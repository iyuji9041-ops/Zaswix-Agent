package com.zaswix.agent.display

import com.zaswix.agent.ui.AppThemePalette
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackgroundScreenManagerTest {

    @Test fun selectsVirtualDisplayWhenPairedOnAndroid12Plus() {
        val mode = BackgroundScreenManager.resolveMode(
            preferBackground = true,
            showFloatingWindow = true,
            canDrawOverlays = true,
            sdkInt = 34,
            virtualDisplayId = 7,
        )
        assertEquals(BackgroundScreenManager.Mode.VIRTUAL_DISPLAY, mode)
    }

    @Test fun fallsBackToFloatingWindowWhenVirtualDisplayUnavailable() {
        val mode = BackgroundScreenManager.resolveMode(
            preferBackground = true,
            showFloatingWindow = true,
            canDrawOverlays = true,
            sdkInt = 34,
            virtualDisplayId = null,
        )
        assertEquals(BackgroundScreenManager.Mode.FLOATING_WINDOW, mode)
    }

    @Test fun fallsBackToMainScreenWithoutOverlayOrVirtualDisplay() {
        val mode = BackgroundScreenManager.resolveMode(
            preferBackground = true,
            showFloatingWindow = true,
            canDrawOverlays = false,
            sdkInt = 29,
            virtualDisplayId = 5,
        )
        assertEquals(BackgroundScreenManager.Mode.MAIN_SCREEN, mode)
    }

    @Test fun allFourMockupThemesResolve() {
        assertEquals(4, AppThemePalette.ALL.size)
        assertEquals("obsidian", AppThemePalette.forId("unknown").id)
        assertEquals("crimson", AppThemePalette.forId("crimson").id)
        assertEquals("slate", AppThemePalette.forId("slate").id)
        assertEquals("light", AppThemePalette.forId("light").id)
    }
}
