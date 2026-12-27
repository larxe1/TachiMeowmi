package tachiyomi.presentation.widget

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.Dp
import androidx.core.graphics.drawable.toBitmap
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.ImageProvider
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.padding
import androidx.glance.unit.ColorProvider
import coil3.annotation.ExperimentalCoilApi
import coil3.asDrawable
import coil3.imageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.transformations
import coil3.size.Precision
import coil3.size.Scale
import coil3.transform.RoundedCornersTransformation
import dev.zacsweers.metro.HasMemberInjections
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.util.system.dpToPx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import mihon.core.metro.metroGraph
import mihon.presentation.widget.di.PresentationWidgetGraph
import tachiyomi.domain.manga.model.MangaCover
import tachiyomi.domain.updates.interactor.GetUpdates
import tachiyomi.domain.updates.model.UpdatesWithRelations
import tachiyomi.presentation.widget.components.LockedWidget
import tachiyomi.presentation.widget.components.UpdatesWidget
import tachiyomi.presentation.widget.components.WidgetThumbnailHeight
import tachiyomi.presentation.widget.components.WidgetThumbnailWidth
import tachiyomi.presentation.widget.util.appWidgetBackgroundRadius
import kotlin.time.Clock
import kotlin.time.Instant

@HasMemberInjections
abstract class BaseUpdatesGridGlanceWidget : GlanceAppWidget() {

    @Inject private lateinit var getUpdates: GetUpdates

    @Inject private lateinit var preferences: SecurityPreferences

    override val sizeMode = SizeMode.Exact

    abstract val foreground: ColorProvider
    abstract val background: ImageProvider
    abstract val topPadding: Dp
    abstract val bottomPadding: Dp

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        context.metroGraph<PresentationWidgetGraph>().inject(this)
        val locked = preferences.useAuthenticator.get()
        val initialDisplayMode = UpdatesWidgetPreferences.getDisplayMode(context)
        val containerModifier = GlanceModifier
            .fillMaxSize()
            .background(background)
            .appWidgetBackground()
            .padding(top = topPadding, bottom = bottomPadding)
            .appWidgetBackgroundRadius()

        provideContent {
            // If app lock enabled, don't do anything
            if (locked) {
                LockedWidget(
                    foreground = foreground,
                    modifier = containerModifier,
                )
                return@provideContent
            }

            val flow = remember {
                combine(
                    getUpdates.subscribe(false, DateLimit),
                    UpdatesWidgetPreferences.observeDisplayMode(context),
                ) { rawData, mode ->
                    rawData.prepareEntries(context) to mode
                }
            }
            val widgetState by flow.collectAsState(initial = null)
            UpdatesWidget(
                entries = widgetState?.first,
                displayMode = widgetState?.second ?: initialDisplayMode,
                contentColor = foreground,
                modifier = containerModifier,
            )
        }
    }

    @OptIn(ExperimentalCoilApi::class)
    private suspend fun List<UpdatesWithRelations>.prepareEntries(
        context: Context,
    ): List<UpdatesWidgetEntry> {
        val grouped = groupUpdatesForWidget(this)
        if (grouped.isEmpty()) {
            return emptyList()
        }

        val updatesByMangaId = LinkedHashMap<Long, UpdatesWithRelations>(grouped.size)
        for (item in this) {
            if (!updatesByMangaId.containsKey(item.mangaId)) {
                updatesByMangaId[item.mangaId] = item
                if (updatesByMangaId.size >= grouped.size) {
                    break
                }
            }
        }

        // Keep thumbnails compact so up to 20 RemoteViews bitmaps stay well under the 1 MB binder limit.
        val isApiSOrAbove = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val maxWidthPx = if (isApiSOrAbove) MAX_THUMBNAIL_WIDTH_PX_S else MAX_THUMBNAIL_WIDTH_PX_PRE_S
        val maxHeightPx = if (isApiSOrAbove) MAX_THUMBNAIL_HEIGHT_PX_S else MAX_THUMBNAIL_HEIGHT_PX_PRE_S
        val widthPx = WidgetThumbnailWidth.value.toInt().dpToPx.coerceAtMost(maxWidthPx)
        val heightPx = WidgetThumbnailHeight.value.toInt().dpToPx.coerceAtMost(maxHeightPx)
        val roundPx = context.resources.getDimension(R.dimen.appwidget_inner_radius)

        return withContext(Dispatchers.Default) {
            grouped.map { entry ->
                val updatesView = updatesByMangaId[entry.mangaId] ?: return@map entry
                val bitmap = loadCoverThumbnail(
                    context = context,
                    updatesView = updatesView,
                    widthPx = widthPx,
                    heightPx = heightPx,
                    roundPx = roundPx,
                    isApiSOrAbove = isApiSOrAbove,
                )
                entry.copy(cover = bitmap)
            }
        }
    }

    @OptIn(ExperimentalCoilApi::class)
    private suspend fun loadCoverThumbnail(
        context: Context,
        updatesView: UpdatesWithRelations,
        widthPx: Int,
        heightPx: Int,
        roundPx: Float,
        isApiSOrAbove: Boolean,
    ): Bitmap? {
        return runCatching {
            val request = ImageRequest.Builder(context)
                .data(
                    MangaCover(
                        mangaId = updatesView.mangaId,
                        sourceId = updatesView.sourceId,
                        isMangaFavorite = true,
                        url = updatesView.coverData.url,
                        lastModified = updatesView.coverData.lastModified,
                    ),
                )
                .memoryCachePolicy(CachePolicy.DISABLED)
                .precision(Precision.EXACT)
                .size(widthPx, heightPx)
                .scale(Scale.FILL)
                .let {
                    if (!isApiSOrAbove) {
                        it.transformations(RoundedCornersTransformation(roundPx))
                    } else {
                        it // Handled by system
                    }
                }
                .build()
            val rawBitmap = context.imageLoader.execute(request)
                .image
                ?.asDrawable(context.resources)
                ?.toBitmap()
                ?: return null

            if (isApiSOrAbove && rawBitmap.config != Bitmap.Config.RGB_565) {
                rawBitmap.copy(Bitmap.Config.RGB_565, false)?.also {
                    rawBitmap.recycle()
                } ?: rawBitmap
            } else {
                rawBitmap
            }
        }.getOrNull()
    }

    companion object {
        private const val MAX_THUMBNAIL_WIDTH_PX_S = 88
        private const val MAX_THUMBNAIL_HEIGHT_PX_S = 124
        private const val MAX_THUMBNAIL_WIDTH_PX_PRE_S = 72
        private const val MAX_THUMBNAIL_HEIGHT_PX_PRE_S = 101

        val DateLimit: Instant
            get() = Clock.System.now().minus(3, DateTimeUnit.MONTH, TimeZone.currentSystemDefault())
    }
}
