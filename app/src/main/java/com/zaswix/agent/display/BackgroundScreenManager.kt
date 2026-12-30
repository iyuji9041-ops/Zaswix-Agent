package com.zaswix.agent.display

import android.content.Context
import android.os.Build
import android.provider.Settings as AndroidSettings
import com.zaswix.agent.Settings

/**
 * Pure state/routing layer for Mika-style non-intrusive task execution:
 * - Mode 1 (`FLOATING_WINDOW`): Works immediately on Android 8+ with Overlay permission. Shows a
 *   compact draggable live-preview card above the user's app with step status, Stop, and Open controls.
 * - Mode 2 (`VIRTUAL_DISPLAY`): Uses a hidden Android virtual display (Android 12+, recommended 14+)
 *   when a paired Wireless Debugging / local display helper provides an active displayId.
 */
object BackgroundScreenManager {

    enum class Mode { MAIN_SCREEN, FLOATING_WINDOW, VIRTUAL_DISPLAY }

    data class DisplayState(
        val mode: Mode,
        val activeDisplayId: Int? = null,
        val helperConnected: Boolean = false,
        val supportedVirtualDisplay: Boolean = false,
    )

    @Volatile private var pairedDisplayId: Int? = null
    @Volatile private var helperConnected: Boolean = false

    val isVirtualDisplaySupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    /** Called by an optional Wireless Debugging / local shell helper when a hidden display is created or released. */
    fun setVirtualDisplay(displayId: Int?) {
        pairedDisplayId = displayId?.takeIf { it > 0 }
        helperConnected = pairedDisplayId != null
    }

    fun resolveMode(
        preferBackground: Boolean,
        showFloatingWindow: Boolean,
        canDrawOverlays: Boolean,
        sdkInt: Int,
        virtualDisplayId: Int?,
    ): Mode = when {
        preferBackground && sdkInt >= Build.VERSION_CODES.S && virtualDisplayId != null && virtualDisplayId > 0 ->
            Mode.VIRTUAL_DISPLAY
        showFloatingWindow && canDrawOverlays -> Mode.FLOATING_WINDOW
        else -> Mode.MAIN_SCREEN
    }

    fun currentState(context: Context): DisplayState {
        val settings = Settings(context)
        val canOverlay = runCatching { AndroidSettings.canDrawOverlays(context) }.getOrDefault(false)
        val mode = resolveMode(
            preferBackground = settings.backgroundScreenEnabled,
            showFloatingWindow = settings.floatingTaskWindowEnabled,
            canDrawOverlays = canOverlay,
            sdkInt = Build.VERSION.SDK_INT,
            virtualDisplayId = pairedDisplayId,
        )
        return DisplayState(
            mode = mode,
            activeDisplayId = pairedDisplayId,
            helperConnected = helperConnected,
            supportedVirtualDisplay = isVirtualDisplaySupported,
        )
    }

    /** Target display ID for Accessibility/screenshots: returns virtual display ID when active, else 0 (default screen). */
    fun targetDisplayId(context: Context): Int {
        val state = currentState(context)
        return if (state.mode == Mode.VIRTUAL_DISPLAY) state.activeDisplayId ?: 0 else 0
    }
}
