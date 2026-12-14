package com.spatialkit.scene

import com.spatialkit.render.AnimationState
import com.spatialkit.render.ModelHandle
import com.spatialkit.render.RenderCapabilities
import com.spatialkit.render.SceneData
import com.spatialkit.render.SceneRenderer
import com.spatialkit.tracking.HitTestResult
import com.spatialkit.tracking.Pose
import com.spatialkit.tracking.TrackingCapabilities
import com.spatialkit.tracking.TrackingConfig
import com.spatialkit.tracking.TrackingFrame
import com.spatialkit.tracking.TrackingProvider
import com.spatialkit.tracking.TrackingSessionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class SpatialRuntime2Test {
    private class CountingProvider : TrackingProvider {
        var initializeCalls = 0
        var startCalls = 0
        var stopCalls = 0
        var disposeCalls = 0

        override val capabilities =
            TrackingCapabilities(
                supportsPlaneDetection = false,
                supportsImageTracking = false,
                supportsDepth = false,
                supportsHdrLightEstimation = false,
                supportsAnchors = false,
                supportsAnchorPersistence = false,
            )
        override val state: StateFlow<TrackingSessionState> = MutableStateFlow(TrackingSessionState.Ready)

        override suspend fun initialize(config: TrackingConfig) {
            initializeCalls++
        }

        override suspend fun start() {
            startCalls++
        }

        override fun stop() {
            stopCalls++
        }

        override fun dispose() {
            disposeCalls++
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

    private class CountingRenderer : SceneRenderer {
        var disposeCalls = 0
        override val capabilities =
            RenderCapabilities(
                supportsIbl = false,
                supportsShadows = false,
                supportsOcclusion = false,
                supportsAnimation = false,
            )

        override fun submitScene(scene: SceneData) {}

        override fun render(
            frame: TrackingFrame?,
            frameTimeNanos: Long,
        ) {}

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

        override fun dispose() {
            disposeCalls++
        }
    }

    @Test
    fun stopStartCycleResumesWithoutReinitializingTheProvider() =
        runTest {
            val provider = CountingProvider()
            val renderer = CountingRenderer()
            val runtime = testRuntime(provider, renderer)

            runtime.start()
            runtime.stop()
            runtime.start() // app resumed
            runtime.stop()

            assertEquals(1, provider.initializeCalls, "initialize must run once per provider lifetime")
            assertEquals(2, provider.startCalls)
            assertEquals(2, provider.stopCalls)
            runtime.dispose()
        }

    @Test
    fun disposeIsIdempotentAndReleasesBoth() =
        runTest {
            val provider = CountingProvider()
            val renderer = CountingRenderer()
            val runtime = testRuntime(provider, renderer)
            runtime.start()

            runtime.dispose()
            runtime.dispose()

            assertEquals(1, provider.disposeCalls)
            assertEquals(1, renderer.disposeCalls)
        }
}
