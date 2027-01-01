package com.hyperhalo.overlay

import com.hyperhalo.core.PortalSide

/**
 * Resolves Smart Hold (智感握持) sidebar side selection and mid-drag switching with hysteresis.
 */
object SmartHoldSideResolver {

    // Multi-capture requires pushing much closer to the screen edge (outer 14%) before revealing
    // the sidebar, and automatically collapses it again when pulling back past 30% toward center
    // so the sidebar does not obstruct content while collecting multiple items.
    const val MULTI_CAPTURE_EDGE_REVEAL_FRACTION = 0.14f
    const val MULTI_CAPTURE_COLLAPSE_FRACTION = 0.30f

    fun resolveNextSide(
        currentSide: PortalSide?,
        rawX: Float,
        anchorX: Float,
        screenW: Int,
        dragThresholdPx: Float,
        isMultiCapture: Boolean = false
    ): PortalSide? {
        val safeW = screenW.coerceAtLeast(1).toFloat()
        if (isMultiCapture) {
            val leftReveal = safeW * MULTI_CAPTURE_EDGE_REVEAL_FRACTION
            val rightReveal = safeW - leftReveal
            val leftCollapse = safeW * MULTI_CAPTURE_COLLAPSE_FRACTION
            val rightCollapse = safeW - leftCollapse
            if (currentSide == null) {
                return when {
                    rawX <= leftReveal -> PortalSide.LEFT
                    rawX >= rightReveal -> PortalSide.RIGHT
                    else -> null
                }
            }
            return when (currentSide) {
                PortalSide.LEFT -> when {
                    rawX >= rightReveal -> PortalSide.RIGHT
                    rawX >= leftCollapse -> null
                    else -> PortalSide.LEFT
                }
                PortalSide.RIGHT -> when {
                    rawX <= leftReveal -> PortalSide.LEFT
                    rawX <= rightCollapse -> null
                    else -> PortalSide.RIGHT
                }
            }
        }

        // Derive right-hand thresholds from the left ones so both sides are exactly mirrored
        // (0.70f / 0.65f literals are not float-exact complements of 0.30f / 0.35f).
        val leftZone = safeW * 0.30f
        val rightZone = safeW - leftZone
        val leftSwitch = safeW * 0.35f
        val rightSwitch = safeW - leftSwitch
        if (currentSide == null) {
            val dx = rawX - anchorX
            val wantsLeft = dx <= -dragThresholdPx || rawX <= leftZone
            val wantsRight = dx >= dragThresholdPx || rawX >= rightZone
            return when {
                wantsLeft && wantsRight -> when {
                    // Conflicting signals (e.g. big drag away from an edge zone): follow the drag.
                    dx < 0f -> PortalSide.LEFT
                    dx > 0f -> PortalSide.RIGHT
                    // No drag at all: pick the nearer edge (ties are impossible with 30/70 zones).
                    rawX <= safeW / 2f -> PortalSide.LEFT
                    else -> PortalSide.RIGHT
                }
                wantsLeft -> PortalSide.LEFT
                wantsRight -> PortalSide.RIGHT
                else -> null
            }
        }

        return when {
            currentSide == PortalSide.RIGHT && rawX <= leftSwitch -> PortalSide.LEFT
            currentSide == PortalSide.LEFT && rawX >= rightSwitch -> PortalSide.RIGHT
            else -> currentSide
        }
    }
}
