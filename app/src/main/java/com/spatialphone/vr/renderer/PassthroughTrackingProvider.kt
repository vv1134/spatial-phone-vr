package com.spatialphone.vr.renderer

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.google.ar.core.Anchor
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.spatialphone.vr.input.HandTrackingManager
import com.spatialphone.vr.input.YuvBitmapConverter
import com.spatialphone.vr.spatial.Math3D
import com.spatialphone.vr.spatial.Quat
import com.spatialphone.vr.spatial.Vec3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Provides smooth rear-camera passthrough texture updates and head tracking.
 * Defaults to Camera2 + GAME_ROTATION_VECTOR (60 FPS, zero compass jitter, zero ARCore flicker),
 * with optional ARCore 6DoF room anchoring that holds last valid pose during brief tracking drops.
 */
class PassthroughTrackingProvider(
    private val activity: Activity,
    private val handTrackingManager: HandTrackingManager,
    private val onFirstTrackingReady: () -> Unit
) : SensorEventListener {

    enum class TrackingMode {
        INITIALIZING,
        ARCORE_6DOF,
        GYRO_CAMERA2_3DOF
    }

    @Volatile var mode: TrackingMode = TrackingMode.INITIALIZING
        private set
    @Volatile var statusSummary: String = "Starting camera..."
        private set
    @Volatile var arCore6DofEnabled: Boolean = false
        private set

    var cameraTextureId: Int = 0
        private set

    val cameraTexMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

    // ARCore state
    private var arSession: Session? = null
    private var lastDisplayRotation: Int = -1
    private var lastGeoWidth: Int = 0
    private var lastGeoHeight: Int = 0
    private var arCoreFrameAvailable = false
    private val lastValidArViewMat = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val lastValidArProjMat = FloatArray(16)
    private var hasValidArPose = false

    // Camera2 + Gyro state
    private var fallbackSurfaceTexture: SurfaceTexture? = null
    private var fallbackSurface: Surface? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var sensorOrientationDeg: Int = 90
    private var cameraAspect: Float = 16f / 9f
    private val fallbackFramePending = AtomicBoolean(false)

    private val sensorManager by lazy {
        activity.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    }
    private val gyroLock = Any()
    private val rawRotMat = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val remappedRotMat = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val alignedRotMat = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val gyroViewMat = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private var smoothedGyroQuat: Quat = Quat.IDENTITY
    @Volatile private var hasGyroSample = false
    private var firstSampleNotified = false
    private var lastHandFeedMs = 0L

    private val ndcQuad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }
    val cameraTexCoordsBuffer: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
            position(0)
        }

    fun setArCore6Dof(enabled: Boolean): Boolean {
        if (arCore6DofEnabled == enabled) return true
        if (enabled) {
            val avail = runCatching { ArCoreApk.getInstance().checkAvailability(activity) }.getOrNull()
            if (avail != ArCoreApk.Availability.SUPPORTED_INSTALLED) {
                statusSummary = "Google Play Services for AR not installed"
                return false
            }
        }
        arCore6DofEnabled = enabled
        onPause()
        onResume()
        return true
    }

    fun onGlSurfaceCreated(oesTextureId: Int) {
        cameraTextureId = oesTextureId
        val session = arSession
        if (mode == TrackingMode.ARCORE_6DOF && session != null) {
            runCatching { session.setCameraTextureNames(intArrayOf(cameraTextureId)) }
        } else if (mode == TrackingMode.GYRO_CAMERA2_3DOF) {
            startCamera2OnTexture()
        }
    }

    fun onResume() {
        resolveRearCameraOrientation()
        firstSampleNotified = false
        if (arCore6DofEnabled) {
            val availability = runCatching {
                ArCoreApk.getInstance().checkAvailability(activity)
            }.getOrNull()
            if (availability == ArCoreApk.Availability.SUPPORTED_INSTALLED && tryStartArCore()) {
                return
            }
            arCore6DofEnabled = false
        }
        startFallbackMode("Camera2 + Smooth Gyro (60 FPS)")
    }

    private fun resolveRearCameraOrientation() {
        runCatching {
            val camMgr = activity.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val rearId = camMgr.cameraIdList.firstOrNull { id ->
                camMgr.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: camMgr.cameraIdList.firstOrNull() ?: return
            val chars = camMgr.getCameraCharacteristics(rearId)
            sensorOrientationDeg = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = streamMap?.getOutputSizes(SurfaceTexture::class.java)
            val chosen = sizes?.firstOrNull { it.width == 1280 && it.height == 720 }
                ?: sizes?.firstOrNull { it.width in 960..1920 && it.height in 540..1080 }
            if (chosen != null && chosen.height > 0) {
                cameraAspect = chosen.width.toFloat() / chosen.height.toFloat()
            }
        }
    }

    fun onPause() {
        runCatching { arSession?.pause() }
        stopCamera2AndSensors()
    }

    fun onDestroy() {
        runCatching { arSession?.close() }
        arSession = null
        stopCamera2AndSensors()
    }

    private fun tryStartArCore(): Boolean {
        return try {
            Matrix.setIdentityM(cameraTexMatrix, 0)
            val session = arSession ?: Session(activity).also {
                val cfg = Config(it).apply {
                    updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                    focusMode = Config.FocusMode.AUTO
                    planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                }
                it.configure(cfg)
                if (cameraTextureId != 0) {
                    it.setCameraTextureNames(intArrayOf(cameraTextureId))
                }
                arSession = it
            }
            session.resume()
            mode = TrackingMode.ARCORE_6DOF
            statusSummary = "ARCore 6DoF Room Lock Active"
            true
        } catch (t: Throwable) {
            Log.w(TAG, "ARCore unavailable, falling back to Camera2+Gyro: ${t.message}")
            runCatching { arSession?.close() }
            arSession = null
            false
        }
    }

    private fun startFallbackMode(label: String) {
        mode = TrackingMode.GYRO_CAMERA2_3DOF
        statusSummary = label
        // Prefer GAME_ROTATION_VECTOR (no magnetometer jitter indoors/near VR magnets)
        val rotSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (rotSensor != null) {
            sensorManager.registerListener(this, rotSensor, SensorManager.SENSOR_DELAY_GAME)
        }
        if (cameraTextureId != 0) {
            startCamera2OnTexture()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCamera2OnTexture() {
        if (cameraDevice != null) return
        val thread = HandlerThread("Camera2Passthrough").apply { start() }
        bgThread = thread
        val handler = Handler(thread.looper)
        bgHandler = handler

        val camMgr = activity.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val rearId = camMgr.cameraIdList.firstOrNull { id ->
            val chars = camMgr.getCameraCharacteristics(id)
            chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: camMgr.cameraIdList.firstOrNull() ?: return

        val chars = camMgr.getCameraCharacteristics(rearId)
        sensorOrientationDeg = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

        val st = SurfaceTexture(cameraTextureId).apply {
            setDefaultBufferSize(1280, 720)
            setOnFrameAvailableListener { fallbackFramePending.set(true) }
        }
        fallbackSurfaceTexture = st
        val previewSurface = Surface(st).also { fallbackSurface = it }

        val reader = ImageReader.newInstance(480, 360, ImageFormat.YUV_420_888, 2).apply {
            setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    if (handTrackingManager.enabled && handTrackingManager.isReady()) {
                        feedHandTrackerIfNeeded(img)
                    }
                } finally {
                    img.close()
                }
            }, handler)
        }
        imageReader = reader

        runCatching {
            camMgr.openCamera(rearId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    runCatching {
                        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(previewSurface)
                            addTarget(reader.surface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        }
                        @Suppress("DEPRECATION")
                        camera.createCaptureSession(
                            listOf(previewSurface, reader.surface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    captureSession = session
                                    runCatching { session.setRepeatingRequest(req.build(), null, handler) }
                                }

                                override fun onConfigureFailed(session: CameraCaptureSession) {
                                    statusSummary = "Camera2 preview config failed"
                                }
                            },
                            handler
                        )
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                }
            }, handler)
        }.onFailure { t ->
            statusSummary = "Camera open failed: ${t.message}"
        }
    }

    private fun stopCamera2AndSensors() {
        runCatching { sensorManager.unregisterListener(this) }
        runCatching { captureSession?.close() }
        runCatching { cameraDevice?.close() }
        runCatching { imageReader?.close() }
        runCatching { fallbackSurface?.release() }
        runCatching { fallbackSurfaceTexture?.release() }
        captureSession = null
        cameraDevice = null
        imageReader = null
        fallbackSurface = null
        fallbackSurfaceTexture = null
        bgThread?.quitSafely()
        bgThread = null
        bgHandler = null
    }

    fun updateDisplayGeometry(displayRotation: Int, eyeViewportW: Int, eyeViewportH: Int) {
        val safeW = max(1, eyeViewportW)
        val safeH = max(1, eyeViewportH)
        if (lastDisplayRotation != displayRotation || lastGeoWidth != safeW || lastGeoHeight != safeH) {
            lastDisplayRotation = displayRotation
            lastGeoWidth = safeW
            lastGeoHeight = safeH
            arSession?.setDisplayGeometry(displayRotation, safeW, safeH)
        }
    }

    fun updateFrame(
        eyeViewportW: Int,
        eyeViewportH: Int,
        outViewMatrix: FloatArray,
        outProjMatrix: FloatArray
    ): Boolean {
        val aspect = max(1, eyeViewportW).toFloat() / max(1, eyeViewportH).toFloat()

        if (mode == TrackingMode.ARCORE_6DOF) {
            val session = arSession
            if (session != null) {
                try {
                    Matrix.setIdentityM(cameraTexMatrix, 0)
                    val frame: Frame = session.update()
                    val cam = frame.camera
                    if (frame.hasDisplayGeometryChanged() || !arCoreFrameAvailable) {
                        ndcQuad.position(0)
                        cameraTexCoordsBuffer.position(0)
                        frame.transformCoordinates2d(
                            Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,
                            ndcQuad,
                            Coordinates2d.TEXTURE_NORMALIZED,
                            cameraTexCoordsBuffer
                        )
                        cameraTexCoordsBuffer.position(0)
                        arCoreFrameAvailable = true
                    }

                    feedHandTrackerFromArCore(frame)

                    if (cam.trackingState == TrackingState.TRACKING) {
                        cam.getViewMatrix(lastValidArViewMat, 0)
                        cam.getProjectionMatrix(lastValidArProjMat, 0, 0.08f, 40f)
                        System.arraycopy(lastValidArViewMat, 0, outViewMatrix, 0, 16)
                        System.arraycopy(lastValidArProjMat, 0, outProjMatrix, 0, 16)
                        if (!hasValidArPose) {
                            hasValidArPose = true
                            onFirstTrackingReady()
                        }
                        return true
                    } else if (hasValidArPose) {
                        // Hold last valid pose smoothly instead of jumping/blinking to origin
                        System.arraycopy(lastValidArViewMat, 0, outViewMatrix, 0, 16)
                        System.arraycopy(lastValidArProjMat, 0, outProjMatrix, 0, 16)
                        return false
                    } else {
                        Matrix.setIdentityM(outViewMatrix, 0)
                        cam.getProjectionMatrix(outProjMatrix, 0, 0.08f, 40f)
                        return false
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "ARCore update failed: ${t.message}")
                }
            }
        }

        // Camera2 + Smoothed Gyroscope path
        if (fallbackFramePending.compareAndSet(true, false)) {
            runCatching {
                fallbackSurfaceTexture?.updateTexImage()
                fallbackSurfaceTexture?.getTransformMatrix(cameraTexMatrix)
            }
        }
        updateFallbackCameraUvs(aspect)

        synchronized(gyroLock) {
            if (hasGyroSample) {
                System.arraycopy(gyroViewMat, 0, outViewMatrix, 0, 16)
            } else {
                Matrix.setIdentityM(outViewMatrix, 0)
            }
        }
        val proj = Math3D.perspectiveMat4(Math.toRadians(60.0).toFloat(), aspect, 0.08f, 40f)
        System.arraycopy(proj, 0, outProjMatrix, 0, 16)
        return false
    }

    private fun updateFallbackCameraUvs(eyeAspect: Float) {
        var uMin = 0f; var uMax = 1f
        var vMin = 0f; var vMax = 1f
        if (cameraAspect > eyeAspect) {
            val keep = (eyeAspect / cameraAspect).coerceIn(0.35f, 1f)
            val pad = (1f - keep) * 0.5f
            uMin = pad; uMax = 1f - pad
        } else {
            val keep = (cameraAspect / eyeAspect).coerceIn(0.35f, 1f)
            val pad = (1f - keep) * 0.5f
            vMin = pad; vMax = 1f - pad
        }
        // Standard bottom-up OpenGL UVs; cameraTexMatrix handles orientation and Y-flip.
        cameraTexCoordsBuffer.position(0)
        cameraTexCoordsBuffer.put(floatArrayOf(
            uMin, vMin,
            uMax, vMin,
            uMin, vMax,
            uMax, vMax
        ))
        cameraTexCoordsBuffer.position(0)
    }

    private fun feedHandTrackerFromArCore(frame: Frame) {
        if (!handTrackingManager.enabled || !handTrackingManager.isReady()) return
        val now = System.currentTimeMillis()
        if (now - lastHandFeedMs < 80L) return
        lastHandFeedMs = now

        val img = try {
            frame.acquireCameraImage()
        } catch (_: Throwable) {
            return
        }
        try {
            feedHandTrackerIfNeeded(img)
        } finally {
            img.close()
        }
    }

    private fun feedHandTrackerIfNeeded(image: android.media.Image) {
        val now = System.currentTimeMillis()
        if (now - lastHandFeedMs < 80L) return
        lastHandFeedMs = now
        val displayDeg = when (lastDisplayRotation) {
            Surface.ROTATION_0 -> 0
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 90
        }
        val uprightDeg = (sensorOrientationDeg - displayDeg + 360) % 360
        val bmp = YuvBitmapConverter.toDownscaledBitmap(
            image = image,
            targetMaxWidth = 224,
            rotationDegrees = uprightDeg
        ) ?: return
        handTrackingManager.processFrameAsync(bmp)
    }

    fun createWorldAnchor(pos: Vec3, orient: Quat): Anchor? {
        if (mode != TrackingMode.ARCORE_6DOF) return null
        val session = arSession ?: return null
        return runCatching {
            val pose = Pose(
                floatArrayOf(pos.x, pos.y, pos.z),
                floatArrayOf(orient.x, orient.y, orient.z, orient.w)
            )
            session.createAnchor(pose)
        }.getOrNull()
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_GAME_ROTATION_VECTOR ||
            event.sensor.type == Sensor.TYPE_ROTATION_VECTOR
        ) {
            SensorManager.getRotationMatrixFromVector(rawRotMat, event.values)
            @Suppress("DEPRECATION")
            val rotation = activity.windowManager.defaultDisplay.rotation
            when (rotation) {
                Surface.ROTATION_90 -> SensorManager.remapCoordinateSystem(
                    rawRotMat, SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X, remappedRotMat
                )
                Surface.ROTATION_180 -> SensorManager.remapCoordinateSystem(
                    rawRotMat, SensorManager.AXIS_MINUS_X, SensorManager.AXIS_MINUS_Y, remappedRotMat
                )
                Surface.ROTATION_270 -> SensorManager.remapCoordinateSystem(
                    rawRotMat, SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X, remappedRotMat
                )
                else -> System.arraycopy(rawRotMat, 0, remappedRotMat, 0, 16)
            }

            // SensorManager outputs row-major R_world_from_device, which in OpenGL column-major
            // layout is already M_device_from_world. Rotate ENU world (+Z up) into GL world (+Y up, -Z forward).
            Matrix.rotateM(alignedRotMat, 0, remappedRotMat, 0, 90f, 1f, 0f, 0f)
            val targetQuat = Quat.fromRotationMatrix4(alignedRotMat)

            var shouldNotifyFirst = false
            synchronized(gyroLock) {
                if (!hasGyroSample) {
                    smoothedGyroQuat = targetQuat
                    hasGyroSample = true
                    if (!firstSampleNotified) {
                        firstSampleNotified = true
                        shouldNotifyFirst = true
                    }
                } else {
                    smoothedGyroQuat = Quat.slerp(smoothedGyroQuat, targetQuat, 0.30f)
                }
                val mat = smoothedGyroQuat.toMatrix4()
                System.arraycopy(mat, 0, gyroViewMat, 0, 16)
            }
            if (shouldNotifyFirst) {
                onFirstTrackingReady()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val TAG = "PassthroughTracking"
    }
}
