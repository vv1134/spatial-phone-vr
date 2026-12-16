package com.spatialphone.vr.input

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot

data class HandState(
    val detected: Boolean = false,
    val pointerX: Float = 0.5f,
    val pointerY: Float = 0.5f,
    val isPinching: Boolean = false,
    val pinchStrength: Float = 0f,
    val landmarksFlat: FloatArray = FloatArray(0),
    val timestampMs: Long = 0L
)

/**
 * Runs MediaPipe HandLandmarker asynchronously on throttled rear-camera frames
 * to provide Apple Vision Pro style air-pinch clicking and dragging.
 */
class HandTrackingManager(private val context: Context) {

    @Volatile var enabled: Boolean = true
    @Volatile var statusText: String = "Hand Tracking: Initializing"
        private set
    @Volatile var latestState: HandState = HandState()
        private set

    private val executor = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    private var handLandmarker: HandLandmarker? = null

    private var smoothX = 0.5f
    private var smoothY = 0.5f
    private var hasSmoothSeed = false
    private var lastPinching = false
    private var lastDetectTimeMs = 0L

    fun initializeAsync() {
        executor.execute {
            try {
                // Verify bundled asset exists
                context.assets.open(MODEL_ASSET).use { }
                val baseOptions = BaseOptions.builder()
                    .setModelAssetPath(MODEL_ASSET)
                    .build()
                val options = HandLandmarkerOptionsBuilder(baseOptions)
                handLandmarker = HandLandmarker.createFromOptions(context, options)
                statusText = "Hand Tracking: Ready"
            } catch (t: Throwable) {
                statusText = "Hand model unavailable (${t.javaClass.simpleName})"
                Log.w(TAG, statusText, t)
            }
        }
    }

    private fun HandLandmarkerOptionsBuilder(baseOptions: BaseOptions) =
        com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(baseOptions)
            .setRunningMode(RunningMode.IMAGE)
            .setNumHands(1)
            .setMinHandDetectionConfidence(0.45f)
            .setMinHandPresenceConfidence(0.45f)
            .setMinTrackingConfidence(0.45f)
            .build()

    fun isReady(): Boolean = handLandmarker != null

    /**
     * Submits a downscaled upright Bitmap for detection. Drops frame immediately if busy or disabled,
     * keeping GL rendering at full frame rate. Takes ownership of [bitmap] and recycles it.
     */
    fun processFrameAsync(bitmap: Bitmap) {
        if (!enabled || handLandmarker == null) {
            bitmap.recycle()
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastDetectTimeMs < 45L || !busy.compareAndSet(false, true)) {
            bitmap.recycle()
            return
        }
        lastDetectTimeMs = now

        executor.execute {
            try {
                val landmarker = handLandmarker ?: return@execute
                val mpImage = BitmapImageBuilder(bitmap).build()
                val result = landmarker.detect(mpImage)
                updateFromResult(result)
            } catch (t: Throwable) {
                Log.w(TAG, "Hand detection failed: ${t.message}")
            } finally {
                bitmap.recycle()
                busy.set(false)
            }
        }
    }

    private fun updateFromResult(result: HandLandmarkerResult) {
        val hands = result.landmarks()
        val now = System.currentTimeMillis()
        if (hands.isEmpty()) {
            hasSmoothSeed = false
            lastPinching = false
            latestState = HandState(detected = false, timestampMs = now)
            return
        }

        val lm = hands[0]
        if (lm.size < 21) return

        val wrist = lm[0]
        val thumbTip = lm[4]
        val indexTip = lm[8]
        val middleMcp = lm[9]

        val handScale = hypot(
            (wrist.x() - middleMcp.x()).toDouble(),
            (wrist.y() - middleMcp.y()).toDouble()
        ).toFloat().coerceAtLeast(0.05f)

        val pinchDist = hypot(
            (thumbTip.x() - indexTip.x()).toDouble(),
            (thumbTip.y() - indexTip.y()).toDouble()
        ).toFloat()

        val ratio = pinchDist / handScale
        val isPinch = if (lastPinching) ratio < 0.50f else ratio < 0.36f
        lastPinching = isPinch

        val pinchStrength = (1f - (ratio - 0.25f) / 0.45f).coerceIn(0f, 1f)

        // Aim with midpoint between thumb and index while pinching, or index tip when open
        val rawX = if (isPinch) (thumbTip.x() + indexTip.x()) * 0.5f else indexTip.x()
        val rawY = if (isPinch) (thumbTip.y() + indexTip.y()) * 0.5f else indexTip.y()

        if (!hasSmoothSeed) {
            smoothX = rawX
            smoothY = rawY
            hasSmoothSeed = true
        } else {
            val alpha = 0.36f
            smoothX += (rawX - smoothX) * alpha
            smoothY += (rawY - smoothY) * alpha
        }

        val flat = FloatArray(lm.size * 2)
        for (i in lm.indices) {
            flat[i * 2] = lm[i].x()
            flat[i * 2 + 1] = lm[i].y()
        }

        latestState = HandState(
            detected = true,
            pointerX = smoothX.coerceIn(0f, 1f),
            pointerY = smoothY.coerceIn(0f, 1f),
            isPinching = isPinch,
            pinchStrength = pinchStrength,
            landmarksFlat = flat,
            timestampMs = now
        )
    }

    fun release() {
        executor.shutdownNow()
        runCatching { handLandmarker?.close() }
        handLandmarker = null
    }

    companion object {
        private const val TAG = "HandTrackingManager"
        private const val MODEL_ASSET = "hand_landmarker.task"
    }
}
