package app.tachimeowmi.ui.reader

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PageAnalysisTest {

    private fun page(
        width: Int = 96,
        height: Int = 96,
        rtl: Boolean = false,
        gray: (Int, Int) -> Int,
    ): PageProfile {
        val pixels = IntArray(width * height) { 0xff000000.toInt() or (gray(it % width, it / width) * 0x010101) }
        return PageAnalysis.analyze(pixels, width, height, rtl)
    }

    private fun drawing(seed: Int, brightness: Int = 0): PageProfile = page { x, y ->
        val block = (x / 6 * 13 + y / 6 * 7 + seed * 5) % 17
        24 + block * 9 + (x + y) % 2 * 52 + brightness
    }

    @Test
    fun `full rows precede column splits with reversed columns only in RTL`() {
        fun grid(rtl: Boolean) = page(rtl = rtl) { x, y ->
            if (x in 46..49 || y in 46..49) 255 else 64
        }
        val topLeft = PanelRect(0f, 0f, 0.5f, 0.5f)
        val topRight = PanelRect(0.5f, 0f, 1f, 0.5f)
        val bottomLeft = PanelRect(0f, 0.5f, 0.5f, 1f)
        val bottomRight = PanelRect(0.5f, 0.5f, 1f, 1f)
        assertEquals(listOf(topLeft, topRight, bottomLeft, bottomRight), grid(false).panels)
        assertEquals(listOf(topRight, topLeft, bottomRight, bottomLeft), grid(true).panels)
        assertEquals(listOf(0.5f), grid(false).gutters)
    }

    @Test
    fun `flat gray paper separates a wide top panel and two bottom panels at thumbnail scale too`() {
        for (scale in listOf(1, 2)) {
            val sheet = page(width = 400 / scale, height = 600 / scale) { col, row ->
                val x = col * scale
                val y = row * scale
                val top = x in 10..389 && y in 10..239
                val lower = (x in 10..189 || x in 200..389) && y in 250..589
                if (top || lower) 0x50 else 0xcc
            }
            val row = (245 / scale).toFloat() / (600 / scale)
            val column = (195 / scale).toFloat() / (400 / scale)
            assertEquals(listOf(row), sheet.gutters)
            assertEquals(
                listOf(
                    PanelRect(0f, 0f, 1f, row),
                    PanelRect(0f, row, column, 1f),
                    PanelRect(column, row, 1f, 1f),
                ),
                sheet.panels,
            )
        }
    }

    @Test
    fun `muted shading stray marks and gray stripes without matching borders are not gutters`() {
        val shading = page { x, y ->
            when {
                x !in 5..90 || y !in 5..90 || y in 46..49 -> 204
                y < 46 -> 80
                else -> 180
            }
        }
        val marks = page { x, y ->
            if (x in 5..90 && (y in 25..27 || y in 68..70)) 80 else 204
        }
        val stripe = page { x, y ->
            when {
                x == 0 || x == 95 -> 150
                y in 46..49 -> 204
                else -> 80
            }
        }
        for (sheet in listOf(shading, marks, stripe)) {
            assertEquals(listOf(PanelRect(0f, 0f, 1f, 1f)), sheet.panels)
            assertTrue(sheet.gutters.isEmpty())
        }
    }

    @Test
    fun `local black gutters in staggered columns are not strip stops`() {
        val staggered = page(rtl = true) { x, y ->
            if (x in 46..49 || (x < 46 && y in 22..25) || (x > 49 && y in 70..73)) 0 else 170
        }
        assertEquals(
            listOf(
                PanelRect(0.5f, 0f, 1f, 0.75f),
                PanelRect(0.5f, 0.75f, 1f, 1f),
                PanelRect(0f, 0f, 0.5f, 0.25f),
                PanelRect(0f, 0.25f, 0.5f, 1f),
            ),
            staggered.panels,
        )
        assertTrue(staggered.gutters.isEmpty())
    }

    @Test
    fun `stray ink thin lines and paper margins do not split a single panel`() {
        val sheet = page { x, y ->
            when {
                x == 48 && y in 15..16 -> 24
                y < 34 || y == 62 || x < 9 || x > 86 -> 255
                else -> 64
            }
        }
        assertEquals(listOf(PanelRect(0f, 0f, 1f, 1f)), sheet.panels)
        assertTrue(sheet.gutters.isEmpty())
    }

    @Test
    fun `many rows keep full strip stops while guided regions stay bounded`() {
        val sheet = page(height = 960) { _, y -> if (y % 32 in 0..3) 255 else 64 }
        assertEquals(29, sheet.gutters.size)
        assertTrue(sheet.panels.size in 2..16)
        assertEquals(0f, sheet.panels.first().top)
        assertEquals(1f, sheet.panels.last().bottom)
        sheet.panels.zipWithNext().forEach { (a, b) -> assertEquals(a.bottom, b.top) }
    }

    @Test
    fun `nearest gutter snaps in both directions without stalling or skipping a viewport`() {
        val sheet = page(height = 400) { _, y -> if (y in 158..161 || y in 182..185) 255 else 64 }
        assertEquals(0.46f, sheet.step(0f, 0.5f))
        assertEquals(0.4f, sheet.step(0.84f, 0.5f, forward = false))
        assertTrue(sheet.step(0.46f, 0.25f) in 0.64f..0.71f)
        assertTrue(sheet.step(0.95f, 0.25f) > 1f)
        assertTrue(sheet.step(0.05f, 1.3f, forward = false) < 0f)
        assertEquals(0.5f, sheet.step(0.5f, Float.NaN))
    }

    @Test
    fun `dense drawings advance less than whitespace and transparency hides RGB`() {
        val blank = PageAnalysis.analyze(IntArray(96 * 96) { it * 367 and 0xffffff }, 96, 96)
        val busy = drawing(0)
        assertEquals(0f, blank.density)
        assertTrue(busy.density in 0.5f..1f)
        assertTrue(busy.step(0f, 0.5f) < blank.step(0f, 0.5f))
        assertNull(blank.fingerprint)
    }

    @Test
    fun `same boundary credits tolerate mild tone change but reject different art and aspect`() {
        val credit = drawing(1)
        assertTrue(PageAnalysis.sameContent(credit, drawing(1, brightness = 4)))
        assertFalse(PageAnalysis.sameContent(credit, drawing(3)))
        val narrow = page(width = 48) { x, y ->
            24 + ((x / 3 * 13 + y / 6 * 7 + 5) % 17) * 9 + (x + y) % 2 * 52
        }
        assertTrue(narrow.fingerprint != null)
        assertFalse(PageAnalysis.sameContent(credit, narrow))
    }

    @Test
    fun `blank sparse and repetitive filler never counts as repeated art`() {
        val white = page { _, _ -> 255 }
        val sparse = page { x, y -> if (x in 40..53 && y in 80..89) 0 else 255 }
        val texture = page { x, y -> (x + y) % 2 * 255 }
        for (sheet in listOf(white, sparse, texture)) {
            assertNull(sheet.fingerprint)
            assertFalse(PageAnalysis.sameContent(sheet, sheet))
            assertEquals(0, PageAnalysis.recapOverlap(listOf(sheet), listOf(sheet)))
        }
    }

    @Test
    fun `recap must be an uninterrupted ordered suffix matching the next prefix`() {
        val a = drawing(1)
        val b = drawing(2)
        val c = drawing(3)
        val tail = listOf(a, b, c)
        assertEquals(2, PageAnalysis.recapOverlap(tail, listOf(drawing(2, 3), c, a)))
        assertEquals(1, PageAnalysis.recapOverlap(tail, listOf(c, b)))
        assertEquals(0, PageAnalysis.recapOverlap(tail, listOf(b, a, c)))
        assertEquals(0, PageAnalysis.recapOverlap(emptyList(), listOf(c)))
        assertEquals(0, PageAnalysis.recapOverlap(tail, emptyList()))
    }

    @Test
    fun `invalid buffers and unsafe sizes return a neutral full page`() {
        val invalid = listOf(
            PageAnalysis.analyze(intArrayOf(), 0, 0),
            PageAnalysis.analyze(intArrayOf(0), Int.MAX_VALUE, Int.MAX_VALUE),
            PageAnalysis.analyze(IntArray(512 * 513), 512, 513),
            PageAnalysis.analyze(IntArray(800), 32, 32),
        )
        for (profile in invalid) {
            assertEquals(listOf(PanelRect(0f, 0f, 1f, 1f)), profile.panels)
            assertNull(profile.fingerprint)
            assertTrue(profile.gutters.isEmpty())
        }
    }
}
