package com.zaswix.agent.display

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.zaswix.agent.R
import com.zaswix.agent.Settings
import com.zaswix.agent.service.JarvisService
import com.zaswix.agent.ui.AppThemePalette
import com.zaswix.agent.ui.MainActivity
import kotlin.math.abs

/**
 * Draggable Mika-style floating live task window shown above other apps while Zaswix executes tasks.
 * Displays the current task, live step status, and quick Stop / Open buttons.
 */
object FloatingTaskWindow {

    private val main = Handler(Looper.getMainLooper())
    private var root: LinearLayout? = null
    private var titleView: TextView? = null
    private var stepView: TextView? = null
    private var badgeView: TextView? = null
    private var wm: WindowManager? = null
    private var params: WindowManager.LayoutParams? = null

    val isShowing: Boolean get() = root != null

    @SuppressLint("ClickableViewAccessibility")
    fun update(context: Context, taskTitle: String, stepText: String, badge: String = "LIVE") {
        val app = context.applicationContext
        val settings = Settings(app)
        if (!settings.floatingTaskWindowEnabled || MainActivity.isForeground) {
            hide()
            return
        }
        if (!AndroidSettings.canDrawOverlays(app)) return
        main.post {
            if (root == null) createView(app)
            titleView?.text = taskTitle
            stepView?.text = stepText
            badgeView?.text = badge
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createView(app: Context) {
        val windowManager = app.getSystemService(WindowManager::class.java) ?: return
        wm = windowManager
        val themed = android.view.ContextThemeWrapper(app, R.style.Theme_Jarvis)
        val p = AppThemePalette.forId(Settings(app).appTheme)
        val pad = dp(app, 14f).toInt()
        val card = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            elevation = dp(app, 14f)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(app, 22f)
                setColor(Color.argb(236, Color.red(p.surfaceLow), Color.green(p.surfaceLow), Color.blue(p.surfaceLow)))
                setStroke(dp(app, 1f).toInt(), p.outline)
            }
        }

        val header = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(themed).apply {
            textSize = 13f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(p.onSurface)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        }
        val badge = TextView(themed).apply {
            textSize = 9.5f
            setTextColor(p.greenFg)
            setPadding(dp(app, 7f).toInt(), dp(app, 2f).toInt(), dp(app, 7f).toInt(), dp(app, 2f).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(app, 999f)
                setColor(p.greenBg)
            }
        }
        header.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(app, 8f).toInt()
        })
        header.addView(badge)

        val step = TextView(themed).apply {
            textSize = 11.5f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(p.onSurfaceVar)
            setPadding(0, dp(app, 6f).toInt(), 0, dp(app, 10f).toInt())
        }

        val actions = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val openBtn = MaterialButton(themed).apply {
            text = app.getString(R.string.open_jarvis)
            textSize = 11f
            isAllCaps = false
            setPadding(dp(app, 12f).toInt(), 0, dp(app, 12f).toInt(), 0)
            setOnClickListener {
                runCatching {
                    app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
        }
        val stopBtn = MaterialButton(themed).apply {
            text = app.getString(R.string.stop)
            textSize = 11f
            isAllCaps = false
            setPadding(dp(app, 12f).toInt(), 0, dp(app, 12f).toInt(), 0)
            setOnClickListener {
                JarvisService.start(app, JarvisService.ACTION_STOP_TASK)
                hide()
            }
        }
        actions.addView(openBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(app, 36f).toInt()).apply {
            marginEnd = dp(app, 6f).toInt()
        })
        actions.addView(stopBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(app, 36f).toInt()))

        card.addView(header)
        card.addView(step)
        card.addView(actions)

        val lp = WindowManager.LayoutParams(
            dp(app, 250f).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(app, 16f).toInt()
            y = dp(app, 86f).toInt()
            setTitle("Zaswix floating task window")
        }

        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        card.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY; startX = lp.x; startY = lp.y; false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX; val dy = ev.rawY - downY
                    if (abs(dx) > 8 || abs(dy) > 8) {
                        lp.x = (startX + dx).toInt()
                        lp.y = (startY + dy).toInt()
                        runCatching { wm?.updateViewLayout(card, lp) }
                        true
                    } else false
                }
                else -> false
            }
        }

        root = card; titleView = title; stepView = step; badgeView = badge; params = lp
        runCatching { windowManager.addView(card, lp) }
            .onFailure {
                root = null; titleView = null; stepView = null; badgeView = null; params = null
            }
    }

    fun hide() {
        main.post {
            val v = root
            root = null; titleView = null; stepView = null; badgeView = null; params = null
            if (v != null) runCatching { wm?.removeView(v) }
        }
    }

    private fun dp(context: Context, v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, context.resources.displayMetrics)
}
