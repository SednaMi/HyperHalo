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
