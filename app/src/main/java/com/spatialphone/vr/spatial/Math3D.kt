package com.spatialphone.vr.spatial

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

data class Vec3(val x: Float = 0f, val y: Float = 0f, val z: Float = 0f) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Float) = Vec3(x * s, y * s, z * s)
    operator fun unaryMinus() = Vec3(-x, -y, -z)

    fun dot(o: Vec3): Float = x * o.x + y * o.y + z * o.z
    fun cross(o: Vec3): Vec3 = Vec3(
        y * o.z - z * o.y,
        z * o.x - x * o.z,
        x * o.y - y * o.x
    )

    fun lengthSquared(): Float = x * x + y * y + z * z
    fun length(): Float = sqrt(lengthSquared())

    fun lerp(target: Vec3, t: Float): Vec3 =
        Vec3(x + (target.x - x) * t, y + (target.y - y) * t, z + (target.z - z) * t)

    fun normalized(): Vec3 {
        val len = length()
        return if (len > 1e-6f) Vec3(x / len, y / len, z / len) else Vec3(0f, 0f, 1f)
    }

    companion object {
        val ZERO = Vec3(0f, 0f, 0f)
        val UP = Vec3(0f, 1f, 0f)
        val FORWARD = Vec3(0f, 0f, -1f)
    }
}

data class Quat(val x: Float = 0f, val y: Float = 0f, val z: Float = 0f, val w: Float = 1f) {
    fun normalized(): Quat {
        val len = sqrt(x * x + y * y + z * z + w * w)
        return if (len > 1e-6f) Quat(x / len, y / len, z / len, w / len) else IDENTITY
    }

    fun conjugate(): Quat = Quat(-x, -y, -z, w)

    operator fun times(o: Quat): Quat = Quat(
        w * o.x + x * o.w + y * o.z - z * o.y,
        w * o.y - x * o.z + y * o.w + z * o.x,
        w * o.z + x * o.y - y * o.x + z * o.w,
        w * o.w - x * o.x - y * o.y - z * o.z
    ).normalized()

    fun rotate(v: Vec3): Vec3 {
        val qv = Vec3(x, y, z)
        val t = qv.cross(v) * 2f
        return v + t * w + qv.cross(t)
    }

    fun toMatrix4(translation: Vec3 = Vec3.ZERO): FloatArray {
        val xx = x * x
        val yy = y * y
        val zz = z * z
        val xy = x * y
        val xz = x * z
        val yz = y * z
        val wx = w * x
        val wy = w * y
        val wz = w * z

        // Column-major 4x4 matrix (OpenGL convention)
        return floatArrayOf(
            1f - 2f * (yy + zz), 2f * (xy + wz), 2f * (xz - wy), 0f,
            2f * (xy - wz), 1f - 2f * (xx + zz), 2f * (yz + wx), 0f,
            2f * (xz + wy), 2f * (yz - wx), 1f - 2f * (xx + yy), 0f,
            translation.x, translation.y, translation.z, 1f
        )
    }

    companion object {
        val IDENTITY = Quat(0f, 0f, 0f, 1f)

        fun slerp(a: Quat, b: Quat, t: Float): Quat {
            var dot = a.x * b.x + a.y * b.y + a.z * b.z + a.w * b.w
            var bx = b.x; var by = b.y; var bz = b.z; var bw = b.w
            if (dot < 0f) {
                dot = -dot
                bx = -bx; by = -by; bz = -bz; bw = -bw
            }
            if (dot > 0.9995f) {
                return Quat(
                    a.x + t * (bx - a.x),
                    a.y + t * (by - a.y),
                    a.z + t * (bz - a.z),
                    a.w + t * (bw - a.w)
                ).normalized()
            }
            val theta0 = kotlin.math.acos(dot.coerceIn(-1f, 1f))
            val theta = theta0 * t
            val sinTheta = sin(theta)
            val sinTheta0 = sin(theta0)
            val s0 = cos(theta) - dot * sinTheta / sinTheta0
            val s1 = sinTheta / sinTheta0
            return Quat(
                s0 * a.x + s1 * bx,
                s0 * a.y + s1 * by,
                s0 * a.z + s1 * bz,
                s0 * a.w + s1 * bw
            ).normalized()
        }

        /**
         * Extracts rotation quaternion from a column-major 4x4 rotation matrix.
         */
        fun fromRotationMatrix4(m: FloatArray): Quat {
            val m00 = m[0]; val m10 = m[1]; val m20 = m[2]
            val m01 = m[4]; val m11 = m[5]; val m21 = m[6]
            val m02 = m[8]; val m12 = m[9]; val m22 = m[10]
            val trace = m00 + m11 + m22
            return if (trace > 0f) {
                val s = sqrt(trace + 1f) * 2f
                Quat((m21 - m12) / s, (m02 - m20) / s, (m10 - m01) / s, 0.25f * s)
            } else if (m00 > m11 && m00 > m22) {
                val s = sqrt(1f + m00 - m11 - m22) * 2f
                Quat(0.25f * s, (m01 + m10) / s, (m02 + m20) / s, (m21 - m12) / s)
            } else if (m11 > m22) {
                val s = sqrt(1f + m11 - m00 - m22) * 2f
                Quat((m01 + m10) / s, 0.25f * s, (m12 + m21) / s, (m02 - m20) / s)
            } else {
                val s = sqrt(1f + m22 - m00 - m11) * 2f
                Quat((m02 + m20) / s, (m12 + m21) / s, 0.25f * s, (m10 - m01) / s)
            }.normalized()
        }

        /**
         * Builds an orientation whose local +Z points along [forwardPlusZ] (towards the viewer)
         * and local +Y stays aligned with [upHint].
         */
        fun facingDirection(forwardPlusZ: Vec3, upHint: Vec3 = Vec3.UP): Quat {
            val zAxis = forwardPlusZ.normalized()
            val xAxis = upHint.cross(zAxis).let {
                if (it.lengthSquared() < 1e-5f) Vec3(1f, 0f, 0f) else it.normalized()
            }
            val yAxis = zAxis.cross(xAxis).normalized()

            val m00 = xAxis.x; val m01 = yAxis.x; val m02 = zAxis.x
            val m10 = xAxis.y; val m11 = yAxis.y; val m12 = zAxis.y
            val m20 = xAxis.z; val m21 = yAxis.z; val m22 = zAxis.z

            val trace = m00 + m11 + m22
            return if (trace > 0f) {
                val s = sqrt(trace + 1f) * 2f
                Quat((m21 - m12) / s, (m02 - m20) / s, (m10 - m01) / s, 0.25f * s)
            } else if (m00 > m11 && m00 > m22) {
                val s = sqrt(1f + m00 - m11 - m22) * 2f
                Quat(0.25f * s, (m01 + m10) / s, (m02 + m20) / s, (m21 - m12) / s)
            } else if (m11 > m22) {
                val s = sqrt(1f + m11 - m00 - m22) * 2f
                Quat((m01 + m10) / s, 0.25f * s, (m12 + m21) / s, (m02 - m20) / s)
            } else {
                val s = sqrt(1f + m22 - m00 - m11) * 2f
                Quat((m02 + m20) / s, (m12 + m21) / s, 0.25f * s, (m10 - m01) / s)
            }.normalized()
        }
    }
}

data class Ray(val origin: Vec3, val direction: Vec3)

data class PanelHit(
    val distance: Float,
    val u: Float,
    val v: Float,
    val hitPointWorld: Vec3,
    val region: HitRegion
)

enum class HitRegion {
    CONTENT,
    TITLE_BAR,
    RESIZE_HANDLE,
    BTN_BACK,
    BTN_CURVE,
    BTN_CLOSE
}

object Math3D {

    fun multiplyMat4(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(16)
        for (col in 0 until 4) {
            for (row in 0 until 4) {
                var sum = 0f
                for (k in 0 until 4) {
                    sum += a[k * 4 + row] * b[col * 4 + k]
                }
                out[col * 4 + row] = sum
            }
        }
        return out
    }

    fun multiplyMat4Vec4(m: FloatArray, x: Float, y: Float, z: Float, w: Float): FloatArray {
        return floatArrayOf(
            m[0] * x + m[4] * y + m[8] * z + m[12] * w,
            m[1] * x + m[5] * y + m[9] * z + m[13] * w,
            m[2] * x + m[6] * y + m[10] * z + m[14] * w,
            m[3] * x + m[7] * y + m[11] * z + m[15] * w
        )
    }

    fun invertMat4(m: FloatArray): FloatArray? {
        val inv = FloatArray(16)
        inv[0] = m[5] * m[10] * m[15] - m[5] * m[11] * m[14] - m[9] * m[6] * m[15] + m[9] * m[7] * m[14] + m[13] * m[6] * m[11] - m[13] * m[7] * m[10]
        inv[4] = -m[4] * m[10] * m[15] + m[4] * m[11] * m[14] + m[8] * m[6] * m[15] - m[8] * m[7] * m[14] - m[12] * m[6] * m[11] + m[12] * m[7] * m[10]
        inv[8] = m[4] * m[9] * m[15] - m[4] * m[11] * m[13] - m[8] * m[5] * m[15] + m[8] * m[7] * m[13] + m[12] * m[5] * m[11] - m[12] * m[7] * m[9]
        inv[12] = -m[4] * m[9] * m[14] + m[4] * m[10] * m[13] + m[8] * m[5] * m[14] - m[8] * m[6] * m[13] - m[12] * m[5] * m[10] + m[12] * m[6] * m[9]
        inv[1] = -m[1] * m[10] * m[15] + m[1] * m[11] * m[14] + m[9] * m[2] * m[15] - m[9] * m[3] * m[14] - m[13] * m[2] * m[11] + m[13] * m[3] * m[10]
        inv[5] = m[0] * m[10] * m[15] - m[0] * m[11] * m[14] - m[8] * m[2] * m[15] + m[8] * m[3] * m[14] + m[12] * m[2] * m[11] - m[12] * m[3] * m[10]
        inv[9] = -m[0] * m[9] * m[15] + m[0] * m[11] * m[13] + m[8] * m[1] * m[15] - m[8] * m[3] * m[13] - m[12] * m[1] * m[11] + m[12] * m[3] * m[9]
        inv[13] = m[0] * m[9] * m[14] - m[0] * m[10] * m[13] - m[8] * m[1] * m[14] + m[8] * m[2] * m[13] + m[12] * m[1] * m[10] - m[12] * m[2] * m[9]
        inv[2] = m[1] * m[6] * m[15] - m[1] * m[7] * m[14] - m[5] * m[2] * m[15] + m[5] * m[3] * m[14] + m[13] * m[2] * m[7] - m[13] * m[3] * m[6]
        inv[6] = -m[0] * m[6] * m[15] + m[0] * m[7] * m[14] + m[4] * m[2] * m[15] - m[4] * m[3] * m[14] - m[12] * m[2] * m[7] + m[12] * m[3] * m[6]
        inv[10] = m[0] * m[5] * m[15] - m[0] * m[7] * m[13] - m[4] * m[1] * m[15] + m[4] * m[3] * m[13] + m[12] * m[1] * m[7] - m[12] * m[3] * m[5]
        inv[14] = -m[0] * m[5] * m[14] + m[0] * m[6] * m[13] + m[4] * m[1] * m[14] - m[4] * m[2] * m[13] - m[12] * m[1] * m[6] + m[12] * m[2] * m[5]
        inv[3] = -m[1] * m[6] * m[11] + m[1] * m[7] * m[10] + m[5] * m[2] * m[11] - m[5] * m[3] * m[10] - m[9] * m[2] * m[7] + m[9] * m[3] * m[6]
        inv[7] = m[0] * m[6] * m[11] - m[0] * m[7] * m[10] - m[4] * m[2] * m[11] + m[4] * m[3] * m[10] + m[8] * m[2] * m[7] - m[8] * m[3] * m[6]
        inv[11] = -m[0] * m[5] * m[11] + m[0] * m[7] * m[9] + m[4] * m[1] * m[11] - m[4] * m[3] * m[9] - m[8] * m[1] * m[7] + m[8] * m[3] * m[5]
        inv[15] = m[0] * m[5] * m[10] - m[0] * m[6] * m[9] - m[4] * m[1] * m[10] + m[4] * m[2] * m[9] + m[8] * m[1] * m[6] - m[8] * m[2] * m[5]

        val det = m[0] * inv[0] + m[1] * inv[4] + m[2] * inv[8] + m[3] * inv[12]
        if (abs(det) < 1e-8f) return null
        val invDet = 1f / det
        for (i in 0 until 16) inv[i] *= invDet
        return inv
    }

    fun perspectiveMat4(fovYRad: Float, aspect: Float, near: Float, far: Float): FloatArray {
        val f = 1f / kotlin.math.tan(fovYRad / 2f)
        val nf = 1f / (near - far)
        return floatArrayOf(
            f / aspect, 0f, 0f, 0f,
            0f, f, 0f, 0f,
            0f, 0f, (far + near) * nf, -1f,
            0f, 0f, 2f * far * near * nf, 0f
        )
    }

    fun rayFromNdc(ndcX: Float, ndcY: Float, invViewProj: FloatArray): Ray {
        val near = multiplyMat4Vec4(invViewProj, ndcX, ndcY, -1f, 1f)
        val far = multiplyMat4Vec4(invViewProj, ndcX, ndcY, 1f, 1f)
        val nW = if (abs(near[3]) > 1e-6f) near[3] else 1f
        val fW = if (abs(far[3]) > 1e-6f) far[3] else 1f
        val origin = Vec3(near[0] / nW, near[1] / nW, near[2] / nW)
        val target = Vec3(far[0] / fW, far[1] / fW, far[2] / fW)
        return Ray(origin, (target - origin).normalized())
    }

    fun extractCameraPosition(viewMatrix: FloatArray): Vec3 {
        val invView = invertMat4(viewMatrix) ?: return Vec3.ZERO
        return Vec3(invView[12], invView[13], invView[14])
    }

    fun extractCameraForward(viewMatrix: FloatArray): Vec3 {
        val invView = invertMat4(viewMatrix) ?: return Vec3.FORWARD
        // Column 2 negated is -Z in world space
        return Vec3(-invView[8], -invView[9], -invView[10]).normalized()
    }

    fun curvedRadiusForWidth(widthMeters: Float): Float = max(1.65f, widthMeters * 1.15f)

    /**
     * Intersects a world-space ray with a floating SpatialWindow (either flat or curved) including
     * its 3D chrome bars (bottom drag bar, top Back/Curve/Close buttons, bottom-right resize corner).
     */
    fun intersectWindow(
        worldRay: Ray,
        windowPos: Vec3,
        windowOrient: Quat,
        widthMeters: Float,
        heightMeters: Float,
        curved: Boolean
    ): PanelHit? {
        val invOrient = windowOrient.conjugate()
        val localOrigin = invOrient.rotate(worldRay.origin - windowPos)
        val localDir = invOrient.rotate(worldRay.direction).normalized()

        val barHeight = 0.085f
        val barGap = 0.025f
        val halfW = widthMeters * 0.5f
        val halfH = heightMeters * 0.5f

        // Check flat plane z = 0 for chrome controls (top buttons, bottom drag handle, resize corner)
        var bestHit: PanelHit? = null
        if (abs(localDir.z) > 1e-5f) {
            val tPlane = -localOrigin.z / localDir.z
            if (tPlane > 0.05f) {
                val hx = localOrigin.x + localDir.x * tPlane
                val hy = localOrigin.y + localDir.y * tPlane
                val hitWorld = worldRay.origin + worldRay.direction * tPlane

                // Top button row above content: [Back]  [Curve]  [Close]
                val topMinY = halfH + barGap
                val topMaxY = topMinY + barHeight
                if (hy in topMinY..topMaxY) {
                    val btnW = minOf(0.18f, widthMeters * 0.22f)
                    when {
                        hx in -halfW..(-halfW + btnW) -> {
                            bestHit = PanelHit(tPlane, 0f, 0f, hitWorld, HitRegion.BTN_BACK)
                        }
                        hx in (halfW - btnW * 2.15f)..(halfW - btnW * 1.1f) -> {
                            bestHit = PanelHit(tPlane, 0f, 0f, hitWorld, HitRegion.BTN_CURVE)
                        }
                        hx in (halfW - btnW)..halfW -> {
                            bestHit = PanelHit(tPlane, 0f, 0f, hitWorld, HitRegion.BTN_CLOSE)
                        }
                        hx in -halfW..halfW -> {
                            bestHit = PanelHit(tPlane, 0.5f, 0.5f, hitWorld, HitRegion.TITLE_BAR)
                        }
                    }
                }

                // Bottom drag bar & bottom-right resize grip
                val botMaxY = -halfH - barGap
                val botMinY = botMaxY - barHeight
                if (hy in botMinY..botMaxY && hx in -halfW..halfW) {
                    val resizeW = minOf(0.20f, widthMeters * 0.25f)
                    val region = if (hx >= halfW - resizeW) HitRegion.RESIZE_HANDLE else HitRegion.TITLE_BAR
                    bestHit = PanelHit(tPlane, 0.5f, 0.5f, hitWorld, region)
                }
            }
        }

        // Content surface intersection (curved cylinder arc or flat plane)
        val contentHit = if (curved) {
            intersectCurvedContent(worldRay, localOrigin, localDir, widthMeters, heightMeters)
        } else {
            intersectFlatContent(worldRay, localOrigin, localDir, widthMeters, heightMeters)
        }

        return when {
            bestHit != null && contentHit != null -> if (bestHit.distance < contentHit.distance) bestHit else contentHit
            else -> bestHit ?: contentHit
        }
    }

    private fun intersectFlatContent(
        worldRay: Ray,
        localOrigin: Vec3,
        localDir: Vec3,
        widthMeters: Float,
        heightMeters: Float
    ): PanelHit? {
        if (abs(localDir.z) < 1e-5f) return null
        val t = -localOrigin.z / localDir.z
        if (t <= 0.05f) return null
        val hx = localOrigin.x + localDir.x * t
        val hy = localOrigin.y + localDir.y * t
        val halfW = widthMeters * 0.5f
        val halfH = heightMeters * 0.5f
        if (hx !in -halfW..halfW || hy !in -halfH..halfH) return null
        val u = (hx + halfW) / widthMeters
        val v = 1f - (hy + halfH) / heightMeters // Android View Y=0 is top
        return PanelHit(t, u, v, worldRay.origin + worldRay.direction * t, HitRegion.CONTENT)
    }

    private fun intersectCurvedContent(
        worldRay: Ray,
        localOrigin: Vec3,
        localDir: Vec3,
        widthMeters: Float,
        heightMeters: Float
    ): PanelHit? {
        val radius = curvedRadiusForWidth(widthMeters)
        val halfAngle = (widthMeters * 0.5f) / radius
        val halfH = heightMeters * 0.5f

        val oz = localOrigin.z - radius
        val a = localDir.x * localDir.x + localDir.z * localDir.z
        if (a < 1e-6f) return null
        val b = 2f * (localOrigin.x * localDir.x + oz * localDir.z)
        val c = localOrigin.x * localOrigin.x + oz * oz - radius * radius
        val disc = b * b - 4f * a * c
        if (disc < 0f) return null

        val sqrtDisc = sqrt(disc)
        val tCandidates = floatArrayOf((-b - sqrtDisc) / (2f * a), (-b + sqrtDisc) / (2f * a))
        var bestT = Float.MAX_VALUE
        var bestU = 0f
        var bestV = 0f
        var found = false

        for (t in tCandidates) {
            if (t <= 0.05f || t >= bestT) continue
            val hx = localOrigin.x + localDir.x * t
            val hy = localOrigin.y + localDir.y * t
            val hz = localOrigin.z + localDir.z * t
            if (hy !in -halfH..halfH) continue
            // Front concave half of cylinder has hz <= radius
            if (hz > radius) continue
            val angle = atan2(hx, radius - hz)
            if (abs(angle) <= halfAngle) {
                bestT = t
                bestU = (angle + halfAngle) / (2f * halfAngle)
                bestV = 1f - (hy + halfH) / heightMeters
                found = true
            }
        }
        return if (found) {
            PanelHit(bestT, bestU, bestV, worldRay.origin + worldRay.direction * bestT, HitRegion.CONTENT)
        } else {
            null
        }
    }
}
