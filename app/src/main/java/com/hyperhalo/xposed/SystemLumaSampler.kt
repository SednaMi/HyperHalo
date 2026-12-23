package com.hyperhalo.xposed

import android.graphics.Rect
import android.view.CompositionSamplingListener
import android.view.SurfaceControl
import java.util.concurrent.Executor

/**
 * Isolated wrapper around hidden [CompositionSamplingListener].
 * Instantiated ONLY inside system_server by [SystemServerHook]; never referenced by app code.
 */
internal class SystemLumaSampler(
    executor: Executor,
    private val onSample: (Float) -> Unit
) {
    private val lock = Any()
    private var destroyed = false
    private var registered = false

    private val listener = object : CompositionSamplingListener(executor) {
        override fun onSampleCollected(medianLuma: Float) {
            runCatching { onSample(medianLuma) }
        }
    }

    fun update(stopLayer: SurfaceControl?, rect: Rect): Boolean {
        if (rect.width() <= 0 || rect.height() <= 0) return false
        synchronized(lock) {
            if (destroyed) return false
            if (registered) {
                runCatching { CompositionSamplingListener.unregister(listener) }
                registered = false
            }
            if (stopLayer != null && !runCatching { stopLayer.isValid }.getOrDefault(false)) {
                return false
            }
            val ok = runCatching {
                CompositionSamplingListener.register(listener, 0, stopLayer, Rect(rect))
                true
            }.getOrDefault(false)
            registered = ok
            return ok
        }
    }

    fun destroy() {
        synchronized(lock) {
            if (destroyed) return
            destroyed = true
            if (registered) {
                runCatching { CompositionSamplingListener.unregister(listener) }
                registered = false
            }
            runCatching { listener.destroy() }
        }
    }
}
