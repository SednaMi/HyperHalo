package com.hyperhalo.xposed

import kotlin.math.hypot

/**
 * Pure-Kotlin state machine tracking a single-finger hold inside the bottom gesture bar.
 *
 * Emits a short grace period before signaling an interruptible pre-trigger transition glow
 * so quick home swipes, app switches, and keyboard taps never flash.
 */
class GestureBarHoldTracker(
    val graceMs: Long = 55L,
    val transitionDurationMs: Long = 340L
) {
    sealed class Action {
        object None : Action()
        data class ScheduleGrace(val generation: Int, val delayMs: Long) : Action()
        data class StartTransition(val generation: Int, val durationMs: Long) : Action()
        data class FireTrigger(val generation: Int) : Action()
        data class Cancel(val wasTransitioning: Boolean) : Action()
    }

    private var tracking: Boolean = false
    private var transitioning: Boolean = false
    private var generation: Int = 0
    private var anchorX: Float = 0f
    private var anchorY: Float = 0f

    fun isTracking(): Boolean = tracking

    fun isTransitioning(): Boolean = transitioning

    fun onTouch(
        actionMasked: Int,
        pointerCount: Int,
        x: Float,
        y: Float,
        screenW: Int,
        screenH: Int,
        barHeightPx: Float,
        slopPx: Float
    ): Action {
        return when (actionMasked) {
            ACTION_DOWN -> {
                val prevTransitioning = transitioning
                if (pointerCount == 1 &&
                    screenW > 0 &&
                    screenH > 0 &&
                    y >= screenH - barHeightPx &&
                    x >= screenW * 0.10f &&
                    x <= screenW * 0.90f
                ) {
                    tracking = true
                    transitioning = false
                    anchorX = x
                    anchorY = y
                    generation += 1
                    Action.ScheduleGrace(generation, graceMs)
                } else {
                    clearState()
                    if (prevTransitioning) Action.Cancel(wasTransitioning = true) else Action.None
                }
            }

            ACTION_POINTER_DOWN -> {
                if (!tracking && !transitioning) return Action.None
                val wasTrans = transitioning
                clearState()
                Action.Cancel(wasTransitioning = wasTrans)
            }

            ACTION_MOVE -> {
                if (!tracking && !transitioning) return Action.None
                if (pointerCount != 1 || hypot(x - anchorX, y - anchorY) > slopPx) {
                    val wasTrans = transitioning
                    clearState()
                    Action.Cancel(wasTransitioning = wasTrans)
                } else {
                    Action.None
                }
            }

            ACTION_UP,
            ACTION_CANCEL -> {
                if (!tracking && !transitioning) return Action.None
                val wasTrans = transitioning
                clearState()
                Action.Cancel(wasTransitioning = wasTrans)
            }

            else -> Action.None
        }
    }

    fun onGraceTimeout(generation: Int): Action {
        if (!tracking || transitioning || this.generation != generation) {
            return Action.None
        }
        transitioning = true
        return Action.StartTransition(generation, transitionDurationMs)
    }

    fun onHoldTimeout(generation: Int): Action {
        if (!tracking || !transitioning || this.generation != generation) {
            return Action.None
        }
        clearState()
        return Action.FireTrigger(generation)
    }

    fun onTriggerIntercepted() {
        clearState()
    }

    fun reset(): Action {
        if (!tracking && !transitioning) return Action.None
        val wasTrans = transitioning
        clearState()
        return Action.Cancel(wasTransitioning = wasTrans)
    }

    private fun clearState() {
        tracking = false
        transitioning = false
        anchorX = 0f
        anchorY = 0f
    }

    companion object {
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1
        const val ACTION_MOVE = 2
        const val ACTION_CANCEL = 3
        const val ACTION_POINTER_DOWN = 5
    }
}
