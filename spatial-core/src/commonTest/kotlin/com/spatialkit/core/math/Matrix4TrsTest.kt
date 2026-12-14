package com.spatialkit.core.math

import kotlin.test.Test
import kotlin.test.assertEquals

class Matrix4TrsTest {
    private fun assertSame(
        expected: Matrix4,
        actual: FloatArray,
        offset: Int = 0,
    ) {
        for (i in 0..15) {
            assertEquals(expected[i], actual[offset + i], 1e-5f, "element $i")
        }
    }

    @Test
    fun allocationFreeTrsMatchesComposedMatrices() {
        val t = Vec3(1f, -2f, 3f)
        val r = Quaternion.fromAxisAngle(Vec3(0.3f, 1f, -0.2f).normalized(), 1.1f)
        val s = Vec3(2f, 0.5f, 3f) // non-uniform on purpose

        val expected = Matrix4.translation(t) * Matrix4.rotation(r) * Matrix4.scale(s)
        val out = FloatArray(16)
        Matrix4.trs(t, r, s, out)

        assertSame(expected, out)
        assertSame(expected, Matrix4.trs(t, r, s).toFloatArray())
    }

    @Test
    fun trsWritesAtOffsetAndNormalizesRotation() {
        val out = FloatArray(20) { Float.NaN }
        val q = Quaternion(0f, 0f, 0f, 2f) // non-unit identity
        Matrix4.trs(Vec3(4f, 5f, 6f), q, Vec3.ONE, out, offset = 4)

        assertSame(Matrix4.translation(4f, 5f, 6f), out, offset = 4)
    }

    @Test
    fun copyIntoWritesColumnMajorWithoutCopyingTheMatrix() {
        val m = Matrix4.translation(7f, 8f, 9f)
        val dest = FloatArray(16)
        m.copyInto(dest)
        assertEquals(7f, dest[12])
        assertEquals(8f, dest[13])
        assertEquals(9f, dest[14])
        assertEquals(1f, dest[15])
    }
}
