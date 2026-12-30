package com.zaswix.agent.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.PixelFormat
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import com.zaswix.agent.Settings
import com.zaswix.agent.voice.LiveCallManager
import java.io.File
import kotlin.math.abs

/**
 * Draggable floating Zaswix agent avatar overlay shown on top of apps.
 * Supports a custom user picture / animated GIF or WebP (via ImageDecoder on API 28+),
 * or the built-in animated Zaswix orb. Auto-hides before opening Android Settings.
 */
object FloatingAvatarOverlay {

    private val main = Handler(Looper.getMainLooper())
    private var root: FrameLayout? = null
    private var orbView: ArcReactorView? = null
    private var gifView: ImageView? = null
    private var wm: WindowManager? = null
    private var params: WindowManager.LayoutParams? = null
    private var appContext: Context? = null
    private var liveListener: ((LiveCallManager.Snapshot) -> Unit)? = null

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
        appContext = app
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
            val sizePx = dp(app, settings.floatingAvatarSizeDp.toFloat()).toInt()
            val container = FrameLayout(app).apply {
                elevation = dp(app, 10f)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(40, 0, 0, 0))
                }
            }
            val orb = ArcReactorView(app).apply {
                palette = AppThemePalette.forId(settings.appTheme)
                mode = ArcReactorView.Mode.IDLE
            }
            val gif = ImageView(app).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(view: android.view.View, outline: android.graphics.Outline) {
                        outline.setOval(0, 0, view.width, view.height)
                    }
                }
            }
            container.addView(orb, FrameLayout.LayoutParams(sizePx, sizePx, Gravity.CENTER))
            val inner = (sizePx * 0.72f).toInt()
            container.addView(gif, FrameLayout.LayoutParams(inner, inner, Gravity.CENTER))

            val lp = WindowManager.LayoutParams(
                sizePx + dp(app, 12f).toInt(),
                sizePx + dp(app, 12f).toInt(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = app.resources.displayMetrics.widthPixels - sizePx - dp(app, 24f).toInt()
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
                        lp.x = (startX + dx).toInt()
                        lp.y = (startY + dy).toInt()
                        runCatching { wm?.updateViewLayout(container, lp) }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            onAvatarTap(app)
                        } else {
                            // Soft edge snap
                            val screenW = app.resources.displayMetrics.widthPixels
                            lp.x = if (lp.x + container.width / 2 < screenW / 2) dp(app, 8f).toInt()
                            else screenW - container.width - dp(app, 8f).toInt()
                            runCatching { wm?.updateViewLayout(container, lp) }
                        }
                        true
                    }
                    else -> false
                }
            }

            root = container
            orbView = orb
            gifView = gif
            params = lp
            refreshAppearance(app)
            runCatching { windowManager.addView(container, lp) }

            val listener: (LiveCallManager.Snapshot) -> Unit = { snap ->
                orbView?.audioLevel = snap.level
                orbView?.mode = when (snap.state) {
                    LiveCallManager.State.CONNECTING -> ArcReactorView.Mode.WORKING
                    LiveCallManager.State.LISTENING -> ArcReactorView.Mode.LISTENING
                    LiveCallManager.State.SPEAKING -> ArcReactorView.Mode.SPEAKING
                    else -> ArcReactorView.Mode.IDLE
                }
            }
            liveListener = listener
            LiveCallManager.addListener(listener)
        }
    }

    fun refreshAppearance(context: Context) {
        val settings = Settings(context)
        val orb = orbView ?: return
        val gif = gifView ?: return
        orb.palette = AppThemePalette.forId(settings.appTheme)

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
                    orb.avatarBitmap = null
                    if (decoded is AnimatedImageDrawable) decoded.start()
                    return
                }
            }
            val bmp = loadAvatarBitmap(context)
            gif.visibility = android.view.View.GONE
            orb.avatarBitmap = bmp
        } else {
            gif.visibility = android.view.View.GONE
            orb.avatarBitmap = null
        }
    }

    fun hide() {
        main.post {
            liveListener?.let { LiveCallManager.removeListener(it) }
            liveListener = null
            val v = root
            root = null
            orbView = null
            gifView = null
            params = null
            if (v != null) runCatching { wm?.removeView(v) }
        }
    }

    private fun onAvatarTap(context: Context) {
        val settings = Settings(context)
        if (settings.geminiApiKey().isNotBlank()) {
            LiveCallManager.toggle(context)
        } else {
            val open = android.content.Intent(context, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(open) }
        }
    }

    private fun dp(context: Context, v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, context.resources.displayMetrics)
}
