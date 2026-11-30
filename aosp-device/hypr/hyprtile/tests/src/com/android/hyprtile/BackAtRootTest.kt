package com.android.hyprtile

import org.junit.Assert.assertEquals
import org.junit.Test

class BackAtRootTest {
    private fun back(tiling: Boolean = true, fromBack: Boolean = true, inDesk: Boolean = true, optIn: Boolean = false, fullscreen: Boolean = false) =
        backAtRoot(tiling, fromBack, inDesk, optIn, fullscreen)

    @Test
    fun deskAppsThatDoNotOptInAreLeftToShell() {
        assertEquals(BackAtRoot.SHELL, back(optIn = false))
    }

    @Test
    fun deskAppsThatOptInAreMinimized() {
        // Chrome, Brave, Where Winds Meet: Shell did nothing for them.
        assertEquals(BackAtRoot.MINIMIZE, back(optIn = true))
    }

    @Test
    fun fullscreenWindowsGoBackToTheirWorkspaceMinimized() {
        // Where Winds Meet fullscreen quit on Back.
        assertEquals(BackAtRoot.MINIMIZE_ON_WORKSPACE, back(inDesk = false, optIn = true, fullscreen = true))
        assertEquals(BackAtRoot.MINIMIZE_ON_WORKSPACE, back(inDesk = false, optIn = false, fullscreen = true))
    }

    @Test
    fun otherFullscreenTasksKeepAndroidsBack() {
        assertEquals(BackAtRoot.ANDROID, back(inDesk = false))
    }

    @Test
    fun moveTaskToBackAndTilingOffAreNotChanged() {
        assertEquals(BackAtRoot.SHELL, back(fromBack = false, optIn = true))
        assertEquals(BackAtRoot.ANDROID, back(fromBack = false, inDesk = false, fullscreen = true))
        assertEquals(BackAtRoot.SHELL, back(tiling = false, optIn = true))
        assertEquals(BackAtRoot.ANDROID, back(tiling = false, inDesk = false, fullscreen = true))
    }
}
