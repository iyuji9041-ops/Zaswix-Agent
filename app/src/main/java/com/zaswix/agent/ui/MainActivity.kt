package com.zaswix.agent.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.fragment.app.Fragment
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.zaswix.agent.R
import com.zaswix.agent.Settings
import com.zaswix.agent.databinding.ActivityMainBinding
import com.zaswix.agent.voice.LiveCallManager

/** Home / Models / Settings hosted inside the M3 Expressive Floating Pill Dock shell. */
class MainActivity : AppCompatActivity() {

    private lateinit var ui: ActivityMainBinding
    private lateinit var settings: Settings
    private var liveListener: ((LiveCallManager.Snapshot) -> Unit)? = null

    private val pickAvatarLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val saved = FloatingAvatarOverlay.saveAvatarFromUri(this, uri)
        if (saved != null) {
            FloatingAvatarOverlay.refreshAppearance(this)
            (supportFragmentManager.findFragmentById(R.id.pages) as? HomeFragment)?.refreshAvatar()
            Toast.makeText(this, "Floating avatar updated", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Could not load that image", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        if (!settings.onboarded) {
            startActivity(Intent(this, OnboardingActivity::class.java))
            finish()
            return
        }
        ui = ActivityMainBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ui.root.padForSystemBars()
        ViewCompat.setOnApplyWindowInsetsListener(ui.nav) { _, insets -> insets }

        // Always hide overlays before launching Android Settings so tapjacking never blocks Accessibility.
        Setup.beforeSettingsOpen = {
            FloatingAvatarOverlay.hide()
            com.zaswix.agent.display.FloatingTaskWindow.hide()
        }

        ui.pillDock.setOnTabSelectedListener { tabId ->
            if (ui.nav.selectedItemId != tabId) ui.nav.selectedItemId = tabId
        }
        ui.nav.setOnItemSelectedListener { item ->
            ui.pillDock.select(item.itemId, animate = true, notify = false)
            show(
                when (item.itemId) {
                    R.id.nav_models -> ModelsFragment()
                    R.id.nav_settings -> SettingsFragment()
                    else -> HomeFragment()
                },
            )
            true
        }
        ui.controlsPill.setOnClickListener { showControlsSheet() }
        ui.liveCallFab.setOnClickListener { toggleLiveCall() }

        applyThemeAndDock()

        if (savedInstanceState == null) {
            val startTab = intent.getIntExtra(EXTRA_TAB, R.id.nav_home)
            ui.nav.selectedItemId = startTab
            ui.pillDock.select(startTab, animate = false, notify = false)
            if (!Setup.isDone(this, Setup.Item.MICROPHONE)) requestPermissions(Setup.PERMISSIONS, 1)
        }
    }

    override fun onResume() {
        super.onResume()
        isForeground = true
        // Never overlap Zaswix's own Home UI, title, Orb, or Send button!
        FloatingAvatarOverlay.hide()
        com.zaswix.agent.display.FloatingTaskWindow.hide()
        applyThemeAndDock()
        val l: (LiveCallManager.Snapshot) -> Unit = { snap ->
            if (!isFinishing && !isDestroyed) updateLiveFab(snap)
        }
        liveListener = l
        LiveCallManager.addListener(l)
    }

    override fun onPause() {
        isForeground = false
        liveListener?.let { LiveCallManager.removeListener(it) }
        liveListener = null
        if (!isFinishing && settings.floatingAvatarEnabled && Setup.isDone(this, Setup.Item.OVERLAY)) {
            FloatingAvatarOverlay.show(this)
        }
        super.onPause()
    }

    fun goTo(tabId: Int) {
        ui.nav.selectedItemId = tabId
    }

    fun pickCustomAvatar() {
        pickAvatarLauncher.launch(arrayOf("image/*"))
    }

    fun applyThemeAndDock() {
        val p = AppThemePalette.forId(settings.appTheme)
        ui.mainRoot.setBackgroundColor(p.bg)
        window.statusBarColor = p.bg
        window.navigationBarColor = p.bg
        ui.pillDock.applyTheme(p)
        ui.pillDock.applyDockStyle(settings.dockStyle)
        ui.controlsPill.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999f
            setColor(p.surfaceLow)
            setStroke(2, p.outline)
        }
        ui.controlsLabel.setTextColor(p.onSurface)
        ui.controlsIcon.imageTintList = ColorStateList.valueOf(p.onSurface)
        val scrim = GradientDrawable(
            GradientDrawable.Orientation.BOTTOM_TOP,
            intArrayOf(
                Color.argb(245, Color.red(p.bg), Color.green(p.bg), Color.blue(p.bg)),
                Color.argb(175, Color.red(p.bg), Color.green(p.bg), Color.blue(p.bg)),
                Color.argb(0, Color.red(p.bg), Color.green(p.bg), Color.blue(p.bg)),
            ),
        )
        ui.dockScrim.background = scrim
        FloatingAvatarOverlay.refreshAppearance(this)
        (supportFragmentManager.findFragmentById(R.id.pages) as? HomeFragment)?.applyPalette(p)
    }

    private fun toggleLiveCall() {
        if (settings.geminiApiKey().isBlank()) {
            Toast.makeText(this, R.string.live_call_needs_key, Toast.LENGTH_LONG).show()
            goTo(R.id.nav_models)
            return
        }
        if (!Setup.isDone(this, Setup.Item.MICROPHONE)) {
            requestPermissions(Setup.PERMISSIONS, 1)
            return
        }
        val active = LiveCallManager.toggle(this)
        Toast.makeText(
            this,
            if (active) R.string.live_call_connecting else R.string.live_call_end,
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun updateLiveFab(snap: LiveCallManager.Snapshot) {
        val active = snap.state != LiveCallManager.State.IDLE && snap.state != LiveCallManager.State.ERROR
        val scale = if (snap.state == LiveCallManager.State.SPEAKING) 1.08f + snap.level * 0.14f else if (active) 1.06f else 1f
        ui.liveCallFab.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
        val p = AppThemePalette.forId(settings.appTheme)
        ui.liveCallFab.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (active) p.primaryContainer else Color.parseColor("#1F1F26"))
            setStroke(if (active) 4 else 2, if (active) p.primary else Color.argb(46, 255, 255, 255))
        }
        if (snap.state == LiveCallManager.State.ERROR && !snap.error.isNullOrBlank()) {
            Toast.makeText(this, snap.error, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showControlsSheet() {
        val p = AppThemePalette.forId(settings.appTheme)
        val dialog = BottomSheetDialog(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(p.surfaceLow)
        }
        fun title(text: String) = TextView(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(p.onSurfaceVar)
            setPadding(0, 24, 0, 10)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        }
        box.addView(TextView(this).apply {
            text = "Zaswix Controls"
            textSize = 20f
            setTextColor(p.onSurface)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        })

        // Theme picker row
        box.addView(title("Material 3 Theme"))
        val themeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        AppThemePalette.ALL.forEach { pal ->
            val btn = MaterialButton(this).apply {
                text = pal.label
                textSize = 11f
                isAllCaps = false
                val selected = settings.appTheme == pal.id
                backgroundTintList = ColorStateList.valueOf(if (selected) pal.primary else p.surfaceHigh)
                setTextColor(if (selected) pal.onPrimary else p.onSurface)
                setOnClickListener {
                    settings.appTheme = pal.id
                    applyThemeAndDock()
                    dialog.dismiss()
                }
            }
            themeRow.addView(btn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 6
            })
        }
        box.addView(themeRow)

        // Dock style row
        box.addView(title("Pill Dock Style"))
        val dockRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("standard" to "Standard", "expand" to "Expand", "minimal" to "Minimal").forEach { (id, label) ->
            val btn = MaterialButton(this).apply {
                text = label
                textSize = 11f
                isAllCaps = false
                val selected = settings.dockStyle == id
                backgroundTintList = ColorStateList.valueOf(if (selected) p.primary else p.surfaceHigh)
                setTextColor(if (selected) p.onPrimary else p.onSurface)
                setOnClickListener {
                    settings.dockStyle = id
                    applyThemeAndDock()
                    dialog.dismiss()
                }
            }
            dockRow.addView(btn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 6
            })
        }
        box.addView(dockRow)

        // Floating avatar toggle + custom photo/GIF picker
        val avatarSwitch = MaterialSwitch(this).apply {
            text = getString(R.string.floating_avatar_toggle)
            setTextColor(p.onSurface)
            isChecked = settings.floatingAvatarEnabled
            setOnCheckedChangeListener { _, checked ->
                settings.floatingAvatarEnabled = checked
                if (checked) {
                    if (!Setup.isDone(this@MainActivity, Setup.Item.OVERLAY)) Setup.openOverlaySettings(this@MainActivity)
                    else FloatingAvatarOverlay.show(this@MainActivity)
                } else {
                    FloatingAvatarOverlay.hide()
                }
            }
        }
        box.addView(avatarSwitch, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = 20
        })

        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        actionsRow.addView(MaterialButton(this).apply {
            text = getString(R.string.floating_avatar_pick)
            isAllCaps = false
            textSize = 12f
            backgroundTintList = ColorStateList.valueOf(p.surfaceHigh)
            setTextColor(p.onSurface)
            setOnClickListener {
                dialog.dismiss()
                pickCustomAvatar()
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 8 })
        actionsRow.addView(MaterialButton(this).apply {
            text = getString(R.string.live_call_title)
            isAllCaps = false
            textSize = 12f
            backgroundTintList = ColorStateList.valueOf(p.primary)
            setTextColor(p.onPrimary)
            setOnClickListener {
                dialog.dismiss()
                toggleLiveCall()
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(actionsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = 14
        })

        dialog.setContentView(box)
        dialog.show()
    }

    private fun show(fragment: Fragment) {
        supportFragmentManager.beginTransaction()
            .setCustomAnimations(android.R.anim.fade_in, android.R.anim.fade_out)
            .replace(R.id.pages, fragment)
            .commit()
    }

    companion object {
        const val EXTRA_TAB = "tab"
        @Volatile var isForeground: Boolean = false
    }
}
