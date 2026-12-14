package com.spatialkit.scene

import com.spatialkit.engine.EngineError
import com.spatialkit.render.AnimationState
import com.spatialkit.render.ModelHandle
import com.spatialkit.render.RenderCapabilities
import com.spatialkit.render.SceneData
import com.spatialkit.render.SceneRenderer
import com.spatialkit.tracking.HitTestResult
import com.spatialkit.tracking.Pose
import com.spatialkit.tracking.TrackingCapabilities
import com.spatialkit.tracking.TrackingConfig
import com.spatialkit.tracking.TrackingFailedException
import com.spatialkit.tracking.TrackingFrame
import com.spatialkit.tracking.TrackingProvider
import com.spatialkit.tracking.TrackingSessionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SpatialRuntime2LifecycleTest {
    private class ScriptedProvider(
        supportsDepth: Boolean = false,
    ) : TrackingProvider {
        var initializeCalls = 0
        var startCalls = 0
        var stopCalls = 0

        /** When set, initialize() suspends until it completes. */
        var initializeGate: CompletableDeferred<Unit>? = null

        /** Thrown by the next initialize(), then cleared. */
        var failNextInitialize: Exception? = null

        override val capabilities =
            TrackingCapabilities(
                supportsPlaneDetection = false,
                supportsImageTracking = false,
                supportsDepth = supportsDepth,
                supportsHdrLightEstimation = false,
                supportsAnchors = false,
                supportsAnchorPersistence = false,
            )
        override val state = MutableStateFlow<TrackingSessionState>(TrackingSessionState.Uninitialized)

        override suspend fun initialize(config: TrackingConfig) {
            initializeCalls++
            initializeGate?.await()
            failNextInitialize?.let {
                failNextInitialize = null
                throw it
            }
            state.value = TrackingSessionState.Ready
        }

        override suspend fun start() {
            startCalls++
            state.value = TrackingSessionState.Running
        }

        override fun stop() {
            stopCalls++
            state.value = TrackingSessionState.Ready
        }

        override fun dispose() {
            state.value = TrackingSessionState.Disposed
        }

        override fun update(frameTimeNanos: Long): TrackingFrame? = null

        override fun hitTest(
            screenX: Float,
            screenY: Float,
        ): HitTestResult? = null

        override fun createAnchor(
            pose: Pose,
            planeId: String?,
        ): String? = null

        override fun removeAnchor(anchorId: String) {}
    }

    private class NoopRenderer(
        supportsOcclusion: Boolean = false,
    ) : SceneRenderer {
        var renders = 0
        override val capabilities =
            RenderCapabilities(
                supportsIbl = false,
                supportsShadows = false,
                supportsOcclusion = supportsOcclusion,
                supportsAnimation = false,
            )

        override fun submitScene(scene: SceneData) {}

        override fun render(
            frame: TrackingFrame?,
            frameTimeNanos: Long,
        ) {
            renders++
        }

        override suspend fun loadModel(glb: ByteArray): ModelHandle = error("unused")

        override fun setModelTransform(
            handle: ModelHandle,
            matrix: FloatArray,
        ) {}

        override fun setAnimation(
            handle: ModelHandle,
            state: AnimationState?,
        ) {}

        override fun destroyModel(handle: ModelHandle) {}

        override fun dispose() {}
    }

    @Test
    fun stopDuringPendingStartLeavesTheLoopStopped() =
        runTest {
            val provider = ScriptedProvider().apply { initializeGate = CompletableDeferred() }
            val ticker = ManualFrameSource()
            val runtime = testRuntime(provider, NoopRenderer(), ticker)

            launch { runtime.start() }
            runCurrent() // suspended inside initialize()
            runtime.stop() // app backgrounded mid-start
            provider.initializeGate!!.complete(Unit)
            runCurrent()

            assertFalse(runtime.isRunning)
            assertFalse(ticker.isTicking)
            assertEquals(0, provider.startCalls, "the platform session must not resume in the background")

            runtime.start() // app resumed
            assertTrue(runtime.isRunning)
            assertEquals(1, provider.initializeCalls)
            assertEquals(1, provider.startCalls)
        }

    @Test
    fun concurrentStartsInitializeOnce() =
        runTest {
            val provider = ScriptedProvider().apply { initializeGate = CompletableDeferred() }
            val runtime = testRuntime(provider, NoopRenderer())

            launch { runtime.start() }
            launch { runtime.start() } // e.g. a lifecycle resume racing the first start
            runCurrent()
            provider.initializeGate!!.complete(Unit)
            runCurrent()

            assertTrue(runtime.isRunning)
            assertEquals(1, provider.initializeCalls)
            assertEquals(1, provider.startCalls)
        }

    @Test
    fun failedStartCanBeRetried() =
        runTest {
            val provider =
                ScriptedProvider().apply {
                    failNextInitialize =
                        IllegalStateException(
                            "no camera permission",
                        )
                }
            val runtime = testRuntime(provider, NoopRenderer())

            assertFailsWith<IllegalStateException> { runtime.start() }
            assertFalse(runtime.isRunning)

            runtime.start() // permission granted, user returns
            assertTrue(runtime.isRunning)
            assertEquals(2, provider.initializeCalls)
        }

    @Test
    fun midSessionTrackingFailureStopsTheLoopAndReportsIt() =
        runTest {
            val provider = ScriptedProvider()
            val ticker = ManualFrameSource()
            val renderer = NoopRenderer()
            val runtime = testRuntime(provider, renderer, ticker)
            val errors = mutableListOf<Throwable>()
            runtime.onFrameError = { errors += it }
            runtime.start()

            ticker.tick(1L)
            assertEquals(1, renderer.renders)

            provider.state.value = TrackingSessionState.Failed("camera unavailable")
            ticker.tick(2L)

            assertFalse(runtime.isRunning)
            assertFalse(ticker.isTicking)
            assertIs<TrackingFailedException>(errors.single())
            assertEquals(1, renderer.renders, "no render after the failure")

            runtime.start() // host resumed: retry the platform session
            assertTrue(runtime.isRunning)
            assertEquals(2, provider.startCalls)
        }

    @Test
    fun sessionReportsTrackingFailureAsSessionFailed() =
        runTest {
            val provider = ScriptedProvider()
            val ticker = ManualFrameSource()
            val session = testSession(provider, NoopRenderer(), ticker)
            val errors = mutableListOf<EngineError>()
            session.start(onError = { errors += it })

            provider.state.value = TrackingSessionState.Failed("camera unavailable")
            ticker.tick(1L)

            assertIs<EngineError.SessionFailed>(errors.single())
            assertFalse(session.isRunning)
        }

    @Test
    fun persistentFrameErrorsAreRateLimitedNotLatched() =
        runTest {
            val ticker = ManualFrameSource()
            val session = testSession(ScriptedProvider(), NoopRenderer(), ticker)
            val errors = mutableListOf<EngineError>()
            session.start(onError = { errors += it })
            // The fake provider yields no frames, so the user onFrame never
            // runs; make the tick itself throw instead.
            session.runtime.onFrame = { error("boom") }

            ticker.tick(1_000_000_000L)
            ticker.tick(1_016_000_000L) // within a second: suppressed
            ticker.tick(2_100_000_000L) // past a second: reported again

            assertEquals(2, errors.size)
            assertTrue(errors.all { it is EngineError.RuntimeError })
            assertTrue(session.isRunning, "frame errors keep the loop ticking")
        }

    @Test
    fun configIsFixedAtFirstInitialization() =
        runTest {
            val session = testSession(ScriptedProvider(supportsDepth = true), NoopRenderer(supportsOcclusion = true))
            session.start(TrackingConfig(depth = false))
            session.stop()
            session.start(TrackingConfig(depth = true)) // ignored: provider already initialized

            assertFalse(session.occlusionActive, "occlusion must reflect the config tracking actually runs with")
            assertEquals(false, session.runtime.activeConfig?.depth)
        }
}
