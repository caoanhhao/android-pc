package com.android.hyprtile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OverviewTest {
    private val area = Box(0, 45, 2538, 1058)

    @Test
    fun noMinimizedWindowsNoShelf() {
        assertEquals(emptyList<Box>(), minimizedShelf(area, emptyList()))
        assertEquals(emptyList<Box>(), minimizedShelf(Box(0, 0, 0, 0), listOf(100 to 100)))
    }

    @Test
    fun oneWindowSitsCentredAtTheBottom() {
        // Chromium minimized by Back: its last tile was 617 x 495.
        val (b) = minimizedShelf(area, listOf(617 to 495))
        val gap = area.height / 40
        assertEquals(area.bottom - gap, b.bottom)
        assertEquals(area.height / 5, b.height)
        assertEquals(617.0 / 495, b.width.toDouble() / b.height, 0.02)
        assertEquals(area.left + area.width / 2.0, (b.left + b.right) / 2.0, 1.0)
    }

    @Test
    fun boxesKeepOrderAndDoNotOverlap() {
        val boxes = minimizedShelf(area, listOf(600 to 1000, 1250 to 1000, 400 to 400))
        assertEquals(3, boxes.size)
        boxes.zipWithNext().forEach { (a, b) -> assertTrue("$a before $b", a.right < b.left) }
        assertTrue(boxes.all { it.bottom == boxes[0].bottom && it.height == boxes[0].height })
    }

    @Test
    fun oddShapesAreClamped() {
        val (tall, wide) = minimizedShelf(area, listOf(100 to 2000, 3000 to 100))
        assertEquals(0.5, tall.width.toDouble() / tall.height, 0.02)
        assertEquals(2.0, wide.width.toDouble() / wide.height, 0.02)
        val (unknown) = minimizedShelf(area, listOf(0 to 0))
        assertEquals(unknown.height, unknown.width)
    }

    @Test
    fun aLongRowShrinksIntoTheArea() {
        val boxes = minimizedShelf(area, List(20) { 1000 to 500 })
        assertTrue(boxes.first().left >= area.left)
        assertTrue(boxes.last().right <= area.right)
        assertTrue(boxes[0].height < area.height / 5)
        assertTrue(boxes.all { it.top >= area.top })
    }
}
