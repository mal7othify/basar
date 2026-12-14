package com.spatialkit.scene

import com.spatialkit.core.math.Vec3
import com.spatialkit.tracking.LightEstimate
import kotlin.test.Test
import kotlin.test.assertEquals

class TrackingBridgeTest {
    @Test
    fun mainLightLuxIsNormalizedForTheV1Contract() {
        val estimate =
            LightEstimate(
                ambientIntensity = 0.8f,
                ambientColor = Vec3.ONE,
                mainLightIntensityLux = LightEstimate.NOMINAL_MAIN_LIGHT_LUX * 1.5f,
                mainLightColor = Vec3.ONE,
                mainLightDirection = Vec3(0f, -1f, 0f),
            )

        val v1 = estimate.toEngine()

        // v1 promises "1.0 ≈ nominal", not physical lux
        assertEquals(1.5f, v1.directionalIntensity, 1e-5f)
        assertEquals(0.8f, v1.ambientIntensity, 1e-5f)
        assertEquals(Vec3(0f, -1f, 0f), v1.directionalDirection)
    }
}
