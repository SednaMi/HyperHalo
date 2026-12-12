package com.hyperportal.overlay

import com.hyperportal.core.PortalSide

/**
 * Resolves Smart Hold (智感握持) sidebar side selection and mid-drag switching with hysteresis.
 */
object SmartHoldSideResolver {

    fun resolveNextSide(
        currentSide: PortalSide?,
        rawX: Float,
        anchorX: Float,
        screenW: Int,
        dragThresholdPx: Float
    ): PortalSide? {
        val safeW = screenW.coerceAtLeast(1).toFloat()
        if (currentSide == null) {
            val dx = rawX - anchorX
            return when {
                dx <= -dragThresholdPx || rawX <= safeW * 0.30f -> PortalSide.LEFT
                dx >= dragThresholdPx || rawX >= safeW * 0.70f -> PortalSide.RIGHT
                else -> null
            }
        }

        return when {
            currentSide == PortalSide.RIGHT && rawX <= safeW * 0.35f -> PortalSide.LEFT
            currentSide == PortalSide.LEFT && rawX >= safeW * 0.65f -> PortalSide.RIGHT
            else -> currentSide
        }
    }
}
