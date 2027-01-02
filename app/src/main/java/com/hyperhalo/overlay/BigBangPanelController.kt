package com.hyperhalo.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.hyperhalo.core.BackdropContrastResolver
import com.hyperhalo.core.BigBangMode
import com.hyperhalo.core.BigBangToken
import com.hyperhalo.core.BigBangTokenizer
import com.hyperhalo.core.CardTopHint
import com.hyperhalo.core.CardTopHintResolver
import com.hyperhalo.core.DiagnosticLogger
import com.hyperhalo.core.HyperFreeformLauncher
import com.hyperhalo.core.HyperMaterialHelper
import com.hyperhalo.core.LiveBackdropLumaClient
import com.hyperhalo.core.PortalPrefs
import com.hyperhalo.core.PortalSide
import com.hyperhalo.core.SystemToastHelper
import com.hyperhalo.core.TokenKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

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
    private val anchorCharOffset: Int = -1,
    private val anchorParagraphRatio: Float = -1f,
    private val syncHintProvider: ((String) -> CardTopHint?)? = null,
    private val asyncTranslationProvider: (suspend (String) -> CardTopHint?)? = null,
    private val coroutineScope: CoroutineScope? = null,
    private val onSelectionChanged: (selectedText: String, baseText: String) -> Unit,
    private val onDragHover: (rawX: Float, rawY: Float) -> Unit,
    private val onDragFinish: (isUp: Boolean, selectedText: String) -> DropOutcome
) {

    enum class DropOutcome {
        LAUNCHED_AND_DISMISSED,
        RETOKENIZE_IN_PLACE,
        STASHING_ANIMATED,
        RELEASED_OFF_TARGET
    }

    private enum class GestureMode {
        NONE,
        PENDING,
        SWEEP,
        SCROLL
    }

    private var baseText: String = if (initialText.length > MAX_BIGBANG_CHARS) {
        initialText.substring(0, MAX_BIGBANG_CHARS)
    } else {
        initialText
    }
    private var mode: BigBangMode = BigBangMode.WORD
    private var tokens: List<BigBangToken> =
        BigBangTokenizer.tokenize(baseText, PortalPrefs.getUrlCleanRules())
    private var focusedParagraphIndex: Int =
        BigBangTokenizer.resolveAnchorParagraph(
            tokens = tokens,
            anchorCharOffset = anchorCharOffset,
            anchorParagraphRatio = anchorParagraphRatio,
            rawText = baseText
        )
    private var hasUserInteracted: Boolean = false
    private var topUseLightInk: Boolean = isDark
    private var previewScrollToEnd: Boolean = true
    private val selectedIndices = linkedSetOf<Int>()
    private val chipViews = mutableMapOf<Int, TextView>()

    private var topDialog: Dialog? = null
    private var bottomDialog: Dialog? = null
    private var tempDragDialog: Dialog? = null
    private var tempDragGeneration: Int = 0
    private var tempDragExiting: Boolean = false
    private var tempDragRoot: View? = null

    private var pendingTopGlassBlurRunnable: Runnable? = null
    private var pendingBottomGlassBlurRunnable: Runnable? = null
    private var topRootLayout: LinearLayout? = null
    private var modeHeaderView: LinearLayout? = null
    private var modeSegmentedTrack: FrameLayout? = null
    private var modeHeaderDivider: View? = null
    private var modeIndicatorPill: ModeIndicatorPillView? = null
    private val modeIndicatorRect = RectF()
    private var modeIndicatorInitialized: Boolean = false
    private var modeIndicatorAnimator: ValueAnimator? = null
    private var modeWordTab: TextView? = null
    private var modeSentenceTab: TextView? = null
    private var headerSelectToggleBtn: TextView? = null
    private var headerCopyBtn: TextView? = null
    private var headerCopyResetRunnable: Runnable? = null
    private var modeHeaderHeightPx: Int = 0
    private var topScrollView: ScrollView? = null
    private var chipLayout: WrapChipLayout? = null
    private var bottomContainerView: LinearLayout? = null
    private var bottomScrollView: PreviewScrollView? = null
    private var bottomTextView: TextView? = null
    private var bottomHintDivider: View? = null
    private var bottomHintView: TextView? = null
    private var activeBottomHint: CardTopHint? = null
    private var bottomHintJob: Job? = null
    private var bottomHintGeneration: Int = 0

    private var screenW = 0
    private var screenH = 0
    private var dockRefH = 0
    private var dockCenterY = 0
    private var cardMaxW = 0
    private var baseTopCardX = 0
    private var topCardW = 0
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
    private var pendingTempDragRawX = 0f
    private var pendingTempDragRawY = 0f
    private var hasPendingTempDragFrame = false
    private var tempDragFrameScheduled = false
    private val tempDragFrameCallback = Choreographer.FrameCallback {
        tempDragFrameScheduled = false
        if (!hasPendingTempDragFrame || dismissed) {
            hasPendingTempDragFrame = false
            return@FrameCallback
        }
        val rawX = pendingTempDragRawX
        val rawY = pendingTempDragRawY
        hasPendingTempDragFrame = false
        moveTempDragCard(rawX, rawY)
        onDragHover(rawX, rawY)
    }

    private fun scheduleTempDragFrame(rawX: Float, rawY: Float) {
        pendingTempDragRawX = rawX
        pendingTempDragRawY = rawY
        hasPendingTempDragFrame = true
        if (!tempDragFrameScheduled) {
            tempDragFrameScheduled = true
            Choreographer.getInstance().postFrameCallback(tempDragFrameCallback)
        }
    }

    private fun cancelPendingTempDragFrame() {
        if (tempDragFrameScheduled) {
            Choreographer.getInstance().removeFrameCallback(tempDragFrameCallback)
        }
        tempDragFrameScheduled = false
        hasPendingTempDragFrame = false
    }
    private var tempDragTextView: TextView? = null
    private var tempDragTextUseLight: Boolean? = null
    private var tempDragTextShadowColor: Int = BackdropContrastResolver.DARK_TEXT_SHADOW
    private var tempDragTextColorAnim: ValueAnimator? = null
    private var tempDragHoveringDock: Boolean = false
    private var lastTempDragX: Int = Int.MIN_VALUE
    private var currentTempDragTiltDeg: Float = 0f
    private val tempDragTiltSettleRunnable = Runnable { settleTempDragTilt() }
    private val argbEvaluator = android.animation.ArgbEvaluator()
    private val chipColorAnimators = HashMap<TextView, ValueAnimator>()
    private val chipBgStyleAnimators = HashMap<TextView, ValueAnimator>()
    private val chipCurrentBgColors = HashMap<TextView, Int>()
    private val chipCurrentStrokeColors = HashMap<TextView, Int>()
    private var focusGlowAnimator: ValueAnimator? = null
    private var pendingFocusGlowRunnable: Runnable? = null
    private var pendingFocusScrollRunnable: Runnable? = null
    private val focusGlowTargets = mutableListOf<BigBangToken>()
    private val modeTabColorAnimators = HashMap<TextView, ValueAnimator>()
    private var lastModeTrackWidth: Int = -1
    private var dismissed = false

    private val enterInterpolator = OverlayDesignTokens.effectsEnterInterpolator()
    private val exitInterpolator = OverlayDesignTokens.effectsExitInterpolator()
    private val spatialStandardSpring = OverlayDesignTokens.spatialStandardSpring()

    val currentSelectedText: String
        get() = BigBangTokenizer.joinSelectedTokens(tokens, selectedIndices)

    val currentBaseText: String
        get() = baseText

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (dismissed || tokens.isEmpty()) return

        val metrics = OverlayDesignTokens.getSafeScreenMetrics(windowManager, appContext.resources)
        screenW = metrics.width
        screenH = metrics.height

        dockRefH = maxOf(dockCard.height, (screenH * 0.48f).toInt())
        val dockLoc = IntArray(2)
        dockCard.getLocationOnScreen(dockLoc)
        dockCenterY = if (dockCard.height > 0 && dockLoc[1] >= 0) {
            dockLoc[1] + dockCard.height / 2
        } else {
            screenH / 2
        }

        val bounds = computeHorizontalBounds(
            activeSide = activeSide,
            screenW = screenW,
            dockLeftOnScreen = dockLoc[0],
            dockWidth = dockCard.width,
            restingDockMarginPx = dp(11),
            fallbackDockWidthPx = dp(66),
            dockGapPx = dp(10),
            outerMarginPx = dp(14),
            minCardWidthPx = dp(180)
        )
        baseTopCardX = bounds.first
        cardMaxW = bounds.second

        // --- Top Card Dialog (mode segmented header + wrap_content chips/sentences up to ~65% of sidebar height) ---
        val tDialog = createPanelDialog(windowTitle = "HyperHaloBigBangTop")
        modeHeaderHeightPx = dp(38)
        val headerRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        modeHeaderView = headerRow
        val initPalette = resolveModeHeaderPalette(topUseLightInk)
        val strokePx = (0.75f * appContext.resources.displayMetrics.density).coerceAtLeast(1f)
        val strokePxInt = strokePx.roundToInt().coerceAtLeast(1)
        val segmentedGroup = FrameLayout(appContext).apply {
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = GradientDrawable().apply {
                setColor(initPalette.trackBg)
                setStroke(strokePxInt, initPalette.trackStroke)
                cornerRadius = dp(999).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        modeSegmentedTrack = segmentedGroup
        val indicatorPill = ModeIndicatorPillView(
            context = appContext,
            fillColor = initPalette.pillBg,
            strokeColor = initPalette.pillStroke,
            strokeWidthPx = strokePx
        ).apply {
            visibility = View.INVISIBLE
        }
        modeIndicatorPill = indicatorPill
        modeIndicatorInitialized = false
        val tabRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val wordTab = createModeTabView("按词") { switchMode(BigBangMode.WORD) }
        val sentenceTab = createModeTabView("按句") { switchMode(BigBangMode.SENTENCE) }
        modeWordTab = wordTab
        modeSentenceTab = sentenceTab
        tabRow.addView(wordTab)
        tabRow.addView(sentenceTab)
        segmentedGroup.addView(
            indicatorPill,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        segmentedGroup.addView(tabRow)
        headerRow.addView(segmentedGroup)

        val headerSpacer = View(appContext).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        headerRow.addView(headerSpacer)

        val copyBtn = createHeaderActionPill("复制") { v ->
            val selected = currentSelectedText
            if (selected.isBlank()) return@createHeaderActionPill
            OverlayDesignTokens.performHaptic(v, OverlayDesignTokens.HapticTier.CONFIRM, force = true)
            HyperFreeformLauncher.copyTextReliably(appContext, selected)
            SystemToastHelper.show(appContext, "已复制")
            headerCopyResetRunnable?.let { v.removeCallbacks(it) }
            v.text = "已复制"
            if (!OverlayDesignTokens.isReducedMotion()) {
                v.animate().cancel()
                v.scaleX = 1.08f
                v.scaleY = 1.08f
                v.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(OverlayDesignTokens.EMPHASIS_POP_MS)
                    .setInterpolator(OverlayDesignTokens.spatialEmphasisSpring())
                    .start()
            }
            val resetTask = Runnable {
                headerCopyResetRunnable = null
                if (!dismissed && headerCopyBtn === v) {
                    v.text = "复制"
                }
            }
            headerCopyResetRunnable = resetTask
            v.postDelayed(resetTask, 850L)
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(6)
            }
        }
        headerCopyBtn = copyBtn

        val selectToggleBtn = createHeaderActionPill("全选") { v ->
            OverlayDesignTokens.performHaptic(v, OverlayDesignTokens.HapticTier.TICK)
            toggleSelectAllOrClear()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(6)
            }
        }
        headerSelectToggleBtn = selectToggleBtn
        headerRow.addView(copyBtn)
        headerRow.addView(selectToggleBtn)

        updateModeHeaderStyle(animate = false)
        syncHeaderActionButtons(animate = false)
        segmentedGroup.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val w = right - left
            if (modeIndicatorAnimator == null && w > 0 && w != lastModeTrackWidth) {
                lastModeTrackWidth = w
                syncModeIndicatorPill(animate = false)
            }
        }

        val headerDivider = View(appContext).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
            setBackgroundColor(initPalette.divider)
        }
        modeHeaderDivider = headerDivider

        val wrapLayout = WrapChipLayout(appContext).apply {
            clipChildren = false
            clipToPadding = false
            setPadding(dp(10), dp(10), dp(10), dp(12))
        }
        chipLayout = wrapLayout

        val scroll = ScrollView(appContext).apply {
            clipChildren = true
            clipToPadding = true
            clipToOutline = true
            outlineProvider = ViewOutlineProvider.BOUNDS
            isVerticalScrollBarEnabled = false
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(24))
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            addView(
                wrapLayout,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        topScrollView = scroll

        val rootContainer = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = true
            clipToPadding = true
            addView(headerRow)
            addView(headerDivider)
            addView(scroll)
        }
        topRootLayout = rootContainer

        populateChips()
        val topMetrics = measureTopCardSize()
        topCardW = topMetrics.width
        topCardH = topMetrics.height
        topCardX = computeTopX(topCardW)
        currentTopY = computeTopY(topCardH, includeBottom = false, bottomH = 0)

        val startX = topCardX + if (activeSide == PortalSide.RIGHT) dp(24) else -dp(24)
        tDialog.setContentView(rootContainer, ViewGroup.LayoutParams(topCardW, topCardH))
        tDialog.window?.let { win ->
            runCatching {
                HyperMaterialHelper.applyWindowGlassBlur(
                    appContext,
                    win,
                    dp(OverlayDesignTokens.PANEL_RADIUS_DP).toFloat(),
                    isDark,
                    HyperMaterialHelper.GlassSurfaceStyle.READABLE_PANEL
                )
            }
            win.setLayout(topCardW, topCardH)
            win.attributes = win.attributes.apply {
                width = topCardW
                height = topCardH
                gravity = Gravity.TOP or Gravity.START
                x = startX
                y = currentTopY
                alpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
            }
        }
        topDialog = tDialog
        runCatching { tDialog.show() }.onFailure { err ->
            DiagnosticLogger.e("BigBangPanel", "Failed to show topDialog", err)
            dismissImmediate()
            return
        }

        HyperMaterialHelper.runWhenMaterialReady(tDialog) {
            if (dismissed || topDialog !== tDialog || !tDialog.isShowing) return@runWhenMaterialReady
            scrollToFocusedParagraph()
            if (OverlayDesignTokens.isReducedMotion()) {
                tDialog.window?.let { win ->
                    val scaleTarget = HyperMaterialHelper.resolveScaleTargetView(win)
                    scaleTarget.scaleX = 1f
                    scaleTarget.scaleY = 1f
                    val lp = win.attributes
                    lp.x = topCardX
                    lp.alpha = 1f
                    runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                }
                startTopCardLumaWatch(topCardX, currentTopY, topCardW, topCardH)
            } else {
                tDialog.window?.let { win ->
                    val scaleTarget = HyperMaterialHelper.resolveScaleTargetView(win)
                    if (win.decorView !== scaleTarget) {
                        win.decorView.scaleX = 1f
                        win.decorView.scaleY = 1f
                    }
                    scaleTarget.pivotX = if (activeSide == PortalSide.RIGHT) topCardW.toFloat() else 0f
                    scaleTarget.pivotY = topCardH * 0.5f
                    scaleTarget.scaleX = 0.91f
                    scaleTarget.scaleY = 0.91f
                    scaleTarget.animate().cancel()
                    scaleTarget.animate()
                        .setStartDelay(0L)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(OverlayDesignTokens.PANEL_ENTER_MS)
                        .setInterpolator(spatialStandardSpring)
                        .start()
                }
                animateDialogWindow(
                    dialog = tDialog,
                    fromX = startX,
                    toX = topCardX,
                    fromY = null,
                    toY = null,
                    fromAlpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA,
                    toAlpha = 1f,
                    durationMs = OverlayDesignTokens.PANEL_ENTER_MS,
                    interpolator = spatialStandardSpring
                ) {
                    if (!dismissed && topDialog === tDialog && tDialog.isShowing) {
                        startTopCardLumaWatch(topCardX, currentTopY, topCardW, topCardH)
                    }
                }
            }
        }
    }

    private fun createModeTabView(label: String, onClick: () -> Unit): TextView {
        return TextView(appContext).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(12), dp(4), dp(12), dp(4))
            background = null
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnTouchListener { v, event ->
                if (OverlayDesignTokens.isReducedMotion()) return@setOnTouchListener false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.animate().cancel()
                        v.animate()
                            .setStartDelay(0L)
                            .scaleX(0.93f)
                            .scaleY(0.93f)
                            .setDuration(OverlayDesignTokens.PRESS_DOWN_MS)
                            .setInterpolator(OverlayDesignTokens.effectsPressDownInterpolator())
                            .start()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.animate().cancel()
                        v.animate()
                            .setStartDelay(0L)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                            .setInterpolator(OverlayDesignTokens.spatialPressReleaseSpring())
                            .start()
                    }
                }
                false
            }
            setOnClickListener { v ->
                OverlayDesignTokens.performHaptic(v, OverlayDesignTokens.HapticTier.TICK)
                onClick()
            }
        }
    }

    private fun createHeaderActionPill(label: String, onClick: (TextView) -> Unit): TextView {
        return TextView(appContext).apply {
            text = label
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(9), dp(4), dp(9), dp(4))
            isSingleLine = true
            setOnTouchListener { v, event ->
                if (OverlayDesignTokens.isReducedMotion()) return@setOnTouchListener false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.animate().cancel()
                        v.animate()
                            .setStartDelay(0L)
                            .scaleX(0.92f)
                            .scaleY(0.92f)
                            .setDuration(OverlayDesignTokens.PRESS_DOWN_MS)
                            .setInterpolator(OverlayDesignTokens.effectsPressDownInterpolator())
                            .start()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.animate().cancel()
                        v.animate()
                            .setStartDelay(0L)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                            .setInterpolator(OverlayDesignTokens.spatialPressReleaseSpring())
                            .start()
                    }
                }
                false
            }
            setOnClickListener { onClick(this) }
        }
    }

    private fun toggleSelectAllOrClear() {
        if (dismissed || tokens.isEmpty()) return
        clearFocusHighlightIfNeeded()
        val prevSelected = selectedIndices.toSet()
        val selectAll = selectedIndices.isEmpty()
        selectedIndices.clear()
        if (selectAll) {
            for (token in tokens) {
                selectedIndices.add(token.index)
            }
        }
        for (token in tokens) {
            val nowSelected = token.index in selectedIndices
            if (nowSelected != (token.index in prevSelected)) {
                val chip = chipViews[token.index] ?: continue
                applyChipStyle(chip, token, nowSelected)
            }
        }
        previewScrollToEnd = false
        syncHeaderActionButtons(animate = true)
        relayoutTopCardIfNeeded()
        val joined = currentSelectedText
        syncCardLayout(joined, animate = true)
        onSelectionChanged(joined, baseText)
    }

    private fun syncHeaderActionButtons(animate: Boolean) {
        val hasSelection = selectedIndices.isNotEmpty()
        headerSelectToggleBtn?.let { btn ->
            val nextText = if (hasSelection) "清空" else "全选"
            if (btn.text?.toString() != nextText) {
                btn.text = nextText
                if (animate && !OverlayDesignTokens.isReducedMotion()) {
                    btn.animate().cancel()
                    btn.scaleX = 1.07f
                    btn.scaleY = 1.07f
                    btn.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                        .setInterpolator(OverlayDesignTokens.spatialPressReleaseSpring())
                        .start()
                }
            }
        }
        headerCopyBtn?.let { btn ->
            val shouldShow = hasSelection
            if (shouldShow && btn.visibility != View.VISIBLE) {
                headerCopyResetRunnable?.let { btn.removeCallbacks(it) }
                headerCopyResetRunnable = null
                btn.text = "复制"
                btn.visibility = View.VISIBLE
                btn.animate().cancel()
                if (animate && !OverlayDesignTokens.isReducedMotion()) {
                    btn.alpha = 0f
                    btn.scaleX = 0.88f
                    btn.scaleY = 0.88f
                    btn.animate()
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(OverlayDesignTokens.CAPSULE_ENTER_MS)
                        .setInterpolator(OverlayDesignTokens.spatialSnappySpring())
                        .start()
                } else {
                    btn.alpha = 1f
                    btn.scaleX = 1f
                    btn.scaleY = 1f
                }
            } else if (!shouldShow && btn.visibility == View.VISIBLE) {
                headerCopyResetRunnable?.let { btn.removeCallbacks(it) }
                headerCopyResetRunnable = null
                btn.animate().cancel()
                btn.visibility = View.GONE
                btn.alpha = 0f
                btn.text = "复制"
            }
        }
    }

    private fun styleHeaderActionButton(
        btn: TextView?,
        palette: ModeHeaderPalette,
        strokePxInt: Int,
        emphasized: Boolean
    ) {
        btn ?: return
        val bg = (btn.background as? GradientDrawable) ?: GradientDrawable().also {
            it.cornerRadius = dp(999).toFloat()
            btn.background = it
        }
        if (emphasized) {
            bg.setColor(palette.pillBg)
            bg.setStroke(strokePxInt, palette.pillStroke)
            btn.setTextColor(palette.selectedText)
        } else {
            bg.setColor(palette.trackBg)
            bg.setStroke(strokePxInt, palette.trackStroke)
            btn.setTextColor(palette.unselectedText)
        }
        btn.setShadowLayer(
            if (palette.textShadow != Color.TRANSPARENT) dp(1).toFloat() else 0f,
            0f,
            0f,
            palette.textShadow
        )
    }

    private fun updateModeHeaderStyle(animate: Boolean = true) {
        val palette = resolveModeHeaderPalette(topUseLightInk)
        val strokePx = (0.75f * appContext.resources.displayMetrics.density).coerceAtLeast(1f)
        val strokePxInt = strokePx.roundToInt().coerceAtLeast(1)
        (modeSegmentedTrack?.background as? GradientDrawable)?.let { bg ->
            bg.setColor(palette.trackBg)
            bg.setStroke(strokePxInt, palette.trackStroke)
        }
        modeIndicatorPill?.updateStyle(
            fillColor = palette.pillBg,
            strokeColor = palette.pillStroke,
            strokeWidthPx = strokePx
        )
        modeHeaderDivider?.setBackgroundColor(palette.divider)
        styleHeaderActionButton(headerCopyBtn, palette, strokePxInt, emphasized = true)
        styleHeaderActionButton(headerSelectToggleBtn, palette, strokePxInt, emphasized = false)
        val wordSelected = mode == BigBangMode.WORD
        applyModeTabStyle(modeWordTab, wordSelected, animate, palette)
        applyModeTabStyle(modeSentenceTab, !wordSelected, animate, palette)
        syncModeIndicatorPill(animate)
    }

    private fun startTopCardLumaWatch(x: Int, y: Int, w: Int, h: Int) {
        if (dismissed || w <= 0 || h <= 0) return
        LiveBackdropLumaClient.watch(
            context = appContext,
            watchId = LiveBackdropLumaClient.WATCH_BIGBANG_TOP,
            rect = Rect(x, y, x + w, y + h),
            stopWindowTitle = "HyperHaloBackdrop",
            minIntervalMs = 120L
        ) { luma ->
            if (dismissed) return@watch
            val surface = HyperMaterialHelper.resolveSurfaceContrastMetrics(
                appContext,
                isDark,
                HyperMaterialHelper.GlassSurfaceStyle.READABLE_PANEL
            )
            val useLight = BackdropContrastResolver.resolveSurfaceUseLightText(
                backdropLuma = luma,
                isDarkTheme = isDark,
                currentlyLightText = topUseLightInk,
                surface = surface
            )
            if (useLight == topUseLightInk) return@watch
            topUseLightInk = useLight
            updateModeHeaderStyle(animate = true)
            for (token in tokens) {
                if (token in focusGlowTargets) continue
                val chip = chipViews[token.index] ?: continue
                applyChipStyle(chip, token, token.index in selectedIndices)
            }
        }
    }

    private fun syncModeIndicatorPill(animate: Boolean) {
        val pill = modeIndicatorPill ?: return
        val targetTab = if (mode == BigBangMode.WORD) modeWordTab else modeSentenceTab
        targetTab ?: return
        val tw = targetTab.width
        val th = targetTab.height
        if (tw <= 0 || th <= 0) return
        val dstL = targetTab.left.toFloat()
        val dstT = targetTab.top.toFloat()
        val dstR = dstL + tw
        val dstB = dstT + th
        modeIndicatorAnimator?.cancel()
        modeIndicatorAnimator = null
        pill.visibility = View.VISIBLE
        if (!animate || !modeIndicatorInitialized || OverlayDesignTokens.isReducedMotion()) {
            modeIndicatorInitialized = true
            modeIndicatorRect.set(dstL, dstT, dstR, dstB)
            pill.setPillBounds(dstL, dstT, dstR, dstB)
            return
        }
        val startL = modeIndicatorRect.left
        val startT = modeIndicatorRect.top
        val startR = modeIndicatorRect.right
        val startB = modeIndicatorRect.bottom
        modeIndicatorAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = OverlayDesignTokens.REFLOW_MS
            interpolator = OverlayDesignTokens.spatialSnappySpring()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                val curL = startL + (dstL - startL) * f
                val curT = startT + (dstT - startT) * f
                val curR = startR + (dstR - startR) * f
                val curB = startB + (dstB - startB) * f
                modeIndicatorRect.set(curL, curT, curR, curB)
                pill.setPillBounds(curL, curT, curR, curB)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    if (modeIndicatorAnimator === animation) modeIndicatorAnimator = null
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (modeIndicatorAnimator === animation) modeIndicatorAnimator = null
                }
            })
            start()
        }
    }

    /**
     * Zero-relayout canvas-drawn pill inside [modeSegmentedTrack] — glides smoothly at 120Hz
     * with zero `layoutParams` mutation or measure/layout churn.
     */
    private class ModeIndicatorPillView(
        context: Context,
        fillColor: Int,
        strokeColor: Int,
        strokeWidthPx: Float
    ) : View(context) {
        private val rect = RectF()
        private val strokeRect = RectF()
        private var halfStroke = strokeWidthPx * 0.5f
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = fillColor
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
            color = strokeColor
        }

        init {
            setWillNotDraw(false)
            isClickable = false
            isFocusable = false
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(
                resolveSize(0, widthMeasureSpec),
                resolveSize(0, heightMeasureSpec)
            )
        }

        fun updateStyle(fillColor: Int, strokeColor: Int, strokeWidthPx: Float) {
            fillPaint.color = fillColor
            strokePaint.color = strokeColor
            strokePaint.strokeWidth = strokeWidthPx
            halfStroke = strokeWidthPx * 0.5f
            invalidate()
        }

        fun setPillBounds(left: Float, top: Float, right: Float, bottom: Float) {
            rect.set(left, top, right, bottom)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = rect.width()
            val h = rect.height()
            if (w <= 0.5f || h <= 0.5f) return
            val r = minOf(w, h) * 0.5f
            canvas.drawRoundRect(rect, r, r, fillPaint)
            if (Color.alpha(strokePaint.color) > 0 && w > strokePaint.strokeWidth && h > strokePaint.strokeWidth) {
                strokeRect.set(
                    rect.left + halfStroke,
                    rect.top + halfStroke,
                    rect.right - halfStroke,
                    rect.bottom - halfStroke
                )
                val sr = (r - halfStroke).coerceAtLeast(0f)
                canvas.drawRoundRect(strokeRect, sr, sr, strokePaint)
            }
        }
    }

    private fun applyModeTabStyle(
        tab: TextView?,
        selected: Boolean,
        animate: Boolean,
        palette: ModeHeaderPalette = resolveModeHeaderPalette(topUseLightInk)
    ) {
        tab ?: return
        tab.typeface = if (selected) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.DEFAULT
        val targetColor = if (selected) palette.selectedText else palette.unselectedText
        tab.setShadowLayer(if (palette.textShadow != Color.TRANSPARENT) dp(1).toFloat() else 0f, 0f, 0f, palette.textShadow)
        modeTabColorAnimators.remove(tab)?.cancel()
        if (animate && !OverlayDesignTokens.isReducedMotion() && tab.isAttachedToWindow && tab.currentTextColor != targetColor) {
            val tabRef = java.lang.ref.WeakReference(tab)
            val anim = ValueAnimator.ofArgb(tab.currentTextColor, targetColor).apply {
                duration = OverlayDesignTokens.CONTRAST_FADE_MS
                interpolator = OverlayDesignTokens.effectsHoverInterpolator()
                addUpdateListener { a -> tabRef.get()?.setTextColor(a.animatedValue as Int) }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        val t = tabRef.get()
                        if (t != null && modeTabColorAnimators[t] === animation) modeTabColorAnimators.remove(t)
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        val t = tabRef.get()
                        if (t != null && modeTabColorAnimators[t] === animation) modeTabColorAnimators.remove(t)
                    }
                })
                start()
            }
            modeTabColorAnimators[tab] = anim
        } else {
            tab.setTextColor(targetColor)
        }
    }

    private fun switchMode(newMode: BigBangMode) {
        if (dismissed || mode == newMode) return
        val cleanRules = PortalPrefs.getUrlCleanRules()
        val nextTokens = when (newMode) {
            BigBangMode.WORD -> BigBangTokenizer.tokenize(baseText, cleanRules)
            BigBangMode.SENTENCE -> BigBangTokenizer.tokenizeBySentence(baseText, cleanRules)
        }
        if (nextTokens.isEmpty()) return

        bottomScrollView?.cancelActiveDrag()
        dismissTempDragCardImmediate()
        chipLayout?.resetGesture()
        cancelFocusGlow(restoreStyle = false)
        hasUserInteracted = true
        val mappedSelection = BigBangTokenizer.mapSelectionAcrossModes(tokens, selectedIndices, nextTokens)
        mode = newMode
        tokens = nextTokens
        selectedIndices.clear()
        selectedIndices.addAll(mappedSelection)
        updateModeHeaderStyle()
        syncHeaderActionButtons(animate = true)
        populateChips()
        animateRetokenizedChips()
        topScrollView?.scrollTo(0, 0)
        relayoutTopCard(keepBottomVisible = selectedIndices.isNotEmpty())
        val joined = currentSelectedText
        syncCardLayout(joined, animate = true)
        onSelectionChanged(joined, baseText)
    }

    private fun relayoutTopCard(keepBottomVisible: Boolean) {
        val topMetrics = measureTopCardSize()
        val newTopW = topMetrics.width
        val newTopH = topMetrics.height
        val topSizeChanged = newTopW != topCardW || newTopH != topCardH
        topCardW = newTopW
        topCardH = newTopH
        topCardX = computeTopX(newTopW)
        val newTopY = computeTopY(
            topH = newTopH,
            includeBottom = keepBottomVisible && bottomVisible,
            bottomH = if (keepBottomVisible && bottomVisible) bottomCardH else 0
        )
        val prevTopY = currentTopY
        currentTopY = newTopY

        topRootLayout?.layoutParams?.let { rlp ->
            rlp.width = newTopW
            rlp.height = newTopH
            topRootLayout?.layoutParams = rlp
        }

        topDialog?.let { dlg ->
            dlg.window?.let { win ->
                dialogAnimators.remove(dlg)?.cancel()
                val scaleTarget = HyperMaterialHelper.resolveScaleTargetView(win)
                scaleTarget.animate().cancel()
                scaleTarget.scaleX = 1f
                scaleTarget.scaleY = 1f
                val lp = win.attributes
                val startY = lp.y
                val startAlpha = lp.alpha
                lp.x = topCardX
                lp.width = newTopW
                lp.height = newTopH
                runCatching {
                    windowManager?.updateViewLayout(win.decorView, lp)
                    win.decorView.invalidateOutline()
                    win.findViewById<View>(android.R.id.content)?.invalidateOutline()
                }.onFailure {
                    win.setLayout(newTopW, newTopH)
                }
                if (topSizeChanged) {
                    scheduleTopGlassBlurRefresh(dlg, win)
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
                        durationMs = OverlayDesignTokens.REFLOW_MS,
                        interpolator = spatialStandardSpring
                    ) {
                        if (!dismissed && topDialog === dlg && dlg.isShowing) {
                            startTopCardLumaWatch(topCardX, newTopY, newTopW, newTopH)
                        }
                    }
                } else {
                    startTopCardLumaWatch(topCardX, newTopY, newTopW, newTopH)
                }
            }
        }
    }

    private fun relayoutTopCardIfNeeded() {
        val next = measureTopCardSize()
        if (shouldRelayoutTopCard(topCardW, topCardH, next.width, next.height)) {
            relayoutTopCard(keepBottomVisible = selectedIndices.isNotEmpty())
        }
    }

    fun reTokenize(newText: String) {
        if (dismissed) return
        val safeText = if (newText.length > MAX_BIGBANG_CHARS) {
            newText.substring(0, MAX_BIGBANG_CHARS)
        } else {
            newText
        }
        val nextTokens = BigBangTokenizer.tokenize(safeText, PortalPrefs.getUrlCleanRules())
        if (nextTokens.isEmpty()) {
            animatePanelsAlpha(1f, OverlayDesignTokens.CONTRAST_FADE_MS)
            return
        }
        bottomHintGeneration++
        bottomHintJob?.cancel()
        bottomHintJob = null
        previewScrollToEnd = true
        baseText = safeText
        mode = BigBangMode.WORD
        tokens = nextTokens
        bottomScrollView?.cancelActiveDrag()
        dismissTempDragCardImmediate()
        chipLayout?.resetGesture()
        cancelFocusGlow(restoreStyle = false)
        focusedParagraphIndex = -1
        hasUserInteracted = false
        selectedIndices.clear()
        updateModeHeaderStyle()
        syncHeaderActionButtons(animate = false)
        populateChips()
        animateRetokenizedChips()
        topScrollView?.scrollTo(0, 0)
        relayoutTopCard(keepBottomVisible = false)
        hideBottomDialog(animate = true)
        onSelectionChanged("", baseText)
    }

    fun animateOut(durationMs: Long = OverlayDesignTokens.PANEL_EXIT_MS, onEnd: (() -> Unit)? = null) {
        if (dismissed) {
            onEnd?.invoke()
            return
        }
        dismissed = true
        LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_BIGBANG_TOP)
        bottomHintGeneration++
        bottomHintJob?.cancel()
        bottomHintJob = null
        chipLayout?.cancelSentenceAssist()
        cancelFocusGlow(restoreStyle = false)
        chipColorAnimators.values.toList().forEach { it.cancel() }
        chipColorAnimators.clear()
        chipBgStyleAnimators.values.toList().forEach { it.cancel() }
        chipBgStyleAnimators.clear()
        modeIndicatorAnimator?.cancel()
        modeIndicatorAnimator = null
        modeTabColorAnimators.values.toList().forEach { it.cancel() }
        modeTabColorAnimators.clear()
        chipViews.values.forEach { it.animate().cancel() }
        chipLayout?.animate()?.cancel()
        modeWordTab?.animate()?.cancel()
        modeSentenceTab?.animate()?.cancel()
        headerSelectToggleBtn?.animate()?.cancel()
        headerCopyBtn?.let { btn ->
            headerCopyResetRunnable?.let { btn.removeCallbacks(it) }
            btn.animate().cancel()
        }
        headerCopyResetRunnable = null
        bottomHintView?.animate()?.cancel()
        bottomScrollView?.cancelActiveDrag()
        topRootLayout?.animate()?.cancel()
        bottomContainerView?.animate()?.cancel()
        dismissTempDragCardImmediate()
        cancelPendingGlassBlurRefreshes()
        val tDlg = topDialog?.takeIf { it.isShowing }
        val bDlg = bottomDialog?.takeIf { it.isShowing }
        val shift = if (activeSide == PortalSide.RIGHT) dp(14) else -dp(14)

        val primaryOut = bDlg ?: tDlg
        if (tDlg != null) {
            val win = tDlg.window
            if (win != null) {
                val st = HyperMaterialHelper.resolveScaleTargetView(win)
                st.resetPivot()
                st.animate().cancel()
                st.animate()
                    .setStartDelay(0L)
                    .scaleX(0.94f)
                    .scaleY(0.94f)
                    .setDuration(durationMs)
                    .setInterpolator(exitInterpolator)
                    .start()
            }
            val curX = win?.attributes?.x ?: topCardX
            val curA = win?.attributes?.alpha ?: 1f
            animateDialogWindow(
                dialog = tDlg,
                fromX = curX,
                toX = curX + shift,
                fromY = null,
                toY = null,
                fromAlpha = curA,
                toAlpha = 0f,
                durationMs = durationMs,
                interpolator = exitInterpolator
            ) {
                if (primaryOut === tDlg) {
                    dismissImmediate()
                    onEnd?.invoke()
                }
            }
        }
        if (bDlg != null) {
            val win = bDlg.window
            if (win != null) {
                val st = HyperMaterialHelper.resolveScaleTargetView(win)
                st.resetPivot()
                st.animate().cancel()
                st.animate()
                    .setStartDelay(0L)
                    .scaleX(0.94f)
                    .scaleY(0.94f)
                    .setDuration(durationMs)
                    .setInterpolator(exitInterpolator)
                    .start()
            }
            val curX = win?.attributes?.x ?: bottomCardX
            val curA = win?.attributes?.alpha ?: 1f
            animateDialogWindow(
                dialog = bDlg,
                fromX = curX,
                toX = curX + shift,
                fromY = null,
                toY = null,
                fromAlpha = curA,
                toAlpha = 0f,
                durationMs = durationMs,
                interpolator = exitInterpolator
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
        LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_BIGBANG_TOP)
        bottomVisible = false
        bottomHintGeneration++
        bottomHintJob?.cancel()
        bottomHintJob = null
        chipLayout?.cancelSentenceAssist()
        cancelPendingTempDragFrame()
        cancelFocusGlow(restoreStyle = false)
        chipColorAnimators.values.toList().forEach { it.cancel() }
        chipColorAnimators.clear()
        chipBgStyleAnimators.values.toList().forEach { it.cancel() }
        chipBgStyleAnimators.clear()
        chipCurrentBgColors.clear()
        chipCurrentStrokeColors.clear()
        modeIndicatorAnimator?.cancel()
        modeIndicatorAnimator = null
        modeTabColorAnimators.values.toList().forEach { it.cancel() }
        modeTabColorAnimators.clear()
        chipViews.values.forEach { it.animate().cancel() }
        chipLayout?.animate()?.cancel()
        modeWordTab?.animate()?.cancel()
        modeSentenceTab?.animate()?.cancel()
        headerSelectToggleBtn?.animate()?.cancel()
        headerCopyBtn?.let { btn ->
            headerCopyResetRunnable?.let { btn.removeCallbacks(it) }
            btn.animate().cancel()
        }
        headerCopyResetRunnable = null
        bottomHintView?.animate()?.cancel()
        bottomScrollView?.cancelActiveDrag()
        topDialog?.window?.let { HyperMaterialHelper.resolveScaleTargetView(it).animate().cancel() }
        bottomDialog?.window?.let { HyperMaterialHelper.resolveScaleTargetView(it).animate().cancel() }
        dialogAnimators.values.toList().forEach { it.cancel() }
        dialogAnimators.clear()
        runningAnimators.toList().forEach { it.cancel() }
        runningAnimators.clear()
        dismissTempDragCardImmediate()
        cancelPendingGlassBlurRefreshes()
        topDialog?.let { runCatching { it.dismiss() } }
        bottomDialog?.let { runCatching { it.dismiss() } }
        topDialog = null
        bottomDialog = null
        topRootLayout = null
        modeHeaderView = null
        modeSegmentedTrack = null
        modeHeaderDivider = null
        modeIndicatorPill = null
        modeWordTab = null
        modeSentenceTab = null
        headerSelectToggleBtn = null
        headerCopyBtn = null
        headerCopyResetRunnable = null
        modeIndicatorInitialized = false
        topScrollView = null
        chipLayout = null
        bottomContainerView = null
        bottomScrollView = null
        bottomTextView = null
        bottomHintDivider = null
        bottomHintView = null
        activeBottomHint = null
        chipViews.clear()
    }

    private fun populateChips() {
        val container = chipLayout ?: return
        chipColorAnimators.values.toList().forEach { it.cancel() }
        chipColorAnimators.clear()
        chipBgStyleAnimators.values.toList().forEach { it.cancel() }
        chipBgStyleAnimators.clear()
        chipCurrentBgColors.clear()
        chipCurrentStrokeColors.clear()
        container.removeAllViews()
        chipViews.clear()

        val sentenceMode = mode == BigBangMode.SENTENCE
        val availW = (cardMaxW - container.paddingLeft - container.paddingRight).coerceAtLeast(1)
        val widthSpec = View.MeasureSpec.makeMeasureSpec(availW, View.MeasureSpec.AT_MOST)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        for (token in tokens) {
            val chip = TextView(appContext).apply {
                text = token.text
                tag = token.index
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                if (sentenceMode) {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    isSingleLine = false
                    ellipsize = null
                    setLineSpacing(0f, 1.20f)
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                } else {
                    gravity = Gravity.CENTER
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                    val hPad = if (token.kind == TokenKind.PUNCT) dp(8) else dp(10)
                    setPadding(hPad, dp(6), hPad, dp(6))
                }
                isClickable = false
                isFocusable = false
            }
            if (!sentenceMode) {
                chip.typeface = resolveChipTypeface(token, selected = true)
                chip.measure(widthSpec, heightSpec)
                chip.minWidth = chip.measuredWidth
                chip.minHeight = chip.measuredHeight
            }
            applyChipStyle(chip, token, selected = token.index in selectedIndices)
            container.addView(chip)
            chipViews[token.index] = chip
        }
    }

    private fun scrollToFocusedParagraph() {
        val targetPara = focusedParagraphIndex
        if (targetPara < 0) return
        val scroll = topScrollView ?: return
        val firstTokenInPara = tokens.firstOrNull { it.paragraphIndex == targetPara } ?: return
        val fallbackChip = chipViews[firstTokenInPara.index] ?: return
        pendingFocusScrollRunnable?.let { scroll.removeCallbacks(it) }
        val scrollRunnable = Runnable {
            pendingFocusScrollRunnable = null
            if (dismissed || hasUserInteracted || focusedParagraphIndex != targetPara) return@Runnable
            var didScroll = false
            val anchorChip = if (anchorCharOffset >= 0) {
                val anchorToken = tokens.firstOrNull { anchorCharOffset in it.startOffset..it.endOffset }
                    ?: tokens.minByOrNull { token ->
                        when {
                            anchorCharOffset < token.startOffset -> token.startOffset - anchorCharOffset
                            anchorCharOffset > token.endOffset -> anchorCharOffset - token.endOffset
                            else -> 0
                        }
                    }
                anchorToken?.let { chipViews[it.index] }
            } else {
                null
            }
            val targetChip = anchorChip ?: fallbackChip
            if (targetPara > 0 || (anchorChip != null && anchorChip.top > dp(64))) {
                val offset = if (targetPara > 0 && anchorChip == null) dp(16) else dp(32)
                val targetY = (targetChip.top - offset).coerceAtLeast(0)
                if (targetY > 0) {
                    scroll.smoothScrollTo(0, targetY)
                    didScroll = true
                }
            }
            if (OverlayDesignTokens.isReducedMotion()) return@Runnable
            val delayMs = if (didScroll) OverlayDesignTokens.PANEL_ENTER_MS + 90L else OverlayDesignTokens.PANEL_ENTER_MS + 40L
            pendingFocusGlowRunnable?.let { scroll.removeCallbacks(it) }
            val runnable = Runnable {
                pendingFocusGlowRunnable = null
                if (!dismissed && !hasUserInteracted && focusedParagraphIndex == targetPara) {
                    playFocusBreathingGlow()
                }
            }
            pendingFocusGlowRunnable = runnable
            scroll.postDelayed(runnable, delayMs)
        }
        pendingFocusScrollRunnable = scrollRunnable
        scroll.post(scrollRunnable)
    }

    private fun playFocusBreathingGlow() {
        if (dismissed || hasUserInteracted || focusedParagraphIndex < 0 || OverlayDesignTokens.isReducedMotion()) return
        cancelFocusGlow(restoreStyle = true)

        val targetPara = focusedParagraphIndex
        val allParaTokens = tokens.filter { it.paragraphIndex == targetPara && it.index !in selectedIndices }
        if (allParaTokens.isEmpty()) return

        val anchorTokenIndex = if (anchorCharOffset >= 0) {
            allParaTokens.firstOrNull { anchorCharOffset in it.startOffset..it.endOffset }?.index
                ?: allParaTokens.minByOrNull { token ->
                    when {
                        anchorCharOffset < token.startOffset -> token.startOffset - anchorCharOffset
                        anchorCharOffset > token.endOffset -> anchorCharOffset - token.endOffset
                        else -> 0
                    }
                }?.index
                ?: -1
        } else {
            -1
        }

        // Cap animated tokens so huge paragraphs stay smooth at 120Hz.
        val maxGlowTokens = 36
        val paraTokens = if (allParaTokens.size > maxGlowTokens) {
            val anchorPos = allParaTokens.indexOfFirst { it.index == anchorTokenIndex }.takeIf { it >= 0 } ?: 0
            val start = (anchorPos - maxGlowTokens / 2).coerceIn(0, allParaTokens.size - maxGlowTokens)
            allParaTokens.subList(start, start + maxGlowTokens)
        } else {
            allParaTokens
        }

        val glowEntries = paraTokens.mapNotNull { token ->
            val chip = chipViews[token.index] ?: return@mapNotNull null
            val drawable = (chip.background as? GradientDrawable) ?: GradientDrawable().also {
                it.cornerRadius = if (mode == BigBangMode.SENTENCE) {
                    dp(OverlayDesignTokens.CHIP_BLOCK_RADIUS_DP).toFloat()
                } else {
                    dp(OverlayDesignTokens.PILL_RADIUS_DP).toFloat()
                }
                chip.background = it
            }
            val isUrl = token.kind == TokenKind.URL
            val baseBg = if (isUrl) {
                Color.parseColor(if (topUseLightInk) "#2938BDF8" else "#222563EB")
            } else {
                Color.parseColor(if (topUseLightInk) "#14FFFFFF" else "#12000000")
            }
            val baseStroke = if (isUrl) {
                Color.parseColor(if (topUseLightInk) "#6638BDF8" else "#592563EB")
            } else {
                Color.TRANSPARENT
            }
            val baseStrokeW = if (isUrl) dp(1).coerceAtLeast(1) else 0
            val isAnchor = anchorTokenIndex >= 0 && token.index == anchorTokenIndex
            Triple(token, chip, FocusGlowEntry(drawable, baseBg, baseStroke, baseStrokeW, isAnchor))
        }
        if (glowEntries.isEmpty()) return

        focusGlowTargets.clear()
        focusGlowTargets.addAll(glowEntries.map { it.first })

        // Reuse GlowHaloView palette: lavender (#A78BFA), sky blue (#60A5FA), warm pink (#FF6B8B)
        val haloPalette = intArrayOf(
            0xFFA78BFA.toInt(),
            0xFF60A5FA.toInt(),
            0xFFFF6B8B.toInt()
        )
        val density = appContext.resources.displayMetrics.density
        val anchorStrokeW = (1.6f * density).roundToInt().coerceAtLeast(2)
        val paraStrokeW = (1.25f * density).roundToInt().coerceAtLeast(1)
        val hasSpecificAnchor = anchorTokenIndex >= 0

        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1150L
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                if (dismissed || hasUserInteracted) {
                    anim.cancel()
                    return@addUpdateListener
                }
                val t = anim.animatedValue as Float
                // Calm breathing envelope: rises 0 -> 1 over first 28%, gently holds peak 28%..46%,
                // then fades smoothly 1 -> 0 over remaining 54%.
                val envelope = when {
                    t <= 0.28f -> sin((t / 0.28f) * (PI / 2.0)).toFloat()
                    t <= 0.46f -> 1f - 0.06f * sin(((t - 0.28f) / 0.18f) * PI).toFloat()
                    else -> ((1.0 + cos(((t - 0.46f) / 0.54f) * PI)) * 0.5).toFloat()
                }.coerceIn(0f, 1f)

                val entryCount = glowEntries.size.coerceAtLeast(1)
                glowEntries.forEachIndexed { idx, (_, chip, entry) ->
                    val weight = when {
                        entry.isAnchor -> 1.0f
                        hasSpecificAnchor -> 0.52f
                        else -> 0.88f
                    }
                    val strength = envelope * weight

                    val phase = ((t * 1.4f) + (idx.toFloat() / entryCount) * 0.35f) % 1f
                    val glowRgb = sampleHaloColor(haloPalette, phase)

                    val maxBgAlpha = if (topUseLightInk) 0.22f else 0.16f
                    val bgOverlay = Color.argb(
                        (255f * maxBgAlpha * strength).roundToInt().coerceIn(0, 255),
                        Color.red(glowRgb),
                        Color.green(glowRgb),
                        Color.blue(glowRgb)
                    )
                    val blendedBg = compositeOver(bgOverlay, entry.baseBg)

                    val maxStrokeAlpha = if (entry.isAnchor || !hasSpecificAnchor) 0.82f else 0.52f
                    val strokeOverlay = Color.argb(
                        (255f * maxStrokeAlpha * strength).roundToInt().coerceIn(0, 255),
                        Color.red(glowRgb),
                        Color.green(glowRgb),
                        Color.blue(glowRgb)
                    )
                    val blendedStroke = compositeOver(strokeOverlay, entry.baseStroke)
                    val targetStrokeW = if (strength > 0.04f) {
                        if (entry.isAnchor) anchorStrokeW else paraStrokeW
                    } else {
                        entry.baseStrokeW
                    }

                    entry.drawable.setColor(blendedBg)
                    entry.drawable.setStroke(targetStrokeW, blendedStroke)

                    val scaleBoost = if (entry.isAnchor || !hasSpecificAnchor) 0.035f else 0.018f
                    val scale = 1f + scaleBoost * envelope
                    chip.scaleX = scale
                    chip.scaleY = scale
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    runningAnimators.remove(animation)
                    if (focusGlowAnimator === animation) {
                        focusGlowAnimator = null
                        restoreFocusGlowChips()
                    }
                }

                override fun onAnimationCancel(animation: Animator) {
                    runningAnimators.remove(animation)
                    if (focusGlowAnimator === animation) {
                        focusGlowAnimator = null
                    }
                }
            })
        }
        focusGlowAnimator = animator
        runningAnimators.add(animator)
        animator.start()
    }

    private data class FocusGlowEntry(
        val drawable: GradientDrawable,
        val baseBg: Int,
        val baseStroke: Int,
        val baseStrokeW: Int,
        val isAnchor: Boolean
    )

    private fun sampleHaloColor(palette: IntArray, fraction: Float): Int {
        val scaled = (fraction.coerceIn(0f, 1f) * (palette.size - 1))
        val idx = scaled.toInt().coerceIn(0, palette.size - 2)
        val localT = scaled - idx
        val c0 = palette[idx]
        val c1 = palette[idx + 1]
        val r = (Color.red(c0) + (Color.red(c1) - Color.red(c0)) * localT).roundToInt()
        val g = (Color.green(c0) + (Color.green(c1) - Color.green(c0)) * localT).roundToInt()
        val b = (Color.blue(c0) + (Color.blue(c1) - Color.blue(c0)) * localT).roundToInt()
        return Color.rgb(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
    }

    private fun compositeOver(fg: Int, bg: Int): Int {
        val fgA = Color.alpha(fg) / 255f
        val bgA = Color.alpha(bg) / 255f
        val outA = fgA + bgA * (1f - fgA)
        if (outA <= 0.001f) return Color.TRANSPARENT
        val r = ((Color.red(fg) * fgA + Color.red(bg) * bgA * (1f - fgA)) / outA).roundToInt()
        val g = ((Color.green(fg) * fgA + Color.green(bg) * bgA * (1f - fgA)) / outA).roundToInt()
        val b = ((Color.blue(fg) * fgA + Color.blue(bg) * bgA * (1f - fgA)) / outA).roundToInt()
        return Color.argb(
            (outA * 255f).roundToInt().coerceIn(0, 255),
            r.coerceIn(0, 255),
            g.coerceIn(0, 255),
            b.coerceIn(0, 255)
        )
    }

    private fun restoreFocusGlowChips() {
        val targets = focusGlowTargets.toList()
        focusGlowTargets.clear()
        for (token in targets) {
            val chip = chipViews[token.index] ?: continue
            chip.scaleX = 1f
            chip.scaleY = 1f
            applyChipStyle(chip, token, selected = token.index in selectedIndices)
        }
    }

    private fun cancelFocusGlow(restoreStyle: Boolean) {
        pendingFocusScrollRunnable?.let { runnable ->
            topScrollView?.removeCallbacks(runnable)
            pendingFocusScrollRunnable = null
        }
        pendingFocusGlowRunnable?.let { runnable ->
            topScrollView?.removeCallbacks(runnable)
            pendingFocusGlowRunnable = null
        }
        focusGlowAnimator?.let { anim ->
            focusGlowAnimator = null
            runningAnimators.remove(anim)
            anim.cancel()
        }
        if (restoreStyle) {
            restoreFocusGlowChips()
        } else {
            focusGlowTargets.clear()
        }
    }

    private fun clearFocusHighlightIfNeeded() {
        if (hasUserInteracted && pendingFocusGlowRunnable == null && focusGlowAnimator == null && focusGlowTargets.isEmpty()) return
        hasUserInteracted = true
        cancelFocusGlow(restoreStyle = true)
    }

    private fun setChipSelected(tokenIndex: Int, selected: Boolean): Boolean {
        val changed = if (selected) {
            selectedIndices.add(tokenIndex)
        } else {
            selectedIndices.remove(tokenIndex)
        }
        if (!changed) return false
        clearFocusHighlightIfNeeded()
        previewScrollToEnd = selectedIndices.isEmpty() || tokenIndex >= (selectedIndices.maxOrNull() ?: tokenIndex)

        val token = tokens.getOrNull(tokenIndex)
        val chip = chipViews[tokenIndex]
        if (token != null && chip != null) {
            applyChipStyle(chip, token, selected)
            animateChipToggle(chip, selected)
        }
        syncHeaderActionButtons(animate = true)
        relayoutTopCardIfNeeded()
        val joined = currentSelectedText
        syncCardLayout(joined, animate = true)
        onSelectionChanged(joined, baseText)
        return true
    }

    private fun animateChipToggle(chip: TextView, selected: Boolean) {
        chip.animate().cancel()
        chip.alpha = 1f
        chip.translationY = 0f
        if (OverlayDesignTokens.isReducedMotion()) {
            chip.scaleX = 1f
            chip.scaleY = 1f
            return
        }
        if (selected && abs(chip.scaleX - 1f) < 0.01f) {
            chip.scaleX = 0.95f
            chip.scaleY = 0.95f
        }
        chip.animate()
            .setStartDelay(0L)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(OverlayDesignTokens.CHIP_TOGGLE_MS)
            .setInterpolator(
                if (selected) OverlayDesignTokens.spatialPressReleaseSpring()
                else OverlayDesignTokens.spatialCriticallyDampedSpring()
            )
            .start()
    }

    private fun animateRetokenizedChips() {
        for (token in tokens) {
            val chip = chipViews[token.index] ?: continue
            chip.animate().cancel()
            chip.alpha = 1f
            chip.scaleX = 1f
            chip.scaleY = 1f
            chip.translationY = 0f
        }
        val container = chipLayout ?: return
        container.animate().cancel()
        if (OverlayDesignTokens.isReducedMotion()) {
            container.alpha = 1f
            container.translationY = 0f
            return
        }
        container.alpha = 0f
        container.translationY = dp(4).toFloat()
        container.animate()
            .setStartDelay(0L)
            .alpha(1f)
            .translationY(0f)
            .setDuration(OverlayDesignTokens.CARD_ENTER_MS)
            .setInterpolator(spatialStandardSpring)
            .start()
    }

    private data class TopMetrics(
        val width: Int,
        val height: Int
    )

    private fun computeTopX(cardW: Int): Int = if (activeSide == PortalSide.RIGHT) {
        baseTopCardX + cardMaxW - cardW
    } else {
        baseTopCardX
    }

    private fun measureTopCardSize(): TopMetrics {
        val wrap = chipLayout ?: return TopMetrics(cardMaxW, dp(96))
        var headerW = 0
        modeHeaderView?.let { header ->
            header.measure(
                View.MeasureSpec.makeMeasureSpec(cardMaxW, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            headerW = header.measuredWidth
            modeHeaderHeightPx = header.measuredHeight + 1
        }
        if (modeHeaderHeightPx <= 0) {
            modeHeaderHeightPx = dp(44)
        }
        wrap.measure(
            View.MeasureSpec.makeMeasureSpec(cardMaxW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val maxTopH = (dockRefH * 0.65f).roundToInt().coerceAtLeast(dp(160))
        val minW = maxOf(dp(140), headerW).coerceAtMost(cardMaxW)
        val targetW = if (mode == BigBangMode.SENTENCE) {
            cardMaxW
        } else {
            (wrap.measuredWidth + dp(2)).coerceIn(minW, cardMaxW)
        }
        if (wrap.measuredWidth != targetW) {
            wrap.measure(
                View.MeasureSpec.makeMeasureSpec(targetW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
        }
        val targetH = (wrap.measuredHeight + modeHeaderHeightPx).coerceIn(dp(56) + modeHeaderHeightPx, maxTopH)
        return TopMetrics(targetW, targetH)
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

    private fun measureBottomCardSize(
        text: String,
        hint: CardTopHint?
    ): BottomMetrics {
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
        var hintPaint: TextPaint? = null
        if (hint != null) {
            val resolvedHintPaint = bottomHintView?.paint ?: TextPaint().apply {
                isAntiAlias = true
                textSize = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP,
                    13f,
                    appContext.resources.displayMetrics
                )
                typeface = Typeface.DEFAULT_BOLD
            }
            hintPaint = resolvedHintPaint
            val hintWidth = resolvedHintPaint.measureText(hint.displayLine).coerceAtMost(maxTextW.toFloat())
            if (hintWidth > widestLine) widestLine = hintWidth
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
        val textH = (finalLayout.height + vPad).coerceIn(dp(50), dp(112))
        val hintExtraH = if (hint != null && hintPaint != null) {
            val fm = hintPaint.fontMetricsInt
            val hintLineH = (fm.descent - fm.ascent).coerceAtLeast(dp(16))
            maxOf(dp(34), hintLineH + dp(17) + 1)
        } else {
            0
        }
        val targetH = textH + hintExtraH
        return BottomMetrics(targetW, targetH, finalLayout.lineCount)
    }

    private fun computeTopY(topH: Int, includeBottom: Boolean, bottomH: Int): Int {
        val metrics = OverlayDesignTokens.getSafeScreenMetrics(windowManager, appContext.resources)
        val groupH = if (includeBottom) topH + pairGapH + bottomH else topH
        val minTopY = metrics.topInset + dp(8)
        val maxTopY = (screenH - metrics.bottomInset - dp(8) - groupH).coerceAtLeast(minTopY)
        return (dockCenterY - groupH / 2).coerceIn(minTopY, maxTopY)
    }

    private fun ensureBottomDialog(): Dialog {
        bottomDialog?.let { return it }
        val bDialog = createPanelDialog(windowTitle = "HyperHaloBigBangBottom")
        val previewText = TextView(appContext).apply {
            text = ""
            setTextColor(if (isDark) OverlayDesignTokens.DARK_PRIMARY_INK else OverlayDesignTokens.LIGHT_PRIMARY_INK)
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
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            isVerticalScrollBarEnabled = false
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(16))
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
            addView(previewText)
        }
        val hintDivider = View(appContext).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                1
            ).apply {
                leftMargin = dp(14)
                rightMargin = dp(14)
            }
            setBackgroundColor(if (isDark) OverlayDesignTokens.DARK_DIVIDER else OverlayDesignTokens.LIGHT_DIVIDER)
            visibility = View.GONE
        }
        val hintText = TextView(appContext).apply {
            text = ""
            setTextColor(Color.parseColor(if (isDark) "#FFE5E7EB" else "#E61F2937"))
            setShadowLayer(
                dp(2).toFloat(),
                0f,
                0f,
                Color.parseColor(if (isDark) "#66000000" else "#80FFFFFF")
            )
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(16), dp(7), dp(16), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            visibility = View.GONE
            setOnTouchListener { v, event ->
                if (OverlayDesignTokens.isReducedMotion()) return@setOnTouchListener false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.animate().cancel()
                        v.animate()
                            .setStartDelay(0L)
                            .scaleX(0.95f)
                            .scaleY(0.95f)
                            .setDuration(OverlayDesignTokens.PRESS_DOWN_MS)
                            .setInterpolator(OverlayDesignTokens.effectsPressDownInterpolator())
                            .start()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.animate().cancel()
                        v.animate()
                            .setStartDelay(0L)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                            .setInterpolator(OverlayDesignTokens.spatialPressReleaseSpring())
                            .start()
                    }
                }
                false
            }
            setOnClickListener { view ->
                val hint = activeBottomHint ?: return@setOnClickListener
                OverlayDesignTokens.performHaptic(view, OverlayDesignTokens.HapticTier.CONFIRM, force = true)
                HyperFreeformLauncher.copyTextReliably(appContext, hint.copyValue)
                SystemToastHelper.show(appContext, hint.copyToast)
            }
        }
        val container = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(scroll)
            addView(hintDivider)
            addView(hintText)
        }
        bottomContainerView = container
        bottomTextView = previewText
        bottomScrollView = scroll
        bottomHintDivider = hintDivider
        bottomHintView = hintText

        bDialog.setContentView(
            container,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        bDialog.window?.let { win ->
            runCatching {
                HyperMaterialHelper.applyWindowGlassBlur(
                    appContext,
                    win,
                    dp(OverlayDesignTokens.PANEL_RADIUS_DP).toFloat(),
                    isDark,
                    HyperMaterialHelper.GlassSurfaceStyle.READABLE_PANEL
                )
            }
            win.setLayout(dp(112), dp(50))
            win.attributes = win.attributes.apply {
                width = dp(112)
                height = dp(50)
                gravity = Gravity.TOP or Gravity.START
                x = topCardX
                y = currentTopY + topCardH + pairGapH
                alpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
            }
        }
        bottomDialog = bDialog
        return bDialog
    }

    private fun syncCardLayout(selectedText: String, animate: Boolean) {
        if (dismissed) return
        val hasSelection = selectedText.isNotBlank()
        val generation = ++bottomHintGeneration
        bottomHintJob?.cancel()
        bottomHintJob = null

        if (hasSelection) {
            val syncHint = syncHintProvider?.invoke(selectedText)
            applyBottomCardState(selectedText, syncHint, animate)

            val scope = coroutineScope
            val translate = asyncTranslationProvider
            if (scope != null && translate != null &&
                CardTopHintResolver.shouldAttemptTranslation(syncHint, selectedText, PortalPrefs.getUrlCleanRules())
            ) {
                bottomHintJob = scope.launch {
                    delay(160L)
                    if (dismissed || generation != bottomHintGeneration) return@launch
                    val asyncHint = translate(selectedText) ?: return@launch
                    if (dismissed || generation != bottomHintGeneration) return@launch
                    if (CardTopHintResolver.canReplace(activeBottomHint, asyncHint)) {
                        applyBottomCardState(selectedText, asyncHint, animate = false)
                    }
                }
            }
        } else {
            activeBottomHint = null
            val newTopY = computeTopY(topCardH, includeBottom = false, bottomH = 0)
            animateTopDialogY(newTopY, animate)
            hideBottomDialog(animate)
        }
    }

    private fun applyBottomCardState(selectedText: String, hint: CardTopHint?, animate: Boolean) {
        if (dismissed || selectedText.isBlank()) return
        val bDlg = ensureBottomDialog()
        activeBottomHint = hint
        val metrics = measureBottomCardSize(selectedText, hint)
        val newW = metrics.width
        val newH = metrics.height
        val newTopY = computeTopY(topCardH, includeBottom = true, bottomH = newH)
        val newBottomY = newTopY + topCardH + pairGapH
        val newBottomX = if (activeSide == PortalSide.RIGHT) {
            baseTopCardX + cardMaxW - newW
        } else {
            baseTopCardX
        }

        animateTopDialogY(newTopY, animate)

        val wasVisible = bottomVisible
        val prevW = bottomCardW
        val prevH = bottomCardH
        val sizeChanged = prevW != newW || prevH != newH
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
        val hintWasVisible = bottomHintView?.visibility == View.VISIBLE
        bottomHintDivider?.visibility = if (hint != null) View.VISIBLE else View.GONE
        bottomHintView?.apply {
            if (hint != null) {
                text = hint.displayLine
                visibility = View.VISIBLE
                if (!hintWasVisible) {
                    animate().cancel()
                    if (OverlayDesignTokens.isReducedMotion()) {
                        alpha = 1f
                        translationY = 0f
                    } else {
                        alpha = 0f
                        translationY = dp(6).toFloat()
                        animate()
                            .setStartDelay(0L)
                            .alpha(1f)
                            .translationY(0f)
                            .setDuration(OverlayDesignTokens.CARD_ENTER_MS)
                            .setInterpolator(spatialStandardSpring)
                            .start()
                    }
                } else {
                    alpha = 1f
                    translationY = 0f
                }
            } else {
                animate().cancel()
                text = ""
                alpha = 0f
                translationY = 0f
                visibility = View.GONE
            }
        }
        bottomScrollView?.let { sv ->
            val followEnd = previewScrollToEnd
            sv.post {
                if (dismissed || bottomScrollView !== sv) return@post
                val contentH = bottomTextView?.height ?: sv.getChildAt(0)?.height ?: 0
                val maxScroll = (contentH - sv.height).coerceAtLeast(0)
                if (maxScroll <= 0) {
                    sv.scrollTo(0, 0)
                } else if (followEnd) {
                    sv.smoothScrollTo(0, maxScroll)
                } else {
                    sv.smoothScrollTo(0, 0)
                }
            }
        }

        bDlg.window?.let { win ->
            dialogAnimators.remove(bDlg)?.cancel()
            val scaleTarget = HyperMaterialHelper.resolveScaleTargetView(win)
            scaleTarget.animate().cancel()
            val lp = win.attributes
            lp.width = newW
            lp.height = newH
            if (!wasVisible || !bDlg.isShowing) {
                val reusingFadingWindow = bDlg.isShowing
                val startAlpha = if (reusingFadingWindow) {
                    lp.alpha.coerceIn(HyperMaterialHelper.WARMUP_HIDDEN_ALPHA, 1f)
                } else if (animate) {
                    HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
                } else {
                    1f
                }
                val startY = if (reusingFadingWindow) lp.y else newBottomY + dp(18)
                lp.x = newBottomX
                lp.y = if (animate) startY else newBottomY
                lp.alpha = startAlpha
                win.setLayout(newW, newH)
                win.attributes = lp
                if (!bDlg.isShowing) {
                    runCatching { bDlg.show() }.onFailure { err ->
                        DiagnosticLogger.w("BigBangPanel", "Failed to show bottomDialog", err)
                    }
                } else {
                    runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                }
                win.decorView.invalidateOutline()
                if (animate) {
                    val revealBottom = {
                        if (!dismissed && bottomVisible && bottomDialog === bDlg && bDlg.isShowing) {
                            val st = HyperMaterialHelper.resolveScaleTargetView(win)
                            if (win.decorView !== st) {
                                win.decorView.scaleX = 1f
                                win.decorView.scaleY = 1f
                            }
                            st.resetPivot()
                            if (!reusingFadingWindow) {
                                st.scaleX = 0.93f
                                st.scaleY = 0.93f
                            }
                            st.animate().cancel()
                            st.animate()
                                .setStartDelay(0L)
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(OverlayDesignTokens.PANEL_ENTER_MS)
                                .setInterpolator(spatialStandardSpring)
                                .start()
                            animateDialogWindow(
                                dialog = bDlg,
                                fromX = null,
                                toX = null,
                                fromY = startY,
                                toY = bottomCardY,
                                fromAlpha = startAlpha,
                                toAlpha = 1f,
                                durationMs = OverlayDesignTokens.PANEL_ENTER_MS,
                                interpolator = spatialStandardSpring
                            )
                        }
                    }
                    if (reusingFadingWindow) {
                        revealBottom()
                    } else {
                        HyperMaterialHelper.runWhenMaterialReady(bDlg) {
                            revealBottom()
                        }
                    }
                } else {
                    scaleTarget.scaleX = 1f
                    scaleTarget.scaleY = 1f
                }
            } else {
                val curY = lp.y
                lp.x = newBottomX
                if (!animate || curY == newBottomY) {
                    lp.y = newBottomY
                }
                lp.alpha = 1f
                scaleTarget.scaleX = 1f
                scaleTarget.scaleY = 1f
                runCatching {
                    windowManager?.updateViewLayout(win.decorView, lp)
                    win.decorView.invalidateOutline()
                    win.findViewById<View>(android.R.id.content)?.invalidateOutline()
                }.onFailure {
                    win.setLayout(newW, newH)
                }
                if (animate && curY != newBottomY) {
                    animateDialogWindow(
                        dialog = bDlg,
                        fromX = null,
                        toX = null,
                        fromY = curY,
                        toY = newBottomY,
                        fromAlpha = 1f,
                        toAlpha = 1f,
                        durationMs = OverlayDesignTokens.REFLOW_MS,
                        interpolator = spatialStandardSpring
                    )
                }
                if (sizeChanged) {
                    scheduleBottomGlassBlurRefresh(bDlg, win)
                }
            }
        }
    }

    private fun hideBottomDialog(animate: Boolean) {
        if (!bottomVisible) return
        bottomVisible = false

        val bDlg = bottomDialog
        if (bDlg == null || !bDlg.isShowing) {
            bottomTextView?.text = ""
            return
        }
        if (animate) {
            val win = bDlg.window
            val curY = win?.attributes?.y ?: bottomCardY
            val curA = win?.attributes?.alpha ?: 1f
            win?.let {
                val st = HyperMaterialHelper.resolveScaleTargetView(it)
                st.resetPivot()
                st.animate().cancel()
                st.animate()
                    .setStartDelay(0L)
                    .scaleX(0.94f)
                    .scaleY(0.94f)
                    .setDuration(OverlayDesignTokens.PANEL_EXIT_MS)
                    .setInterpolator(exitInterpolator)
                    .start()
            }
            animateDialogWindow(
                dialog = bDlg,
                fromX = null,
                toX = null,
                fromY = curY,
                toY = curY + dp(14),
                fromAlpha = curA,
                toAlpha = 0f,
                durationMs = OverlayDesignTokens.PANEL_EXIT_MS,
                interpolator = exitInterpolator
            ) {
                if (!bottomVisible && !dismissed) {
                    bottomTextView?.text = ""
                    runCatching { bDlg.dismiss() }
                }
            }
        } else {
            bottomTextView?.text = ""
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
            durationMs = OverlayDesignTokens.REFLOW_MS,
            interpolator = spatialStandardSpring
        )
    }

    private inner class PreviewScrollView(context: Context) : ScrollView(context) {
        private var downRawX = 0f
        private var downRawY = 0f
        private var dragging = false
        private var scrollingPreview = false
        private var activeDraggedText = ""
        private val dragSlopPx = dp(8).toFloat()

        val currentDraggedText: String
            get() = activeDraggedText.ifBlank { currentSelectedText }

        fun cancelActiveDrag() {
            dragging = false
            scrollingPreview = false
            activeDraggedText = ""
        }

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
                    activeDraggedText = selected
                    bottomDialog?.window?.let { win ->
                        val st = HyperMaterialHelper.resolveScaleTargetView(win)
                        st.resetPivot()
                        st.animate().cancel()
                        if (!OverlayDesignTokens.isReducedMotion()) {
                            st.animate()
                                .setStartDelay(0L)
                                .scaleX(0.975f)
                                .scaleY(0.975f)
                                .setDuration(OverlayDesignTokens.PRESS_DOWN_MS)
                                .setInterpolator(OverlayDesignTokens.effectsPressDownInterpolator())
                                .start()
                        }
                    }
                    super.dispatchTouchEvent(event)
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val selected = currentSelectedText.ifBlank { activeDraggedText }
                    if (selected.isBlank() && !dragging) return false
                    if (!dragging && !scrollingPreview) {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        if (hypot(dx, dy) > dragSlopPx) {
                            val canScrollV = canScrollVertically(1) || canScrollVertically(-1)
                            if (canScrollV && abs(dy) > abs(dx) * 1.25f) {
                                scrollingPreview = true
                                bottomDialog?.window?.let { win ->
                                    val st = HyperMaterialHelper.resolveScaleTargetView(win)
                                    st.animate().cancel()
                                    if (OverlayDesignTokens.isReducedMotion()) {
                                        st.scaleX = 1f
                                        st.scaleY = 1f
                                    } else {
                                        st.animate()
                                            .setStartDelay(0L)
                                            .scaleX(1f)
                                            .scaleY(1f)
                                            .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                                            .setInterpolator(OverlayDesignTokens.spatialCriticallyDampedSpring())
                                            .start()
                                    }
                                }
                            } else {
                                dragging = true
                                activeDraggedText = selected
                                val cancel = MotionEvent.obtain(event).apply {
                                    action = MotionEvent.ACTION_CANCEL
                                }
                                super.dispatchTouchEvent(cancel)
                                cancel.recycle()
                                OverlayDesignTokens.performHaptic(this, OverlayDesignTokens.HapticTier.TICK, force = true)
                                showTempDragCard(activeDraggedText, event.rawX, event.rawY)
                                animatePanelsAlpha(0.32f, OverlayDesignTokens.HOVER_MS)
                            }
                        }
                    }
                    if (dragging) {
                        scheduleTempDragFrame(event.rawX, event.rawY)
                        return true
                    }
                    return super.dispatchTouchEvent(event)
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    bottomDialog?.window?.let { win ->
                        val st = HyperMaterialHelper.resolveScaleTargetView(win)
                        st.animate().cancel()
                        if (OverlayDesignTokens.isReducedMotion()) {
                            st.scaleX = 1f
                            st.scaleY = 1f
                        } else {
                            st.animate()
                                .setStartDelay(0L)
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                                .setInterpolator(OverlayDesignTokens.spatialPressReleaseSpring())
                                .start()
                        }
                    }
                    if (dragging) {
                        dragging = false
                        scrollingPreview = false
                        cancelPendingTempDragFrame()
                        val selected = activeDraggedText.ifBlank { currentSelectedText }
                        activeDraggedText = ""
                        val isUp = event.actionMasked == MotionEvent.ACTION_UP
                        if (isUp) {
                            onDragHover(event.rawX, event.rawY)
                        }
                        when (onDragFinish(isUp, selected)) {
                            DropOutcome.LAUNCHED_AND_DISMISSED -> {
                                dismissTempDragCardImmediate()
                            }

                            DropOutcome.RETOKENIZE_IN_PLACE -> {
                                dismissTempDragCardImmediate()
                                post { reTokenize(selected) }
                            }

                            DropOutcome.STASHING_ANIMATED -> Unit

                            DropOutcome.RELEASED_OFF_TARGET -> {
                                fadeOutTempDragCard()
                                animatePanelsAlpha(1f, OverlayDesignTokens.CONTRAST_FADE_MS)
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

    private fun resolveChipTypeface(token: BigBangToken, selected: Boolean): Typeface {
        // Keep sentence chips at a constant typeface weight to prevent async wrap/height jitter on toggle.
        if (mode == BigBangMode.SENTENCE) return Typeface.DEFAULT
        return if (selected) {
            if (!isDark && token.kind != TokenKind.URL && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                Typeface.create(Typeface.SANS_SERIF, 600, false)
            } else {
                Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
        } else {
            Typeface.DEFAULT
        }
    }

    private fun applyChipStyle(chip: TextView, token: BigBangToken, selected: Boolean) {
        val density = appContext.resources.displayMetrics.density
        val hairlinePx = (0.75f * density).roundToInt().coerceAtLeast(1)
        val bgColor: Int
        val strokeColor: Int
        val strokeWidth: Int
        val textColor: Int

        val useLight = topUseLightInk
        if (token.kind == TokenKind.URL) {
            if (selected) {
                bgColor = if (useLight) CHIP_URL_SEL_BG_LIGHT_INK else CHIP_URL_SEL_BG_DARK_INK
                strokeColor = if (useLight) CHIP_URL_SEL_STROKE_LIGHT_INK else CHIP_URL_SEL_STROKE_DARK_INK
                strokeWidth = hairlinePx
                textColor = if (useLight) CHIP_URL_SEL_TEXT_LIGHT_INK else CHIP_URL_SEL_TEXT_DARK_INK
            } else {
                bgColor = if (useLight) CHIP_URL_IDLE_BG_LIGHT_INK else CHIP_URL_IDLE_BG_DARK_INK
                strokeColor = if (useLight) CHIP_URL_IDLE_STROKE_LIGHT_INK else CHIP_URL_IDLE_STROKE_DARK_INK
                strokeWidth = hairlinePx
                textColor = if (useLight) CHIP_URL_IDLE_TEXT_LIGHT_INK else CHIP_URL_IDLE_TEXT_DARK_INK
            }
        } else if (selected) {
            bgColor = if (useLight) CHIP_SEL_BG_LIGHT_INK else CHIP_SEL_BG_DARK_INK
            strokeColor = if (useLight) CHIP_SEL_STROKE_LIGHT_INK else CHIP_SEL_STROKE_DARK_INK
            strokeWidth = hairlinePx
            textColor = if (useLight) OverlayDesignTokens.DARK_PRIMARY_INK else OverlayDesignTokens.LIGHT_PRIMARY_INK
        } else {
            bgColor = if (useLight) CHIP_IDLE_BG_LIGHT_INK else CHIP_IDLE_BG_DARK_INK
            strokeColor = Color.TRANSPARENT
            strokeWidth = 0
            textColor = if (useLight) CHIP_IDLE_TEXT_LIGHT_INK else CHIP_IDLE_TEXT_DARK_INK
        }

        chip.typeface = resolveChipTypeface(token, selected)
        chip.elevation = if (selected) dp(2).toFloat() else 0f
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            val shadowColor = if (!useLight && selected) CHIP_SHADOW_DARK_INK else Color.TRANSPARENT
            chip.outlineAmbientShadowColor = shadowColor
            chip.outlineSpotShadowColor = shadowColor
        }
        val reducedMotion = OverlayDesignTokens.isReducedMotion()
        chipColorAnimators.remove(chip)?.cancel()
        if (!reducedMotion && chip.isAttachedToWindow && chip.currentTextColor != textColor) {
            val chipRef = java.lang.ref.WeakReference(chip)
            val anim = ValueAnimator.ofArgb(chip.currentTextColor, textColor).apply {
                duration = OverlayDesignTokens.HOVER_MS
                interpolator = OverlayDesignTokens.effectsHoverInterpolator()
                addUpdateListener { a -> chipRef.get()?.setTextColor(a.animatedValue as Int) }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        val target = chipRef.get()
                        if (target != null && chipColorAnimators[target] === animation) {
                            chipColorAnimators.remove(target)
                        }
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        val target = chipRef.get()
                        if (target != null && chipColorAnimators[target] === animation) {
                            chipColorAnimators.remove(target)
                        }
                    }
                })
                start()
            }
            chipColorAnimators[chip] = anim
        } else {
            chip.setTextColor(textColor)
        }
        val bg = (chip.background as? GradientDrawable) ?: GradientDrawable().also {
            chip.background = it
        }
        bg.cornerRadius = if (mode == BigBangMode.SENTENCE) {
            dp(OverlayDesignTokens.CHIP_BLOCK_RADIUS_DP).toFloat()
        } else {
            dp(OverlayDesignTokens.PILL_RADIUS_DP).toFloat()
        }
        val prevBg = chipCurrentBgColors[chip]
        val prevStroke = chipCurrentStrokeColors[chip]
        chipBgStyleAnimators.remove(chip)?.cancel()
        if (!reducedMotion && chip.isAttachedToWindow && prevBg != null && prevStroke != null && (prevBg != bgColor || prevStroke != strokeColor)) {
            val chipRef = java.lang.ref.WeakReference(chip)
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = OverlayDesignTokens.HOVER_MS
                interpolator = OverlayDesignTokens.effectsHoverInterpolator()
                addUpdateListener { a ->
                    val f = a.animatedFraction
                    val curBg = argbEvaluator.evaluate(f, prevBg, bgColor) as Int
                    val curStroke = argbEvaluator.evaluate(f, prevStroke, strokeColor) as Int
                    val target = chipRef.get() ?: return@addUpdateListener
                    chipCurrentBgColors[target] = curBg
                    chipCurrentStrokeColors[target] = curStroke
                    bg.setColor(curBg)
                    bg.setStroke(if (Color.alpha(curStroke) > 0) hairlinePx else 0, curStroke)
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        val target = chipRef.get()
                        if (target != null && chipBgStyleAnimators[target] === animation) {
                            chipBgStyleAnimators.remove(target)
                        }
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        val target = chipRef.get()
                        if (target != null && chipBgStyleAnimators[target] === animation) {
                            chipBgStyleAnimators.remove(target)
                        }
                    }
                })
                start()
            }
            chipBgStyleAnimators[chip] = anim
        } else {
            chipCurrentBgColors[chip] = bgColor
            chipCurrentStrokeColors[chip] = strokeColor
            bg.setColor(bgColor)
            bg.setStroke(strokeWidth, strokeColor)
        }
    }

    private fun cancelPendingGlassBlurRefreshes() {
        pendingTopGlassBlurRunnable?.let { r ->
            topDialog?.window?.decorView?.removeCallbacks(r)
            pendingTopGlassBlurRunnable = null
        }
        pendingBottomGlassBlurRunnable?.let { r ->
            bottomDialog?.window?.decorView?.removeCallbacks(r)
            pendingBottomGlassBlurRunnable = null
        }
    }

    private fun scheduleTopGlassBlurRefresh(dlg: Dialog, win: Window) {
        pendingTopGlassBlurRunnable?.let { win.decorView.removeCallbacks(it) }
        val task = Runnable {
            pendingTopGlassBlurRunnable = null
            if (!dismissed && topDialog === dlg && dlg.isShowing) {
                runCatching {
                    HyperMaterialHelper.applyWindowGlassBlur(
                        appContext,
                        win,
                        dp(OverlayDesignTokens.PANEL_RADIUS_DP).toFloat(),
                        isDark,
                        HyperMaterialHelper.GlassSurfaceStyle.READABLE_PANEL
                    )
                }
            }
        }
        pendingTopGlassBlurRunnable = task
        win.decorView.postDelayed(task, GLASS_BLUR_COALESCE_MS)
    }

    private fun scheduleBottomGlassBlurRefresh(dlg: Dialog, win: Window) {
        pendingBottomGlassBlurRunnable?.let { win.decorView.removeCallbacks(it) }
        val task = Runnable {
            pendingBottomGlassBlurRunnable = null
            if (!dismissed && bottomVisible && bottomDialog === dlg && dlg.isShowing) {
                runCatching {
                    HyperMaterialHelper.applyWindowGlassBlur(
                        appContext,
                        win,
                        dp(OverlayDesignTokens.PANEL_RADIUS_DP).toFloat(),
                        isDark,
                        HyperMaterialHelper.GlassSurfaceStyle.READABLE_PANEL
                    )
                }
            }
        }
        pendingBottomGlassBlurRunnable = task
        win.decorView.postDelayed(task, GLASS_BLUR_COALESCE_MS)
    }

    private fun startTempDragLumaWatch(x: Int, y: Int, w: Int, h: Int) {
        val tv = tempDragTextView ?: return
        LiveBackdropLumaClient.watch(
            context = appContext,
            watchId = LiveBackdropLumaClient.WATCH_DRAG_CARD,
            rect = Rect(x, y, x + w, y + h),
            stopWindowTitle = "HyperHaloBackdrop",
            minIntervalMs = 120L
        ) { luma ->
            if (tempDragExiting || tempDragTextView !== tv) return@watch
            val surface = HyperMaterialHelper.resolveSurfaceContrastMetrics(
                appContext,
                isDark,
                HyperMaterialHelper.GlassSurfaceStyle.DEFAULT
            )
            val useLight = BackdropContrastResolver.resolveSurfaceUseLightText(
                backdropLuma = luma,
                isDarkTheme = isDark,
                currentlyLightText = tempDragTextUseLight,
                surface = surface
            )
            if (useLight == tempDragTextUseLight) return@watch
            tempDragTextUseLight = useLight
            val targetColor = if (useLight) BackdropContrastResolver.LIGHT_TEXT_COLOR else BackdropContrastResolver.DARK_TEXT_COLOR
            val targetShadow = if (useLight) BackdropContrastResolver.LIGHT_TEXT_SHADOW else BackdropContrastResolver.DARK_TEXT_SHADOW
            val startColor = tv.currentTextColor
            val startShadow = tempDragTextShadowColor
            tempDragTextColorAnim?.cancel()
            tempDragTextColorAnim = null
            if (OverlayDesignTokens.isReducedMotion()) {
                tempDragTextShadowColor = targetShadow
                tv.setTextColor(targetColor)
                tv.setShadowLayer(dp(2).toFloat(), 0f, 0f, targetShadow)
                return@watch
            }
            tempDragTextColorAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = OverlayDesignTokens.CONTRAST_FADE_MS
                interpolator = OverlayDesignTokens.effectsHoverInterpolator()
                addUpdateListener { anim ->
                    val f = anim.animatedFraction
                    val c = argbEvaluator.evaluate(f, startColor, targetColor) as Int
                    val sh = argbEvaluator.evaluate(f, startShadow, targetShadow) as Int
                    tempDragTextShadowColor = sh
                    tv.setTextColor(c)
                    tv.setShadowLayer(dp(2).toFloat(), 0f, 0f, sh)
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        if (tempDragTextColorAnim === animation) tempDragTextColorAnim = null
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (tempDragTextColorAnim === animation) tempDragTextColorAnim = null
                    }
                })
                start()
            }
        }
    }

    fun setTempDragHoveringDock(hovering: Boolean) {
        if (tempDragHoveringDock == hovering) return
        tempDragHoveringDock = hovering
        val dlg = tempDragDialog ?: return
        val win = dlg.window ?: return
        if (!dlg.isShowing) return
        val scaleTarget = HyperMaterialHelper.resolveScaleTargetView(win)
        scaleTarget.resetPivot()
        scaleTarget.animate().cancel()
        val targetScale = if (hovering) 0.88f else 1f
        if (OverlayDesignTokens.isReducedMotion()) {
            scaleTarget.scaleX = targetScale
            scaleTarget.scaleY = targetScale
            return
        }
        scaleTarget.animate()
            .setStartDelay(0L)
            .scaleX(targetScale)
            .scaleY(targetScale)
            .setDuration(OverlayDesignTokens.HOVER_MS)
            .setInterpolator(
                if (hovering) OverlayDesignTokens.spatialSnappySpring()
                else OverlayDesignTokens.spatialCriticallyDampedSpring()
            )
            .start()
    }

    private fun showTempDragCard(text: String, rawX: Float, rawY: Float) {
        dismissTempDragCardImmediate()
        val dlg = createPanelDialog(touchable = false, noLimits = true, windowTitle = "HyperHaloBigBangDrag")
        val density = appContext.resources.displayMetrics.density
        val tv = TextView(appContext).apply {
            this.text = text.trim()
            setTextColor(if (isDark) OverlayDesignTokens.DARK_PRIMARY_INK else OverlayDesignTokens.LIGHT_PRIMARY_INK)
            setShadowLayer(
                dp(2).toFloat(),
                0f,
                0f,
                if (isDark) BackdropContrastResolver.LIGHT_TEXT_SHADOW else BackdropContrastResolver.DARK_TEXT_SHADOW
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(176)
            setPadding(dp(15), dp(11), dp(15), dp(11))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val halo = GlowHaloView(appContext).apply {
            compact = true
            cornerRadiusPx = dp(OverlayDesignTokens.CARD_RADIUS_DP).toFloat()
            haloInsetPx = 0.6f * density
            layoutParams = FrameLayout.LayoutParams(0, 0)
            enableAmbient(0.55f)
        }
        val card = object : FrameLayout(appContext) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                measureChild(tv, widthMeasureSpec, heightMeasureSpec)
                val w = tv.measuredWidth
                val h = tv.measuredHeight
                halo.measure(
                    MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
                )
                setMeasuredDimension(w, h)
            }
        }.apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        card.addView(tv)
        card.addView(halo)
        card.measure(
            View.MeasureSpec.makeMeasureSpec(dp(176), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val w = card.measuredWidth.coerceAtLeast(dp(84))
        val h = card.measuredHeight.coerceAtLeast(dp(44))
        val initX = (rawX - w / 2f).roundToInt()
        val initY = (rawY - h / 2f).roundToInt()

        dlg.setContentView(
            card,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        dlg.window?.let { win ->
            runCatching {
                HyperMaterialHelper.applyWindowGlassBlur(
                    appContext,
                    win,
                    dp(OverlayDesignTokens.CARD_RADIUS_DP).toFloat(),
                    isDark,
                    HyperMaterialHelper.GlassSurfaceStyle.DEFAULT,
                    smoothCorner = false
                )
            }
            win.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            win.attributes = win.attributes.apply {
                width = WindowManager.LayoutParams.WRAP_CONTENT
                height = WindowManager.LayoutParams.WRAP_CONTENT
                gravity = Gravity.TOP or Gravity.START
                x = initX
                y = initY
                alpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA
            }
        }
        tempDragRoot = card
        tempDragTextView = tv
        tempDragTextUseLight = isDark
        tempDragTextShadowColor = if (isDark) BackdropContrastResolver.LIGHT_TEXT_SHADOW else BackdropContrastResolver.DARK_TEXT_SHADOW
        tempDragHoveringDock = false
        tempDragExiting = false
        val dragGen = ++tempDragGeneration
        tempDragDialog = dlg
        runCatching { dlg.show() }.onSuccess {
            HyperMaterialHelper.runWhenMaterialReady(dlg) {
                if (dismissed || tempDragDialog !== dlg || !dlg.isShowing ||
                    tempDragGeneration != dragGen || tempDragExiting
                ) {
                    return@runWhenMaterialReady
                }
                val win = dlg.window ?: return@runWhenMaterialReady
                val scaleTarget = HyperMaterialHelper.resolveScaleTargetView(win)
                if (win.decorView !== scaleTarget) {
                    win.decorView.scaleX = 1f
                    win.decorView.scaleY = 1f
                }
                scaleTarget.resetPivot()
                val targetScale = if (tempDragHoveringDock) 0.88f else 1f
                if (OverlayDesignTokens.isReducedMotion()) {
                    scaleTarget.scaleX = targetScale
                    scaleTarget.scaleY = targetScale
                    val lp = win.attributes
                    lp.alpha = 0.98f
                    runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
                } else {
                    scaleTarget.scaleX = 0.84f
                    scaleTarget.scaleY = 0.84f
                    scaleTarget.animate().cancel()
                    scaleTarget.animate()
                        .setStartDelay(0L)
                        .scaleX(targetScale)
                        .scaleY(targetScale)
                        .setDuration(OverlayDesignTokens.CARD_ENTER_MS)
                        .setInterpolator(OverlayDesignTokens.spatialSnappySpring())
                        .start()
                    animateDialogWindow(
                        dialog = dlg,
                        fromX = null,
                        toX = null,
                        fromY = null,
                        toY = null,
                        fromAlpha = HyperMaterialHelper.WARMUP_HIDDEN_ALPHA,
                        toAlpha = 0.98f,
                        durationMs = OverlayDesignTokens.CARD_ENTER_MS,
                        interpolator = enterInterpolator
                    )
                }
                startTempDragLumaWatch(win.attributes.x, win.attributes.y, w, h)
            }
        }.onFailure { err ->
            DiagnosticLogger.w("BigBangPanel", "Failed to show tempDragDialog", err)
        }
    }

    private fun settleTempDragTilt() {
        tempDragRoot?.removeCallbacks(tempDragTiltSettleRunnable)
        lastTempDragX = Int.MIN_VALUE
        currentTempDragTiltDeg = 0f
        val root = tempDragRoot ?: return
        root.animate().cancel()
        if (OverlayDesignTokens.isReducedMotion()) {
            root.rotation = 0f
            return
        }
        if (abs(root.rotation) > 0.05f) {
            root.animate()
                .setStartDelay(0L)
                .rotation(0f)
                .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                .setInterpolator(OverlayDesignTokens.spatialCriticallyDampedSpring())
                .start()
        } else {
            root.rotation = 0f
        }
    }

    private fun moveTempDragCard(rawX: Float, rawY: Float) {
        if (tempDragExiting) return
        val dlg = tempDragDialog ?: return
        val win = dlg.window ?: return
        val root = tempDragRoot
        val w = (root?.width?.takeIf { it > 0 } ?: root?.measuredWidth ?: dp(108)).coerceAtLeast(dp(84))
        val h = (root?.height?.takeIf { it > 0 } ?: root?.measuredHeight ?: dp(48)).coerceAtLeast(dp(44))
        val lp = win.attributes
        val prevX = lp.x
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
        if (root != null) {
            if (OverlayDesignTokens.isReducedMotion()) {
                lastTempDragX = nextX
                if (abs(root.rotation) > 0.05f) root.rotation = 0f
            } else {
                val dx = if (lastTempDragX != Int.MIN_VALUE) (nextX - lastTempDragX).toFloat() else (nextX - prevX).toFloat()
                lastTempDragX = nextX
                if (abs(dx) > 1.5f) {
                    val targetTilt = (dx * 0.20f).coerceIn(-4.5f, 4.5f)
                    currentTempDragTiltDeg = currentTempDragTiltDeg * 0.62f + targetTilt * 0.38f
                    root.rotation = currentTempDragTiltDeg
                    root.removeCallbacks(tempDragTiltSettleRunnable)
                    root.postDelayed(tempDragTiltSettleRunnable, 55L)
                }
            }
        }
        startTempDragLumaWatch(nextX, nextY, w, h)
    }

    private fun fadeOutTempDragCard() {
        val dlg = tempDragDialog ?: return
        tempDragExiting = true
        tempDragGeneration++
        cancelPendingTempDragFrame()
        settleTempDragTilt()
        LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_DRAG_CARD)
        val win = dlg.window
        val curY = win?.attributes?.y ?: 0
        val curAlpha = win?.attributes?.alpha ?: 0.96f
        win?.let {
            val st = HyperMaterialHelper.resolveScaleTargetView(it)
            OverlayDesignTokens.performHaptic(st, OverlayDesignTokens.HapticTier.TICK)
            st.resetPivot()
            st.animate().cancel()
            if (!OverlayDesignTokens.isReducedMotion()) {
                st.animate()
                    .setStartDelay(0L)
                    .scaleX(0.86f)
                    .scaleY(0.86f)
                    .setDuration(OverlayDesignTokens.CARD_EXIT_MS)
                    .setInterpolator(exitInterpolator)
                    .start()
            }
        }
        animateDialogWindow(
            dlg, null, null, curY, curY + dp(10), curAlpha, 0f,
            OverlayDesignTokens.CARD_EXIT_MS, exitInterpolator
        ) {
            if (tempDragDialog === dlg) {
                dismissTempDragCardImmediate()
            } else {
                runCatching { dlg.dismiss() }
            }
        }
    }

    val activeDragText: String
        get() = bottomScrollView?.currentDraggedText?.takeIf { it.isNotBlank() } ?: currentSelectedText

    fun animateTempDragCardSuctionTo(targetCX: Int, targetCY: Int, onEnd: () -> Unit) {
        tempDragExiting = true
        tempDragGeneration++
        LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_DRAG_CARD)
        bottomScrollView?.cancelActiveDrag()
        cancelPendingTempDragFrame()
        animatePanelsAlpha(0f, OverlayDesignTokens.SUCTION_EXIT_MS)
        val dlg = tempDragDialog
        val win = dlg?.window
        if (dlg == null || win == null || !dlg.isShowing || OverlayDesignTokens.isReducedMotion()) {
            dismissTempDragCardImmediate()
            onEnd()
            return
        }
        val root = tempDragRoot
        val w = (root?.width?.takeIf { it > 0 } ?: root?.measuredWidth ?: dp(108)).coerceAtLeast(dp(84))
        val h = (root?.height?.takeIf { it > 0 } ?: root?.measuredHeight ?: dp(48)).coerceAtLeast(dp(44))
        val startX = win.attributes.x
        val startY = win.attributes.y
        val endX = (targetCX - w / 2f).roundToInt()
        val endY = (targetCY - h / 2f).roundToInt()
        val dx = endX - startX
        val dy = endY - startY
        val startAlpha = win.attributes.alpha

        val scaleTarget = HyperMaterialHelper.resolveScaleTargetView(win)
        scaleTarget.resetPivot()
        scaleTarget.animate().cancel()
        scaleTarget.animate()
            .setStartDelay(0L)
            .scaleX(0.18f)
            .scaleY(0.18f)
            .setDuration(OverlayDesignTokens.SUCTION_EXIT_MS)
            .setInterpolator(OverlayDesignTokens.effectsSuctionInterpolator())
            .start()

        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = OverlayDesignTokens.SUCTION_EXIT_MS
            interpolator = OverlayDesignTokens.effectsSuctionInterpolator()
            addUpdateListener { a ->
                if (!dlg.isShowing || !win.decorView.isAttachedToWindow) return@addUpdateListener
                val f = a.animatedFraction
                val lp = win.attributes
                lp.x = (startX + dx * f).roundToInt()
                lp.y = (startY + dy * f).roundToInt()
                lp.alpha = startAlpha * (1f - f)
                runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    runningAnimators.remove(this@apply)
                    if (cancelled) return
                    dismissTempDragCardImmediate()
                    onEnd()
                }
            })
        }
        runningAnimators.add(anim)
        anim.start()
    }

    private fun dismissTempDragCardImmediate() {
        tempDragExiting = true
        tempDragGeneration++
        cancelPendingTempDragFrame()
        LiveBackdropLumaClient.unwatch(appContext, LiveBackdropLumaClient.WATCH_DRAG_CARD)
        tempDragTextColorAnim?.cancel()
        tempDragTextColorAnim = null
        tempDragDialog?.let { dlg ->
            dlg.window?.let { HyperMaterialHelper.resolveScaleTargetView(it).animate().cancel() }
            dialogAnimators.remove(dlg)?.cancel()
            runCatching { dlg.dismiss() }
        }
        tempDragRoot?.animate()?.cancel()
        tempDragRoot?.removeCallbacks(tempDragTiltSettleRunnable)
        lastTempDragX = Int.MIN_VALUE
        currentTempDragTiltDeg = 0f
        tempDragDialog = null
        tempDragRoot = null
        tempDragTextView = null
        tempDragTextUseLight = null
        tempDragHoveringDock = false
    }

    private fun animatePanelsAlpha(targetAlpha: Float, durationMs: Long) {
        val hoverInterp = OverlayDesignTokens.effectsHoverInterpolator()
        topDialog?.let { dlg ->
            if (dlg.isShowing) {
                val cur = dlg.window?.attributes?.alpha ?: 1f
                animateDialogWindow(dlg, null, null, null, null, cur, targetAlpha, durationMs, hoverInterp)
            }
        }
        bottomDialog?.let { dlg ->
            if (dlg.isShowing && bottomVisible) {
                val cur = dlg.window?.attributes?.alpha ?: 1f
                animateDialogWindow(dlg, null, null, null, null, cur, targetAlpha, durationMs, hoverInterp)
            }
        }
    }

    private fun createPanelDialog(
        touchable: Boolean = true,
        noLimits: Boolean = false,
        windowTitle: String = "HyperHaloBigBang"
    ): Dialog {
        return Dialog(appContext, android.R.style.Theme_Translucent_NoTitleBar).apply {
            setCancelable(false)
            window?.let { win ->
                win.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
                var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                    WindowManager.LayoutParams.FLAG_SPLIT_TOUCH
                if (!touchable) {
                    flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                }
                if (noLimits) {
                    flags = flags or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                }
                win.addFlags(flags)
                win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                win.attributes = win.attributes.apply {
                    title = windowTitle
                    OverlayDesignTokens.configureEdgeToEdgeWindow(this)
                }
            }
        }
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
        if (OverlayDesignTokens.isReducedMotion()) {
            val win = dialog.window
            if (win != null && dialog.isShowing && win.decorView.isAttachedToWindow) {
                val lp = win.attributes
                if (fromX != null && toX != null) lp.x = toX
                if (fromY != null && toY != null) lp.y = toY
                lp.alpha = toAlpha.coerceIn(0f, 1f)
                runCatching { windowManager?.updateViewLayout(win.decorView, lp) }
            }
            onEnd?.invoke()
            return
        }
        val alphaInterp = if (toAlpha >= fromAlpha) enterInterpolator else exitInterpolator
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            this.interpolator = interpolator
            var cancelled = false
            addUpdateListener { anim ->
                val win = dialog.window ?: return@addUpdateListener
                if (!dialog.isShowing || !win.decorView.isAttachedToWindow) return@addUpdateListener
                val f = anim.animatedValue as Float
                val alphaFrac = alphaInterp.getInterpolation(anim.animatedFraction)
                val lp = win.attributes
                if (fromX != null && toX != null) {
                    lp.x = (fromX + (toX - fromX) * f).roundToInt()
                }
                if (fromY != null && toY != null) {
                    lp.y = (fromY + (toY - fromY) * f).roundToInt()
                }
                lp.alpha = (fromAlpha + (toAlpha - fromAlpha) * alphaFrac).coerceIn(0f, 1f)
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
        clearFocusHighlightIfNeeded()
        previewScrollToEnd = currentIndex >= anchorIndex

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
                    animateChipToggle(chip, nowSelected)
                }
            }
        }

        syncHeaderActionButtons(animate = true)
        relayoutTopCardIfNeeded()
        val joined = currentSelectedText
        syncCardLayout(joined, animate = true)
        onSelectionChanged(joined, baseText)
        return true
    }

    private inner class WrapChipLayout(context: Context) : ViewGroup(context) {
        private val horizontalSpacing = dp(6)
        private val verticalSpacing = dp(7)
        private val paragraphSpacing = dp(24)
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
        private var lastSweepHapticMs = 0L
        private var lastTouchRawX = 0f
        private var lastTouchRawY = 0f

        private fun performSweepTickHaptic() {
            val nowMs = SystemClock.uptimeMillis()
            if (nowMs - lastSweepHapticMs >= SWEEP_HAPTIC_DEBOUNCE_MS) {
                lastSweepHapticMs = nowMs
                OverlayDesignTokens.performHaptic(this, OverlayDesignTokens.HapticTier.TICK, force = true)
            }
        }
        private var sweepEdgeScrollRunning = false
        private val sweepHoldRunnable = Runnable {
            if (!dismissed && gestureMode == GestureMode.PENDING && downChipIndex >= 0) {
                gestureMode = GestureMode.SWEEP
                parent?.requestDisallowInterceptTouchEvent(true)
                OverlayDesignTokens.performHaptic(this, OverlayDesignTokens.HapticTier.TICK, force = true)
                lastSweptChipIndex = downChipIndex
                applySweepRange(downChipIndex, downChipIndex, sweepTargetSelect, preSweepSelected)
                updateSweepEdgeScroll(lastTouchRawY)
            }
        }
        private val sweepScrollLoc = IntArray(2)
        private val sweepEdgeScrollCallback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (!sweepEdgeScrollRunning || dismissed || gestureMode != GestureMode.SWEEP) {
                    sweepEdgeScrollRunning = false
                    return
                }
                val sv = topScrollView ?: run {
                    sweepEdgeScrollRunning = false
                    return
                }
                sv.getLocationOnScreen(sweepScrollLoc)
                val edgeZone = dp(44).toFloat()
                val step = computeSweepAutoScrollStepPx(
                    touchRawY = lastTouchRawY,
                    viewTopOnScreen = sweepScrollLoc[1],
                    viewHeight = sv.height,
                    edgeZonePx = edgeZone,
                    canScrollUp = sv.canScrollVertically(-1),
                    canScrollDown = sv.canScrollVertically(1),
                    density = appContext.resources.displayMetrics.density
                )
                if (step != 0) {
                    sv.scrollBy(0, step)
                    val localX = if (mode == BigBangMode.SENTENCE) {
                        width / 2f
                    } else {
                        (lastTouchRawX - sweepScrollLoc[0]).coerceIn(
                            paddingLeft.toFloat(),
                            (width - paddingRight).coerceAtLeast(paddingLeft).toFloat()
                        )
                    }
                    val localY = (lastTouchRawY - sweepScrollLoc[1] + sv.scrollY).coerceIn(
                        paddingTop.toFloat(),
                        (height - paddingBottom).coerceAtLeast(paddingTop).toFloat()
                    )
                    val hit = hitTestChipIndex(localX, localY).takeIf { it >= 0 }
                        ?: findNearestChipIndex(localX, localY)
                    if (hit >= 0 && hit != lastSweptChipIndex) {
                        lastSweptChipIndex = hit
                        if (applySweepRange(downChipIndex, hit, sweepTargetSelect, preSweepSelected)) {
                            performSweepTickHaptic()
                        }
                    }
                    Choreographer.getInstance().postFrameCallback(this)
                } else {
                    sweepEdgeScrollRunning = false
                }
            }
        }

        fun cancelSentenceAssist() {
            removeCallbacks(sweepHoldRunnable)
            if (sweepEdgeScrollRunning) {
                sweepEdgeScrollRunning = false
                Choreographer.getInstance().removeFrameCallback(sweepEdgeScrollCallback)
            }
        }

        private fun updateSweepEdgeScroll(rawY: Float) {
            if (gestureMode != GestureMode.SWEEP) {
                if (sweepEdgeScrollRunning) {
                    sweepEdgeScrollRunning = false
                    Choreographer.getInstance().removeFrameCallback(sweepEdgeScrollCallback)
                }
                return
            }
            val sv = topScrollView ?: return
            sv.getLocationOnScreen(sweepScrollLoc)
            val edgeZone = dp(44).toFloat()
            val step = computeSweepAutoScrollStepPx(
                touchRawY = rawY,
                viewTopOnScreen = sweepScrollLoc[1],
                viewHeight = sv.height,
                edgeZonePx = edgeZone,
                canScrollUp = sv.canScrollVertically(-1),
                canScrollDown = sv.canScrollVertically(1),
                density = appContext.resources.displayMetrics.density
            )
            if (step != 0 && !sweepEdgeScrollRunning) {
                sweepEdgeScrollRunning = true
                Choreographer.getInstance().postFrameCallback(sweepEdgeScrollCallback)
            } else if (step == 0 && sweepEdgeScrollRunning) {
                sweepEdgeScrollRunning = false
                Choreographer.getInstance().removeFrameCallback(sweepEdgeScrollCallback)
            }
        }

        private fun paragraphOf(child: View): Int {
            val tokenIdx = (child.tag as? Int) ?: -1
            return tokens.getOrNull(tokenIdx)?.paragraphIndex ?: 0
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val widthMode = MeasureSpec.getMode(widthMeasureSpec)
            val maxWidth = MeasureSpec.getSize(widthMeasureSpec)
            val availWidth = (maxWidth - paddingLeft - paddingRight).coerceAtLeast(1)

            if (mode == BigBangMode.SENTENCE) {
                val sentenceParagraphGap = dp(14)
                var totalHeight = 0
                var prevParagraph = -1
                var visibleCount = 0
                val childWidthSpec = MeasureSpec.makeMeasureSpec(availWidth, MeasureSpec.EXACTLY)
                val childHeightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                for (i in 0 until childCount) {
                    val child = getChildAt(i)
                    if (child.visibility == View.GONE) continue
                    child.measure(childWidthSpec, childHeightSpec)
                    val para = paragraphOf(child)
                    if (visibleCount > 0) {
                        totalHeight += if (prevParagraph >= 0 && para != prevParagraph) {
                            sentenceParagraphGap
                        } else {
                            verticalSpacing
                        }
                    }
                    totalHeight += child.measuredHeight
                    prevParagraph = para
                    visibleCount++
                }
                setMeasuredDimension(maxWidth, totalHeight + paddingTop + paddingBottom)
                return
            }

            var lineWidth = 0
            var maxLineWidth = 0
            var lineHeight = 0
            var totalHeight = 0
            var prevParagraph = -1
            var didWrap = false

            val childWidthSpec = MeasureSpec.makeMeasureSpec(availWidth, MeasureSpec.AT_MOST)
            val childHeightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == View.GONE) continue
                child.measure(childWidthSpec, childHeightSpec)
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                val para = paragraphOf(child)

                if (lineWidth > 0 && prevParagraph >= 0 && para != prevParagraph) {
                    maxLineWidth = maxOf(maxLineWidth, lineWidth)
                    totalHeight += lineHeight + paragraphSpacing
                    lineWidth = cw
                    lineHeight = ch
                } else if (lineWidth > 0 && lineWidth + horizontalSpacing + cw > availWidth) {
                    maxLineWidth = maxOf(maxLineWidth, lineWidth)
                    didWrap = true
                    totalHeight += lineHeight + verticalSpacing
                    lineWidth = cw
                    lineHeight = ch
                } else {
                    if (lineWidth > 0) lineWidth += horizontalSpacing
                    lineWidth += cw
                    lineHeight = maxOf(lineHeight, ch)
                }
                prevParagraph = para
            }
            maxLineWidth = maxOf(maxLineWidth, lineWidth)
            totalHeight += lineHeight
            val measuredW = if (widthMode == MeasureSpec.AT_MOST && !didWrap) {
                (maxLineWidth + paddingLeft + paddingRight).coerceIn(1, maxWidth)
            } else {
                maxWidth
            }
            setMeasuredDimension(measuredW, totalHeight + paddingTop + paddingBottom)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val availWidth = (r - l - paddingLeft - paddingRight).coerceAtLeast(1)
            if (mode == BigBangMode.SENTENCE) {
                val sentenceParagraphGap = dp(14)
                var y = paddingTop
                var prevParagraph = -1
                var visibleCount = 0
                for (i in 0 until childCount) {
                    val child = getChildAt(i)
                    if (child.visibility == View.GONE) continue
                    val para = paragraphOf(child)
                    if (visibleCount > 0) {
                        y += if (prevParagraph >= 0 && para != prevParagraph) {
                            sentenceParagraphGap
                        } else {
                            verticalSpacing
                        }
                    }
                    val targetH = child.measuredHeight
                    child.layout(paddingLeft, y, paddingLeft + availWidth, y + targetH)
                    y += targetH
                    prevParagraph = para
                    visibleCount++
                }
                return
            }
            val rows = mutableListOf<MutableList<View>>()
            val rowParagraphs = mutableListOf<Int>()
            var currentRow = mutableListOf<View>()
            var currentParagraph = -1
            var rowWidth = 0

            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == View.GONE) continue
                val cw = child.measuredWidth
                val para = paragraphOf(child)
                val paragraphChanged = currentRow.isNotEmpty() && currentParagraph >= 0 && para != currentParagraph
                if (paragraphChanged || (currentRow.isNotEmpty() && rowWidth + horizontalSpacing + cw > availWidth)) {
                    rows += currentRow
                    rowParagraphs += currentParagraph
                    currentRow = mutableListOf(child)
                    currentParagraph = para
                    rowWidth = cw
                } else {
                    if (currentRow.isNotEmpty()) rowWidth += horizontalSpacing
                    currentRow += child
                    currentParagraph = para
                    rowWidth += cw
                }
            }
            if (currentRow.isNotEmpty()) {
                rows += currentRow
                rowParagraphs += currentParagraph
            }

            var y = paddingTop
            rows.forEachIndexed { rowIndex, row ->
                val nextPara = rowParagraphs.getOrNull(rowIndex + 1)
                val followedByParagraphBreak = nextPara != null && nextPara != rowParagraphs[rowIndex]
                val isWrappedRow = rowIndex < rows.lastIndex && !followedByParagraphBreak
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
                y += rowHeight + if (followedByParagraphBreak) paragraphSpacing else verticalSpacing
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

        private fun findNearestChipIndex(x: Float, y: Float): Int {
            var bestIdx = -1
            var bestDist = Float.MAX_VALUE
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility != View.VISIBLE) continue
                val cx = (child.left + child.right) * 0.5f
                val cy = (child.top + child.bottom) * 0.5f
                val dy = abs(y - cy) * 2.2f
                val dx = abs(x - cx)
                val score = dx + dy
                if (score < bestDist) {
                    bestDist = score
                    bestIdx = (child.tag as? Int) ?: -1
                }
            }
            return bestIdx
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val hit = hitTestChipIndex(event.x, event.y)
                    if (hit < 0) return false
                    clearFocusHighlightIfNeeded()
                    downX = event.x
                    downY = event.y
                    lastTouchRawX = event.rawX
                    lastTouchRawY = event.rawY
                    downChipIndex = hit
                    sweepTargetSelect = hit !in selectedIndices
                    preSweepSelected = selectedIndices.toSet()
                    gestureMode = GestureMode.PENDING
                    lastSweptChipIndex = -1
                    if (!OverlayDesignTokens.isReducedMotion()) {
                        chipViews[hit]?.let { chip ->
                            chip.animate().cancel()
                            chip.animate()
                                .scaleX(0.93f)
                                .scaleY(0.93f)
                                .setDuration(OverlayDesignTokens.PRESS_DOWN_MS)
                                .setInterpolator(OverlayDesignTokens.effectsPressDownInterpolator())
                                .start()
                        }
                    }
                    val sv = topScrollView
                    val scrollable = sv != null && (sv.canScrollVertically(1) || sv.canScrollVertically(-1))
                    if (scrollable) {
                        postDelayed(sweepHoldRunnable, 180L)
                    }
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    lastTouchRawX = event.rawX
                    lastTouchRawY = event.rawY
                    val dx = abs(event.x - downX)
                    val dy = abs(event.y - downY)
                    when (gestureMode) {
                        GestureMode.PENDING -> {
                            val sv = topScrollView
                            val scrollable = sv != null && (sv.canScrollVertically(1) || sv.canScrollVertically(-1))
                            if (!scrollable && (dy > sweepSlop || dx > sweepSlop)) {
                                removeCallbacks(sweepHoldRunnable)
                                gestureMode = GestureMode.SWEEP
                                parent?.requestDisallowInterceptTouchEvent(true)
                                val cur = hitTestChipIndex(event.x, event.y).takeIf { it >= 0 } ?: downChipIndex
                                lastSweptChipIndex = cur
                                if (applySweepRange(downChipIndex, cur, sweepTargetSelect, preSweepSelected)) {
                                    performSweepTickHaptic()
                                }
                            } else if (scrollable && dx > sweepSlop && dx >= dy * 0.85f) {
                                removeCallbacks(sweepHoldRunnable)
                                gestureMode = GestureMode.SWEEP
                                parent?.requestDisallowInterceptTouchEvent(true)
                                val cur = hitTestChipIndex(event.x, event.y).takeIf { it >= 0 } ?: downChipIndex
                                lastSweptChipIndex = cur
                                if (applySweepRange(downChipIndex, cur, sweepTargetSelect, preSweepSelected)) {
                                    performSweepTickHaptic()
                                }
                                updateSweepEdgeScroll(event.rawY)
                            } else if (scrollable && dy > sweepSlop && dy > dx * 1.15f) {
                                removeCallbacks(sweepHoldRunnable)
                                restoreChipScale(downChipIndex, animate = true)
                                gestureMode = GestureMode.SCROLL
                                parent?.requestDisallowInterceptTouchEvent(false)
                                return false
                            }
                        }

                        GestureMode.SWEEP -> {
                            val hit = hitTestChipIndex(event.x, event.y).takeIf { it >= 0 }
                                ?: findNearestChipIndex(event.x, event.y)
                            if (hit >= 0 && hit != lastSweptChipIndex) {
                                lastSweptChipIndex = hit
                                if (applySweepRange(downChipIndex, hit, sweepTargetSelect, preSweepSelected)) {
                                    performSweepTickHaptic()
                                }
                            }
                            updateSweepEdgeScroll(event.rawY)
                        }

                        else -> return false
                    }
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    cancelSentenceAssist()
                    val toggled = gestureMode == GestureMode.PENDING &&
                        downChipIndex >= 0 &&
                        setChipSelected(downChipIndex, sweepTargetSelect)
                    if (toggled) {
                        OverlayDesignTokens.performHaptic(this, OverlayDesignTokens.HapticTier.TICK)
                    }
                    resetGesture(restoreDownChip = !toggled)
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    cancelSentenceAssist()
                    resetGesture()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun restoreChipScale(index: Int, animate: Boolean) {
            if (index < 0) return
            chipViews[index]?.let { chip ->
                chip.animate().cancel()
                if (!animate || OverlayDesignTokens.isReducedMotion()) {
                    chip.scaleX = 1f
                    chip.scaleY = 1f
                } else if (abs(chip.scaleX - 1f) > 0.005f || abs(chip.scaleY - 1f) > 0.005f) {
                    chip.animate()
                        .setStartDelay(0L)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(OverlayDesignTokens.PRESS_RELEASE_MS)
                        .setInterpolator(OverlayDesignTokens.spatialPressReleaseSpring())
                        .start()
                }
            }
        }

        fun resetGesture(restoreDownChip: Boolean = true) {
            cancelSentenceAssist()
            if (restoreDownChip && downChipIndex >= 0) {
                restoreChipScale(downChipIndex, animate = true)
            }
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
        ).roundToInt()

    companion object {
        private const val MAX_BIGBANG_CHARS = 4000
        private const val SWEEP_HAPTIC_DEBOUNCE_MS = 48L
        private const val GLASS_BLUR_COALESCE_MS = 64L

        // Pre-parsed chip color constants (eliminates Color.parseColor per chip toggle at 120Hz)
        private const val CHIP_URL_SEL_BG_LIGHT_INK = 0x5238BDF8
        private const val CHIP_URL_SEL_BG_DARK_INK = 0x523B82F6
        private const val CHIP_URL_SEL_STROKE_LIGHT_INK = 0xCC7DD3FC.toInt()
        private const val CHIP_URL_SEL_STROKE_DARK_INK = 0xCC60A5FA.toInt()
        private const val CHIP_URL_SEL_TEXT_LIGHT_INK = 0xFFF0F9FF.toInt()
        private const val CHIP_URL_SEL_TEXT_DARK_INK = 0xFF1E40AF.toInt()
        private const val CHIP_URL_IDLE_BG_LIGHT_INK = 0x2938BDF8
        private const val CHIP_URL_IDLE_BG_DARK_INK = 0x222563EB
        private const val CHIP_URL_IDLE_STROKE_LIGHT_INK = 0x6638BDF8
        private const val CHIP_URL_IDLE_STROKE_DARK_INK = 0x592563EB
        private const val CHIP_URL_IDLE_TEXT_LIGHT_INK = 0xFF7DD3FC.toInt()
        private const val CHIP_URL_IDLE_TEXT_DARK_INK = 0xFF1D4ED8.toInt()
        private const val CHIP_SEL_BG_LIGHT_INK = 0x52FFFFFF
        private const val CHIP_SEL_BG_DARK_INK = 0xF2FFFFFF.toInt()
        private const val CHIP_SEL_STROKE_LIGHT_INK = 0x80FFFFFF.toInt()
        private const val CHIP_SEL_STROKE_DARK_INK = 0x3814171F
        private const val CHIP_IDLE_BG_LIGHT_INK = 0x1FFFFFFF
        private const val CHIP_IDLE_BG_DARK_INK = 0x1A14171F
        private const val CHIP_IDLE_TEXT_LIGHT_INK = 0xD6FFFFFF.toInt()
        private const val CHIP_IDLE_TEXT_DARK_INK = 0xDE14171F.toInt()
        private const val CHIP_SHADOW_DARK_INK = 0x1F000000

        internal data class ModeHeaderPalette(
            val trackBg: Int,
            val trackStroke: Int,
            val pillBg: Int,
            val pillStroke: Int,
            val selectedText: Int,
            val unselectedText: Int,
            val textShadow: Int,
            val divider: Int
        )

        internal fun resolveModeHeaderPalette(useLightInk: Boolean): ModeHeaderPalette {
            return if (useLightInk) {
                ModeHeaderPalette(
                    trackBg = 0x29FFFFFF,
                    trackStroke = 0x30FFFFFF,
                    pillBg = 0x57FFFFFF,
                    pillStroke = 0x80FFFFFF.toInt(),
                    selectedText = OverlayDesignTokens.DARK_PRIMARY_INK,
                    unselectedText = 0xCCFFFFFF.toInt(),
                    textShadow = 0x4D000000,
                    divider = OverlayDesignTokens.DARK_DIVIDER
                )
            } else {
                ModeHeaderPalette(
                    trackBg = 0x2414171F,
                    trackStroke = 0x2214171F,
                    pillBg = 0xF5FFFFFF.toInt(),
                    pillStroke = 0x3814171F,
                    selectedText = OverlayDesignTokens.LIGHT_PRIMARY_INK,
                    unselectedText = 0xAD14171F.toInt(),
                    textShadow = Color.TRANSPARENT,
                    divider = OverlayDesignTokens.LIGHT_DIVIDER
                )
            }
        }

        internal fun computeSweepAutoScrollStepPx(
            touchRawY: Float,
            viewTopOnScreen: Int,
            viewHeight: Int,
            edgeZonePx: Float,
            canScrollUp: Boolean,
            canScrollDown: Boolean,
            density: Float
        ): Int {
            if (viewHeight <= 0 || edgeZonePx <= 1f || density <= 0f) return 0
            val topEdge = viewTopOnScreen + edgeZonePx
            val bottomEdge = viewTopOnScreen + viewHeight - edgeZonePx
            return when {
                touchRawY < topEdge && canScrollUp -> {
                    val t = ((topEdge - touchRawY) / edgeZonePx).coerceIn(0f, 1.8f)
                    -(4f * density + t * 8f * density).roundToInt().coerceAtLeast(1)
                }
                touchRawY > bottomEdge && canScrollDown -> {
                    val t = ((touchRawY - bottomEdge) / edgeZonePx).coerceIn(0f, 1.8f)
                    (4f * density + t * 8f * density).roundToInt().coerceAtLeast(1)
                }
                else -> 0
            }
        }

        internal fun shouldRelayoutTopCard(
            currentW: Int,
            currentH: Int,
            nextW: Int,
            nextH: Int
        ): Boolean = nextW != currentW || nextH != currentH

        internal fun computeHorizontalBounds(
            activeSide: PortalSide,
            screenW: Int,
            dockLeftOnScreen: Int,
            dockWidth: Int,
            restingDockMarginPx: Int,
            fallbackDockWidthPx: Int,
            dockGapPx: Int,
            outerMarginPx: Int,
            minCardWidthPx: Int
        ): Pair<Int, Int> {
            val effectiveDockW = if (dockWidth > 0) dockWidth else fallbackDockWidthPx
            return if (activeSide == PortalSide.RIGHT) {
                val settledDockLeft = screenW - restingDockMarginPx - effectiveDockW
                val safeDockLeft = if (dockWidth > 0 && dockLeftOnScreen >= screenW / 2) {
                    minOf(dockLeftOnScreen, settledDockLeft)
                } else {
                    settledDockLeft
                }
                val maxW = (safeDockLeft - dockGapPx - outerMarginPx).coerceAtLeast(minCardWidthPx)
                outerMarginPx to maxW
            } else {
                val settledDockRight = restingDockMarginPx + effectiveDockW
                val safeDockRight = if (dockWidth > 0 && dockLeftOnScreen >= 0 && dockLeftOnScreen + effectiveDockW <= screenW / 2) {
                    maxOf(dockLeftOnScreen + effectiveDockW, settledDockRight)
                } else {
                    settledDockRight
                }
                val baseX = (safeDockRight + dockGapPx).coerceAtLeast(outerMarginPx)
                val maxW = (screenW - baseX - outerMarginPx).coerceAtLeast(minCardWidthPx)
                baseX to maxW
            }
        }
    }
}
