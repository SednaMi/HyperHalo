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
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.hyperhalo.core.HyperMaterialHelper
import com.hyperhalo.core.SubAction
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * Pure layout geometry and 2D hit-testing for [SecondaryCapsule].
 */
internal object SecondaryCapsuleLayout {
    const val MAX_ACTIONS = 8

    data class RectBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)
    data class Spec(val columns: Int, val rows: Int, val maxBubbleWidthPx: Int)

    fun resolveSpec(
        actionCount: Int,
        availableWidthPx: Int,
        minTwoColWidthPx: Int,
        maxSingleColWidthPx: Int,
        maxTwoColWidthPx: Int
    ): Spec {
        val count = actionCount.coerceIn(1, MAX_ACTIONS)
        val useTwoCols = count >= 5 && availableWidthPx >= minTwoColWidthPx
        val columns = if (useTwoCols) 2 else 1
        val rows = (count + columns - 1) / columns
        val safeAvail = availableWidthPx.coerceAtLeast(1)
        val maxBubbleWidthPx = minOf(safeAvail, if (useTwoCols) maxTwoColWidthPx else maxSingleColWidthPx)
        return Spec(columns = columns, rows = rows, maxBubbleWidthPx = maxBubbleWidthPx)
    }

    fun findNearestChipIndex(rawX: Float, rawY: Float, rects: List<RectBounds>): Int {
        if (rects.isEmpty()) return -1
        var bestIdx = 0
        var bestDistSq = Float.MAX_VALUE
        var bestCenterDistSq = Float.MAX_VALUE
        for (i in rects.indices) {
            val r = rects[i]
            val dx = when {
                rawX < r.left -> r.left - rawX
                rawX > r.right -> rawX - r.right
                else -> 0f
            }
            val dy = when {
                rawY < r.top -> r.top - rawY
                rawY > r.bottom -> rawY - r.bottom
                else -> 0f
            }
            val distSq = dx * dx + dy * dy
            val cx = (r.left + r.right) / 2f
            val cy = (r.top + r.bottom) / 2f
            val cdx = rawX - cx
            val cdy = rawY - cy
            val centerDistSq = cdx * cdx + cdy * cdy
            if (distSq < bestDistSq || (distSq == bestDistSq && centerDistSq < bestCenterDistSq)) {
                bestDistSq = distSq
                bestCenterDistSq = centerDistSq
                bestIdx = i
            }
        }
        return bestIdx
    }
}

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
    private class Chip(val action: SubAction, val view: TextView, val parentRow: View, val rect: Rect)

    private val density = context.resources.displayMetrics.density
    private var dialog: Dialog? = null
    private var contentContainer: LinearLayout? = null
    private var closingDialog: Dialog? = null
    private var windowAnimator: ValueAnimator? = null
    private val chips = mutableListOf<Chip>()
    private val chipColorAnimators = WeakHashMap<TextView, ValueAnimator>()
    private val bounds = Rect()
    private var highlightedChip: Chip? = null
    private var keepDefaultSelected: Boolean = false
    private var lastHapticMs: Long = 0L

    private val idleTextColor = Color.parseColor(if (isDark) "#CCFFFFFF" else "#D914171F")
    private val activeTextColor = if (isDark) Color.WHITE else OverlayDesignTokens.LIGHT_PRIMARY_INK
    private val activeFill = Color.parseColor(if (isDark) "#47FFFFFF" else "#EBFFFFFF")
    private val activeStroke = Color.parseColor(if (isDark) "#80FFFFFF" else "#FFFFFFFF")
    private val activeShadowColor = if (!isDark) Color.parseColor("#1F000000") else Color.TRANSPARENT

    val isShowing: Boolean get() = dialog?.isShowing == true
    val highlighted: SubAction? get() = highlightedChip?.action

    private fun dp(v: Int): Int = (v * density).roundToInt()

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
        defaultSelectFirst: Boolean = false,
        onRevealed: (() -> Unit)? = null
    ) {
        dismiss(animate = false)
        val displayActions = actions.take(SecondaryCapsuleLayout.MAX_ACTIONS)
        if (displayActions.isEmpty()) return

        val metrics = OverlayDesignTokens.getSafeScreenMetrics(windowManager, context.resources)
        val gap = dp(8)
        val edgeMargin = dp(10)
        val availableWidthPx = if (capsuleOnLeft) {
            dockLeft - gap - maxOf(edgeMargin, metrics.leftInset)
        } else {
            metrics.width - maxOf(edgeMargin, metrics.rightInset) - (dockRight + gap)
        }.coerceAtLeast(dp(120))

        val spec = SecondaryCapsuleLayout.resolveSpec(
            actionCount = displayActions.size,
            availableWidthPx = availableWidthPx,
            minTwoColWidthPx = dp(216),
            maxSingleColWidthPx = dp(188),
            maxTwoColWidthPx = dp(268)
        )
        val isSinglePill = displayActions.size == 1
        val isTwoCol = spec.columns == 2
        val containerPad = if (isSinglePill) dp(4) else dp(6)
        val rowGap = dp(3)
        val colGap = dp(4)

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(containerPad, containerPad, containerPad, containerPad)
        }

        val newChips = ArrayList<Chip>(displayActions.size)
        val chunked = displayActions.chunked(spec.columns)
        chunked.forEachIndexed { rowIdx, rowActions ->
            val rowView = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                clipChildren = false
                clipToPadding = false
            }
            val rowLp = LinearLayout.LayoutParams(
                if (isSinglePill) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                if (rowIdx > 0) topMargin = rowGap
            }

            rowActions.forEachIndexed { colIdx, action ->
                val cornerRadiusPx = when {
                    isSinglePill -> dp(OverlayDesignTokens.PILL_RADIUS_DP).toFloat()
                    isTwoCol -> dp(11).toFloat()
                    else -> dp(12).toFloat()
                }
                val tv = TextView(context).apply {
                    text = action.label
                    gravity = when {
                        isSinglePill || isTwoCol -> Gravity.CENTER
                        else -> Gravity.START or Gravity.CENTER_VERTICAL
                    }
                    typeface = Typeface.DEFAULT_BOLD
                    setTextSize(
                        TypedValue.COMPLEX_UNIT_SP,
                        when {
                            isTwoCol -> 12f
                            isSinglePill -> 12.5f
                            else -> 13f
                        }
                    )
                    setTextColor(idleTextColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    when {
                        isSinglePill -> setPadding(dp(12), dp(8), dp(12), dp(8))
                        isTwoCol -> setPadding(dp(8), dp(8), dp(8), dp(8))
                        else -> setPadding(dp(12), dp(9), dp(12), dp(9))
                    }
                    background = GradientDrawable().apply {
                        setColor(Color.TRANSPARENT)
                        cornerRadius = cornerRadiusPx
                    }
                }
                val chipLp = when {
                    isTwoCol -> LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (colIdx > 0) leftMargin = colGap
                    }
                    isSinglePill -> LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    else -> LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                rowView.addView(tv, chipLp)
                newChips += Chip(action, tv, rowView, Rect())
            }

            if (isTwoCol && rowActions.size < spec.columns) {
                val spacer = View(context).apply { visibility = View.INVISIBLE }
                val spacerLp = LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = colGap }
                rowView.addView(spacer, spacerLp)
            }

            container.addView(rowView, rowLp)
        }

        val maxHeightPx = (metrics.height - metrics.topInset - metrics.bottomInset - dp(16))
            .coerceAtLeast(dp(48))
        val wSpec = View.MeasureSpec.makeMeasureSpec(spec.maxBubbleWidthPx, View.MeasureSpec.AT_MOST)
        val hSpec = View.MeasureSpec.makeMeasureSpec(maxHeightPx, View.MeasureSpec.AT_MOST)
        container.measure(wSpec, hSpec)
        val w = container.measuredWidth
        val h = container.measuredHeight
        container.layout(0, 0, w, h)

        val rawX = if (capsuleOnLeft) dockLeft - gap - w else dockRight + gap
        val x = rawX.coerceIn(dp(8), (metrics.width - dp(8) - w).coerceAtLeast(dp(8)))
        val minY = metrics.topInset + dp(4)
        val maxY = (metrics.height - metrics.bottomInset - dp(4) - h).coerceAtLeast(minY)
        val y = (slotCenterY - h / 2).coerceIn(minY, maxY)

        newChips.forEach { chip ->
            val v = chip.view
            val rowParent = chip.parentRow
            chip.rect.set(
                x + rowParent.left + v.left,
                y + rowParent.top + v.top,
                x + rowParent.left + v.right,
                y + rowParent.top + v.bottom
            )
        }
        chips += newChips
        bounds.set(x, y, x + w, y + h)
        keepDefaultSelected = defaultSelectFirst && newChips.size == 1
        if (keepDefaultSelected) {
            setHighlight(newChips[0], playHaptic = false, animateColor = false)
        }

        val dlg = dialogFactory()
        dlg.setContentView(
            container,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        dlg.window?.let { win ->
            runCatching {
                HyperMaterialHelper.applyWindowGlassBlur(
                    context,
                    win,
                    dp(OverlayDesignTokens.PANEL_RADIUS_DP).toFloat(),
                    isDark,
                    HyperMaterialHelper.GlassSurfaceStyle.READABLE_PANEL
                )
            }
            win.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            win.attributes = win.attributes.apply {
                title = "HyperHaloSecondaryCapsule"
                OverlayDesignTokens.configureEdgeToEdgeWindow(this)
                gravity = Gravity.TOP or Gravity.START
                this.x = x
                this.y = y
                alpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
            }
        }
        dialog = dlg
        contentContainer = container
        runCatching { dlg.show() }.onFailure {
            dialog = null
            contentContainer = null
            chips.clear()
            return
        }
        HyperMaterialHelper.runWhenMaterialReady(dlg) {
            if (dialog !== dlg || !dlg.isShowing) return@runWhenMaterialReady
            val win = dlg.window ?: return@runWhenMaterialReady
            val scaleTarget = HyperMaterialHelper.resolveScaleTargetView(win)
            if (win.decorView !== scaleTarget) {
                win.decorView.scaleX = 1f
                win.decorView.scaleY = 1f
            }
            val tw = scaleTarget.width.takeIf { it > 0 } ?: w
            val th = scaleTarget.height.takeIf { it > 0 } ?: h
            scaleTarget.pivotX = if (capsuleOnLeft) tw.toFloat() else 0f
            scaleTarget.pivotY = th / 2f
            scaleTarget.scaleX = 0.86f
            scaleTarget.scaleY = 0.86f
            onRevealed?.invoke()

            windowAnimator?.cancel()
            val enterInterp = OverlayDesignTokens.enterInterpolator()
            windowAnimator = ValueAnimator.ofFloat(HyperMaterialHelper.WARMUP_HIDDEN_ALPHA, 1f).apply {
                duration = OverlayDesignTokens.CAPSULE_ENTER_MS
                interpolator = enterInterp
                addUpdateListener { anim ->
                    val f = anim.animatedFraction
                    val scale = 0.86f + 0.14f * f
                    scaleTarget.scaleX = scale
                    scaleTarget.scaleY = scale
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
        val padY = dp(20)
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
        val nearestIdx = SecondaryCapsuleLayout.findNearestChipIndex(
            rawX = rawX,
            rawY = rawY,
            rects = chips.map { c ->
                SecondaryCapsuleLayout.RectBounds(c.rect.left, c.rect.top, c.rect.right, c.rect.bottom)
            }
        )
        setHighlight(chips.getOrNull(nearestIdx))
        return true
    }

    private fun animateChipTextColor(tv: TextView, targetColor: Int, animate: Boolean) {
        chipColorAnimators.remove(tv)?.cancel()
        if (!animate || tv.currentTextColor == targetColor) {
            tv.setTextColor(targetColor)
            return
        }
        val anim = ValueAnimator.ofArgb(tv.currentTextColor, targetColor).apply {
            duration = 90L
            addUpdateListener { a -> tv.setTextColor(a.animatedValue as Int) }
            start()
        }
        chipColorAnimators[tv] = anim
    }

    private fun setHighlight(
        chip: Chip?,
        playHaptic: Boolean = true,
        animateColor: Boolean = true
    ) {
        if (chip === highlightedChip) return
        val hoverInterp = OverlayDesignTokens.hoverInterpolator()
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
            animateChipTextColor(prev.view, idleTextColor, animateColor)
            prev.view.animate().cancel()
            prev.view.animate()
                .setStartDelay(0L)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(85L)
                .setInterpolator(hoverInterp)
                .start()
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
            animateChipTextColor(cur.view, activeTextColor, animateColor)
            cur.view.animate().cancel()
            cur.view.animate()
                .setStartDelay(0L)
                .scaleX(1.06f)
                .scaleY(1.06f)
                .setDuration(90L)
                .setInterpolator(hoverInterp)
                .start()
            if (playHaptic) {
                val nowMs = SystemClock.uptimeMillis()
                if (nowMs - lastHapticMs >= 55L) {
                    lastHapticMs = nowMs
                    cur.view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
            }
        }
    }

    fun dismiss(animate: Boolean = false) {
        highlightedChip = null
        keepDefaultSelected = false
        chips.forEach {
            chipColorAnimators.remove(it.view)?.cancel()
            runCatching { it.view.animate().cancel() }
        }
        chips.clear()
        windowAnimator?.cancel()
        windowAnimator = null
        closingDialog?.let { runCatching { it.dismiss() } }
        closingDialog = null

        val dlg = dialog ?: return
        dialog = null
        contentContainer = null

        if (!animate || !dlg.isShowing) {
            runCatching { dlg.dismiss() }
            return
        }

        closingDialog = dlg
        val win = dlg.window
        val scaleTarget = win?.let { HyperMaterialHelper.resolveScaleTargetView(it) }
        val startAlpha = win?.attributes?.alpha ?: 1f
        val startScale = scaleTarget?.scaleX ?: 1f
        windowAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = OverlayDesignTokens.CAPSULE_EXIT_MS
            interpolator = OverlayDesignTokens.exitInterpolator()
            var cancelled = false
            addUpdateListener { anim ->
                val f = anim.animatedFraction
                if (scaleTarget != null) {
                    val s = startScale + (0.88f - startScale) * f
                    scaleTarget.scaleX = s
                    scaleTarget.scaleY = s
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
