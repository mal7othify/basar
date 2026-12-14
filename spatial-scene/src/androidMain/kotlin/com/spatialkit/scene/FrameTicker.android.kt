package com.spatialkit.scene

import android.view.Choreographer

internal actual class FrameTicker : FrameSource {
    private var callback: Choreographer.FrameCallback? = null

    actual override fun start(onFrame: (frameTimeNanos: Long) -> Unit) {
        stop()
        val frameCallback =
            object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    if (callback !== this) return
                    Choreographer.getInstance().postFrameCallback(this)
                    onFrame(frameTimeNanos)
                }
            }
        callback = frameCallback
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    actual override fun stop() {
        callback?.let(Choreographer.getInstance()::removeFrameCallback)
        callback = null
    }
}
