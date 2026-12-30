package eu.kanade.tachiyomi.ui.reader.viewer.webtoon

import android.graphics.PointF
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import androidx.core.app.ActivityCompat
import androidx.core.view.doOnNextLayout
import androidx.core.view.doOnPreDraw
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.WebtoonLayoutManager
import app.tachimeowmi.ui.reader.MeowmiReaderTools
import app.tachimeowmi.ui.reader.PageProfile
import app.tachimeowmi.ui.reader.ReaderPosition
import app.tachimeowmi.ui.reader.ReaderVision
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.model.ChapterTransition
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.viewer.Viewer
import eu.kanade.tachiyomi.ui.reader.viewer.ViewerNavigation.NavigationRegion
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import mihon.app.di.appGraph
import tachiyomi.core.common.util.system.logcat
import kotlin.math.max
import kotlin.math.min

/**
 * Implementation of a [Viewer] to display pages with a [RecyclerView].
 */
class WebtoonViewer(val activity: ReaderActivity, val isContinuous: Boolean = true) : Viewer {

    val graph by lazy { activity.appGraph }
    val downloadManager by lazy { graph.downloadManager }
    val readerPreferences by lazy { graph.readerPreferences }

    private val scope = MainScope()

    /**
     * Recycler view used by this viewer.
     */
    val recycler = WebtoonRecyclerView(activity)

    /**
     * Frame containing the recycler view.
     */
    private val frame = WebtoonFrame(activity)

    /**
     * Distance to scroll when the user taps on one side of the recycler view.
     */
    private val scrollDistance = activity.resources.displayMetrics.heightPixels * 3 / 4

    /**
     * Layout manager of the recycler view.
     */
    private val layoutManager = WebtoonLayoutManager(activity, scrollDistance)

    /**
     * Configuration used by this viewer, like allow taps, or crop image borders.
     */
    val config = WebtoonConfig(scope, readerPreferences)

    /**
     * Adapter of the recycler view.
     */
    private val adapter = WebtoonAdapter(this)

    /**
     * Currently active item. It can be a chapter page or a chapter transition.
     */
    private var currentPage: Any? = null

    private class PendingOffset(val page: ReaderPage, val fraction: Float)
    private var pendingOffset: PendingOffset? = null
    private var deferredLastPage: ReaderPage? = null
    private var adaptivePage: ReaderPage? = null
    private var adaptiveProfile: PageProfile? = null

    internal fun setAdaptiveProfile(page: ReaderPage?, profile: PageProfile?) {
        adaptivePage = page.takeIf { profile != null }
        adaptiveProfile = profile
    }

    internal fun adaptiveSpeed(): Float {
        val profile = adaptiveProfile ?: return 1f
        return if (currentPage === adaptivePage) ReaderVision.speed(profile.density) else 1f
    }

    private fun stepDistance(forward: Boolean): Int {
        val profile = adaptiveProfile
        val page = adaptivePage
        if (page != null && page === currentPage && profile != null) {
            decodedHolder(page)?.adaptiveDistance(profile, forward)?.let { return it }
        }
        return if (forward) scrollDistance else -scrollDistance
    }

    /**
     * Callback invoked whenever the user touches or drags the webtoon so auto-scroll pauses cleanly.
     */
    var onAutoScrollUserTouch: (() -> Unit)? = null

    private var isAutoScrolling = false
    private var autoScrollConsumedDy = 0

    private val threshold: Int by lazy { readerPreferences.readerHideThreshold.get().threshold }

    init {
        recycler.sidePaddingPercent = config.sidePadding
        recycler.setItemViewCacheSize(RECYCLER_VIEW_CACHE_SIZE)
        recycler.isVisible = false // Don't let the recycler layout yet
        recycler.layoutParams = ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        recycler.isFocusable = false
        recycler.itemAnimator = null
        recycler.layoutManager = layoutManager
        recycler.adapter = adapter
        recycler.onUserTouchListener = { onAutoScrollUserTouch?.invoke() }
        frame.onUserTouchListener = {
            pendingOffset = null
            onAutoScrollUserTouch?.invoke()
        }
        recycler.addOnScrollListener(
            object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                        pendingOffset = null
                        onAutoScrollUserTouch?.invoke()
                    }
                }

                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (isAutoScrolling) {
                        autoScrollConsumedDy += dy
                    }
                    onScrolled()

                    if (
                        !isAutoScrolling &&
                        (dy > threshold || dy < -threshold) &&
                        activity.viewModel.state.value.menuVisible
                    ) {
                        activity.hideMenu()
                    }

                    if (dy < 0) {
                        val firstIndex = layoutManager.findFirstVisibleItemPosition()
                        val firstItem = adapter.items.getOrNull(firstIndex)
                        if (firstItem is ChapterTransition.Prev && firstItem.to != null) {
                            activity.requestPreloadChapter(firstItem.to)
                        }
                    }

                    val lastIndex = layoutManager.findLastEndVisibleItemPosition()
                    val lastItem = adapter.items.getOrNull(lastIndex)
                    if (lastItem is ChapterTransition.Next && lastItem.to == null) {
                        activity.showMenu()
                    }
                }
            },
        )
        recycler.tapListener = { event ->
            val viewPosition = IntArray(2)
            recycler.getLocationOnScreen(viewPosition)
            val viewPositionRelativeToWindow = IntArray(2)
            recycler.getLocationInWindow(viewPositionRelativeToWindow)
            val pos = PointF(
                (event.rawX - viewPosition[0] + viewPositionRelativeToWindow[0]) / recycler.width,
                (event.rawY - viewPosition[1] + viewPositionRelativeToWindow[1]) / recycler.originalHeight,
            )
            when (config.navigator.getAction(pos)) {
                NavigationRegion.MENU -> activity.toggleMenu()
                NavigationRegion.NEXT, NavigationRegion.RIGHT -> scrollDown()
                NavigationRegion.PREV, NavigationRegion.LEFT -> scrollUp()
            }
        }
        recycler.longTapListener = f@{ event ->
            if (activity.viewModel.state.value.menuVisible || config.longTapEnabled) {
                val child = recycler.findChildViewUnder(event.x, event.y)
                if (child != null) {
                    val position = recycler.getChildAdapterPosition(child)
                    val item = adapter.items.getOrNull(position)
                    if (item is ReaderPage) {
                        activity.onPageLongTap(item)
                        return@f true
                    }
                }
            }
            false
        }

        config.imagePropertyChangedListener = {
            recycler.sidePaddingPercent = config.sidePadding
            refreshAdapter()
        }

        config.themeChangedListener = {
            ActivityCompat.recreate(activity)
        }

        config.doubleTapZoomChangedListener = {
            frame.doubleTapZoom = it
        }

        config.zoomPropertyChangedListener = {
            frame.zoomOutDisabled = it
        }

        config.navigationModeChangedListener = {
            val showOnStart = config.navigationOverlayOnStart || config.forceNavigationOverlay
            activity.binding.navigationOverlay.setNavigation(config.navigator, showOnStart)
        }

        frame.layoutParams = ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        frame.addView(recycler)
    }

    private fun checkAllowPreload(page: ReaderPage?): Boolean {
        // Page is transition page - preload allowed
        page ?: return true

        // Initial opening - preload allowed
        currentPage ?: return true

        val nextItem = adapter.items.getOrNull(adapter.items.size - 1)
        val nextChapter = (nextItem as? ChapterTransition.Next)?.to ?: (nextItem as? ReaderPage)?.chapter

        // Allow preload for
        // 1. Going between pages of same chapter
        // 2. Next chapter page
        return when (page.chapter) {
            (currentPage as? ReaderPage)?.chapter -> true
            nextChapter -> true
            else -> false
        }
    }

    /**
     * Returns the view this viewer uses.
     */
    override fun getView(): View {
        return frame
    }

    /**
     * Destroys this viewer. Called when leaving the reader or swapping viewers.
     */
    override fun destroy() {
        super.destroy()
        setAdaptiveProfile(null, null)
        pendingOffset = null
        deferredLastPage = null
        onAutoScrollUserTouch = null
        frame.onUserTouchListener = null
        recycler.onUserTouchListener = null
        scope.cancel()
    }

    /**
     * Called from the RecyclerView listener when a [page] is marked as active. It notifies the
     * activity of the change and requests the preload of the next chapter if this is the last page.
     */
    private fun onPageSelected(page: ReaderPage, allowPreload: Boolean) {
        val pages = page.chapter.pages ?: return
        logcat { "onPageSelected: ${page.number}/${pages.size}" }
        val unreadLast = page === pages.lastOrNull() && !page.chapter.chapter.read
        deferredLastPage = page.takeIf { unreadLast && !endVisible(page) }
        activity.onPageSelected(page, allowCompletion = deferredLastPage == null)

        // Preload next chapter once we're within the last 5 pages of the current chapter
        val inPreloadRange = pages.size - page.number < 5
        if (inPreloadRange && allowPreload && page.chapter == adapter.currentChapter) {
            logcat { "Request preload next chapter because we're at page ${page.number} of ${pages.size}" }
            val nextItem = adapter.items.getOrNull(adapter.items.size - 1)
            val transitionChapter = (nextItem as? ChapterTransition.Next)?.to ?: (nextItem as?ReaderPage)?.chapter
            if (transitionChapter != null) {
                logcat { "Requesting to preload chapter ${transitionChapter.chapter.chapterNumber}" }
                activity.requestPreloadChapter(transitionChapter)
            }
        }
    }

    /**
     * Called from the RecyclerView listener when a [transition] is marked as active. It request the
     * preload of the destination chapter of the transition.
     */
    private fun onTransitionSelected(transition: ChapterTransition) {
        logcat { "onTransitionSelected: $transition" }
        val toChapter = transition.to
        if (toChapter != null) {
            logcat { "Request preload destination chapter because we're on the transition" }
            activity.requestPreloadChapter(toChapter)
        }
    }

    /**
     * Tells this viewer to set the given [chapters] as active.
     */
    override fun setChapters(chapters: ViewerChapters) {
        val forceTransition = config.alwaysShowChapterTransition || currentPage is ChapterTransition
        adapter.setChapters(chapters, forceTransition)
        if (pendingOffset?.page?.chapter != chapters.currChapter) pendingOffset = null

        if (recycler.isGone) {
            logcat { "Recycler first layout" }
            val pages = chapters.currChapter.pages ?: return
            val page = pages[chapters.currChapter.requestedPage.coerceIn(pages.indices)]
            moveToPosition(page, activity.viewModel.takeResumeFraction(page) ?: 0f)
            recycler.isVisible = true
        }
    }

    /**
     * Tells this viewer to move to the given [page].
     */
    override fun moveToPage(page: ReaderPage) {
        moveToPosition(page, 0f)
    }

    internal fun moveToPosition(page: ReaderPage, fraction: Float) {
        pendingOffset = null
        val position = adapter.items.indexOf(page)
        if (position != -1) {
            recycler.stopScroll()
            if (fraction > 0f && fraction <= 1f) pendingOffset = PendingOffset(page, fraction)
            layoutManager.scrollToPositionWithOffset(position, 0)
            if (pendingOffset != null || layoutManager.findLastEndVisibleItemPosition() == -1) {
                onScrolled(pos = position)
            }
            // A return jump can land on an already decoded, cached holder.
            scheduleOffset(page, waitForDecode = true)
        } else {
            logcat { "Page $page not found in adapter" }
        }
    }

    internal fun readingPosition(): ReaderPosition? {
        if (pendingOffset != null || recycler.isLayoutRequested || recycler.hasPendingAdapterUpdates()) return null
        val page = currentPage as? ReaderPage ?: return null
        val holder = decodedHolder(page) ?: return null
        val view = holder.itemView
        val fraction = MeowmiReaderTools.imageFraction(view.top - recycler.paddingTop, view.height) ?: return null
        return ReaderPosition(page.chapter.chapter.id, page.index, page.chapter.pages?.size ?: return null, fraction)
    }

    private fun pageHolder(page: ReaderPage): WebtoonPageHolder? {
        val position = adapter.items.indexOf(page)
        if (position == RecyclerView.NO_POSITION) return null
        return recycler.findViewHolderForAdapterPosition(position) as? WebtoonPageHolder
    }

    private fun decodedHolder(page: ReaderPage): WebtoonPageHolder? = pageHolder(page)?.takeIf { it.isDecoded(page) }

    private fun endVisible(page: ReaderPage): Boolean {
        val view = decodedHolder(page)?.itemView ?: return false
        if (view.height <= 0 || view.isLayoutRequested || pendingOffset != null) return false
        return MeowmiReaderTools.endVisible(
            view.bottom - recycler.paddingTop,
            recycler.height - recycler.paddingTop - recycler.paddingBottom,
        )
    }

    private fun checkLastPage() {
        val page = deferredLastPage ?: return
        if (currentPage !== page || !endVisible(page)) return
        deferredLastPage = null
        activity.viewModel.onWebtoonEndReached(page)
    }

    internal fun onPageDecodeFailed(page: ReaderPage) {
        if (pendingOffset?.page === page) pendingOffset = null
    }

    internal fun onPageDecoded(page: ReaderPage) {
        if (deferredLastPage === page) recycler.doOnPreDraw { checkLastPage() }
        scheduleOffset(page, waitForDecode = false)
    }

    private fun scheduleOffset(page: ReaderPage, waitForDecode: Boolean) {
        val pending = pendingOffset?.takeIf { it.page === page } ?: return
        // The placeholder has viewport height. Only the post-decode layout has the actual strip height.
        recycler.doOnPreDraw {
            if (pendingOffset !== pending) return@doOnPreDraw
            val holder = pageHolder(page)
            val position = holder?.bindingAdapterPosition ?: RecyclerView.NO_POSITION
            if (holder == null || position == RecyclerView.NO_POSITION || adapter.items.getOrNull(position) !== page) {
                pendingOffset = null
                return@doOnPreDraw
            }
            if (waitForDecode && holder.awaitingDecode(page)) return@doOnPreDraw
            val offset = MeowmiReaderTools.imageOffset(pending.fraction, holder.itemView.height)
            if (!holder.isDecoded(page) || offset == null) {
                pendingOffset = null
                return@doOnPreDraw
            }
            layoutManager.scrollToPositionWithOffset(position, offset)
            recycler.doOnNextLayout {
                if (pendingOffset === pending) {
                    pendingOffset = null
                    checkLastPage()
                }
            }
        }
    }

    fun onScrolled(pos: Int? = null) {
        if (pos == null && pendingOffset != null) return
        checkLastPage()
        val position = pos ?: activePosition()
        val item = adapter.items.getOrNull(position)
        val allowPreload = checkAllowPreload(item as? ReaderPage)
        if (item != null && currentPage != item) {
            deferredLastPage = null
            currentPage = item
            when (item) {
                is ReaderPage -> onPageSelected(item, allowPreload)
                is ChapterTransition -> onTransitionSelected(item)
            }
        }
    }

    private fun activePosition(): Int {
        val position = layoutManager.findLastEndVisibleItemPosition()
        val child = layoutManager.findViewByPosition(position)
        if (child != null && child.bottom > recycler.paddingTop) return position
        // A tall strip positioned exactly at y=0 has neither edge inside the end-visible test.
        // Don't report the offscreen preceding page or its transition after a deliberate jump.
        return layoutManager.findFirstVisibleItemPosition()
    }

    /**
     * Programmatically scrolls down by [deltaPx] pixels for auto-scroll.
     * Returns true if the recycler actually moved, or false if unavailable or at the bottom.
     */
    fun scrollByAutoScroll(deltaPx: Int): Boolean {
        if (pendingOffset != null) return false
        if (deltaPx <= 0 || !recycler.isAttachedToWindow || !recycler.isVisible) {
            return false
        }
        if (!recycler.canScrollVertically(1)) {
            return false
        }
        isAutoScrolling = true
        autoScrollConsumedDy = 0
        return try {
            recycler.scrollBy(0, deltaPx)
            autoScrollConsumedDy > 0
        } finally {
            isAutoScrolling = false
        }
    }

    /**
     * Scrolls up by [scrollDistance].
     */
    private fun scrollUp() {
        pendingOffset = null
        val distance = stepDistance(forward = false)
        if (config.usePageTransitions) {
            recycler.smoothScrollBy(0, distance)
        } else {
            recycler.scrollBy(0, distance)
        }
    }

    /**
     * Scrolls down by [scrollDistance].
     */
    private fun scrollDown() {
        pendingOffset = null
        val distance = stepDistance(forward = true)
        if (config.usePageTransitions) {
            recycler.smoothScrollBy(0, distance)
        } else {
            recycler.scrollBy(0, distance)
        }
    }

    /**
     * Called from the containing activity when a key [event] is received. It should return true
     * if the event was handled, false otherwise.
     */
    override fun handleKeyEvent(event: KeyEvent): Boolean {
        val isUp = event.action == KeyEvent.ACTION_UP

        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (!config.volumeKeysEnabled || activity.viewModel.state.value.menuVisible) {
                    return false
                } else if (isUp) {
                    if (!config.volumeKeysInverted) scrollDown() else scrollUp()
                }
            }
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (!config.volumeKeysEnabled || activity.viewModel.state.value.menuVisible) {
                    return false
                } else if (isUp) {
                    if (!config.volumeKeysInverted) scrollUp() else scrollDown()
                }
            }
            KeyEvent.KEYCODE_MENU -> if (isUp) activity.toggleMenu()

            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_PAGE_UP,
            -> if (isUp) scrollUp()

            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_PAGE_DOWN,
            -> if (isUp) scrollDown()
            else -> return false
        }
        return true
    }

    /**
     * Called from the containing activity when a generic motion [event] is received. It should
     * return true if the event was handled, false otherwise.
     */
    override fun handleGenericMotionEvent(event: MotionEvent): Boolean {
        return false
    }

    /**
     * Notifies adapter of changes around the current page to trigger a relayout in the recycler.
     * Used when an image configuration is changed.
     */
    private fun refreshAdapter() {
        val position = layoutManager.findLastEndVisibleItemPosition()
        adapter.refresh()
        adapter.notifyItemRangeChanged(
            max(0, position - 3),
            min(position + 3, adapter.itemCount - 1),
        )
    }
}

// Double the cache size to reduce rebinds/recycles incurred by the extra layout space on scroll direction changes
private const val RECYCLER_VIEW_CACHE_SIZE = 4
