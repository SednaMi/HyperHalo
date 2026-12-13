package com.hyperhalo.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import com.hyperhalo.core.BigBangToken
import com.hyperhalo.core.BigBangTokenizer
import com.hyperhalo.core.HyperMaterialHelper
import com.hyperhalo.core.PortalSide
import com.hyperhalo.core.TokenKind
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Dual-card secondary expansion overlay for BigBang (文字大爆炸).
 * Top card: wrap_content chips capped at ~65% of sidebar height with tap + swipe selection.
 * Bottom card: adaptive-width/height selected-text preview (hidden until selection), aligned
 * to the sidebar side, keeping the combined pair vertically centered with the sidebar.
 */
internal class BigBangPanelController(
    private val appContext: Context,
    private val windowManager: WindowManager?,
    private val activeSide: PortalSide,
    private val isDark: Boolean,
    private val dockCard: View,
    initialText: String,
    private val onSelectionChanged: (selectedText: String, baseText: String) -> Unit,
    private val onDragHover: (rawX: Float, rawY: Float) -> Unit,
    private val onDragFinish: (isUp: Boolean, selectedText: String) -> DropOutcome
) {

    enum class DropOutcome {
        LAUNCHED_AND_DISMISSED,
        RETOKENIZE_IN_PLACE,
        RELEASED_OFF_TARGET
    }

    private enum class GestureMode {
        NONE,
        PENDING,
        SWEEP,
        SCROLL
    }

    private var baseText: String = initialText
    private var tokens: List<BigBangToken> = BigBangTokenizer.tokenize(initialText)
    private val selectedIndices = linkedSetOf<Int>()
    private val chipViews = mutableMapOf<Int, TextView>()

    private var topDialog: Dialog? = null
    private var bottomDialog: Dialog? = null
    private var tempDragDialog: Dialog? = null
    private var tempDragRoot: View? = null

    private var topScrollView: ScrollView? = null
    private var chipLayout: WrapChipLayout? = null
    private var bottomScrollView: PreviewScrollView? = null
    private var bottomTextView: TextView? = null

    private var screenW = 0
    private var screenH = 0
    private var dockRefH = 0
    private var dockCenterY = 0
    private var cardMaxW = 0
    private var topCardX = 0
    private var topCardH = 0
    private var currentTopY = 0
    private var bottomCardW = 0
    private var bottomCardH = 0
    private var bottomCardX = 0
    private var bottomCardY = 0
    private var bottomVisible = false

    private val pairGapH: Int
        get() = dp(10)

    private val runningAnimators = mutableListOf<ValueAnimator>()
    private val dialogAnimators = mutableMapOf<Dialog, ValueAnimator>()
    private var dismissed = false

    private val enterInterpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private val exitInterpolator = PathInterpolator(0.4f, 0f, 1f, 1f)

    val currentSelectedText: String
        get() = BigBangTokenizer.joinSelectedTokens(tokens, selectedIndices)

    val currentBaseText: String
        get() = baseText

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (dismissed) return

        val dm = appContext.resources.displayMetrics
        screenW = dm.widthPixels
        screenH = dm.heightPixels

        dockRefH = if (dockCard.height > 0) dockCard.height else (screenH * 0.54f).toInt()
        val dockLoc = IntArray(2)
        dockCard.getLocationOnScreen(dockLoc)
        dockCenterY = if (dockCard.height > 0 && dockLoc[1] >= 0) {
            dockLoc[1] + dockCard.height / 2
        } else {
            screenH / 2
        }

        cardMaxW = (screenW - dp(77) - dp(10) - dp(14)).coerceAtLeast(dp(180))
        topCardX = if (activeSide == PortalSide.RIGHT) dp(14) else dp(87)

        // --- Top Card Dialog (wrap_content up to ~65% of sidebar height) ---
        val tDialog = createPanelDialog()
        val wrapLayout = WrapChipLayout(appContext).apply {
            setPadding(dp(12), dp(14), dp(12), dp(14))
        }
        chipLayout = wrapLayout

        val scroll = ScrollView(appContext).apply {
            isVerticalScrollBarEnabled = false
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(24))
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = false
            addView(
                wrapLayout,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        topScrollView = scroll

        populateChips()
        topCardH = measureTopCardHeight()
        currentTopY = computeTopY(topCardH, includeBottom = false, bottomH = 0)

        val startX = topCardX + if (activeSide == PortalSide.RIGHT) dp(24) else -dp(24)
        scroll.scaleX = 0.94f
        scroll.scaleY = 0.94f
        tDialog.setContentView(scroll, ViewGroup.LayoutParams(cardMaxW, topCardH))
        tDialog.window?.let { win ->
            HyperMaterialHelper.applyWindowGlassBlur(
                appContext,
                win,
                dp(20).toFloat(),
                isDark,
                HyperMaterialHelper.GlassSurfaceStyle.READABLE_PANEL
            )
            win.setLayout(cardMaxW, topCardH)
            win.attributes = win.attributes.apply {
                width = cardMaxW
                height = topCardH
                gravity = Gravity.TOP or Gravity.START
                x = startX
                y = currentTopY
                alpha = 0f
            }
        }
        topDialog = tDialog
        tDialog.show()

        runWhenWindowReady(tDialog) {
            if (dismissed || topDialog !== tDialog || !tDialog.isShowing) return@runWhenWindowReady
            scroll.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(320L)
                .setInterpolator(enterInterpolator)
                .start()
            animateDialogWindow(
                dialog = tDialog,
                fromX = startX,
                toX = topCardX,
                fromY = null,
                toY = null,
                fromAlpha = 0f,
                toAlpha = 1f,
                durationMs = 320L,
                interpolator = enterInterpolator
            )
        }
    }

    fun reTokenize(newText: String) {
        if (dismissed) return
        baseText = newText
        tokens = BigBangTokenizer.tokenize(newText)
        selectedIndices.clear()
        populateChips()
        topScrollView?.scrollTo(0, 0)

        val newTopH = measureTopCardHeight()
        topCardH = newTopH
        val newTopY = computeTopY(newTopH, includeBottom = false, bottomH = 0)
        val prevTopY = currentTopY
        currentTopY = newTopY

        topDialog?.let { dlg ->
            dlg.window?.let { win ->
                dialogAnimators.remove(dlg)?.cancel()
                val lp = win.attributes
                val startY = lp.y
                val startAlpha = lp.alpha
                lp.width = cardMaxW
                lp.height = newTopH
                runCatching {
                    windowManager?.updateViewLayout(win.decorView, lp)
                    win.decorView.invalidateOutline()
                    win.findViewById<View>(android.R.id.content)?.invalidateOutline()
                }.onFailure {
                    win.setLayout(cardMaxW, newTopH)
                }
                if (startY != newTopY || startAlpha < 0.99f || prevTopY != newTopY) {
                    animateDialogWindow(
                        dialog = dlg,
                        fromX = null,
                        toX = null,
                        fromY = startY,
                        toY = newTopY,
                        fromAlpha = startAlpha,
                        toAlpha = 1f,
                        durationMs = 240L,
                        interpolator = enterInterpolator
                    )
                }
            }
        }
        hideBottomDialog(animate = true)
        onSelectionChanged("", baseText)
    }

    fun animateOut(durationMs: Long = 220L, onEnd: (() -> Unit)? = null) {
        if (dismissed) {
            onEnd?.invoke()
            return
        }
        dismissed = true
        dismissTempDragCardImmediate()

        val tDlg = topDialog?.takeIf { it.isShowing }
        val bDlg = bottomDialog?.takeIf { it.isShowing }
        val shift = if (activeSide == PortalSide.RIGHT) dp(14) else -dp(14)

        val primaryOut = bDlg ?: tDlg
        if (tDlg != null) {
            val curX = tDlg.window?.attributes?.x ?: topCardX
            val curA = tDlg.window?.attributes?.alpha ?: 1f
            animateDialogWindow(
                dialog = tDlg,
                fromX = curX,
                toX = curX + shift,
                fromY = null,
                toY = null,
                fromAlpha = curA,
                toAlpha = 0f,
                durationMs = durationMs,
                interpolator = AccelerateInterpolator()
            ) {
                if (primaryOut === tDlg) {
                    dismissImmediate()
                    onEnd?.invoke()
                }
            }
        }
        if (bDlg != null) {
            val curX = bDlg.window?.attributes?.x ?: bottomCardX
            val curA = bDlg.window?.attributes?.alpha ?: 1f
            animateDialogWindow(
                dialog = bDlg,
                fromX = curX,
                toX = curX + shift,
                fromY = null,
                toY = null,
                fromAlpha = curA,
                toAlpha = 0f,
                durationMs = durationMs,
                interpolator = AccelerateInterpolator()
            ) {
                if (primaryOut === bDlg) {
                    dismissImmediate()
                    onEnd?.invoke()
                }
            }
        }
        if (primaryOut == null) {
            dismissImmediate()
            onEnd?.invoke()
        }
    }

    fun dismissImmediate() {
        dismissed = true
        bottomVisible = false
        dialogAnimators.values.toList().forEach { it.cancel() }
        dialogAnimators.clear()
        runningAnimators.toList().forEach { it.cancel() }
        runningAnimators.clear()
        dismissTempDragCardImmediate()
        topDialog?.let { runCatching { it.dismiss() } }
        bottomDialog?.let { runCatching { it.dismiss() } }
        topDialog = null
        bottomDialog = null
        topScrollView = null
        chipLayout = null
        bottomScrollView = null
        bottomTextView = null
        chipViews.clear()
    }

    private fun populateChips() {
        val container = chipLayout ?: return
        container.removeAllViews()
        chipViews.clear()

        for (token in tokens) {
            val chip = TextView(appContext).apply {
                text = token.text
                tag = token.index
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                gravity = Gravity.CENTER
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                val hPad = if (token.kind == TokenKind.PUNCT) dp(8) else dp(10)
                setPadding(hPad, dp(6), hPad, dp(6))
                isClickable = false
                isFocusable = false
            }
            applyChipStyle(chip, token, selected = token.index in selectedIndices)
            container.addView(chip)
            chipViews[token.index] = chip
        }
    }

    private fun setChipSelected(tokenIndex: Int, selected: Boolean): Boolean {
        val changed = if (selected) {
            selectedIndices.add(tokenIndex)
        } else {
            selectedIndices.remove(tokenIndex)
        }
        if (!changed) return false

        val token = tokens.getOrNull(tokenIndex)
        val chip = chipViews[tokenIndex]
        if (token != null && chip != null) {
            applyChipStyle(chip, token, selected)
        }
        val joined = currentSelectedText
        syncCardLayout(joined, animate = true)
        onSelectionChanged(joined, baseText)
        return true
    }

    private fun measureTopCardHeight(): Int {
        val wrap = chipLayout ?: return dp(96)
        wrap.measure(
            View.MeasureSpec.makeMeasureSpec(cardMaxW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val maxTopH = (dockRefH * 0.65f).roundToInt().coerceAtLeast(dp(120))
        return wrap.measuredHeight.coerceIn(dp(56), maxTopH)
    }

    private fun createPreviewPaint(): TextPaint {
        return TextPaint().apply {
            isAntiAlias = true
            textSize = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                15.5f,
                appContext.resources.displayMetrics
            )
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    }

    private data class BottomMetrics(
        val width: Int,
        val height: Int,
        val lineCount: Int
    )

    private fun measureBottomCardSize(text: String): BottomMetrics {
        val minW = dp(112)
        val maxW = cardMaxW
        val hPad = dp(32)
        val vPad = dp(26)
        val maxTextW = (maxW - hPad).coerceAtLeast(dp(48))
        val paint = bottomTextView?.paint ?: createPreviewPaint()

        val initialLayout = StaticLayout.Builder
            .obtain(text, 0, text.length, paint, maxTextW)
            .setLineSpacing(0f, 1.22f)
            .setIncludePad(true)
            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .build()

        var widestLine = 0f
        for (i in 0 until initialLayout.lineCount) {
            val w = initialLayout.getLineWidth(i)
            if (w > widestLine) widestLine = w
        }
        val targetW = (ceil(widestLine.toDouble()).toInt() + dp(4) + hPad).coerceIn(minW, maxW)
        val finalLayout = if (targetW < maxW) {
            val innerW = (targetW - hPad).coerceAtLeast(1)
            StaticLayout.Builder
                .obtain(text, 0, text.length, paint, innerW)
                .setLineSpacing(0f, 1.22f)
                .setIncludePad(true)
                .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build()
        } else {
            initialLayout
        }
        val targetH = (finalLayout.height + vPad).coerceIn(dp(50), dp(112))
        return BottomMetrics(targetW, targetH, finalLayout.lineCount)
    }

    private fun computeTopY(topH: Int, includeBottom: Boolean, bottomH: Int): Int {
        val groupH = if (includeBottom) topH + pairGapH + bottomH else topH
        val minTopY = dp(36)
        val maxTopY = (screenH - dp(36) - groupH).coerceAtLeast(minTopY)
        return (dockCenterY - groupH / 2).coerceIn(minTopY, maxTopY)
    }

    private fun ensureBottomDialog(): Dialog {
        bottomDialog?.let { return it }
        val bDialog = createPanelDialog()
        val previewText = TextView(appContext).apply {
            text = ""
            setTextColor(Color.parseColor(if (isDark) "#F5FFFFFF" else "#EB161920"))
            setShadowLayer(
                dp(2).toFloat(),
                0f,
                0f,
                Color.parseColor(if (isDark) "#66000000" else "#80FFFFFF")
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setLineSpacing(0f, 1.22f)
            breakStrategy = Layout.BREAK_STRATEGY_SIMPLE
            hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(16), dp(13), dp(16), dp(13))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val scroll = PreviewScrollView(appContext).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
            addView(previewText)
        }
        bottomTextView = previewText
        bottomScrollView = scroll

        bDialog.setContentView(
            scroll,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        bDialog.window?.let { win ->
            HyperMaterialHelper.applyWindowGlassBlur(
                appContext,
                win,
                dp(20).toFloat(),
                isDark,
                HyperMaterialHelper.GlassSurfaceStyle.READABLE_PANEL
            )
            win.setLayout(dp(112), dp(50))
            win.attributes = win.attributes.apply {
                width = dp(112)
                height = dp(50)
                gravity = Gravity.TOP or Gravity.START
                x = topCardX
                y = currentTopY + topCardH + pairGapH
                alpha = 0f
            }
        }
        bottomDialog = bDialog
        return bDialog
    }

    private fun syncCardLayout(selectedText: String, animate: Boolean) {
        if (dismissed) return
        val hasSelection = selectedText.isNotBlank()

        if (hasSelection) {
            val bDlg = ensureBottomDialog()
            val metrics = measureBottomCardSize(selectedText)
            val newW = metrics.width
            val newH = metrics.height
            val newTopY = computeTopY(topCardH, includeBottom = true, bottomH = newH)
            val newBottomY = newTopY + topCardH + pairGapH
            val newBottomX = if (activeSide == PortalSide.RIGHT) {
                topCardX + cardMaxW - newW
            } else {
                topCardX
            }

            animateTopDialogY(newTopY, animate)

            val wasVisible = bottomVisible
            bottomVisible = true
            bottomCardW = newW
            bottomCardH = newH
            bottomCardX = newBottomX
            bottomCardY = newBottomY

            bottomTextView?.apply {
                gravity = if (metrics.lineCount <= 1) {
                    Gravity.CENTER_VERTICAL or Gravity.START
                } else {
                    Gravity.TOP or Gravity.START
                }
                text = selectedText
            }
            bottomScrollView?.apply {
                layoutParams?.let { slp ->
                    slp.width = ViewGroup.LayoutParams.MATCH_PARENT
                    slp.height = ViewGroup.LayoutParams.MATCH_PARENT
                }
                scrollTo(0, 0)
                requestLayout()
            }
            bottomTextView?.requestLayout()

            bDlg.window?.let { win ->
                val lp = win.attributes
                lp.width = newW
                lp.height = newH
                if (!wasVisible || !bDlg.isShowing) {
                    val startY = newBottomY + dp(18)
                    lp.x = newBottomX
                    lp.y = if (animate) startY else newBottomY
                    lp.alpha = if (animate) 0f else 1f
                    win.setLayout(newW, newH)
                    win.attributes = lp
                    if (animate) {
                        bottomScrollView?.apply {
                            animate().cancel()
                            scaleX = 0.93f
                            scaleY = 0.93f
                        }
                    } else {
                        bottomScrollView?.apply {
                            animate().cancel()
                            scaleX = 1f
                            scaleY = 1f
                        }
                    }
                    if (!bDlg.isShowing) {
                        bDlg.show()
                    } else {
                        runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                    }
                    win.decorView.invalidateOutline()
                    if (animate) {
                        runWhenWindowReady(bDlg) {
                            if (dismissed || !bottomVisible || bottomDialog !== bDlg || !bDlg.isShowing) {
                                return@runWhenWindowReady
                            }
                            bottomScrollView?.animate()
                                ?.scaleX(1f)
                                ?.scaleY(1f)
                                ?.setDuration(290L)
                                ?.setInterpolator(enterInterpolator)
                                ?.start()
                            animateDialogWindow(
                                dialog = bDlg,
                                fromX = null,
                                toX = null,
                                fromY = startY,
                                toY = bottomCardY,
                                fromAlpha = 0f,
                                toAlpha = 1f,
                                durationMs = 290L,
                                interpolator = enterInterpolator
                            )
                        }
                    }
                } else {
                    lp.x = newBottomX
                    lp.y = newBottomY
                    lp.alpha = 1f
                    bottomScrollView?.apply {
                        scaleX = 1f
                        scaleY = 1f
                    }
                    dialogAnimators.remove(bDlg)?.cancel()
                    runCatching {
                        windowManager?.updateViewLayout(win.decorView, lp)
                        win.decorView.invalidateOutline()
                        win.findViewById<View>(android.R.id.content)?.invalidateOutline()
                    }.onFailure {
                        win.setLayout(newW, newH)
                    }
                }
            }
        } else {
            val newTopY = computeTopY(topCardH, includeBottom = false, bottomH = 0)
            animateTopDialogY(newTopY, animate)
            hideBottomDialog(animate)
        }
    }

    private fun hideBottomDialog(animate: Boolean) {
        if (!bottomVisible) return
        bottomVisible = false
        bottomTextView?.text = ""

        val bDlg = bottomDialog ?: return
        if (!bDlg.isShowing) return
        if (animate) {
            val curY = bDlg.window?.attributes?.y ?: bottomCardY
            val curA = bDlg.window?.attributes?.alpha ?: 1f
            animateDialogWindow(
                dialog = bDlg,
                fromX = null,
                toX = null,
                fromY = curY,
                toY = curY + dp(14),
                fromAlpha = curA,
                toAlpha = 0f,
                durationMs = 210L,
                interpolator = exitInterpolator
            ) {
                if (!bottomVisible && !dismissed) {
                    runCatching { bDlg.dismiss() }
                }
            }
        } else {
            dialogAnimators.remove(bDlg)?.cancel()
            runCatching { bDlg.dismiss() }
        }
    }

    private fun animateTopDialogY(targetY: Int, animate: Boolean) {
        val prevY = currentTopY
        currentTopY = targetY
        val tDlg = topDialog ?: return
        val win = tDlg.window ?: return
        if (!tDlg.isShowing) return
        val curY = win.attributes.y
        val curA = win.attributes.alpha
        if (curY == targetY && prevY == targetY && curA >= 0.99f) return
        if (!animate) {
            val lp = win.attributes
            lp.y = targetY
            lp.alpha = 1f
            runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
            return
        }
        animateDialogWindow(
            dialog = tDlg,
            fromX = null,
            toX = null,
            fromY = curY,
            toY = targetY,
            fromAlpha = curA,
            toAlpha = 1f,
            durationMs = 260L,
            interpolator = enterInterpolator
        )
    }

    private inner class PreviewScrollView(context: Context) : ScrollView(context) {
        private var downRawX = 0f
        private var downRawY = 0f
        private var dragging = false
        private var scrollingPreview = false
        private val dragSlopPx = dp(8).toFloat()

        @SuppressLint("ClickableViewAccessibility")
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (dismissed) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val selected = currentSelectedText
                    if (selected.isBlank()) return false
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dragging = false
                    scrollingPreview = false
                    super.dispatchTouchEvent(event)
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val selected = currentSelectedText
                    if (selected.isBlank() && !dragging) return false
                    if (!dragging && !scrollingPreview) {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        if (hypot(dx, dy) > dragSlopPx) {
                            val canScrollV = canScrollVertically(1) || canScrollVertically(-1)
                            if (canScrollV && abs(dy) > abs(dx) * 1.25f) {
                                scrollingPreview = true
                            } else {
                                dragging = true
                                val cancel = MotionEvent.obtain(event).apply {
                                    action = MotionEvent.ACTION_CANCEL
                                }
                                super.dispatchTouchEvent(cancel)
                                cancel.recycle()
                                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                showTempDragCard(selected, event.rawX, event.rawY)
                                animatePanelsAlpha(0.32f, 110L)
                            }
                        }
                    }
                    if (dragging) {
                        moveTempDragCard(event.rawX, event.rawY)
                        onDragHover(event.rawX, event.rawY)
                        return true
                    }
                    return super.dispatchTouchEvent(event)
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        dragging = false
                        scrollingPreview = false
                        val selected = currentSelectedText
                        val isUp = event.actionMasked == MotionEvent.ACTION_UP
                        when (onDragFinish(isUp, selected)) {
                            DropOutcome.LAUNCHED_AND_DISMISSED -> {
                                dismissTempDragCardImmediate()
                            }

                            DropOutcome.RETOKENIZE_IN_PLACE -> {
                                dismissTempDragCardImmediate()
                                post { reTokenize(selected) }
                            }

                            DropOutcome.RELEASED_OFF_TARGET -> {
                                fadeOutTempDragCard()
                                animatePanelsAlpha(1f, 130L)
                            }
                        }
                        return true
                    }
                    scrollingPreview = false
                    return super.dispatchTouchEvent(event)
                }
            }
            return super.dispatchTouchEvent(event)
        }
    }

    private fun applyChipStyle(chip: TextView, token: BigBangToken, selected: Boolean) {
        val bgColor: Int
        val strokeColor: Int
        val strokeWidth: Int
        val textColor: Int

        if (token.kind == TokenKind.URL) {
            if (selected) {
                bgColor = Color.parseColor(if (isDark) "#D938BDF8" else "#E62563EB")
                strokeColor = Color.parseColor(if (isDark) "#FFE0F2FE" else "#FF93C5FD")
                strokeWidth = (1.5f * appContext.resources.displayMetrics.density).roundToInt().coerceAtLeast(2)
                textColor = Color.parseColor(if (isDark) "#FF082038" else "#FFFFFFFF")
            } else {
                bgColor = Color.parseColor(if (isDark) "#2938BDF8" else "#222563EB")
                strokeColor = Color.parseColor(if (isDark) "#6638BDF8" else "#592563EB")
                strokeWidth = dp(1).coerceAtLeast(1)
                textColor = Color.parseColor(if (isDark) "#FF7DD3FC" else "#FF1D4ED8")
            }
        } else if (selected) {
            bgColor = Color.parseColor(if (isDark) "#E6FFFFFF" else "#FFFFFFFF")
            strokeColor = Color.parseColor(if (isDark) "#FFFFFFFF" else "#D93B82F6")
            strokeWidth = (1.5f * appContext.resources.displayMetrics.density).roundToInt().coerceAtLeast(2)
            textColor = Color.parseColor(if (isDark) "#FF11141B" else "#FF0F172A")
        } else {
            bgColor = Color.parseColor(if (isDark) "#22FFFFFF" else "#1C000000")
            strokeColor = Color.parseColor(if (isDark) "#1AFFFFFF" else "#14000000")
            strokeWidth = 1
            textColor = Color.parseColor(if (isDark) "#E6FFFFFF" else "#EB14171F")
        }

        chip.typeface = if (selected) {
            Typeface.create("sans-serif-medium", Typeface.NORMAL)
        } else {
            Typeface.DEFAULT
        }
        chip.elevation = if (selected) dp(2).toFloat() else 0f
        chip.setTextColor(textColor)
        chip.background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = dp(999).toFloat()
            if (strokeWidth > 0) {
                setStroke(strokeWidth, strokeColor)
            }
        }
    }

    private fun showTempDragCard(text: String, rawX: Float, rawY: Float) {
        dismissTempDragCardImmediate()
        val dlg = createPanelDialog(touchable = false, noLimits = true)
        val card = FrameLayout(appContext).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val tv = TextView(appContext).apply {
            this.text = text.trim()
            setTextColor(Color.parseColor(if (isDark) "#F5FFFFFF" else "#EB161920"))
            setShadowLayer(
                dp(2).toFloat(),
                0f,
                0f,
                Color.parseColor(if (isDark) "#66000000" else "#80FFFFFF")
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(176)
            setPadding(dp(15), dp(11), dp(15), dp(11))
        }
        card.addView(tv)
        card.measure(
            View.MeasureSpec.makeMeasureSpec(dp(176), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val w = card.measuredWidth.coerceAtLeast(dp(84))
        val h = card.measuredHeight.coerceAtLeast(dp(44))

        dlg.setContentView(
            card,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        dlg.window?.let { win ->
            HyperMaterialHelper.applyWindowGlassBlur(appContext, win, dp(18).toFloat(), isDark)
            win.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            win.attributes = win.attributes.apply {
                width = WindowManager.LayoutParams.WRAP_CONTENT
                height = WindowManager.LayoutParams.WRAP_CONTENT
                gravity = Gravity.TOP or Gravity.START
                x = (rawX - w / 2f).roundToInt()
                y = (rawY - h / 2f).roundToInt()
                alpha = 0.96f
            }
        }
        tempDragRoot = card
        tempDragDialog = dlg
        dlg.show()
    }

    private fun moveTempDragCard(rawX: Float, rawY: Float) {
        val dlg = tempDragDialog ?: return
        val win = dlg.window ?: return
        val root = tempDragRoot
        val w = (root?.width?.takeIf { it > 0 } ?: root?.measuredWidth ?: dp(108)).coerceAtLeast(dp(84))
        val h = (root?.height?.takeIf { it > 0 } ?: root?.measuredHeight ?: dp(48)).coerceAtLeast(dp(44))
        val lp = win.attributes
        val nextX = (rawX - w / 2f).roundToInt()
        val nextY = (rawY - h / 2f).roundToInt()
        if (lp.x == nextX && lp.y == nextY) return
        lp.x = nextX
        lp.y = nextY
        runCatching {
            windowManager?.updateViewLayout(win.decorView, lp)
        }.onFailure {
            win.attributes = lp
        }
    }

    private fun fadeOutTempDragCard() {
        val dlg = tempDragDialog ?: return
        val curAlpha = dlg.window?.attributes?.alpha ?: 0.96f
        animateDialogWindow(dlg, null, null, null, null, curAlpha, 0f, 125L, AccelerateInterpolator()) {
            if (tempDragDialog === dlg) {
                dismissTempDragCardImmediate()
            } else {
                runCatching { dlg.dismiss() }
            }
        }
    }

    private fun dismissTempDragCardImmediate() {
        tempDragDialog?.let { dlg ->
            dialogAnimators.remove(dlg)?.cancel()
            runCatching { dlg.dismiss() }
        }
        tempDragDialog = null
        tempDragRoot = null
    }

    private fun animatePanelsAlpha(targetAlpha: Float, durationMs: Long) {
        topDialog?.let { dlg ->
            if (dlg.isShowing) {
                val cur = dlg.window?.attributes?.alpha ?: 1f
                animateDialogWindow(dlg, null, null, null, null, cur, targetAlpha, durationMs, DecelerateInterpolator())
            }
        }
        bottomDialog?.let { dlg ->
            if (dlg.isShowing && bottomVisible) {
                val cur = dlg.window?.attributes?.alpha ?: 1f
                animateDialogWindow(dlg, null, null, null, null, cur, targetAlpha, durationMs, DecelerateInterpolator())
            }
        }
    }

    private fun createPanelDialog(
        touchable: Boolean = true,
        noLimits: Boolean = false
    ): Dialog {
        return Dialog(appContext, android.R.style.Theme_Translucent_NoTitleBar).apply {
            setCancelable(false)
            window?.let { win ->
                win.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
                var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                if (!touchable) {
                    flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                }
                if (noLimits) {
                    flags = flags or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                }
                win.addFlags(flags)
                win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            }
        }
    }

    private fun runWhenWindowReady(dialog: Dialog, action: () -> Unit) {
        val decor = dialog.window?.decorView ?: return
        if (decor.isAttachedToWindow) {
            decor.post { action() }
            return
        }
        decor.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
                v.post { action() }
            }

            override fun onViewDetachedFromWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
            }
        })
    }

    private fun animateDialogWindow(
        dialog: Dialog,
        fromX: Int?,
        toX: Int?,
        fromY: Int?,
        toY: Int?,
        fromAlpha: Float,
        toAlpha: Float,
        durationMs: Long,
        interpolator: android.animation.TimeInterpolator,
        onEnd: (() -> Unit)? = null
    ) {
        dialogAnimators.remove(dialog)?.cancel()
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            this.interpolator = interpolator
            var cancelled = false
            addUpdateListener { anim ->
                val win = dialog.window ?: return@addUpdateListener
                if (!dialog.isShowing || !win.decorView.isAttachedToWindow) return@addUpdateListener
                val f = anim.animatedFraction
                val lp = win.attributes
                if (fromX != null && toX != null) {
                    lp.x = (fromX + (toX - fromX) * f).roundToInt()
                }
                if (fromY != null && toY != null) {
                    lp.y = (fromY + (toY - fromY) * f).roundToInt()
                }
                lp.alpha = fromAlpha + (toAlpha - fromAlpha) * f
                runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                    if (dialogAnimators[dialog] === animation) {
                        dialogAnimators.remove(dialog)
                    }
                }

                override fun onAnimationEnd(animation: Animator) {
                    runningAnimators.remove(animation)
                    if (dialogAnimators[dialog] === animation) {
                        dialogAnimators.remove(dialog)
                    }
                    if (!cancelled) {
                        onEnd?.invoke()
                    }
                }
            })
        }
        dialogAnimators[dialog] = animator
        runningAnimators.add(animator)
        animator.start()
    }

    private fun applySweepRange(
        anchorIndex: Int,
        currentIndex: Int,
        targetSelect: Boolean,
        baselineSelected: Set<Int>
    ): Boolean {
        if (tokens.isEmpty() || anchorIndex !in tokens.indices || currentIndex !in tokens.indices) {
            return false
        }
        val lo = minOf(anchorIndex, currentIndex)
        val hi = maxOf(anchorIndex, currentIndex)
        val nextSelected = linkedSetOf<Int>()
        for (idx in tokens.indices) {
            val shouldSelect = if (idx in lo..hi) targetSelect else idx in baselineSelected
            if (shouldSelect) {
                nextSelected.add(idx)
            }
        }
        if (nextSelected == selectedIndices) return false

        val prevSelected = selectedIndices.toSet()
        selectedIndices.clear()
        selectedIndices.addAll(nextSelected)

        for (idx in tokens.indices) {
            val nowSelected = idx in nextSelected
            if (nowSelected != (idx in prevSelected)) {
                val token = tokens.getOrNull(idx)
                val chip = chipViews[idx]
                if (token != null && chip != null) {
                    applyChipStyle(chip, token, nowSelected)
                }
            }
        }

        val joined = currentSelectedText
        syncCardLayout(joined, animate = true)
        onSelectionChanged(joined, baseText)
        return true
    }

    private inner class WrapChipLayout(context: Context) : ViewGroup(context) {
        private val horizontalSpacing = dp(6)
        private val verticalSpacing = dp(7)
        private val maxJustifyChipBoost = dp(10)
        private val maxJustifyGapBoost = dp(6)
        private val hitSlop = dp(5)
        private val sweepSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat().coerceAtLeast(dp(8).toFloat())

        private var gestureMode = GestureMode.NONE
        private var downX = 0f
        private var downY = 0f
        private var downChipIndex = -1
        private var sweepTargetSelect = true
        private var preSweepSelected: Set<Int> = emptySet()
        private var lastSweptChipIndex = -1

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxWidth = MeasureSpec.getSize(widthMeasureSpec)
            val availWidth = (maxWidth - paddingLeft - paddingRight).coerceAtLeast(1)

            var lineWidth = 0
            var lineHeight = 0
            var totalHeight = 0

            val childWidthSpec = MeasureSpec.makeMeasureSpec(availWidth, MeasureSpec.AT_MOST)
            val childHeightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == View.GONE) continue
                child.measure(childWidthSpec, childHeightSpec)
                val cw = child.measuredWidth
                val ch = child.measuredHeight

                if (lineWidth > 0 && lineWidth + horizontalSpacing + cw > availWidth) {
                    totalHeight += lineHeight + verticalSpacing
                    lineWidth = cw
                    lineHeight = ch
                } else {
                    if (lineWidth > 0) lineWidth += horizontalSpacing
                    lineWidth += cw
                    lineHeight = maxOf(lineHeight, ch)
                }
            }
            totalHeight += lineHeight
            setMeasuredDimension(maxWidth, totalHeight + paddingTop + paddingBottom)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val availWidth = (r - l - paddingLeft - paddingRight).coerceAtLeast(1)
            val rows = mutableListOf<MutableList<View>>()
            var currentRow = mutableListOf<View>()
            var rowWidth = 0

            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == View.GONE) continue
                val cw = child.measuredWidth
                if (currentRow.isNotEmpty() && rowWidth + horizontalSpacing + cw > availWidth) {
                    rows += currentRow
                    currentRow = mutableListOf(child)
                    rowWidth = cw
                } else {
                    if (currentRow.isNotEmpty()) rowWidth += horizontalSpacing
                    currentRow += child
                    rowWidth += cw
                }
            }
            if (currentRow.isNotEmpty()) {
                rows += currentRow
            }

            var y = paddingTop
            rows.forEachIndexed { rowIndex, row ->
                val isWrappedRow = rowIndex < rows.lastIndex
                var naturalWidth = 0
                var rowHeight = 0
                row.forEachIndexed { idx, child ->
                    naturalWidth += child.measuredWidth
                    if (idx > 0) naturalWidth += horizontalSpacing
                    rowHeight = maxOf(rowHeight, child.measuredHeight)
                }

                val extraSpace = if (isWrappedRow && row.size >= 2) {
                    (availWidth - naturalWidth).coerceAtLeast(0)
                } else {
                    0
                }
                val gapCount = (row.size - 1).coerceAtLeast(1)
                val totalGapBoost = if (extraSpace > 0) {
                    minOf((extraSpace * 0.35f).roundToInt(), gapCount * maxJustifyGapBoost)
                } else {
                    0
                }
                val totalChipBoost = if (extraSpace > totalGapBoost) {
                    minOf(extraSpace - totalGapBoost, row.size * maxJustifyChipBoost)
                } else {
                    0
                }

                var x = paddingLeft
                row.forEachIndexed { idx, child ->
                    val chipBoost = if (totalChipBoost > 0) {
                        val base = totalChipBoost / row.size
                        val rem = totalChipBoost % row.size
                        base + if (idx < rem) 1 else 0
                    } else {
                        0
                    }
                    val targetW = child.measuredWidth + chipBoost
                    val targetH = child.measuredHeight
                    if (chipBoost > 0) {
                        child.measure(
                            MeasureSpec.makeMeasureSpec(targetW, MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(targetH, MeasureSpec.EXACTLY)
                        )
                    }
                    val childTop = y + (rowHeight - targetH) / 2
                    child.layout(x, childTop, x + targetW, childTop + targetH)

                    val gapBoost = if (totalGapBoost > 0 && idx < row.lastIndex) {
                        val base = totalGapBoost / gapCount
                        val rem = totalGapBoost % gapCount
                        base + if (idx < rem) 1 else 0
                    } else {
                        0
                    }
                    x += targetW + horizontalSpacing + gapBoost
                }
                y += rowHeight + verticalSpacing
            }
        }

        private fun hitTestChipIndex(x: Float, y: Float): Int {
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility != View.VISIBLE) continue
                if (x >= child.left - hitSlop && x <= child.right + hitSlop &&
                    y >= child.top - hitSlop && y <= child.bottom + hitSlop
                ) {
                    return (child.tag as? Int) ?: -1
                }
            }
            return -1
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val hit = hitTestChipIndex(event.x, event.y)
                    if (hit < 0) return false
                    downX = event.x
                    downY = event.y
                    downChipIndex = hit
                    sweepTargetSelect = hit !in selectedIndices
                    preSweepSelected = selectedIndices.toSet()
                    gestureMode = GestureMode.PENDING
                    lastSweptChipIndex = -1
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = abs(event.x - downX)
                    val dy = abs(event.y - downY)
                    when (gestureMode) {
                        GestureMode.PENDING -> {
                            if (dx > sweepSlop && dx >= dy * 0.85f) {
                                gestureMode = GestureMode.SWEEP
                                parent?.requestDisallowInterceptTouchEvent(true)
                                val cur = hitTestChipIndex(event.x, event.y).takeIf { it >= 0 } ?: downChipIndex
                                lastSweptChipIndex = cur
                                if (applySweepRange(downChipIndex, cur, sweepTargetSelect, preSweepSelected)) {
                                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                }
                            } else if (dy > sweepSlop && dy > dx * 1.15f) {
                                gestureMode = GestureMode.SCROLL
                                parent?.requestDisallowInterceptTouchEvent(false)
                                return false
                            }
                        }

                        GestureMode.SWEEP -> {
                            val hit = hitTestChipIndex(event.x, event.y)
                            if (hit >= 0 && hit != lastSweptChipIndex) {
                                lastSweptChipIndex = hit
                                if (applySweepRange(downChipIndex, hit, sweepTargetSelect, preSweepSelected)) {
                                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                }
                            }
                        }

                        else -> return false
                    }
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    if (gestureMode == GestureMode.PENDING && downChipIndex >= 0) {
                        if (setChipSelected(downChipIndex, sweepTargetSelect)) {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                    }
                    resetGesture()
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    resetGesture()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun resetGesture() {
            gestureMode = GestureMode.NONE
            downChipIndex = -1
            preSweepSelected = emptySet()
            lastSweptChipIndex = -1
            parent?.requestDisallowInterceptTouchEvent(false)
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            appContext.resources.displayMetrics
        ).toInt()
}
