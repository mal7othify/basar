package com.spatialkit.scene

/**
 * A source of frame ticks driving the runtime's frame loop. The platform
 * implementation is [FrameTicker]; tests substitute a manual source so the
 * loop can be stepped deterministically without a display.
 */
internal interface FrameSource {
    /** Starts delivering ticks to [onFrame] (frame timestamp in nanoseconds). */
    fun start(onFrame: (frameTimeNanos: Long) -> Unit)

    /** Stops delivering ticks. Safe to call when not started. */
    fun stop()
}

/**
 * Platform vsync ticker driving the v2 frame loop on the main thread
 * (Choreographer on Android, CADisplayLink on iOS, a plain timer on JVM).
 *
 * The callback receives the frame timestamp in nanoseconds. [start] and
 * [stop] must be called from the main thread; the callback fires there too.
 */
internal expect class FrameTicker() : FrameSource {
    override fun start(onFrame: (frameTimeNanos: Long) -> Unit)

    override fun stop()
}
