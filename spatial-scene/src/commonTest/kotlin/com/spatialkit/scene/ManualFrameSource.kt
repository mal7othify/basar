package com.spatialkit.scene

import com.spatialkit.render.SceneRenderer
import com.spatialkit.tracking.TrackingProvider

/** A [FrameSource] stepped by hand, so tests never touch a platform vsync. */
internal class ManualFrameSource : FrameSource {
    private var callback: ((Long) -> Unit)? = null
    var startCalls = 0
        private set

    val isTicking: Boolean get() = callback != null

    override fun start(onFrame: (frameTimeNanos: Long) -> Unit) {
        startCalls++
        callback = onFrame
    }

    override fun stop() {
        callback = null
    }

    /** Delivers one tick at [frameTimeNanos]; no-op while stopped. */
    fun tick(frameTimeNanos: Long) {
        callback?.invoke(frameTimeNanos)
    }
}

internal fun testRuntime(
    provider: TrackingProvider,
    renderer: SceneRenderer,
    ticker: FrameSource = ManualFrameSource(),
): SpatialRuntime2 = SpatialRuntime2(provider, renderer, ticker)

internal fun testSession(
    provider: TrackingProvider,
    renderer: SceneRenderer,
    ticker: FrameSource = ManualFrameSource(),
): SpatialSession2 = SpatialSession2(testRuntime(provider, renderer, ticker))
