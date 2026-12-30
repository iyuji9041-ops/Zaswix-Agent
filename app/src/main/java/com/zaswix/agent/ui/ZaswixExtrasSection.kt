package com.zaswix.agent.ui

import android.app.Activity
import android.content.res.ColorStateList
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.zaswix.agent.R
import com.zaswix.agent.Settings
import com.zaswix.agent.display.BackgroundScreenManager

/**
 * Adds the M3 Expressive Appearance, Floating Agent Avatar, Hybrid Gemini/Antigravity,
 * Android 13-16 Unlock Helper, and Mika-style Background Screen cards to Settings.
 */
object ZaswixExtrasSection {

    fun attach(activity: Activity, settings: Settings, parent: ViewGroup): () -> Unit {
        val p = AppThemePalette.forId(settings.appTheme)
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        fun sectionHeader(titleRes: Int) = TextView(activity).apply {
            setText(titleRes)
            textSize = 12f
            setTextColor(p.onSurfaceVar)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(24)
                bottomMargin = dp(8)
                marginStart = dp(6)
            }
        }

        fun card(): Pair<MaterialCardView, LinearLayout> {
            val inner = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(16), dp(18), dp(16))
            }
            val cv = MaterialCardView(activity).apply {
                radius = dp(24).toFloat()
                strokeWidth = dp(1)
                strokeColor = p.outline
                setCardBackgroundColor(p.surfaceLow)
                addView(inner)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }
            return cv to inner
        }

        // ---- 1. Hybrid Voice & Speed + Restricted Settings Helper ----
        val (hybridCard, hybridBox) = card()
        hybridBox.addView(MaterialSwitch(activity).apply {
            setText(R.string.gemini_voice_always_on)
            setTextColor(p.onSurface)
            isChecked = settings.geminiVoiceAlwaysOn
            setOnCheckedChangeListener { _, v -> settings.geminiVoiceAlwaysOn = v }
        })
        hybridBox.addView(MaterialSwitch(activity).apply {
            setText(R.string.antigravity_fast_mode)
            setTextColor(p.onSurface)
            isChecked = settings.antigravityFastMode
            setOnCheckedChangeListener { _, v -> settings.antigravityFastMode = v }
        })
        hybridBox.addView(MaterialButton(activity).apply {
            setText(R.string.unlock_guide_btn)
            isAllCaps = false
            backgroundTintList = ColorStateList.valueOf(p.surfaceHigh)
            setTextColor(p.onSurface)
            cornerRadius = dp(999)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
            setOnClickListener { Setup.showRestrictedSettingsGuide(activity) }
        })
        parent.addView(sectionHeader(R.string.section_permissions))
        parent.addView(hybridCard)

        // ---- 2. Appearance (4 M3 Themes + 3 Pill Dock Styles) ----
        parent.addView(sectionHeader(R.string.section_appearance))
        val (appCard, appBox) = card()
        appBox.addView(TextView(activity).apply {
            setText(R.string.theme_label)
            textSize = 12f
            setTextColor(p.onSurfaceVar)
        })
        val themeGroup = ChipGroup(activity).apply {
            isSingleSelection = true
            isSelectionRequired = true
        }
        AppThemePalette.ALL.forEach { pal ->
            themeGroup.addView(Chip(activity).apply {
                text = pal.label
                isCheckable = true
                tag = pal.id
                isChecked = settings.appTheme == pal.id
                setOnClickListener {
                    settings.appTheme = pal.id
                    (activity as? MainActivity)?.applyThemeAndDock()
                }
            })
        }
        appBox.addView(themeGroup)

        appBox.addView(TextView(activity).apply {
            setText(R.string.dock_style_label)
            textSize = 12f
            setTextColor(p.onSurfaceVar)
            setPadding(0, dp(10), 0, 0)
        })
        val dockGroup = ChipGroup(activity).apply {
            isSingleSelection = true
            isSelectionRequired = true
        }
        listOf(
            "standard" to R.string.dock_standard,
            "expand" to R.string.dock_expand,
            "minimal" to R.string.dock_minimal,
        ).forEach { (id, labelRes) ->
            dockGroup.addView(Chip(activity).apply {
                setText(labelRes)
                isCheckable = true
                tag = id
                isChecked = settings.dockStyle == id
                setOnClickListener {
                    settings.dockStyle = id
                    (activity as? MainActivity)?.applyThemeAndDock()
                }
            })
        }
        appBox.addView(dockGroup)
        parent.addView(appCard)

        // ---- 3. Floating Agent Avatar ----
        parent.addView(sectionHeader(R.string.section_floating_agent))
        val (avCard, avBox) = card()
        val avSwitch = MaterialSwitch(activity).apply {
            setText(R.string.floating_avatar_toggle)
            setTextColor(p.onSurface)
            isChecked = settings.floatingAvatarEnabled
            setOnCheckedChangeListener { _, checked ->
                settings.floatingAvatarEnabled = checked
                if (checked) {
                    if (!Setup.isDone(activity, Setup.Item.OVERLAY)) Setup.openOverlaySettings(activity)
                    else FloatingAvatarOverlay.show(activity)
                } else {
                    FloatingAvatarOverlay.hide()
                }
            }
        }
        avBox.addView(avSwitch)
        avBox.addView(MaterialButton(activity).apply {
            setText(R.string.floating_avatar_pick)
            isAllCaps = false
            backgroundTintList = ColorStateList.valueOf(p.surfaceHigh)
            setTextColor(p.onSurface)
            cornerRadius = dp(999)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
            setOnClickListener { (activity as? MainActivity)?.pickCustomAvatar() }
        })
        avBox.addView(MaterialButton(activity).apply {
            setText(R.string.floating_avatar_reset)
            isAllCaps = false
            backgroundTintList = ColorStateList.valueOf(p.surface)
            setTextColor(p.onSurfaceVar)
            cornerRadius = dp(999)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }
            setOnClickListener {
                settings.floatingAvatarPath = ""
                FloatingAvatarOverlay.refreshAppearance(activity)
                Toast.makeText(activity, "Reset to Zaswix orb", Toast.LENGTH_SHORT).show()
            }
        })
        parent.addView(avCard)

        // ---- 4. Background Screen (Mika-style) ----
        parent.addView(sectionHeader(R.string.section_background_screen))
        val (bgCard, bgBox) = card()
        val statusText = TextView(activity).apply {
            textSize = 12f
            setTextColor(p.onSurfaceVar)
            setPadding(0, 0, 0, dp(8))
        }
        bgBox.addView(statusText)
        bgBox.addView(MaterialSwitch(activity).apply {
            setText(R.string.floating_task_window_toggle)
            setTextColor(p.onSurface)
            isChecked = settings.floatingTaskWindowEnabled
            setOnCheckedChangeListener { _, v -> settings.floatingTaskWindowEnabled = v }
        })
        bgBox.addView(MaterialSwitch(activity).apply {
            setText(R.string.background_screen_toggle)
            setTextColor(p.onSurface)
            isChecked = settings.backgroundScreenEnabled
            setOnCheckedChangeListener { _, v ->
                settings.backgroundScreenEnabled = v
                val st = BackgroundScreenManager.currentState(activity)
                statusText.text = modeLabel(st)
            }
        })
        bgBox.addView(MaterialButton(activity).apply {
            setText(R.string.background_screen_setup)
            isAllCaps = false
            backgroundTintList = ColorStateList.valueOf(p.surfaceHigh)
            setTextColor(p.onSurface)
            cornerRadius = dp(999)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                MaterialAlertDialogBuilder(activity)
                    .setTitle(R.string.bg_screen_guide_title)
                    .setMessage(R.string.bg_screen_guide_body)
                    .setPositiveButton(R.string.close, null)
                    .show()
            }
        })
        parent.addView(bgCard)

        return {
            val st = BackgroundScreenManager.currentState(activity)
            statusText.text = modeLabel(st)
        }
    }

    private fun modeLabel(st: BackgroundScreenManager.DisplayState): String = when (st.mode) {
        BackgroundScreenManager.Mode.VIRTUAL_DISPLAY -> "Active: Hidden virtual display (#${st.activeDisplayId})"
        BackgroundScreenManager.Mode.FLOATING_WINDOW -> "Active: Floating live task window"
        BackgroundScreenManager.Mode.MAIN_SCREEN ->
            if (st.supportedVirtualDisplay) "Active: Main screen (enable Overlay or pair Wireless Debugging)"
            else "Active: Main screen (Android 12+ required for virtual display)"
    }
}
