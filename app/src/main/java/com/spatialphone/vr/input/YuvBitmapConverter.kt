package com.spatialphone.vr.input

import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.Image
import kotlin.math.max

/**
 * Fast, stride-safe converter from Android YUV_420_888 camera Image to a downscaled upright Bitmap
 * for MediaPipe hand landmark detection.
 */
object YuvBitmapConverter {

    fun toDownscaledBitmap(
        image: Image,
        targetMaxWidth: Int = 256,
        rotationDegrees: Int = 0
    ): Bitmap? {
        if (image.planes.size < 3) return null
        val srcW = image.width
        val srcH = image.height
        if (srcW <= 0 || srcH <= 0) return null

        val step = max(1, srcW / targetMaxWidth)
        val outW = srcW / step
        val outH = srcH / step
        if (outW <= 0 || outH <= 0) return null

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixStride = vPlane.pixelStride

        val pixels = IntArray(outW * outH)
        var outIdx = 0

        for (oy in 0 until outH) {
            val sy = oy * step
            val yRowOffset = sy * yRowStride
            val uvRow = sy shr 1
            val uRowOffset = uvRow * uRowStride
            val vRowOffset = uvRow * vRowStride

            for (ox in 0 until outW) {
                val sx = ox * step
                val yVal = (yBuf.get(yRowOffset + sx * yPixStride).toInt() and 0xFF) - 16
                val uvCol = sx shr 1
                val uVal = (uBuf.get(uRowOffset + uvCol * uPixStride).toInt() and 0xFF) - 128
                val vVal = (vBuf.get(vRowOffset + uvCol * vPixStride).toInt() and 0xFF) - 128

                val yScaled = if (yVal < 0) 0 else yVal * 1192
                var r = (yScaled + 1634 * vVal) shr 10
                var g = (yScaled - 833 * vVal - 400 * uVal) shr 10
                var b = (yScaled + 2066 * uVal) shr 10

                if (r < 0) r = 0 else if (r > 255) r = 255
                if (g < 0) g = 0 else if (g > 255) g = 255
                if (b < 0) b = 0 else if (b > 255) b = 255

                pixels[outIdx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        val rawBitmap = Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888)
        if (rotationDegrees == 0) return rawBitmap

        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val rotated = Bitmap.createBitmap(rawBitmap, 0, 0, outW, outH, matrix, false)
        if (rotated !== rawBitmap) {
            rawBitmap.recycle()
        }
        return rotated
    }
}
