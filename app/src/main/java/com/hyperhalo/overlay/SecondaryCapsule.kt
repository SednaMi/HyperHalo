package com.hyperhalo.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import com.hyperhalo.core.HyperMaterialHelper
import com.hyperhalo.core.SubAction

/**
 * Secondary bubble capsule shown next to a dock slot after hovering it for ~0.5s.
 *
 * The pointer session is already captured by the drag, so the capsule window is not touchable;
 * selection is resolved purely from raw pointer coordinates via [updatePointer].
 */
internal class SecondaryCapsule(
    private val context: Context,
    private val windowManager: WindowManager?,
    private val isDark: Boolean,
    private val dialogFactory: () -> Dialog
) {
    private class Chip(val action: SubAction, val view: TextView, val rect: Rect)

    private val density = context.resources.displayMetrics.density
    private var dialog: Dialog? = null
    private var contentRow: LinearLayout? = null
    private var closingDialog: Dialog? = null
    private var windowAnimator: ValueAnimator? = null
    private val chips = mutableListOf<Chip>()
    private val bounds = Rect()
    private var highlightedChip: Chip? = null
    private var keepDefaultSelected: Boolean = false

    private val idleTextColor = Color.parseColor(if (isDark) "#CCFFFFFF" else "#D9111827")
    private val activeTextColor = Color.parseColor(if (isDark) "#FFFFFFFF" else "#FF000000")
    private val activeFill = Color.parseColor(if (isDark) "#47FFFFFF" else "#EBFFFFFF")
    private val activeStroke = Color.parseColor(if (isDark) "#80FFFFFF" else "#FFFFFFFF")
    private val activeShadowColor = if (!isDark) Color.parseColor("#1F000000") else Color.TRANSPARENT

    val isShowing: Boolean get() = dialog?.isShowing == true
    val highlighted: SubAction? get() = highlightedChip?.action

    private fun dp(v: Int): Int = (v * density).toInt()

    /**
     * @param dockLeft / dockRight screen X edges of the dock card.
     * @param capsuleOnLeft true when the dock sits on the right edge, so the capsule opens towards the left.
     */
    fun show(
        actions: List<SubAction>,
        slotCenterY: Int,
        dockLeft: Int,
        dockRight: Int,
        capsuleOnLeft: Boolean,
        defaultSelectFirst: Boolean = false
    ) {
        dismiss(animate = false)
        if (actions.isEmpty()) return

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val newChips = actions.map { action ->
            val tv = TextView(context).apply {
                text = action.label
                gravity = Gravity.CENTER
                typeface = Typeface.DEFAULT_BOLD
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(idleTextColor)
                maxLines = 1
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = GradientDrawable().apply {
                    setColor(Color.TRANSPARENT)
                    cornerRadius = dp(999).toFloat()
                }
            }
            row.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            Chip(action, tv, Rect())
        }

        val spec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        row.measure(spec, spec)
        val w = row.measuredWidth
        val h = row.measuredHeight
        row.layout(0, 0, w, h)

        val dm = context.resources.displayMetrics
        val gap = dp(8)
        val rawX = if (capsuleOnLeft) dockLeft - gap - w else dockRight + gap
        val x = rawX.coerceIn(dp(8), (dm.widthPixels - dp(8) - w).coerceAtLeast(dp(8)))
        val y = (slotCenterY - h / 2).coerceIn(dp(44), (dm.heightPixels - dp(44) - h).coerceAtLeast(dp(44)))

        newChips.forEach { chip ->
            val v = chip.view
            chip.rect.set(x + v.left, y + v.top, x + v.right, y + v.bottom)
        }
        chips += newChips
        bounds.set(x, y, x + w, y + h)
        keepDefaultSelected = defaultSelectFirst && newChips.size == 1
        if (keepDefaultSelected) {
            setHighlight(newChips[0], playHaptic = false)
        }

        val dlg = dialogFactory()
        dlg.setContentView(row, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        dlg.window?.let { win ->
            runCatching {
                HyperMaterialHelper.applyWindowGlassBlur(
                    context,
                    win,
                    dp(20).toFloat(),
                    isDark,
                    HyperMaterialHelper.GlassSurfaceStyle.READABLE_PANEL
                )
            }
            win.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            win.attributes = win.attributes.apply {
                title = "HyperHaloSecondaryCapsule"
                gravity = Gravity.TOP or Gravity.START
                this.x = x
                this.y = y
                alpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
            }
        }
        dialog = dlg
        contentRow = row
        row.scaleX = 0.86f
        row.scaleY = 0.86f
        row.pivotX = if (capsuleOnLeft) w.toFloat() else 0f
        row.pivotY = h / 2f
        runCatching { dlg.show() }.onFailure {
            dialog = null
            contentRow = null
            chips.clear()
            return
        }
        HyperMaterialHelper.runWhenMaterialReady(dlg) {
            if (dialog !== dlg || !dlg.isShowing) return@runWhenMaterialReady
            windowAnimator?.cancel()
            windowAnimator = ValueAnimator.ofFloat(HyperMaterialHelper.WARMUP_HIDDEN_ALPHA, 1f).apply {
                duration = 140L
                interpolator = DecelerateInterpolator(1.4f)
                addUpdateListener { anim ->
                    val f = anim.animatedFraction
                    val scale = 0.86f + 0.14f * f
                    row.scaleX = scale
                    row.scaleY = scale
                    updateDialogAlpha(dlg, anim.animatedValue as Float)
                }
                start()
            }
        }
    }

    /** Returns true while the pointer is inside the capsule, highlighting the chip under it. */
    fun updatePointer(rawX: Float, rawY: Float): Boolean {
        if (!isShowing) return false
        val padX = dp(18)
        val padY = dp(28)
        val inside = rawX >= bounds.left - padX && rawX <= bounds.right + padX &&
            rawY >= bounds.top - padY && rawY <= bounds.bottom + padY
        if (!inside) {
            if (!keepDefaultSelected) {
                setHighlight(null)
            } else {
                setHighlight(chips.firstOrNull(), playHaptic = false)
            }
            return false
        }
        val nearest = chips.minByOrNull { chip ->
            val cx = (chip.rect.left + chip.rect.right) / 2f
            kotlin.math.abs(rawX - cx)
        }
        setHighlight(nearest)
        return true
    }

    private fun setHighlight(chip: Chip?, playHaptic: Boolean = true) {
        if (chip === highlightedChip) return
        highlightedChip?.let { prev ->
            (prev.view.background as? GradientDrawable)?.apply {
                setColor(Color.TRANSPARENT)
                setStroke(0, Color.TRANSPARENT)
            }
            prev.view.elevation = 0f
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                prev.view.outlineAmbientShadowColor = Color.TRANSPARENT
                prev.view.outlineSpotShadowColor = Color.TRANSPARENT
            }
            prev.view.setTextColor(idleTextColor)
            prev.view.animate().cancel()
            prev.view.animate().scaleX(1f).scaleY(1f).setDuration(85L).start()
        }
        highlightedChip = chip
        chip?.let { cur ->
            (cur.view.background as? GradientDrawable)?.apply {
                setColor(activeFill)
                setStroke(dp(1).coerceAtLeast(1), activeStroke)
            }
            cur.view.elevation = dp(2).toFloat()
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                cur.view.outlineAmbientShadowColor = activeShadowColor
                cur.view.outlineSpotShadowColor = activeShadowColor
            }
            cur.view.setTextColor(activeTextColor)
            cur.view.animate().cancel()
            cur.view.animate().scaleX(1.06f).scaleY(1.06f).setDuration(90L).start()
            if (playHaptic) {
                cur.view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            }
        }
    }

    fun dismiss(animate: Boolean = false) {
        highlightedChip = null
        keepDefaultSelected = false
        chips.forEach { runCatching { it.view.animate().cancel() } }
        chips.clear()
        windowAnimator?.cancel()
        windowAnimator = null
        closingDialog?.let { runCatching { it.dismiss() } }
        closingDialog = null

        val dlg = dialog ?: return
        val row = contentRow
        dialog = null
        contentRow = null

        if (!animate || !dlg.isShowing) {
            runCatching { dlg.dismiss() }
            return
        }

        closingDialog = dlg
        val startAlpha = dlg.window?.attributes?.alpha ?: 1f
        val startScale = row?.scaleX ?: 1f
        windowAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 90L
            interpolator = AccelerateInterpolator()
            var cancelled = false
            addUpdateListener { anim ->
                val f = anim.animatedFraction
                if (row != null) {
                    val s = startScale + (0.88f - startScale) * f
                    row.scaleX = s
                    row.scaleY = s
                }
                updateDialogAlpha(dlg, startAlpha * (1f - f))
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled) {
                        runCatching { dlg.dismiss() }
                        if (closingDialog === dlg) {
                            closingDialog = null
                        }
                    }
                }
            })
            start()
        }
    }

    private fun updateDialogAlpha(dlg: Dialog, alpha: Float) {
        val win = dlg.window ?: return
        if (!dlg.isShowing || !win.decorView.isAttachedToWindow) return
        val lp = win.attributes
        lp.alpha = alpha.coerceIn(0f, 1f)
        runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
    }
}
