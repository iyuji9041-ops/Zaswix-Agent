package com.zaswix.agent.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.min
import kotlin.math.sin

/**
 * Material 3 Expressive Orb Stage matching the Zaswix HTML mockup:
 * - Off: subtle dark core
 * - Idle: gentle breathing disc
 * - Listening: dual expanding concentric rings
 * - Working / Thinking: rotating thin arc spinner
 * - Speaking: 4-bar animated waveform (plus live RMS pulse)
 * Also renders a custom user avatar bitmap inside the circular core when set.
 */
class ArcReactorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    enum class Mode { OFF, IDLE, LISTENING, WORKING, SPEAKING }

    var mode: Mode = Mode.OFF
        set(value) { field = value; invalidate() }

    /** Live audio loudness 0..1 for speaking/listening reactivity. */
    var audioLevel: Float = 0f
        set(value) { field = value.coerceIn(0f, 1f); if (animate) invalidate() }

    var palette: AppThemePalette = AppThemePalette.OBSIDIAN
        set(value) { field = value; invalidate() }

    var avatarBitmap: Bitmap? = null
        set(value) {
            field = value
            avatarShader = value?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
            invalidate()
        }

    /** Disable for screenshots/tests so a single static frame is drawn. */
    var animate = true

    private var avatarShader: BitmapShader? = null
    private val shaderMatrix = Matrix()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val avatarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val arc = RectF()
    private val barRect = RectF()
    private val startTime = System.currentTimeMillis()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val t = if (animate) (System.currentTimeMillis() - startTime) / 1000f else 0.4f
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f
        val core = r * 0.60f

        val activeColor = when (mode) {
            Mode.OFF -> palette.orbCore
            Mode.WORKING -> palette.surfaceHigh
            else -> palette.primary
        }

        // Expanding concentric rings for Listening / Speaking.
        if (mode == Mode.LISTENING || mode == Mode.SPEAKING) {
            val speed = if (mode == Mode.SPEAKING) 0.9f else 0.55f
            val baseRing = if (mode == Mode.SPEAKING) palette.primary else palette.orbRing
            ring.strokeWidth = r * 0.018f
            for (i in 0 until 2) {
                val p = ((t * speed + i * 0.5f) % 1f)
                ring.color = withAlpha(baseRing, ((if (mode == Mode.SPEAKING) 140 else 110) * (1 - p)).toInt())
                val rr = core + (r * 0.96f - core) * p + audioLevel * r * 0.06f
                canvas.drawCircle(cx, cy, rr, ring)
            }
        }

        // Rotating arc spinner for Thinking / Working.
        if (mode == Mode.WORKING) {
            val ar = core + r * 0.14f
            ring.strokeWidth = r * 0.028f
            ring.color = withAlpha(palette.primary, 40)
            canvas.drawCircle(cx, cy, ar, ring)
            ring.color = palette.primary
            arc.set(cx - ar, cy - ar, cx + ar, cy + ar)
            canvas.drawArc(arc, t * 280f, 95f, false, ring)
        }

        val scale = when (mode) {
            Mode.IDLE -> 1f + 0.03f * sin(t * 1.6f)
            Mode.LISTENING -> 1.04f + audioLevel * 0.08f
            Mode.SPEAKING -> 1.05f + audioLevel * 0.12f
            Mode.WORKING -> 0.96f
            Mode.OFF -> 1f
        }
        val radius = core * scale

        fill.color = activeColor
        canvas.drawCircle(cx, cy, radius, fill)

        val shader = avatarShader
        val bmp = avatarBitmap
        if (shader != null && bmp != null && bmp.width > 0 && bmp.height > 0) {
            val diameter = radius * 2f
            val s = maxOf(diameter / bmp.width, diameter / bmp.height)
            shaderMatrix.reset()
            shaderMatrix.setScale(s, s)
            shaderMatrix.postTranslate(cx - bmp.width * s / 2f, cy - bmp.height * s / 2f)
            shader.setLocalMatrix(shaderMatrix)
            avatarPaint.shader = shader
            canvas.drawCircle(cx, cy, radius - r * 0.02f, avatarPaint)
        }

        // 4-bar waveform inside orb core when speaking (matches HTML mockup).
        if (mode == Mode.SPEAKING && bmp == null) {
            barPaint.color = palette.onPrimary
            val barW = r * 0.055f
            val gap = r * 0.055f
            val totalW = barW * 4 + gap * 3
            val startX = cx - totalW / 2f
            val phases = floatArrayOf(0f, 0.9f, 1.8f, 0.6f)
            for (i in 0 until 4) {
                val wave = 0.35f + 0.65f * ((sin(t * 9.0 + phases[i]).toFloat() + 1f) / 2f)
                val barH = (r * 0.14f + r * 0.26f * wave * (0.55f + audioLevel * 0.6f))
                val left = startX + i * (barW + gap)
                barRect.set(left, cy - barH / 2f, left + barW, cy + barH / 2f)
                canvas.drawRoundRect(barRect, barW / 2f, barW / 2f, barPaint)
            }
        }

        if (animate && mode != Mode.OFF && isAttachedToWindow) postInvalidateOnAnimation()
    }

    private fun withAlpha(c: Int, a: Int) = Color.argb(a.coerceIn(0, 255), Color.red(c), Color.green(c), Color.blue(c))
}
