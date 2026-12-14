package com.android.hyprtile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MonitorTest {
    @Test
    fun parsesSelectors() {
        assertEquals(MonitorSelector.Toward(Direction.LEFT), MonitorSelector.parse("l"))
        assertEquals(MonitorSelector.Toward(Direction.RIGHT), MonitorSelector.parse("right"))
        assertEquals(MonitorSelector.Relative(1), MonitorSelector.parse("+1"))
        assertEquals(MonitorSelector.Relative(-1), MonitorSelector.parse("-1"))
        assertEquals(MonitorSelector.Id(2), MonitorSelector.parse("2"))
        assertEquals(MonitorSelector.Id(2), MonitorSelector.parse("DISPLAY-2"))
        assertEquals(MonitorSelector.Id(0), MonitorSelector.parse("display-0"))
        assertNull(MonitorSelector.parse(""))
        assertNull(MonitorSelector.parse("HDMI-A-1"))
        assertNull(MonitorSelector.parse("+x"))
    }

    @Test
    fun picksMonitors() {
        val displays = listOf(2, 0)
        val right = { d: Direction -> if (d == Direction.RIGHT) 2 else null }
        assertEquals(2, pickMonitor(MonitorSelector.Relative(1), 0, displays, right))
        assertEquals(0, pickMonitor(MonitorSelector.Relative(1), 2, displays, right))
        assertEquals(2, pickMonitor(MonitorSelector.Relative(-1), 0, displays, right))
        assertEquals(2, pickMonitor(MonitorSelector.Toward(Direction.RIGHT), 0, displays, right))
        assertNull(pickMonitor(MonitorSelector.Toward(Direction.LEFT), 0, displays, right))
        assertEquals(2, pickMonitor(MonitorSelector.Id(2), 0, displays, right))
        assertNull(pickMonitor(MonitorSelector.Id(0), 0, displays, right))
        assertNull(pickMonitor(MonitorSelector.Id(5), 0, displays, right))
        assertNull(pickMonitor(MonitorSelector.Relative(1), 0, listOf(0), right))
    }

    @Test
    fun parsesMoveWindow() {
        assertEquals(MoveWindowArg.InDirection(Direction.UP), MoveWindowArg.parse("u"))
        assertEquals(MoveWindowArg.ToMonitor(MonitorSelector.Relative(1), false), MoveWindowArg.parse("mon:+1"))
        assertEquals(MoveWindowArg.ToMonitor(MonitorSelector.Id(2), true), MoveWindowArg.parse("mon:2 silent"))
        assertEquals(MoveWindowArg.ToMonitor(MonitorSelector.Toward(Direction.LEFT), false), MoveWindowArg.parse("MON: l"))
        assertNull(MoveWindowArg.parse("mon:2 loud"))
        assertNull(MoveWindowArg.parse("mon:"))
        assertNull(MoveWindowArg.parse("x"))
    }
}
