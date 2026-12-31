package com.zaswix.agent.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Lightweight, 60 fps real-time animated companion character for both the Floating Agent bubble
 * and the Floating Pill (with live CC). Reacts to speech loudness with lip-sync mouth movement,
 * head bob, gesturing hands, blinking eyes, listening lean, and thinking glance.
 */
class ZaswixCharacterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    enum class Mode { IDLE, LISTENING, THINKING, SPEAKING }

    var mode: Mode = Mode.IDLE
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** Normalized loudness (0..1) driving lip-sync mouth, hand gestures, and glow pulse. */
    @Volatile var audioLevel: Float = 0f

    /** Optional dynamic loudness supplier (used by TaskIsland while speaking/listening). */
    var levelProvider: (() -> Float?)? = null

    var palette: AppThemePalette = AppThemePalette.OBSIDIAN
        set(value) {
            field = value
            invalidate()
        }

    var animate: Boolean = true
        set(value) {
            field = value
            if (value) invalidate()
        }

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val visorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(18, 22, 34) }
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val mouthPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        strokeCap = Paint.Cap.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val handPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val blushPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val mouthPath = Path()

    private val startMs = SystemClock.uptimeMillis()
    private var smoothLevel = 0f

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val t = (SystemClock.uptimeMillis() - startMs) / 1000f
        val targetLvl = (levelProvider?.invoke() ?: audioLevel).coerceIn(0f, 1f)
        smoothLevel += (targetLvl - smoothLevel) * 0.35f
        val lvl = smoothLevel

        val cx = w / 2f
        val cy = h / 2f
        val s = minOf(w, h) * 0.42f

        val primary = palette.primary
        val accent = when (mode) {
            Mode.SPEAKING -> Color.rgb(90, 210, 255)
            Mode.LISTENING -> Color.rgb(98, 235, 165)
            Mode.THINKING -> Color.rgb(255, 198, 92)
            Mode.IDLE -> primary
        }

        // Soft aura behind character (pulses with voice loudness).
        val auraRadius = s * (1.02f + sin(t * 2.4f) * 0.04f + lvl * 0.22f)
        glowPaint.color = Color.argb((42 + (lvl * 85)).toInt().coerceIn(0, 140), Color.red(accent), Color.green(accent), Color.blue(accent))
        canvas.drawCircle(cx, cy, auraRadius, glowPaint)

        // Human-like body motion: breathing bob, talking bounce, listening lean.
        val bobY = when (mode) {
            Mode.SPEAKING -> sin(t * 9.5f) * s * (0.06f + lvl * 0.08f)
            Mode.LISTENING -> sin(t * 3.8f) * s * 0.04f - s * 0.03f
            Mode.THINKING -> sin(t * 2.6f) * s * 0.035f
            Mode.IDLE -> sin(t * 2.0f) * s * 0.04f
        }
        val tiltDeg = when (mode) {
            Mode.SPEAKING -> sin(t * 5.2f) * (3.5f + lvl * 5.5f)
            Mode.LISTENING -> 4.0f + sin(t * 2.4f) * 1.8f
            Mode.THINKING -> -6.5f + sin(t * 1.4f) * 2.0f
            Mode.IDLE -> sin(t * 1.2f) * 2.2f
        }

        canvas.save()
        canvas.translate(cx, cy + bobY)
        canvas.rotate(tiltDeg)

        // Little waving/gesturing hands on both sides.
        handPaint.color = Color.WHITE
        val handBaseY = s * 0.34f
        val leftWave = when (mode) {
            Mode.SPEAKING -> sin(t * 11f) * s * (0.20f + lvl * 0.16f) - s * 0.12f
            Mode.LISTENING -> -s * 0.08f + sin(t * 3.5f) * s * 0.04f
            Mode.THINKING -> -s * 0.18f + sin(t * 2.2f) * s * 0.05f
            Mode.IDLE -> sin(t * 2.0f) * s * 0.05f
        }
        val rightWave = when (mode) {
            Mode.SPEAKING -> cos(t * 10.2f) * s * (0.20f + lvl * 0.16f) - s * 0.12f
            Mode.LISTENING -> -s * 0.08f + cos(t * 3.5f) * s * 0.04f
            Mode.THINKING -> s * 0.02f
            Mode.IDLE -> cos(t * 2.0f) * s * 0.05f
        }
        val handR = s * 0.16f
        canvas.drawCircle(-s * 0.90f, handBaseY + leftWave, handR, handPaint)
        canvas.drawCircle(s * 0.90f, handBaseY + rightWave, handR, handPaint)

        // Antenna bobble on top.
        bodyPaint.color = Color.argb(235, 245, 247, 255)
        bodyPaint.strokeWidth = (s * 0.085f).coerceAtLeast(1.5f)
        bodyPaint.style = Paint.Style.STROKE
        canvas.drawLine(0f, -s * 0.72f, 0f, -s * 0.96f, bodyPaint)
        bodyPaint.style = Paint.Style.FILL
        dotPaint.color = accent
        canvas.drawCircle(0f, -s * 1.00f, s * (0.11f + lvl * 0.04f), dotPaint)

        // Rounded pearly head capsule.
        bodyPaint.color = Color.argb(250, 246, 248, 255)
        rect.set(-s * 0.78f, -s * 0.72f, s * 0.78f, s * 0.68f)
        canvas.drawRoundRect(rect, s * 0.56f, s * 0.56f, bodyPaint)

        // Dark expressive glass visor face.
        rect.set(-s * 0.62f, -s * 0.48f, s * 0.62f, s * 0.42f)
        canvas.drawRoundRect(rect, s * 0.36f, s * 0.36f, visorPaint)

        // Natural blink cycle every ~3.2s.
        val blinkPhase = t % 3.2f
        val blinkScale = if (blinkPhase > 3.04f) {
            val b = (blinkPhase - 3.04f) / 0.16f
            abs(b - 0.5f) * 2f * 0.9f + 0.1f
        } else {
            1f
        }

        // Eye gaze offset (looks sideways while thinking).
        val gazeX = when (mode) {
            Mode.THINKING -> sin(t * 1.8f) * s * 0.10f
            Mode.SPEAKING -> sin(t * 2.6f) * s * 0.03f
            else -> 0f
        }
        val gazeY = when (mode) {
            Mode.THINKING -> -s * 0.07f
            Mode.LISTENING -> -s * 0.02f
            else -> 0f
        }

        val eyeY = -s * 0.09f + gazeY
        val eyeRx = s * 0.125f
        val eyeRy = s * (if (mode == Mode.LISTENING) 0.17f else 0.145f) * blinkScale
        eyePaint.color = accent
        rect.set(-s * 0.28f - eyeRx + gazeX, eyeY - eyeRy, -s * 0.28f + eyeRx + gazeX, eyeY + eyeRy)
        canvas.drawRoundRect(rect, eyeRx, eyeRx, eyePaint)
        rect.set(s * 0.28f - eyeRx + gazeX, eyeY - eyeRy, s * 0.28f + eyeRx + gazeX, eyeY + eyeRy)
        canvas.drawRoundRect(rect, eyeRx, eyeRx, eyePaint)

        // Rosy glowing cheeks when speaking/happy.
        if (mode == Mode.SPEAKING || mode == Mode.LISTENING) {
            blushPaint.color = Color.argb((45 + lvl * 55).toInt().coerceIn(0, 110), 255, 130, 165)
            canvas.drawCircle(-s * 0.44f, s * 0.14f, s * 0.08f, blushPaint)
            canvas.drawCircle(s * 0.44f, s * 0.14f, s * 0.08f, blushPaint)
        }

        // Real-time lip-sync mouth.
        mouthPaint.color = accent
        val mouthY = s * 0.18f
        when (mode) {
            Mode.SPEAKING -> {
                val open = (0.06f + lvl * 0.20f + abs(sin(t * 14f)) * 0.08f).coerceAtMost(0.24f) * s
                val mw = s * (0.20f + lvl * 0.08f)
                rect.set(-mw, mouthY - open * 0.45f, mw, mouthY + open * 0.75f)
                canvas.drawRoundRect(rect, open * 0.5f + 1f, open * 0.5f + 1f, mouthPaint)
            }
            Mode.THINKING -> {
                mouthPaint.style = Paint.Style.STROKE
                mouthPaint.strokeWidth = (s * 0.065f).coerceAtLeast(1.2f)
                canvas.drawLine(-s * 0.12f, mouthY, s * 0.12f, mouthY - s * 0.03f, mouthPaint)
                mouthPaint.style = Paint.Style.FILL
            }
            else -> {
                mouthPaint.style = Paint.Style.STROKE
                mouthPaint.strokeWidth = (s * 0.065f).coerceAtLeast(1.2f)
                mouthPath.reset()
                mouthPath.moveTo(-s * 0.16f, mouthY - s * 0.01f)
                mouthPath.quadTo(0f, mouthY + s * 0.12f, s * 0.16f, mouthY - s * 0.01f)
                canvas.drawPath(mouthPath, mouthPaint)
                mouthPaint.style = Paint.Style.FILL
            }
        }

        // Orbiting thought sparks when thinking.
        if (mode == Mode.THINKING) {
            dotPaint.color = accent
            for (i in 0..2) {
                val a = t * 3.8f + i * 2.094f
                canvas.drawCircle(cos(a) * s * 1.05f, sin(a) * s * 0.35f - s * 0.55f, s * 0.065f, dotPaint)
            }
        }

        canvas.restore()

        if (animate && isAttachedToWindow && visibility == VISIBLE) {
            postInvalidateOnAnimation()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (animate) postInvalidateOnAnimation()
    }
}
