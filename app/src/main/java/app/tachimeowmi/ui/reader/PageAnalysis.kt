package app.tachimeowmi.ui.reader

import kotlin.math.abs

internal data class PanelRect(val left: Float, val top: Float, val right: Float, val bottom: Float)

internal data class PageProfile(
    val panels: List<PanelRect>,
    val density: Float,
    val gutters: List<Float>,
    val fingerprint: PageFingerprint?,
) {
    // Coordinates are fractions of the rendered page height. Don't clamp at a page seam:
    // the surrounding strip can contain several pages within a single viewport.
    fun step(from: Float, viewport: Float, forward: Boolean = true): Float {
        if (!from.isFinite()) return 0f
        if (!viewport.isFinite() || viewport <= 0f) return from
        val distance = viewport * (0.89f - 0.08f * density)
        val target = if (forward) from + distance else from - distance
        return gutters.minByOrNull { abs(it - target) }
            ?.takeIf { abs(it - target) <= viewport * 0.1f }
            ?: target
    }
}

// Compare local tone AND detail. A similar amount of white space or the same panel
// layout alone isn't evidence of a duplicate. No source bitmap or pixel buffer is retained.
internal class PageFingerprint(
    private val aspect: Float,
    private val tones: IntArray,
    private val detail: IntArray,
) {
    fun matches(other: PageFingerprint): Boolean {
        if (abs(aspect - other.aspect) > minOf(aspect, other.aspect) * 0.03f) return false
        var toneError = 0
        var detailError = 0
        for (i in tones.indices) {
            val toneDelta = abs(tones[i] - other.tones[i])
            val detailDelta = abs(detail[i] - other.detail[i])
            if (toneDelta > 40 || detailDelta > 80) return false
            toneError += toneDelta
            detailError += detailDelta
        }
        return toneError <= 7 * tones.size && detailError <= 12 * tones.size
    }
}

internal object PageAnalysis {
    private const val GRID = 16
    private const val CELLS = GRID * GRID
    private val fallback = PageProfile(listOf(PanelRect(0f, 0f, 1f, 1f)), 0f, emptyList(), null)

    // Input is a small, row-major ARGB thumbnail, never the full decoder output.
    fun analyze(pixels: IntArray, width: Int, height: Int, rtl: Boolean = false): PageProfile {
        if (width !in 1..1024 || height !in 1..1024 || pixels.size > 262_144 || width * height != pixels.size) {
            return fallback
        }
        val luma = IntArray(pixels.size)
        val tones = IntArray(CELLS)
        val detail = IntArray(CELLS)
        val counts = IntArray(CELLS)
        var edges = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                val color = pixels[i]
                val red = color ushr 16 and 255
                val green = color ushr 8 and 255
                val blue = color and 255
                val gray = (77 * red + 150 * green + 29 * blue) ushr 8
                // Composite on paper so RGB hidden behind transparency produces no detail.
                val value = 255 - (255 - gray) * (color ushr 24) / 255
                luma[i] = value
                val cell = (y * GRID / height) * GRID + x * GRID / width
                tones[cell] += value
                counts[cell]++
                if ((x > 0 && abs(value - luma[i - 1]) >= 32) || (y > 0 && abs(value - luma[i - width]) >= 32)) {
                    edges++
                    detail[cell]++
                }
            }
        }
        val density = (edges * 3f / pixels.size).coerceAtMost(1f)
        val fingerprint = if (width >= GRID && height >= GRID && edges >= pixels.size * 0.02f) {
            for (i in tones.indices) {
                tones[i] /= counts[i]
                detail[i] = detail[i] * 255 / counts[i]
            }
            // Sparse page numbers, flat halftones and low-contrast filler are not safe to skip.
            if (tones.max() - tones.min() >= 48 && detail.count { it >= 12 } >= 24) {
                PageFingerprint(width.toFloat() / height, tones, detail)
            } else {
                null
            }
        } else {
            null
        }
        val layout = Layout(luma, width, height, rtl)
        val page = Box(0, 0, width, height)
        val rows = layout.bands(page, horizontal = true)
        val panels = buildList { layout.split(page, rows, 0, this) }
        return PageProfile(panels, density, rows.map { it / height.toFloat() }, fingerprint)
    }

    fun sameContent(a: PageProfile, b: PageProfile): Boolean {
        val left = a.fingerprint ?: return false
        val right = b.fingerprint ?: return false
        return left.matches(right)
    }

    // Both windows are in reading order. Never skip a partial or out-of-order match.
    fun recapOverlap(previousTail: List<PageProfile>, currentHead: List<PageProfile>): Int {
        for (n in minOf(previousTail.size, currentHead.size) downTo 1) {
            if ((0 until n).all { sameContent(previousTail[previousTail.size - n + it], currentHead[it]) }) {
                return n
            }
        }
        return 0
    }

    private data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int)

    private class Layout(val luma: IntArray, val width: Int, val height: Int, val rtl: Boolean) {
        private val shortSide = minOf(width, height)
        private val minPanel = maxOf(5, shortSide / 7)
        private val minBand = maxOf(2, shortSide / 100)
        private val paper = flatPaper()

        // Only promote a non-white tone to paper when all four outer edges independently
        // support it. A light stripe through full-bleed art isn't evidence of a gutter.
        private fun flatPaper(): Int? {
            val bottom = (height - 1) * width
            var sum = 0
            for (x in 0 until width) sum += luma[x] + luma[bottom + x]
            for (y in 0 until height) sum += luma[y * width] + luma[y * width + width - 1]
            val tone = sum / (2 * (width + height))
            if (tone > 235) return null

            fun flat(start: Int, stride: Int, length: Int): Boolean {
                var outliers = 0
                for (i in 0 until length) {
                    if (abs(luma[start + i * stride] - tone) > 10) outliers++
                    if (outliers > length / 50) return false
                }
                return true
            }

            if (!flat(0, 1, width) || !flat(bottom, 1, width)) return null
            if (!flat(0, width, height) || !flat(width - 1, width, height)) return null
            // A full-bleed solid drawing interrupted only by narrow white gutters also
            // has a mostly uniform border. Don't invert paper and ink on those pages.
            if (luma.count { abs(it - tone) >= 48 } * 20 < luma.size) return null
            return tone
        }

        // A gutter must span almost the entire local region, have material on both
        // sides, and be wide enough not to be a single line of ink.
        fun bands(box: Box, horizontal: Boolean): List<Int> {
            val start = if (horizontal) box.top else box.left
            val end = if (horizontal) box.bottom else box.right
            if (end - start < minPanel * 2 + minBand) return emptyList()
            val length = if (horizontal) box.right - box.left else box.bottom - box.top
            val stride = if (horizontal) 1 else width
            val lines = IntArray(end - start)
            val strong = if (paper != null) IntArray(lines.size) else null
            for (i in lines.indices) {
                val offset = box.top * width + box.left + i * if (horizontal) width else 1
                var background = 0
                var black = 0
                var ink = 0
                for (j in 0 until length) {
                    val value = luma[offset + j * stride]
                    if (paper != null) {
                        val contrast = abs(value - paper)
                        if (contrast <= 10) background++
                        if (contrast >= 48) ink++
                    } else {
                        if (value >= 238) background++
                        if (value <= 17) black++
                    }
                }
                lines[i] = background - black
                if (strong != null) strong[i] = ink
            }
            val threshold = length - length / (if (paper == null) 25 else 50)
            fun colorAt(i: Int) =
                when {
                    lines[i] >= threshold -> 1
                    lines[i] <= -threshold -> -1
                    else -> 0
                }

            // A stray mark in the margin must not turn a long run of paper into a gutter.
            val span = if (paper != null) minPanel else minPanel / 2
            fun hasArt(from: Int, color: Int): Boolean {
                if (strong != null) {
                    return (from until from + span).count { strong[it] * 100 >= length * 9 } >= 4
                }
                var contrast = 0
                for (i in from until from + span) contrast += length - lines[i] * color
                return contrast * 8 >= span * length
            }

            return buildList {
                var i = 0
                while (i < lines.size) {
                    val first = i
                    val color = colorAt(i++)
                    while (i < lines.size && colorAt(i) == color) i++
                    if (color == 0 || i - first < minBand) continue
                    if (first < minPanel || lines.size - i < minPanel) continue
                    if (color < 0 && i - first > shortSide / 8) continue
                    if (!hasArt(first - span, color) || !hasArt(i, color)) continue
                    add(start + (first + i) / 2)
                }
            }
        }

        // Split full rows before columns. A vertical split exposes local gutters in
        // staggered layouts. The center cut balances recursion; depth caps output at 16.
        fun split(box: Box, rows: List<Int>, depth: Int, result: MutableList<PanelRect>) {
            if (depth < 4) {
                val row = rows.minByOrNull { abs(2 * it - box.top - box.bottom) }
                if (row != null) {
                    visit(box.copy(bottom = row), depth, result)
                    visit(box.copy(top = row), depth, result)
                    return
                }
                val column = bands(box, horizontal = false).minByOrNull { abs(2 * it - box.left - box.right) }
                if (column != null) {
                    val left = box.copy(right = column)
                    val right = box.copy(left = column)
                    visit(if (rtl) right else left, depth, result)
                    visit(if (rtl) left else right, depth, result)
                    return
                }
            }
            result += PanelRect(
                box.left.toFloat() / width,
                box.top.toFloat() / height,
                box.right.toFloat() / width,
                box.bottom.toFloat() / height,
            )
        }

        private fun visit(box: Box, depth: Int, result: MutableList<PanelRect>) {
            split(box, bands(box, horizontal = true), depth + 1, result)
        }
    }
}
