package com.spatialphone.vr.spatial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Math3DTest {

    @Test
    fun rayHitsCenterOfFlatWindow() {
        val ray = Ray(Vec3(0f, 0f, 0f), Vec3(0f, 0f, -1f))
        val hit = Math3D.intersectWindow(
            worldRay = ray,
            windowPos = Vec3(0f, 0f, -2.0f),
            windowOrient = Quat.IDENTITY,
            widthMeters = 2.0f,
            heightMeters = 1.0f,
            curved = false
        )
        assertNotNull(hit)
        assertEquals(HitRegion.CONTENT, hit!!.region)
        assertEquals(2.0f, hit.distance, 0.01f)
        assertEquals(0.5f, hit.u, 0.01f)
        assertEquals(0.5f, hit.v, 0.01f)
    }

    @Test
    fun rayHitsCurvedCinemaWindowWithValidUv() {
        val ray = Ray(Vec3(0f, 0f, 0f), Vec3(0.25f, 0f, -1f).normalized())
        val hit = Math3D.intersectWindow(
            worldRay = ray,
            windowPos = Vec3(0f, 0f, -2.2f),
            windowOrient = Quat.IDENTITY,
            widthMeters = 3.2f,
            heightMeters = 1.8f,
            curved = true
        )
        assertNotNull(hit)
        assertEquals(HitRegion.CONTENT, hit!!.region)
        assertTrue(hit.u in 0.55f..0.85f)
        assertEquals(0.5f, hit.v, 0.02f)
    }

    @Test
    fun rayMissesOutsideWindowBounds() {
        val ray = Ray(Vec3(0f, 0f, 0f), Vec3(0.9f, 0.9f, -1f).normalized())
        val hit = Math3D.intersectWindow(
            worldRay = ray,
            windowPos = Vec3(0f, 0f, -2.0f),
            windowOrient = Quat.IDENTITY,
            widthMeters = 1.0f,
            heightMeters = 0.6f,
            curved = false
        )
        assertNull(hit)
    }

    @Test
    fun facingDirectionPointsLocalZTowardViewer() {
        val q = Quat.facingDirection(Vec3(0f, 0f, 1f))
        val rotatedZ = q.rotate(Vec3(0f, 0f, 1f))
        assertEquals(0f, rotatedZ.x, 0.01f)
        assertEquals(0f, rotatedZ.y, 0.01f)
        assertEquals(1f, rotatedZ.z, 0.01f)
    }

    @Test
    fun rotationMatrixRoundTripAndSlerpWork() {
        val q = Quat.facingDirection(Vec3(0.4f, 0.2f, 0.9f).normalized())
        val mat = q.toMatrix4()
        val parsed = Quat.fromRotationMatrix4(mat)
        val mid = Quat.slerp(Quat.IDENTITY, parsed, 0.5f)
        assertTrue(mid.rotate(Vec3(0f, 0f, 1f)).length() > 0.99f)
        val origRot = q.rotate(Vec3(1f, 0f, 0f))
        val parsedRot = parsed.rotate(Vec3(1f, 0f, 0f))
        assertEquals(origRot.x, parsedRot.x, 0.01f)
        assertEquals(origRot.y, parsedRot.y, 0.01f)
        assertEquals(origRot.z, parsedRot.z, 0.01f)
    }
}
