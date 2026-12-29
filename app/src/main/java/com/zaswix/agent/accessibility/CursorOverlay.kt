package com.zaswix.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import com.zaswix.agent.Settings

/**
 * Skydive-style touch-through animated cursor overlay showing where Jarvis is about to tap or swipe.
 * Uses `TYPE_ACCESSIBILITY_OVERLAY`, so it needs no extra "display over other apps" permission.
 */
internal class CursorOverlay(private val service: AccessibilityService) {
    private val main = Handler(Looper.getMainLooper())
    private val wm = service.getSystemService(WindowManager::class.java)
    private val density = service.resources.displayMetrics.density
    private var layer: FrameLayout? = null
    private var cursorView: CursorView? = null
    private var animator: ValueAnimator? = null
    private var hideRunnable = Runnable { removeLayer() }
    @Volatile private var closed = false

    private var lastX = service.resources.displayMetrics.widthPixels * 0.5f
    private var lastY = service.resources.displayMetrics.heightPixels * 0.45f

    private fun enabled(): Boolean = runCatching { Settings(service).showAgentCursor }.getOrDefault(true)

    /** Glides the cursor to (x, y) and triggers a tap ripple. Sleeps briefly off the main thread so the move is visible before clicking. */
    fun animateTap(x: Float, y: Float, longPress: Boolean = false) {
        if (closed || !enabled()) return
        main.post {
            if (closed || JarvisAccessibilityService.instance !== service) return@post
            val view = ensureView() ?: return@post
            val startX = lastX
            val startY = lastY
            lastX = x
            lastY = y
            startMoveAndRipple(view, startX, startY, x, y, moveMs = 220L, rippleMs = if (longPress) 700L else 380L)
            scheduleHide(1600L)
        }
        pauseOffMainThread(210L)
    }

    /** Glides the cursor along a swipe path with a fading trail. */
    fun animateSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        if (closed || !enabled()) return
        main.post {
            if (closed || JarvisAccessibilityService.instance !== service) return@post
            val view = ensureView() ?: return@post
            lastX = x2
            lastY = y2
            startSwipeTrail(view, x1, y1, x2, y2, durationMs.coerceIn(220L, 900L))
            scheduleHide(durationMs.coerceIn(220L, 900L) + 1200L)
        }
    }

    fun hide() {
        main.post { removeLayer() }
    }

    fun close() {
        closed = true
        hide()
    }

    private fun pauseOffMainThread(ms: Long) {
        if (Looper.myLooper() == Looper.getMainLooper()) return
        runCatching { Thread.sleep(ms) }
    }

    private fun scheduleHide(delayMs: Long) {
        main.removeCallbacks(hideRunnable)
        main.postDelayed(hideRunnable, delayMs)
    }

    private fun ensureView(): CursorView? {
        cursorView?.let { if (it.isAttachedToWindow) return it }
        val view = CursorView(service, density)
        val root = FrameLayout(service).apply { addView(view, FrameLayout.LayoutParams(-1, -1)) }
        val params = WindowManager.LayoutParams(
            -1, -1,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply { title = "Jarvis cursor" }
        return try {
            wm.addView(root, params)
            layer = root
            cursorView = view
            view
        } catch (_: WindowManager.BadTokenException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun removeLayer() {
        main.removeCallbacks(hideRunnable)
        animator?.cancel()
        animator = null
        layer?.let {
            if (it.isAttachedToWindow) runCatching { wm.removeViewImmediate(it) }
        }
        layer = null
        cursorView = null
    }

    private fun startMoveAndRipple(
        view: CursorView,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        moveMs: Long,
        rippleMs: Long,
    ) {
        animator?.cancel()
        view.trailAlpha = 0f
        val total = moveMs + rippleMs
        animator = ValueAnimator.ofFloat(0f, total.toFloat()).apply {
            duration = total
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                if (t <= moveMs) {
                    val p = (t / moveMs).coerceIn(0f, 1f)
                    view.cursorX = x1 + (x2 - x1) * p
                    view.cursorY = y1 + (y2 - y1) * p
                    view.rippleProgress = 0f
                    view.cursorAlpha = 1f
                } else {
                    view.cursorX = x2
                    view.cursorY = y2
                    view.rippleProgress = ((t - moveMs) / rippleMs).coerceIn(0f, 1f)
                    view.cursorAlpha = 1f
                }
                view.invalidate()
            }
            start()
        }
    }

    private fun startSwipeTrail(view: CursorView, x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        animator?.cancel()
        view.trailX1 = x1
        view.trailY1 = y1
        view.rippleProgress = 0f
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val p = anim.animatedValue as Float
                view.cursorX = x1 + (x2 - x1) * p
                view.cursorY = y1 + (y2 - y1) * p
                view.trailX2 = view.cursorX
                view.trailY2 = view.cursorY
                view.trailAlpha = 1f - p * 0.4f
                view.cursorAlpha = 1f
                view.invalidate()
            }
            start()
        }
    }

    private class CursorView(service: AccessibilityService, private val d: Float) : View(service) {
        var cursorX = 0f
        var cursorY = 0f
        var cursorAlpha = 0f
        var rippleProgress = 0f
        var trailX1 = 0f
        var trailY1 = 0f
        var trailX2 = 0f
        var trailY2 = 0f
        var trailAlpha = 0f

        private val origin = IntArray(2)
        private val arrow = Path()
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            if (cursorAlpha <= 0f) return
            getLocationOnScreen(origin)
            val ox = origin[0].toFloat()
            val oy = origin[1].toFloat()
            val cx = cursorX - ox
            val cy = cursorY - oy

            if (trailAlpha > 0.02f) {
                strokePaint.color = Color.argb((170 * trailAlpha).toInt(), 56, 189, 248)
                strokePaint.strokeWidth = 6 * d
                canvas.drawLine(trailX1 - ox, trailY1 - oy, trailX2 - ox, trailY2 - oy, strokePaint)
            }

            if (rippleProgress > 0f && rippleProgress < 1f) {
                val radius = (10 + 36 * rippleProgress) * d
                val alpha = ((1f - rippleProgress) * 230).toInt().coerceIn(0, 255)
                strokePaint.color = Color.argb(alpha, 56, 189, 248)
                strokePaint.strokeWidth = 4 * d
                canvas.drawCircle(cx, cy, radius, strokePaint)

                fillPaint.color = Color.argb((alpha * 0.25f).toInt(), 56, 189, 248)
                canvas.drawCircle(cx, cy, radius * 0.7f, fillPaint)
            }

            // Crisp Skydive-style glowing pointer arrow anchored at its tip (cx, cy).
            arrow.reset()
            arrow.moveTo(cx, cy)
            arrow.lineTo(cx, cy + 24 * d)
            arrow.lineTo(cx + 6.5f * d, cy + 18 * d)
            arrow.lineTo(cx + 12 * d, cy + 27 * d)
            arrow.lineTo(cx + 15.5f * d, cy + 25 * d)
            arrow.lineTo(cx + 10 * d, cy + 16 * d)
            arrow.lineTo(cx + 18 * d, cy + 16 * d)
            arrow.close()

            strokePaint.color = Color.argb((230 * cursorAlpha).toInt(), 15, 23, 42)
            strokePaint.strokeWidth = 3.5f * d
            canvas.drawPath(arrow, strokePaint)

            fillPaint.color = Color.argb((255 * cursorAlpha).toInt(), 56, 189, 248)
            canvas.drawPath(arrow, fillPaint)

            // Small glowing tip dot for precision.
            fillPaint.color = Color.argb((255 * cursorAlpha).toInt(), 255, 255, 255)
            canvas.drawCircle(cx, cy, 3 * d, fillPaint)
        }
    }
}
