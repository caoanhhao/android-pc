package com.android.hyprtile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverviewTest {
    /** Waydroid's 2538 x 1058 below the 33 px bar, and the same display turned. */
    private val landscape = Box(0, 33, 2538, 1058)
    private val portrait = Box(0, 33, 1058, 2538)
    private val gap = 24
    private val label = 36

    /** Tiled windows of different shapes, then a floating one, as on a busy workspace. */
    private fun windows(n: Int) = List(n) { i ->
        when (i % 4) {
            0 -> 1250 to 1000
            1 -> 620 to 1000
            2 -> 1800 to 760
            else -> 900 to 900
        }
    }

    private fun check(area: Box, sizes: List<Pair<Int, Int>>): List<Box> {
        val cards = overviewGrid(area, sizes, gap, label)
        assertEquals(sizes.size, cards.size)
        for (c in cards) {
            assertTrue("$c inside $area", c.left >= area.left && c.top >= area.top &&
                c.right <= area.right && c.bottom <= area.bottom)
            assertTrue("$c has a thumbnail", c.height > label && c.width > 0)
        }
        for (i in cards.indices) for (j in i + 1 until cards.size) {
            val a = cards[i]
            val b = cards[j]
            val apart = a.right + gap - 1 <= b.left || b.right + gap - 1 <= a.left ||
                a.bottom + gap - 1 <= b.top || b.bottom + gap - 1 <= a.top
            assertTrue("$a and $b are a gap apart", apart)
            // Row by row, left to right.
            assertTrue("$a before $b", b.top > a.top || (b.top == a.top && b.left > a.left))
        }
        for ((c, s) in cards.zip(sizes)) {
            val want = if (s.first <= 0 || s.second <= 0) 1.0
                else (s.first.toDouble() / s.second).coerceIn(OVERVIEW_MIN_ASPECT, OVERVIEW_MAX_ASPECT)
            assertEquals("shape of $c", want, c.width.toDouble() / (c.height - label), 0.02 * want + 0.01)
        }
        return cards
    }

    /** Share of [area] the thumbnails cover. */
    private fun used(area: Box, cards: List<Box>) =
        cards.sumOf { it.width.toDouble() * (it.height - label) } / (area.width.toDouble() * area.height)

    @Test
    fun nothingToLayOut() {
        assertEquals(emptyList<Box>(), overviewGrid(landscape, emptyList(), gap, label))
        assertEquals(emptyList<Box>(), overviewGrid(Box(0, 0, 0, 0), listOf(100 to 100), gap, label))
        assertEquals(emptyList<Box>(), overviewGrid(Box(0, 0, 500, 30), listOf(100 to 100), gap, label))
    }

    @Test
    fun oneWindowFillsTheHeightCentred() {
        for (area in listOf(landscape, portrait)) {
            val (c) = check(area, listOf(1250 to 1000))
            if (area == landscape) assertEquals(area.height.toDouble(), c.height.toDouble(), 1.0) else assertEquals(area.width.toDouble(), c.width.toDouble(), 1.0)
            assertEquals((area.left + area.right) / 2.0, (c.left + c.right) / 2.0, 1.0)
            assertEquals((area.top + area.bottom) / 2.0, (c.top + c.bottom) / 2.0, 1.0)
        }
    }

    @Test
    fun twoWindowsSideBySideInLandscapeStackedInPortrait() {
        val wide = check(landscape, listOf(1250 to 1000, 1250 to 1000))
        assertEquals(wide[0].top, wide[1].top)
        val tall = check(portrait, listOf(1250 to 1000, 1250 to 1000))
        assertTrue(tall[1].top > tall[0].bottom)
    }

    @Test
    fun cardsNeverOverlapAndKeepTheirShape() {
        for (n in listOf(1, 2, 3, 5, 8, 12)) {
            for (area in listOf(landscape, portrait)) check(area, windows(n))
        }
    }

    @Test
    fun theWholeScreenIsUsed() {
        // The old overview drew a workspace as one display-shaped cell, its windows at their
        // places: a sixth of the screen or less once windows overlapped. Now the thumbnails
        // cover most of it, even with many windows (one wide window on the turned display
        // fills its width, a third of the screen).
        for ((n, min) in listOf(1 to 0.33, 2 to 0.55, 3 to 0.55, 5 to 0.5, 8 to 0.45, 12 to 0.4)) {
            for (area in listOf(landscape, portrait)) {
                val share = used(area, check(area, windows(n)))
                assertTrue("$n windows in $area cover $share", share >= min)
            }
        }
    }

    @Test
    fun atLeastAsLargeAsTheBestPlainGrid() {
        // Equal windows: the justified rows match or beat every rows x columns grid.
        for (n in listOf(2, 3, 5, 8, 12)) {
            for (area in listOf(landscape, portrait)) {
                val sizes = List(n) { 1600 to 900 }
                val share = used(area, check(area, sizes))
                var plain = 0.0
                for (rows in 1..n) {
                    val cols = (n + rows - 1) / rows
                    val h = minOf(
                        (area.width - (cols - 1) * gap) / cols / (1600.0 / 900),
                        (area.height - rows * label - (rows - 1) * gap).toDouble() / rows)
                    if (h > 0) plain = maxOf(plain, n * h * h * 1600 / 900 / (area.width.toDouble() * area.height))
                }
                assertTrue("$n windows in $area: $share vs grid $plain", share >= plain - 0.01)
            }
        }
    }

    @Test
    fun oddShapesAreClamped() {
        val (tall, wide, unknown) = check(landscape, listOf(100 to 2000, 3000 to 100, 0 to 0))
        assertEquals(OVERVIEW_MIN_ASPECT, tall.width.toDouble() / (tall.height - label), 0.02)
        assertEquals(OVERVIEW_MAX_ASPECT, wide.width.toDouble() / (wide.height - label), 0.05)
        assertEquals(1.0, unknown.width.toDouble() / (unknown.height - label), 0.02)
    }

    @Test
    fun theOtherWorkspacesGetAStripOnTop() {
        val (none, all) = overviewAreas(landscape, 0, gap)
        assertNull(none)
        assertEquals(landscape, all)
        val (strip, grid) = overviewAreas(landscape, 3, gap)
        strip!!
        assertEquals(landscape.top, strip.top)
        assertEquals(landscape.height / 5, strip.height)
        assertEquals(strip.bottom + gap, grid.top)
        assertEquals(landscape.bottom, grid.bottom)
    }
}
