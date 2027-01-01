package com.hyperhalo.xposed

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

    fun isTracking(): Boolean = tracking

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
        if (elapsed <= 120L && hPa < baselineHpa) {
            baselineHpa = hPa
        }

        val delta = hPa - baselineHpa
        if (delta > maxSaneDeltaHpa) {
            return Action.None
        }

        val safeThreshold = thresholdHpa.coerceIn(0.20f, 1.50f)
        if (delta >= safeThreshold) {
            consecutiveAbove += 1
            val fastSpike = delta >= safeThreshold * 1.45f && lastDeltaHpa >= safeThreshold * 0.35f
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
 *    settles motionless for [stationaryDelayMs] (and after [cooldownMs] since session start or last
 *    trigger), arms barometer sampling so pressing firmly with the holding finger collects the
 *    target underneath it.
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
    private var primaryStillSinceMs: Long = 0L
    private var armStartMs: Long = 0L
    private var cooldownUntilMs: Long = 0L
    private var sampleCount: Int = 0
    private var baselineHpa: Float = Float.NaN
    private var consecutiveAbove: Int = 0
    private var lastDeltaHpa: Float = 0f

    fun isArmed(): Boolean = armed

    fun isSessionActive(): Boolean = sessionActive

    fun onSessionStarted(x: Float, y: Float, nowMs: Long): Long {
        clearArm()
        sessionActive = true
        secondaryActive = false
        primaryX = x
        primaryY = y
        primaryStillSinceMs = nowMs
        cooldownUntilMs = nowMs + cooldownMs
        return nextArmDelayMs(nowMs)
    }

    fun onPrimaryTouch(x: Float, y: Float, slopPx: Float, nowMs: Long): Action {
        if (!sessionActive) return Action.None
        if (primaryX < 0f || primaryY < 0f) {
            primaryX = x
            primaryY = y
            primaryStillSinceMs = nowMs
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
        if (!sessionActive || secondaryActive || armed || primaryX < 0f || primaryY < 0f) {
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
        return Action.StartSampling(generation, maxArmMs)
    }

    fun nextArmDelayMs(nowMs: Long): Long {
        if (!sessionActive || secondaryActive || armed || primaryX < 0f || primaryY < 0f) {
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

    fun onSecondaryUp(currentPrimaryX: Float, currentPrimaryY: Float, nowMs: Long): Action {
        if (!sessionActive) return Action.None
        secondaryActive = false
        if (currentPrimaryX >= 0f && currentPrimaryY >= 0f) {
            primaryX = currentPrimaryX
            primaryY = currentPrimaryY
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
        if (hPa < baselineHpa) {
            baselineHpa = hPa
        } else if (!armedForSecondary && consecutiveAbove == 0 && (hPa - baselineHpa) < safeThreshold * 0.42f) {
            baselineHpa += (hPa - baselineHpa) * 0.06f
        }

        val delta = hPa - baselineHpa
        if (delta > maxSaneDeltaHpa) {
            return Action.None
        }

        if (delta >= safeThreshold) {
            consecutiveAbove += 1
            val fastSpike = delta >= safeThreshold * 1.45f && lastDeltaHpa >= safeThreshold * 0.35f
            if (elapsed >= minHoldMs && (consecutiveAbove >= 2 || fastSpike)) {
                val fireX = anchorX
                val fireY = anchorY
                val isSec = armedForSecondary
                cooldownUntilMs = nowMs + cooldownMs
                primaryStillSinceMs = nowMs
                clearArm()
                return Action.FireCollect(generation, delta, fireX, fireY, isSec)
            }
        } else {
            consecutiveAbove = 0
        }
        lastDeltaHpa = delta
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
    }
}
