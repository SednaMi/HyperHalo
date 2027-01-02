package com.hyperhalo.xposed

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pure-Kotlin state machine detecting a firm screen press via short, touch-gated
 * barometer (`Sensor.TYPE_PRESSURE`) delta spikes on sealed (IP68) devices.
 */
class BarometerPressTracker(
    val minHoldMs: Long = 45L,
    val maxHoldMs: Long = 1600L,
    val cooldownMs: Long = 1100L,
    val maxSaneDeltaHpa: Float = 15.0f
) {
    sealed class Action {
        object None : Action()
        data class StartSampling(val generation: Int, val maxHoldMs: Long) : Action()
        object StopSampling : Action()
        data class PressProgress(
            val generation: Int,
            val progress: Float,
            val anchorX: Float,
            val anchorY: Float,
            val isInitial: Boolean = false
        ) : Action()
        data class PressCancel(val generation: Int) : Action()
        data class FireTrigger(
            val generation: Int,
            val deltaHpa: Float,
            val anchorX: Float = -1f,
            val anchorY: Float = -1f
        ) : Action()
    }

    private var tracking: Boolean = false
    private var generation: Int = 0
    private var anchorX: Float = 0f
    private var anchorY: Float = 0f
    private var downTimeMs: Long = 0L
    private var lastTriggerMs: Long = -1L
    private var sampleCount: Int = 0
    private var baselineHpa: Float = Float.NaN
    private var consecutiveAbove: Int = 0
    private var lastDeltaHpa: Float = 0f
    private var feedbackActive: Boolean = false
    private var lastReportedProgress: Float = 0f
    private var lastProgressSentMs: Long = 0L

    fun isTracking(): Boolean = tracking

    fun isFeedbackActive(): Boolean = feedbackActive

    fun onTouch(
        actionMasked: Int,
        pointerCount: Int,
        x: Float,
        y: Float,
        screenW: Int,
        screenH: Int,
        bottomExcludePx: Float,
        slopPx: Float,
        nowMs: Long,
        cooldownOverrideMs: Long? = null
    ): Action {
        return when (actionMasked) {
            ACTION_DOWN -> {
                val effectiveCooldownMs = cooldownOverrideMs ?: cooldownMs
                val cooldownOk = lastTriggerMs < 0L || (nowMs - lastTriggerMs) >= effectiveCooldownMs
                val insideAllowedArea = screenW > 0 && screenH > 0 && y < screenH - bottomExcludePx
                if (pointerCount == 1 && insideAllowedArea && cooldownOk) {
                    tracking = true
                    generation += 1
                    anchorX = x
                    anchorY = y
                    downTimeMs = nowMs
                    sampleCount = 0
                    baselineHpa = Float.NaN
                    consecutiveAbove = 0
                    lastDeltaHpa = 0f
                    feedbackActive = false
                    lastReportedProgress = 0f
                    lastProgressSentMs = 0L
                    Action.StartSampling(generation, maxHoldMs)
                } else {
                    val wasTracking = tracking
                    clearState()
                    if (wasTracking) Action.StopSampling else Action.None
                }
            }

            ACTION_MOVE -> {
                if (!tracking) return Action.None
                if (pointerCount != 1 || hypot(x - anchorX, y - anchorY) > slopPx) {
                    clearState()
                    Action.StopSampling
                } else {
                    Action.None
                }
            }

            ACTION_UP,
            ACTION_CANCEL,
            ACTION_POINTER_DOWN -> {
                if (!tracking) return Action.None
                clearState()
                Action.StopSampling
            }

            else -> Action.None
        }
    }

    fun onPressureSample(
        generation: Int,
        hPa: Float,
        thresholdHpa: Float,
        nowMs: Long
    ): Action {
        if (!tracking || this.generation != generation || !hPa.isFinite() || hPa <= 0f) {
            return Action.None
        }
        val elapsed = nowMs - downTimeMs
        if (elapsed > maxHoldMs) {
            clearState()
            return Action.StopSampling
        }

        sampleCount += 1
        if (sampleCount == 1) {
            baselineHpa = hPa
            return Action.None
        }
        if (consecutiveAbove == 0 && hPa < baselineHpa) {
            baselineHpa = hPa
        }

        val delta = hPa - baselineHpa
        if (delta > maxSaneDeltaHpa) {
            return Action.None
        }

        val safeThreshold = thresholdHpa.coerceIn(0.20f, 1.50f)
        if (delta >= safeThreshold) {
            consecutiveAbove += 1
            val fastSpike = delta >= safeThreshold * 1.25f && lastDeltaHpa >= safeThreshold * 0.20f
            if (elapsed >= minHoldMs && (consecutiveAbove >= 2 || fastSpike)) {
                val fireX = anchorX
                val fireY = anchorY
                lastTriggerMs = nowMs
                clearState()
                return Action.FireTrigger(generation, delta, fireX, fireY)
            }
        } else {
            consecutiveAbove = 0
        }
        lastDeltaHpa = delta

        val engageDelta = computeFeedbackEngageDelta(safeThreshold)
        val disengageDelta = computeFeedbackDisengageDelta(safeThreshold)
        if (!feedbackActive) {
            if (delta >= engageDelta) {
                val progress = computeFeedbackProgress(delta, engageDelta, safeThreshold)
                feedbackActive = true
                lastReportedProgress = progress
                lastProgressSentMs = nowMs
                return Action.PressProgress(generation, progress, anchorX, anchorY, isInitial = true)
            }
        } else {
            if (delta < disengageDelta) {
                feedbackActive = false
                lastReportedProgress = 0f
                lastProgressSentMs = 0L
                return Action.PressCancel(generation)
            }
            val progress = computeFeedbackProgress(delta, engageDelta, safeThreshold)
            val reachedFull = progress >= 0.99f && lastReportedProgress < 0.99f
            val movedEnough = abs(progress - lastReportedProgress) >= FEEDBACK_MIN_STEP
            val intervalOk = (nowMs - lastProgressSentMs) >= FEEDBACK_MIN_INTERVAL_MS
            if (reachedFull || (intervalOk && movedEnough)) {
                lastReportedProgress = progress
                lastProgressSentMs = nowMs
                return Action.PressProgress(generation, progress, anchorX, anchorY, isInitial = false)
            }
        }
        return Action.None
    }

    fun onTimeout(generation: Int): Action {
        if (!tracking || this.generation != generation) return Action.None
        clearState()
        return Action.StopSampling
    }

    fun reset(): Action {
        if (!tracking) return Action.None
        clearState()
        return Action.StopSampling
    }

    private fun clearState() {
        tracking = false
        anchorX = 0f
        anchorY = 0f
        downTimeMs = 0L
        sampleCount = 0
        baselineHpa = Float.NaN
        consecutiveAbove = 0
        lastDeltaHpa = 0f
        feedbackActive = false
        lastReportedProgress = 0f
        lastProgressSentMs = 0L
    }

    companion object {
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1
        const val ACTION_MOVE = 2
        const val ACTION_CANCEL = 3
        const val ACTION_POINTER_DOWN = 5

        const val DEFAULT_THRESHOLD_HPA = 0.45f
        const val LIGHT_THRESHOLD_HPA = 0.30f
        const val HEAVY_THRESHOLD_HPA = 0.70f

        const val MODE_REGION_CAPTURE = "REGION_CAPTURE"
        const val MODE_DIRECT_CAPTURE = "DIRECT_CAPTURE"
        const val MULTI_COLLECT_COOLDOWN_MS = 520L

        const val FEEDBACK_ENGAGE_RATIO = 0.28f
        const val FEEDBACK_DISENGAGE_RATIO = 0.14f
        const val FEEDBACK_MIN_DELTA_HPA = 0.08f
        const val FEEDBACK_MIN_STEP = 0.04f
        const val FEEDBACK_MIN_INTERVAL_MS = 16L

        internal fun computeFeedbackEngageDelta(safeThreshold: Float): Float =
            maxOf(safeThreshold * FEEDBACK_ENGAGE_RATIO, FEEDBACK_MIN_DELTA_HPA)

        internal fun computeFeedbackDisengageDelta(safeThreshold: Float): Float =
            minOf(safeThreshold * FEEDBACK_DISENGAGE_RATIO, computeFeedbackEngageDelta(safeThreshold) * 0.55f)

        internal fun computeFeedbackProgress(
            delta: Float,
            engageDelta: Float,
            safeThreshold: Float
        ): Float {
            val denom = (safeThreshold - engageDelta).coerceAtLeast(0.05f)
            val raw = ((delta - engageDelta) / denom).coerceIn(0f, 1f)
            return (0.08f + raw * 0.92f).coerceIn(0f, 1f)
        }
    }
}

/**
 * Pure-Kotlin state machine detecting barometer firm re-presses during an active pointer session
 * (while the primary finger keeps holding a lifted card) to collect additional targets without
 * lifting the primary finger:
 *
 * 1. Secondary finger down (`onSecondaryDown`): arms immediately so pressing firmly on a target
 *    with the other hand collects it before lift; cancels immediately if the secondary finger
 *    starts swiping (> slopPx).
 * 2. Primary finger stationary (`onPrimaryTouch` / `checkStationaryArm`): after the primary finger
 *    has either relocated away from the last captured position (or the secondary finger scrolled
 *    new content underneath it) and then settles motionless for [stationaryDelayMs] (and after
 *    [cooldownMs] since session start or last trigger), arms barometer sampling so pressing firmly
 *    with the holding finger collects the target underneath it.
 */
class BarometerRepressTracker(
    val stationaryDelayMs: Long = 110L,
    val minHoldMs: Long = 40L,
    val maxArmMs: Long = 8000L,
    val secondaryMaxArmMs: Long = 1600L,
    val cooldownMs: Long = BarometerPressTracker.MULTI_COLLECT_COOLDOWN_MS,
    val maxSaneDeltaHpa: Float = 15.0f
) {
    sealed class Action {
        object None : Action()
        data class StartSampling(val generation: Int, val maxHoldMs: Long) : Action()
        object StopSampling : Action()
        data class PressProgress(
            val generation: Int,
            val progress: Float,
            val x: Float,
            val y: Float,
            val isSecondary: Boolean,
            val isInitial: Boolean = false
        ) : Action()
        data class PressCancel(val generation: Int) : Action()
        data class FireCollect(
            val generation: Int,
            val deltaHpa: Float,
            val x: Float,
            val y: Float,
            val isSecondary: Boolean
        ) : Action()
    }

    private var sessionActive: Boolean = false
    private var armed: Boolean = false
    private var armedForSecondary: Boolean = false
    private var secondaryActive: Boolean = false
    private var generation: Int = 0
    private var anchorX: Float = -1f
    private var anchorY: Float = -1f
    private var primaryX: Float = -1f
    private var primaryY: Float = -1f
    private var lastCapturedPrimaryX: Float = -1f
    private var lastCapturedPrimaryY: Float = -1f
    private var primaryMovedSinceLastCapture: Boolean = false
    private var primaryStillSinceMs: Long = 0L
    private var armStartMs: Long = 0L
    private var cooldownUntilMs: Long = 0L
    private var sampleCount: Int = 0
    private var baselineHpa: Float = Float.NaN
    private var consecutiveAbove: Int = 0
    private var lastDeltaHpa: Float = 0f
    private var feedbackActive: Boolean = false
    private var lastReportedProgress: Float = 0f
    private var lastProgressSentMs: Long = 0L

    fun isArmed(): Boolean = armed

    fun isSessionActive(): Boolean = sessionActive

    fun isFeedbackActive(): Boolean = feedbackActive

    fun onSessionStarted(
        x: Float,
        y: Float,
        nowMs: Long,
        requireRelocationBeforePrimaryArm: Boolean = true
    ): Long {
        clearArm()
        sessionActive = true
        secondaryActive = false
        primaryX = x
        primaryY = y
        lastCapturedPrimaryX = x
        lastCapturedPrimaryY = y
        primaryMovedSinceLastCapture = !requireRelocationBeforePrimaryArm
        primaryStillSinceMs = nowMs
        cooldownUntilMs = nowMs + cooldownMs
        return nextArmDelayMs(nowMs)
    }

    fun onPrimaryTouch(
        x: Float,
        y: Float,
        slopPx: Float,
        nowMs: Long,
        relocationSlopPx: Float = slopPx
    ): Action {
        if (!sessionActive) return Action.None
        if (primaryX < 0f || primaryY < 0f) {
            primaryX = x
            primaryY = y
            if (lastCapturedPrimaryX < 0f || lastCapturedPrimaryY < 0f) {
                lastCapturedPrimaryX = x
                lastCapturedPrimaryY = y
            }
            primaryStillSinceMs = nowMs
        }
        if (!primaryMovedSinceLastCapture &&
            lastCapturedPrimaryX >= 0f &&
            lastCapturedPrimaryY >= 0f &&
            hypot(x - lastCapturedPrimaryX, y - lastCapturedPrimaryY) > relocationSlopPx
        ) {
            primaryMovedSinceLastCapture = true
        }
        val dist = hypot(x - primaryX, y - primaryY)
        if (dist > slopPx) {
            primaryX = x
            primaryY = y
            primaryStillSinceMs = nowMs
            if (armed && !armedForSecondary) {
                clearArm()
                return Action.StopSampling
            }
            return Action.None
        }
        if (secondaryActive || armed) return Action.None
        return checkStationaryArm(nowMs)
    }

    fun checkStationaryArm(nowMs: Long): Action {
        if (!sessionActive ||
            secondaryActive ||
            armed ||
            !primaryMovedSinceLastCapture ||
            primaryX < 0f ||
            primaryY < 0f
        ) {
            return Action.None
        }
        if (nowMs < cooldownUntilMs || (nowMs - primaryStillSinceMs) < stationaryDelayMs) {
            return Action.None
        }
        armed = true
        armedForSecondary = false
        generation += 1
        anchorX = primaryX
        anchorY = primaryY
        armStartMs = nowMs
        sampleCount = 0
        baselineHpa = Float.NaN
        consecutiveAbove = 0
        lastDeltaHpa = 0f
        feedbackActive = false
        lastReportedProgress = 0f
        lastProgressSentMs = 0L
        return Action.StartSampling(generation, maxArmMs)
    }

    fun nextArmDelayMs(nowMs: Long): Long {
        if (!sessionActive ||
            secondaryActive ||
            armed ||
            !primaryMovedSinceLastCapture ||
            primaryX < 0f ||
            primaryY < 0f
        ) {
            return -1L
        }
        val remainCooldown = (cooldownUntilMs - nowMs).coerceAtLeast(0L)
        val remainStill = (stationaryDelayMs - (nowMs - primaryStillSinceMs)).coerceAtLeast(0L)
        return maxOf(remainCooldown, remainStill) + 15L
    }

    fun onSecondaryDown(x: Float, y: Float, nowMs: Long): Action {
        if (!sessionActive) return Action.None
        secondaryActive = true
        if (nowMs < cooldownUntilMs) {
            return if (armed) {
                clearArm()
                Action.StopSampling
            } else {
                Action.None
            }
        }
        armed = true
        armedForSecondary = true
        generation += 1
        anchorX = x
        anchorY = y
        armStartMs = nowMs
        sampleCount = 0
        baselineHpa = Float.NaN
        consecutiveAbove = 0
        lastDeltaHpa = 0f
        feedbackActive = false
        lastReportedProgress = 0f
        lastProgressSentMs = 0L
        return Action.StartSampling(generation, secondaryMaxArmMs)
    }

    fun onSecondaryMove(x: Float, y: Float, slopPx: Float): Action {
        if (!sessionActive || !secondaryActive) return Action.None
        if (armed && armedForSecondary && hypot(x - anchorX, y - anchorY) > slopPx) {
            clearArm()
            return Action.StopSampling
        }
        return Action.None
    }

    fun onSecondaryUp(
        currentPrimaryX: Float,
        currentPrimaryY: Float,
        nowMs: Long,
        contentMayHaveMoved: Boolean = true
    ): Action {
        if (!sessionActive) return Action.None
        secondaryActive = false
        if (currentPrimaryX >= 0f && currentPrimaryY >= 0f) {
            primaryX = currentPrimaryX
            primaryY = currentPrimaryY
        }
        if (contentMayHaveMoved) {
            primaryMovedSinceLastCapture = true
        }
        primaryStillSinceMs = nowMs
        if (armed) {
            clearArm()
            return Action.StopSampling
        }
        return Action.None
    }

    fun onPressureSample(
        generation: Int,
        hPa: Float,
        thresholdHpa: Float,
        nowMs: Long
    ): Action {
        if (!sessionActive || !armed || this.generation != generation || !hPa.isFinite() || hPa <= 0f) {
            return Action.None
        }
        val elapsed = nowMs - armStartMs
        val limitMs = if (armedForSecondary) secondaryMaxArmMs else maxArmMs
        if (elapsed > limitMs) {
            clearArm()
            return Action.StopSampling
        }

        sampleCount += 1
        if (sampleCount == 1) {
            baselineHpa = hPa
            return Action.None
        }
        val safeThreshold = thresholdHpa.coerceIn(0.20f, 1.50f)
        val engageDelta = BarometerPressTracker.computeFeedbackEngageDelta(safeThreshold)
        val disengageDelta = BarometerPressTracker.computeFeedbackDisengageDelta(safeThreshold)
        if (hPa < baselineHpa) {
            baselineHpa = hPa
        } else if (!armedForSecondary && !feedbackActive && consecutiveAbove == 0 && (hPa - baselineHpa) < engageDelta) {
            baselineHpa += (hPa - baselineHpa) * 0.06f
        }

        val delta = hPa - baselineHpa
        if (delta > maxSaneDeltaHpa) {
            return Action.None
        }

        if (delta >= safeThreshold) {
            consecutiveAbove += 1
            val fastSpike = delta >= safeThreshold * 1.25f && lastDeltaHpa >= safeThreshold * 0.20f
            if (elapsed >= minHoldMs && (consecutiveAbove >= 2 || fastSpike)) {
                val fireX = anchorX
                val fireY = anchorY
                val isSec = armedForSecondary
                cooldownUntilMs = nowMs + cooldownMs
                primaryStillSinceMs = nowMs
                if (!isSec) {
                    lastCapturedPrimaryX = fireX
                    lastCapturedPrimaryY = fireY
                    primaryMovedSinceLastCapture = false
                }
                clearArm()
                return Action.FireCollect(generation, delta, fireX, fireY, isSec)
            }
        } else {
            consecutiveAbove = 0
        }
        lastDeltaHpa = delta

        if (!feedbackActive) {
            if (delta >= engageDelta) {
                val progress = BarometerPressTracker.computeFeedbackProgress(delta, engageDelta, safeThreshold)
                feedbackActive = true
                lastReportedProgress = progress
                lastProgressSentMs = nowMs
                return Action.PressProgress(
                    generation = generation,
                    progress = progress,
                    x = anchorX,
                    y = anchorY,
                    isSecondary = armedForSecondary,
                    isInitial = true
                )
            }
        } else {
            if (delta < disengageDelta) {
                feedbackActive = false
                lastReportedProgress = 0f
                lastProgressSentMs = 0L
                return Action.PressCancel(generation)
            }
            val progress = BarometerPressTracker.computeFeedbackProgress(delta, engageDelta, safeThreshold)
            val reachedFull = progress >= 0.99f && lastReportedProgress < 0.99f
            val movedEnough = abs(progress - lastReportedProgress) >= BarometerPressTracker.FEEDBACK_MIN_STEP
            val intervalOk = (nowMs - lastProgressSentMs) >= BarometerPressTracker.FEEDBACK_MIN_INTERVAL_MS
            if (reachedFull || (intervalOk && movedEnough)) {
                lastReportedProgress = progress
                lastProgressSentMs = nowMs
                return Action.PressProgress(
                    generation = generation,
                    progress = progress,
                    x = anchorX,
                    y = anchorY,
                    isSecondary = armedForSecondary,
                    isInitial = false
                )
            }
        }
        return Action.None
    }

    fun onTimeout(generation: Int): Action {
        if (!armed || this.generation != generation) return Action.None
        clearArm()
        return Action.StopSampling
    }

    fun reset(): Action {
        val wasArmed = armed
        sessionActive = false
        secondaryActive = false
        primaryX = -1f
        primaryY = -1f
        lastCapturedPrimaryX = -1f
        lastCapturedPrimaryY = -1f
        primaryMovedSinceLastCapture = false
        primaryStillSinceMs = 0L
        cooldownUntilMs = 0L
        clearArm()
        return if (wasArmed) Action.StopSampling else Action.None
    }

    private fun clearArm() {
        armed = false
        armedForSecondary = false
        anchorX = -1f
        anchorY = -1f
        armStartMs = 0L
        sampleCount = 0
        baselineHpa = Float.NaN
        consecutiveAbove = 0
        lastDeltaHpa = 0f
        feedbackActive = false
        lastReportedProgress = 0f
        lastProgressSentMs = 0L
    }
}
