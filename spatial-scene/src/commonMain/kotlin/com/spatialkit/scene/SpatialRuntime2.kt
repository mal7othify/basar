package com.spatialkit.scene

import com.spatialkit.render.SceneRenderer
import com.spatialkit.tracking.TrackingConfig
import com.spatialkit.tracking.TrackingFailedException
import com.spatialkit.tracking.TrackingFrame
import com.spatialkit.tracking.TrackingProvider
import com.spatialkit.tracking.TrackingSessionState
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The v2 runtime: composes a [TrackingProvider] and a [SceneRenderer] and
 * owns the frame loop (`docs/V2_REALISM_REWRITE.md` §4).
 *
 * Per vsync tick (main thread): `provider.update()` → [onFrame] callback →
 * `renderer.render(frame)`. Node/scene mutation therefore happens on the
 * frame thread, preserving the build-once / mutate-from-onFrame update model.
 *
 * ## Lifecycle
 *
 * All lifecycle calls ([start], [stop], [dispose]) must come from the main
 * thread. [start] is serialized: concurrent calls run one after another, and
 * a [stop] issued while a [start] is still suspended (for example the app is
 * backgrounded during the AR runtime's availability check) wins — the
 * pending start completes its setup but leaves the loop stopped. A failed
 * [start] can be retried.
 *
 * If the provider fails mid-session ([TrackingSessionState.Failed]), the loop
 * stops and [onFrameError] receives a [TrackingFailedException]; calling
 * [start] again retries the platform session.
 *
 * Named SpatialRuntime2 only while the v1 SpatialRuntime still exists.
 */
public class SpatialRuntime2 internal constructor(
    public val provider: TrackingProvider,
    public val renderer: SceneRenderer,
    private val ticker: FrameSource,
) {
    /** Creates a runtime driven by the platform's vsync ticker. */
    public constructor(provider: TrackingProvider, renderer: SceneRenderer) :
        this(provider, renderer, FrameTicker())

    private val lifecycle = Mutex()
    private var running = false
    private var disposed = false
    private var initialized = false

    /** Incremented by every [stop]; a pending [start] that observes a change aborts. */
    private var stopGeneration = 0L

    /** Timestamp of the most recent tick (0 before the first). */
    internal var lastTickNanos: Long = 0L
        private set

    /** Whether the frame loop is currently ticking. */
    public val isRunning: Boolean get() = running

    /**
     * The configuration the provider was initialized with, or null before
     * the first successful initialization. Providers initialize once per
     * lifetime, so a different config passed to a later [start] is ignored.
     */
    public var activeConfig: TrackingConfig? = null
        private set

    /** Called every tick with this frame's tracking state (null while none). */
    public var onFrame: ((TrackingFrame?) -> Unit)? = null

    /**
     * Called when a tick throws (including from [onFrame]) and when tracking
     * fails mid-session ([TrackingFailedException]). Without a handler the
     * exception propagates and kills the frame loop — set one to report and
     * keep ticking (the session layer does).
     */
    public var onFrameError: ((Throwable) -> Unit)? = null

    /**
     * Initializes (once per lifetime) and starts tracking, then begins
     * ticking the frame loop. Suspends until tracking is running; throws on
     * setup failure, after which [start] may be called again.
     *
     * Returns without starting when [stop] or [dispose] was called while this
     * call was suspended; check [isRunning] if the distinction matters.
     */
    public suspend fun start(config: TrackingConfig = TrackingConfig()) {
        val generation = stopGeneration
        lifecycle.withLock {
            check(!disposed) { "Runtime is disposed" }
            if (running) return
            if (!initialized) {
                provider.initialize(config)
                initialized = true
                activeConfig = config
            }
            if (generation != stopGeneration || disposed) return
            provider.start()
            if (generation != stopGeneration || disposed) {
                // Paused while the platform session was starting: undo it.
                if (!disposed) provider.stop()
                return
            }
            running = true
            ticker.start(::tick)
        }
    }

    /**
     * Stops the frame loop and pauses tracking; [start] resumes. Also
     * cancels the effect of a [start] that is still suspended.
     */
    public fun stop() {
        stopGeneration++
        if (!running) return
        running = false
        ticker.stop()
        provider.stop()
    }

    /** Stops and releases the provider and renderer. Idempotent. */
    public fun dispose() {
        if (disposed) return
        stop()
        disposed = true
        provider.dispose()
        renderer.dispose()
    }

    private fun tick(frameTimeNanos: Long) {
        if (!running) return
        lastTickNanos = frameTimeNanos
        try {
            val frame = provider.update(frameTimeNanos)
            if (frame == null) {
                val state = provider.state.value
                if (state is TrackingSessionState.Failed) {
                    failMidSession(state)
                    return
                }
            }
            onFrame?.invoke(frame)
            renderer.render(frame, frameTimeNanos)
        } catch (e: Exception) {
            onFrameError?.invoke(e) ?: throw e
        }
    }

    private fun failMidSession(state: TrackingSessionState.Failed) {
        // The provider is already Failed; stop the loop without pausing it
        // again, so the next start() can retry the platform session.
        stopGeneration++
        running = false
        ticker.stop()
        val error = TrackingFailedException(state.message, state.cause)
        onFrameError?.invoke(error) ?: throw error
    }
}
