package com.zaswix.agent.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.PixelFormat
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.zaswix.agent.R
import com.zaswix.agent.Settings
import com.zaswix.agent.service.JarvisService
import com.zaswix.agent.voice.LiveCallManager
import java.io.File
import kotlin.math.abs

/**
 * Draggable floating Zaswix agent avatar with a DeepX-style expandable Quick Action Drawer:
 * tap the bubble to open quick actions (`Live`, `Ask`, `Torch`, `Home`, `Stop`, `Hide`).
 * Supports custom user photo / animated GIF or WebP, or the built-in animated Zaswix orb.
 */
object FloatingAvatarOverlay {

    private val main = Handler(Looper.getMainLooper())
    private var root: LinearLayout? = null
    private var bubbleWrap: FrameLayout? = null
    private var drawer: LinearLayout? = null
    private var orbView: ArcReactorView? = null
    private var characterView: ZaswixCharacterView? = null
    private var gifView: ImageView? = null
    private var liveActionLabel: TextView? = null
    private var wm: WindowManager? = null
    private var params: WindowManager.LayoutParams? = null
    private var liveListener: ((LiveCallManager.Snapshot) -> Unit)? = null
    private var drawerOpen = false
    private var torchOn = false

    val isShowing: Boolean get() = root != null

    /** Saves a user-picked image/GIF/WebP URI into app filesDir so it survives restarts & permission revocation. */
    fun saveAvatarFromUri(context: Context, uri: Uri): String? = runCatching {
        val dir = File(context.filesDir, "avatar").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val mime = context.contentResolver.getType(uri).orEmpty()
        val ext = when {
            "gif" in mime -> "gif"
            "webp" in mime -> "webp"
            "png" in mime -> "png"
            else -> "jpg"
        }
        val dest = File(dir, "custom_avatar.$ext")
        context.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { out -> input.copyTo(out) }
        } ?: return null
        Settings(context).floatingAvatarPath = dest.absolutePath
        dest.absolutePath
    }.getOrNull()

    fun loadAvatarBitmap(context: Context): Bitmap? {
        val path = Settings(context).floatingAvatarPath
        if (path.isBlank()) return null
        val file = File(path)
        if (!file.isFile) return null
        return runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show(context: Context) {
        val app = context.applicationContext
        val settings = Settings(app)
        if (!settings.floatingAvatarEnabled) {
            hide()
            return
        }
        if (!AndroidSettings.canDrawOverlays(app)) return
        main.post {
            if (root != null) {
                refreshAppearance(app)
                return@post
            }
            val windowManager = app.getSystemService(WindowManager::class.java) ?: return@post
            wm = windowManager
            val themed = ContextThemeWrapper(app, R.style.Theme_Jarvis)
            val p = AppThemePalette.forId(settings.appTheme)
            val sizePx = dp(app, settings.floatingAvatarSizeDp.toFloat()).toInt()

            val outer = LinearLayout(themed).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                clipChildren = false
                clipToPadding = false
            }

            // Expandable Quick Action Drawer (DeepX-style pills right beside the bubble).
            val actionDrawer = LinearLayout(themed).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                visibility = android.view.View.GONE
                elevation = dp(app, 12f)
                setPadding(dp(app, 8f).toInt(), dp(app, 6f).toInt(), dp(app, 8f).toInt(), dp(app, 6f).toInt())
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(app, 999f)
                    setColor(Color.argb(236, Color.red(p.surfaceLow), Color.green(p.surfaceLow), Color.blue(p.surfaceLow)))
                    setStroke(dp(app, 1f).toInt(), p.outline)
                }
            }

            fun addAction(label: String, accent: Boolean = false, onClick: () -> Unit): TextView {
                val tv = TextView(themed).apply {
                    text = label
                    textSize = 11.5f
                    maxLines = 1
                    typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                    setTextColor(if (accent) p.onPrimary else p.onSurface)
                    setPadding(dp(app, 10f).toInt(), dp(app, 7f).toInt(), dp(app, 10f).toInt(), dp(app, 7f).toInt())
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(app, 999f)
                        setColor(if (accent) p.primary else p.surfaceHigh)
                    }
                    setOnClickListener {
                        onClick()
                        setDrawerVisible(false)
                    }
                }
                actionDrawer.addView(
                    tv,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(app, 5f).toInt() },
                )
                return tv
            }

            liveActionLabel = addAction(if (LiveCallManager.isActive) "End" else "Live", accent = true) {
                if (settings.geminiApiKey().isBlank()) {
                    Toast.makeText(app, R.string.live_call_needs_key, Toast.LENGTH_SHORT).show()
                    openApp(app, R.id.nav_models)
                } else {
                    LiveCallManager.toggle(app)
                }
            }
            addAction("Ask") { JarvisService.start(app, JarvisService.ACTION_LISTEN) }
            addAction("Torch") { toggleTorch(app) }
            addAction("Home") { openApp(app, R.id.nav_home) }
            addAction("Stop") {
                LiveCallManager.stop()
                if (JarvisService.running) JarvisService.start(app, JarvisService.ACTION_STOP_TASK)
            }
            addAction("Hide") {
                settings.floatingAvatarEnabled = false
                hide()
            }

            val container = FrameLayout(themed).apply {
                elevation = dp(app, 12f)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(46, 0, 0, 0))
                }
            }
            val orb = ArcReactorView(themed).apply {
                palette = p
                mode = ArcReactorView.Mode.IDLE
                visibility = android.view.View.GONE
            }
            val character = ZaswixCharacterView(themed).apply {
                palette = p
                mode = ZaswixCharacterView.Mode.IDLE
            }
            val gif = ImageView(themed).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(view: android.view.View, outline: android.graphics.Outline) {
                        outline.setOval(0, 0, view.width, view.height)
                    }
                }
            }
            container.addView(orb, FrameLayout.LayoutParams(sizePx, sizePx, Gravity.CENTER))
            container.addView(character, FrameLayout.LayoutParams(sizePx, sizePx, Gravity.CENTER))
            val inner = (sizePx * 0.72f).toInt()
            container.addView(gif, FrameLayout.LayoutParams(inner, inner, Gravity.CENTER))

            outer.addView(actionDrawer, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(app, 6f).toInt() })
            outer.addView(container, LinearLayout.LayoutParams(
                sizePx + dp(app, 8f).toInt(),
                sizePx + dp(app, 8f).toInt(),
            ))

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dp(app, 10f).toInt()
                y = app.resources.displayMetrics.heightPixels / 2
                title = "Zaswix floating avatar"
            }

            var downX = 0f
            var downY = 0f
            var startX = 0
            var startY = 0
            var moved = false
            container.setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = ev.rawX; downY = ev.rawY
                        startX = lp.x; startY = lp.y
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - downX
                        val dy = ev.rawY - downY
                        if (abs(dx) > 10 || abs(dy) > 10) moved = true
                        // Gravity.END measures x from the right edge.
                        lp.x = (startX - dx).toInt().coerceAtLeast(0)
                        lp.y = (startY + dy).toInt().coerceAtLeast(dp(app, 32f).toInt())
                        runCatching { wm?.updateViewLayout(outer, lp) }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            setDrawerVisible(!drawerOpen)
                        } else if (!drawerOpen) {
                            lp.x = dp(app, 8f).toInt()
                            runCatching { wm?.updateViewLayout(outer, lp) }
                        }
                        true
                    }
                    else -> false
                }
            }

            root = outer
            bubbleWrap = container
            drawer = actionDrawer
            orbView = orb
            characterView = character
            gifView = gif
            params = lp
            drawerOpen = false
            refreshAppearance(app)
            runCatching { windowManager.addView(outer, lp) }
                .onFailure {
                    root = null; bubbleWrap = null; drawer = null; orbView = null; characterView = null; gifView = null; params = null
                }

            val listener: (LiveCallManager.Snapshot) -> Unit = { snap ->
                orbView?.audioLevel = snap.level
                orbView?.mode = when (snap.state) {
                    LiveCallManager.State.CONNECTING -> ArcReactorView.Mode.WORKING
                    LiveCallManager.State.LISTENING -> ArcReactorView.Mode.LISTENING
                    LiveCallManager.State.SPEAKING -> ArcReactorView.Mode.SPEAKING
                    else -> ArcReactorView.Mode.IDLE
                }
                characterView?.audioLevel = snap.level
                characterView?.mode = when (snap.state) {
                    LiveCallManager.State.CONNECTING -> ZaswixCharacterView.Mode.THINKING
                    LiveCallManager.State.LISTENING -> ZaswixCharacterView.Mode.LISTENING
                    LiveCallManager.State.SPEAKING -> ZaswixCharacterView.Mode.SPEAKING
                    else -> ZaswixCharacterView.Mode.IDLE
                }
                liveActionLabel?.text = if (LiveCallManager.isActive) "End" else "Live"
            }
            liveListener = listener
            LiveCallManager.addListener(listener)
        }
    }

    private fun setDrawerVisible(show: Boolean) {
        drawerOpen = show
        val d = drawer ?: return
        if (show) {
            d.visibility = android.view.View.VISIBLE
            d.alpha = 0f
            d.scaleX = 0.85f
            d.scaleY = 0.85f
            d.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start()
        } else {
            d.animate().alpha(0f).scaleX(0.85f).scaleY(0.85f).setDuration(140)
                .withEndAction { d.visibility = android.view.View.GONE }.start()
        }
        val v = root
        val lp = params
        if (v != null && lp != null) runCatching { wm?.updateViewLayout(v, lp) }
    }

    private fun toggleTorch(context: Context) {
        val cm = context.getSystemService(CameraManager::class.java) ?: return
        runCatching {
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return
            torchOn = !torchOn
            cm.setTorchMode(id, torchOn)
            Toast.makeText(context, if (torchOn) "Flashlight ON" else "Flashlight OFF", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(context, "Flashlight unavailable", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openApp(context: Context, tabId: Int) {
        runCatching {
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_TAB, tabId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            )
        }
    }

    fun refreshAppearance(context: Context) {
        val settings = Settings(context)
        val orb = orbView ?: return
        val character = characterView ?: return
        val gif = gifView ?: return
        val pal = AppThemePalette.forId(settings.appTheme)
        orb.palette = pal
        character.palette = pal

        val path = settings.floatingAvatarPath
        val file = if (path.isNotBlank()) File(path) else null
        if (file != null && file.isFile) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && (file.extension == "gif" || file.extension == "webp")) {
                val decoded = runCatching {
                    val src = ImageDecoder.createSource(file)
                    ImageDecoder.decodeDrawable(src)
                }.getOrNull()
                if (decoded != null) {
                    gif.setImageDrawable(decoded)
                    gif.visibility = android.view.View.VISIBLE
                    character.visibility = android.view.View.GONE
                    orb.visibility = android.view.View.VISIBLE
                    orb.avatarBitmap = null
                    if (decoded is AnimatedImageDrawable) decoded.start()
                    return
                }
            }
            val bmp = loadAvatarBitmap(context)
            gif.visibility = android.view.View.GONE
            character.visibility = android.view.View.GONE
            orb.visibility = android.view.View.VISIBLE
            orb.avatarBitmap = bmp
        } else {
            // Default: expressive real-time animated Zaswix character!
            gif.visibility = android.view.View.GONE
            orb.visibility = android.view.View.GONE
            orb.avatarBitmap = null
            character.visibility = android.view.View.VISIBLE
        }
    }

    fun hide() {
        main.post {
            liveListener?.let { LiveCallManager.removeListener(it) }
            liveListener = null
            drawerOpen = false
            val v = root
            root = null
            bubbleWrap = null
            drawer = null
            orbView = null
            characterView = null
            gifView = null
            liveActionLabel = null
            params = null
            if (v != null) runCatching { wm?.removeView(v) }
        }
    }

    private fun dp(context: Context, v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, context.resources.displayMetrics)
}
