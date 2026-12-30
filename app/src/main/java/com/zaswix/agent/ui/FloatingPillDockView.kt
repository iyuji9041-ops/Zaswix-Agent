package com.zaswix.agent.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.zaswix.agent.R

/**
 * Material 3 Expressive Floating Pill Dock with spring-sliding active capsule indicator,
 * three dock styles ("standard", "expand", "minimal"), and icon bounce micro-interaction.
 */
class FloatingPillDockView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    data class Tab(val id: Int, val label: String, val iconRes: Int)

    private val indicator = View(context)
    private val row = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val tabViews = mutableListOf<TabHolder>()
    private var selectedId: Int = R.id.nav_home
    private var dockStyle: String = "standard"
    private var palette: AppThemePalette = AppThemePalette.OBSIDIAN
    private var onSelect: ((Int) -> Unit)? = null
    private var indicatorAnimator: ValueAnimator? = null

    private class TabHolder(
        val id: Int,
        val container: LinearLayout,
        val icon: ImageView,
        val label: TextView,
    )

    private val bgDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(999f)
    }
    private val indicatorDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(999f)
    }

    init {
        val pad = dp(6f).toInt()
        setPadding(pad, pad, pad, pad)
        background = bgDrawable
        elevation = dp(12f)
        clipToPadding = false
        clipChildren = false

        indicator.background = indicatorDrawable
        addView(indicator, LayoutParams(0, dp(46f).toInt(), Gravity.START or Gravity.CENTER_VERTICAL))
        addView(row, LayoutParams(LayoutParams.WRAP_CONTENT, dp(46f).toInt(), Gravity.CENTER_VERTICAL))

        val tabs = listOf(
            Tab(R.id.nav_home, context.getString(R.string.nav_home), R.drawable.ic_home),
            Tab(R.id.nav_models, context.getString(R.string.models_title), R.drawable.ic_bolt),
            Tab(R.id.nav_settings, context.getString(R.string.settings_title), R.drawable.ic_settings),
        )
        tabs.forEachIndexed { idx, tab ->
            val container = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setPadding(dp(18f).toInt(), 0, dp(18f).toInt(), 0)
                setOnClickListener { select(tab.id, animate = true, notify = true) }
            }
            val icon = ImageView(context).apply {
                setImageDrawable(ContextCompat.getDrawable(context, tab.iconRes)?.mutate())
                val sz = dp(20f).toInt()
                layoutParams = LinearLayout.LayoutParams(sz, sz)
            }
            val label = TextView(context).apply {
                text = tab.label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(7f).toInt() }
            }
            container.addView(icon)
            container.addView(label)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT,
            ).apply {
                if (idx > 0) marginStart = dp(2f).toInt()
            }
            row.addView(container, lp)
            tabViews += TabHolder(tab.id, container, icon, label)
        }
        applyTheme(palette)
        applyDockStyle(dockStyle)
    }

    fun setOnTabSelectedListener(listener: (Int) -> Unit) {
        onSelect = listener
    }

    fun applyTheme(p: AppThemePalette) {
        palette = p
        bgDrawable.setColor(p.dockBg)
        bgDrawable.setStroke(dp(1f).toInt(), p.dockBorder)
        indicatorDrawable.setColor(p.dockActivePill)
        refreshTabVisuals(animateBounce = false)
    }

    fun applyDockStyle(style: String) {
        dockStyle = style
        for (h in tabViews) {
            val active = h.id == selectedId
            val showLabel = when (dockStyle) {
                "expand" -> active
                "minimal" -> false
                else -> true
            }
            h.label.visibility = if (showLabel) View.VISIBLE else View.GONE
            val hPad = when {
                dockStyle == "expand" && active -> dp(20f).toInt()
                else -> dp(17f).toInt()
            }
            h.container.setPadding(hPad, 0, hPad, 0)
        }
        post { moveIndicator(animate = true) }
    }

    fun select(tabId: Int, animate: Boolean = true, notify: Boolean = false) {
        val changed = selectedId != tabId
        selectedId = tabId
        applyDockStyle(dockStyle)
        refreshTabVisuals(animateBounce = animate && changed)
        post { moveIndicator(animate = animate) }
        if (notify) onSelect?.invoke(tabId)
    }

    private fun refreshTabVisuals(animateBounce: Boolean) {
        for (h in tabViews) {
            val active = h.id == selectedId
            val color = if (active) palette.dockActiveFg else palette.onSurfaceVar
            h.label.setTextColor(color)
            h.icon.imageTintList = ColorStateList.valueOf(color)
            if (active && animateBounce) {
                h.icon.animate()
                    .scaleX(1.2f).scaleY(1.2f)
                    .setDuration(140)
                    .withEndAction {
                        h.icon.animate().scaleX(1f).scaleY(1f).setDuration(180).start()
                    }.start()
            }
        }
    }

    private fun moveIndicator(animate: Boolean) {
        val holder = tabViews.firstOrNull { it.id == selectedId } ?: return
        val targetX = holder.container.left.toFloat()
        val targetW = holder.container.width
        if (targetW <= 0) return

        val lp = indicator.layoutParams as LayoutParams
        if (!animate || indicator.width == 0) {
            indicatorAnimator?.cancel()
            lp.width = targetW
            indicator.layoutParams = lp
            indicator.translationX = targetX
            return
        }

        val startX = indicator.translationX
        val startW = lp.width.takeIf { it > 0 } ?: targetW
        indicatorAnimator?.cancel()
        indicatorAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 340L
            interpolator = OvershootInterpolator(1.25f)
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                indicator.translationX = startX + (targetX - startX) * f
                val curLp = indicator.layoutParams as LayoutParams
                curLp.width = (startW + (targetW - startW) * f).toInt().coerceAtLeast(1)
                indicator.layoutParams = curLp
            }
            start()
        }
    }

    private fun dp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
}
