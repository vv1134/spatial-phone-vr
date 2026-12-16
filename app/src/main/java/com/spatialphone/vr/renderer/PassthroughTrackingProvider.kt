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
import kotlin.math.max

/**
 * Provides rear-camera passthrough texture updates, camera tracking matrices (ARCore 6DoF when
 * available, Camera2 + Gyroscope 3DoF fallback otherwise), and throttled CPU frames for
 * MediaPipe hand tracking.
 */
class PassthroughTrackingProvider(
    private val activity: Activity,
    private val handTrackingManager: HandTrackingManager
) : SensorEventListener {

    enum class TrackingMode {
        INITIALIZING,
        ARCORE_6DOF,
        GYRO_CAMERA2_3DOF
    }

    @Volatile var mode: TrackingMode = TrackingMode.INITIALIZING
        private set
    @Volatile var statusSummary: String = "Initializing camera..."
        private set

    var cameraTextureId: Int = 0
        private set

    // ARCore state
    private var arSession: Session? = null
    private var lastDisplayRotation: Int = -1
    private var lastGeoWidth: Int = 0
    private var lastGeoHeight: Int = 0
    private var arCoreFrameAvailable = false

    // Camera2 + Gyro fallback state
    private var fallbackSurfaceTexture: SurfaceTexture? = null
    private var fallbackSurface: Surface? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var sensorOrientationDeg: Int = 90
    @Volatile private var fallbackFramePending = false

    private val sensorManager by lazy {
        activity.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    }
    private val rawRotMat = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val remappedRotMat = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val gyroViewMat = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private var hasGyroSample = false
    private var lastHandFeedMs = 0L

    private val ndcQuad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }
    private val transformedTexCoords = FloatArray(8)
    val cameraTexCoordsBuffer: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f))
            position(0)
        }

    fun onGlSurfaceCreated(oesTextureId: Int) {
        cameraTextureId = oesTextureId
        val session = arSession
        if (session != null) {
            runCatching { session.setCameraTextureNames(intArrayOf(cameraTextureId)) }
        } else if (mode == TrackingMode.GYRO_CAMERA2_3DOF) {
            startCamera2OnTexture()
        }
    }

    fun onResume() {
        resolveRearCameraOrientation()
        val availability = runCatching {
            ArCoreApk.getInstance().checkAvailability(activity)
        }.getOrDefault(ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_COMPATIBLE)

        if (availability == ArCoreApk.Availability.SUPPORTED_INSTALLED) {
            if (tryStartArCore()) return
        }
        startFallbackMode(
            if (availability.isSupported) "Gyro 3DoF (Install AR Services for 6DoF)"
            else "Gyro 3DoF + Camera2 Passthrough"
        )
    }

    private fun resolveRearCameraOrientation() {
        runCatching {
            val camMgr = activity.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val rearId = camMgr.cameraIdList.firstOrNull { id ->
                camMgr.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: camMgr.cameraIdList.firstOrNull() ?: return
            sensorOrientationDeg = camMgr.getCameraCharacteristics(rearId)
                .get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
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
            statusSummary = "ARCore 6DoF Spatial Lock Active"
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
        val rotSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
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
            setOnFrameAvailableListener { fallbackFramePending = true }
        }
        fallbackSurfaceTexture = st
        val previewSurface = Surface(st).also { fallbackSurface = it }

        val reader = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2).apply {
            setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    feedHandTrackerIfNeeded(img)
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
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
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

    /**
     * Updates camera texture and computes current center View & Projection matrices.
     * Returns true when ARCore has active 6DoF tracking.
     */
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
                    val frame: Frame = session.update()
                    val cam = frame.camera
                    if (frame.hasDisplayGeometryChanged() || !arCoreFrameAvailable) {
                        ndcQuad.position(0)
                        frame.transformCoordinates2d(
                            Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,
                            ndcQuad,
                            Coordinates2d.TEXTURE_NORMALIZED,
                            transformedTexCoords
                        )
                        cameraTexCoordsBuffer.position(0)
                        cameraTexCoordsBuffer.put(transformedTexCoords)
                        cameraTexCoordsBuffer.position(0)
                        arCoreFrameAvailable = true
                    }

                    feedHandTrackerFromArCore(frame)

                    if (cam.trackingState == TrackingState.TRACKING) {
                        cam.getViewMatrix(outViewMatrix, 0)
                        cam.getProjectionMatrix(outProjMatrix, 0, 0.08f, 40f)
                        return true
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

        // Camera2 + Gyroscope 3DoF path
        if (fallbackFramePending) {
            fallbackFramePending = false
            runCatching { fallbackSurfaceTexture?.updateTexImage() }
        }
        // Standard landscape sensor texture UV (aspect-preserving center crop)
        updateFallbackCameraUvs(aspect)

        if (hasGyroSample) {
            System.arraycopy(gyroViewMat, 0, outViewMatrix, 0, 16)
        } else {
            Matrix.setIdentityM(outViewMatrix, 0)
        }
        val proj = Math3D.perspectiveMat4(Math.toRadians(62.0).toFloat(), aspect, 0.08f, 40f)
        System.arraycopy(proj, 0, outProjMatrix, 0, 16)
        return false
    }

    private fun updateFallbackCameraUvs(eyeAspect: Float) {
        val camAspect = 16f / 9f
        var uMin = 0f; var uMax = 1f
        var vMin = 0f; var vMax = 1f
        if (camAspect > eyeAspect) {
            val keep = (eyeAspect / camAspect).coerceIn(0.3f, 1f)
            val pad = (1f - keep) * 0.5f
            uMin = pad; uMax = 1f - pad
        } else {
            val keep = (camAspect / eyeAspect).coerceIn(0.3f, 1f)
            val pad = (1f - keep) * 0.5f
            vMin = pad; vMax = 1f - pad
        }
        // OpenGL quad corners: (-1,-1), (1,-1), (-1,1), (1,1); SurfaceTexture Y is inverted
        cameraTexCoordsBuffer.position(0)
        cameraTexCoordsBuffer.put(floatArrayOf(
            uMin, vMax,
            uMax, vMax,
            uMin, vMin,
            uMax, vMin
        ))
        cameraTexCoordsBuffer.position(0)
    }

    private fun feedHandTrackerFromArCore(frame: Frame) {
        if (!handTrackingManager.enabled || !handTrackingManager.isReady()) return
        val now = System.currentTimeMillis()
        if (now - lastHandFeedMs < 55L) return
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
        if (!handTrackingManager.enabled || !handTrackingManager.isReady()) return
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
            targetMaxWidth = 240,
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
        if (event.sensor.type == Sensor.TYPE_ROTATION_VECTOR ||
            event.sensor.type == Sensor.TYPE_GAME_ROTATION_VECTOR
        ) {
            SensorManager.getRotationMatrixFromVector(rawRotMat, event.values)
            val rotation = activity.windowManager.defaultDisplay.rotation
            when (rotation) {
                Surface.ROTATION_90 -> SensorManager.remapCoordinateSystem(
                    rawRotMat, SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X, remappedRotMat
                )
                Surface.ROTATION_270 -> SensorManager.remapCoordinateSystem(
                    rawRotMat, SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X, remappedRotMat
                )
                else -> System.arraycopy(rawRotMat, 0, remappedRotMat, 0, 16)
            }
            // View matrix is transpose/inverse of camera-to-world rotation
            Matrix.transposeM(gyroViewMat, 0, remappedRotMat, 0)
            hasGyroSample = true
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val TAG = "PassthroughTracking"
    }
}
