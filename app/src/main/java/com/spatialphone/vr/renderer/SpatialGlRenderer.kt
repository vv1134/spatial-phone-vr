package com.spatialphone.vr.renderer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.view.Surface
import android.view.WindowManager
import com.spatialphone.vr.input.HandTrackingManager
import com.spatialphone.vr.input.SpatialInputController
import com.spatialphone.vr.spatial.DockAction
import com.spatialphone.vr.spatial.DockButtonSpec
import com.spatialphone.vr.spatial.HitRegion
import com.spatialphone.vr.spatial.Math3D
import com.spatialphone.vr.spatial.Quat
import com.spatialphone.vr.spatial.SpatialWindow
import com.spatialphone.vr.spatial.Vec3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.sin

/**
 * Stereoscopic VR + Mono AR OpenGL ES 2.0 renderer.
 * Renders live camera passthrough, anchored flat & curved VirtualDisplay/WebView windows,
 * crisp 2D-textured 3D chrome & Spatial Dock buttons, 3D laser pointer, and hand landmarks.
 */
class SpatialGlRenderer(
    private val context: Context,
    private val trackingProvider: PassthroughTrackingProvider,
    private val handTrackingManager: HandTrackingManager,
    private val inputController: SpatialInputController,
    private val onWindowSurfaceReady: (SpatialWindow) -> Unit
) : GLSurfaceView.Renderer {

    @Volatile var stereoVrMode: Boolean = false
    @Volatile var transparentWindows: Boolean = false
    @Volatile var followHeadMode: Boolean = false
    @Volatile var ipdMeters: Float = 0.064f
    @Volatile var passthroughDimLevel: Float = 0.0f

    private val windows = mutableListOf<SpatialWindow>()
    private val pendingInitQueue = ConcurrentLinkedQueue<SpatialWindow>()
    private val pendingRemoveQueue = ConcurrentLinkedQueue<SpatialWindow>()
    @Volatile private var pendingRecenter = true

    private var viewportW = 1280
    private var viewportH = 720

    // Dock state anchored smoothly in world space
    private var dockCenter = Vec3(0f, -0.62f, -1.55f)
    private var dockOrient = Quat.IDENTITY

    val dockButtons = listOf(
        DockButtonSpec(DockAction.NEW_YOUTUBE, "YouTube", 0xFFEF4444.toInt()),
        DockButtonSpec(DockAction.NEW_BROWSER, "Browser", 0xFF38BDF8.toInt()),
        DockButtonSpec(DockAction.TOGGLE_APPS, "Apps", 0xFF8B5CF6.toInt()),
        DockButtonSpec(DockAction.TOGGLE_KEYBOARD, "Keys", 0xFF10B981.toInt()),
        DockButtonSpec(DockAction.TOGGLE_TRANSPARENT, "Glass", 0xFF06B6D4.toInt()),
        DockButtonSpec(DockAction.TOGGLE_FOLLOW, "Room", 0xFF6366F1.toInt()),
        DockButtonSpec(DockAction.TOGGLE_VR_MODE, "VR/Full", 0xFFF59E0B.toInt()),
        DockButtonSpec(DockAction.RECENTER, "Center", 0xFFEC4899.toInt())
    )

    // Programs
    private var progPassthrough = 0
    private var progOesPanel = 0
    private var progTex2d = 0
    private var progSolid = 0

    // Reusable buffers
    private val quadPosBuf = floatBuf(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val unitQuadVerts = floatBuf(floatArrayOf(
        -0.5f, -0.5f, 0f,
         0.5f, -0.5f, 0f,
        -0.5f,  0.5f, 0f,
         0.5f,  0.5f, 0f
    ))
    private val unitQuadUvs = floatBuf(floatArrayOf(
        0f, 1f,
        1f, 1f,
        0f, 0f,
        1f, 0f
    ))

    private val centerViewMat = FloatArray(16)
    private val centerProjMat = FloatArray(16)
    private val eyeViewMat = FloatArray(16)
    private val mvpMat = FloatArray(16)

    // Cached GL textures for 2D UI labels
    private val buttonTextureCache = mutableMapOf<String, Int>()

    fun enqueueAddWindow(win: SpatialWindow) {
        pendingInitQueue.add(win)
    }

    fun enqueueRemoveWindow(win: SpatialWindow) {
        win.isClosed = true
        pendingRemoveQueue.add(win)
    }

    fun requestRecenter() {
        pendingRecenter = true
    }

    fun getWindowsSnapshot(): List<SpatialWindow> = synchronized(windows) { windows.toList() }

    fun getWindowById(id: Int): SpatialWindow? = synchronized(windows) {
        windows.firstOrNull { it.id == id }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)

        progPassthrough = SpatialShaders.linkProgram(SpatialShaders.PASSTHROUGH_VERT, SpatialShaders.PASSTHROUGH_FRAG)
        progOesPanel = SpatialShaders.linkProgram(SpatialShaders.OES_PANEL_VERT, SpatialShaders.OES_PANEL_FRAG)
        progTex2d = SpatialShaders.linkProgram(SpatialShaders.TEXTURE_2D_VERT, SpatialShaders.TEXTURE_2D_FRAG)
        progSolid = SpatialShaders.linkProgram(SpatialShaders.SOLID_VERT, SpatialShaders.SOLID_FRAG)

        val camTex = genOesTexture()
        trackingProvider.onGlSurfaceCreated(camTex)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportW = width.coerceAtLeast(1)
        viewportH = height.coerceAtLeast(1)
    }

    override fun onDrawFrame(gl: GL10?) {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        val displayRot = wm.defaultDisplay.rotation
        val eyeW = if (stereoVrMode) viewportW / 2 else viewportW
        val eyeH = viewportH
        trackingProvider.updateDisplayGeometry(displayRot, eyeW, eyeH)

        trackingProvider.updateFrame(eyeW, eyeH, centerViewMat, centerProjMat)
        processWindowQueues()

        if (pendingRecenter) {
            pendingRecenter = false
            recenterAllToCurrentView()
        }

        // Pull latest frames from all window SurfaceTextures on the GL thread
        val snapshot = synchronized(windows) { windows.toList() }
        for (win in snapshot) {
            if (win.hasNewFrame.compareAndSet(true, false)) {
                runCatching {
                    win.surfaceTexture?.updateTexImage()
                    win.surfaceTexture?.getTransformMatrix(win.texTransformMatrix)
                }
            }
        }

        if (followHeadMode) {
            updateFollowPose(snapshot)
        }

        // Update raycasting & input using center view pose
        inputController.updateFrame(
            eyeViewMatrix = centerViewMat,
            eyeProjMatrix = centerProjMat,
            windows = snapshot,
            dockCenter = dockCenter,
            dockOrientation = dockOrient,
            dockButtons = dockButtons,
            handState = handTrackingManager.latestState
        )

        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)

        if (stereoVrMode) {
            val halfW = viewportW / 2
            // Left eye
            GLES20.glViewport(0, 0, halfW, viewportH)
            buildEyeViewMatrix(centerViewMat, -ipdMeters * 0.5f, eyeViewMat)
            renderSceneForEye(eyeViewMat, centerProjMat, snapshot)

            // Right eye
            GLES20.glViewport(halfW, 0, viewportW - halfW, viewportH)
            buildEyeViewMatrix(centerViewMat, +ipdMeters * 0.5f, eyeViewMat)
            renderSceneForEye(eyeViewMat, centerProjMat, snapshot)

            // Thin center divider line in VR Box view
            GLES20.glViewport(0, 0, viewportW, viewportH)
            drawCenterVrDivider()
        } else {
            GLES20.glViewport(0, 0, viewportW, viewportH)
            renderSceneForEye(centerViewMat, centerProjMat, snapshot)
        }
    }

    private fun buildEyeViewMatrix(baseView: FloatArray, eyeOffsetX: Float, out: FloatArray) {
        System.arraycopy(baseView, 0, out, 0, 16)
        // Shift camera along eye X axis in view space: view' = translate(-eyeOffsetX, 0, 0) * baseView
        out[12] -= eyeOffsetX
    }

    private fun renderSceneForEye(
        viewMatrix: FloatArray,
        projMatrix: FloatArray,
        snapshot: List<SpatialWindow>
    ) {
        // 1. Camera passthrough background
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        drawPassthroughBackground()

        // 2. 3D Anchored Spatial Windows (sorted far to near)
        val camPos = Math3D.extractCameraPosition(viewMatrix)
        val sorted = snapshot.sortedByDescending { win ->
            val (pos, _) = win.currentPose()
            (pos - camPos).lengthSquared()
        }

        val viewProj = Math3D.multiplyMat4(projMatrix, viewMatrix)
        for (win in sorted) {
            if (!win.isInitialized || win.isClosed) continue
            drawSpatialWindow(win, viewProj)
        }

        // 3. Floating Spatial Dock (always visible in VR Mode, or when multiple windows exist)
        if (stereoVrMode) {
            drawSpatialDock(viewProj)
        }

        // 4. 3D Pointer Cursor Dot (shown in VR mode, Mouse mode, or Hand Tracking mode)
        if (stereoVrMode || inputController.activeSource != SpatialInputController.SourceMode.GAZE) {
            drawCursorReticle(viewProj, viewMatrix, projMatrix)
        }
    }

    private fun drawPassthroughBackground() {
        GLES20.glUseProgram(progPassthrough)
        val posLoc = GLES20.glGetAttribLocation(progPassthrough, "aPosition")
        val texLoc = GLES20.glGetAttribLocation(progPassthrough, "aTexCoord")
        val texMatLoc = GLES20.glGetUniformLocation(progPassthrough, "uTexMatrix")
        val samplerLoc = GLES20.glGetUniformLocation(progPassthrough, "uTexture")
        val dimLoc = GLES20.glGetUniformLocation(progPassthrough, "uDimAlpha")

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, trackingProvider.cameraTextureId)
        GLES20.glUniform1i(samplerLoc, 0)
        GLES20.glUniformMatrix4fv(texMatLoc, 1, false, trackingProvider.cameraTexMatrix, 0)
        GLES20.glUniform1f(dimLoc, if (transparentWindows) 0f else passthroughDimLevel)

        quadPosBuf.position(0)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, quadPosBuf)

        trackingProvider.cameraTexCoordsBuffer.position(0)
        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 0, trackingProvider.cameraTexCoordsBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(texLoc)
    }

    private fun drawSpatialWindow(win: SpatialWindow, viewProj: FloatArray) {
        val (pos, orient) = win.currentPose()
        val model = orient.toMatrix4(pos)
        val isHovered = inputController.hoveredWindowId == win.id

        // Backing glow frame (skipped in Transparent AR mode so real background stays crisp)
        if (!win.curved && !transparentWindows) {
            val frameScale = FloatArray(16)
            System.arraycopy(model, 0, frameScale, 0, 16)
            Matrix.scaleM(frameScale, 0, win.widthMeters + 0.03f, win.heightMeters + 0.03f, 1f)
            val frameMvp = Math3D.multiplyMat4(viewProj, frameScale)
            drawSolidUnitQuad(
                frameMvp,
                if (isHovered) floatArrayOf(0.22f, 0.74f, 0.97f, 0.35f)
                else floatArrayOf(0.08f, 0.14f, 0.25f, 0.55f)
            )
        }

        // Main OES Content Surface (flat or curved cinema mesh)
        GLES20.glUseProgram(progOesPanel)
        val mvpLoc = GLES20.glGetUniformLocation(progOesPanel, "uMvpMatrix")
        val texMatLoc = GLES20.glGetUniformLocation(progOesPanel, "uTexMatrix")
        val samplerLoc = GLES20.glGetUniformLocation(progOesPanel, "uTexture")
        val alphaLoc = GLES20.glGetUniformLocation(progOesPanel, "uAlpha")
        val transLoc = GLES20.glGetUniformLocation(progOesPanel, "uTransparentMode")
        val posLoc = GLES20.glGetAttribLocation(progOesPanel, "aPosition")
        val uvLoc = GLES20.glGetAttribLocation(progOesPanel, "aTexCoord")

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, win.oesTextureId)
        GLES20.glUniform1i(samplerLoc, 0)
        GLES20.glUniform1f(alphaLoc, 0.98f)
        GLES20.glUniform1f(transLoc, if (transparentWindows) 1.0f else 0.0f)
        GLES20.glUniformMatrix4fv(texMatLoc, 1, false, win.texTransformMatrix, 0)

        if (win.curved) {
            val (verts, uvs, count) = getOrBuildCurvedMesh(win.id, win.widthMeters, win.heightMeters)
            val curvedMvp = Math3D.multiplyMat4(viewProj, model)
            GLES20.glUniformMatrix4fv(mvpLoc, 1, false, curvedMvp, 0)
            verts.position(0)
            uvs.position(0)
            GLES20.glEnableVertexAttribArray(posLoc)
            GLES20.glVertexAttribPointer(posLoc, 3, GLES20.GL_FLOAT, false, 0, verts)
            GLES20.glEnableVertexAttribArray(uvLoc)
            GLES20.glVertexAttribPointer(uvLoc, 2, GLES20.GL_FLOAT, false, 0, uvs)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, count)
        } else {
            val contentModel = FloatArray(16)
            System.arraycopy(model, 0, contentModel, 0, 16)
            Matrix.scaleM(contentModel, 0, win.widthMeters, win.heightMeters, 1f)
            val contentMvp = Math3D.multiplyMat4(viewProj, contentModel)
            GLES20.glUniformMatrix4fv(mvpLoc, 1, false, contentMvp, 0)
            unitQuadVerts.position(0)
            unitQuadUvs.position(0)
            GLES20.glEnableVertexAttribArray(posLoc)
            GLES20.glVertexAttribPointer(posLoc, 3, GLES20.GL_FLOAT, false, 0, unitQuadVerts)
            GLES20.glEnableVertexAttribArray(uvLoc)
            GLES20.glVertexAttribPointer(uvLoc, 2, GLES20.GL_FLOAT, false, 0, unitQuadUvs)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(uvLoc)

        // Draw 3D Window Chrome (Top buttons: Back / Curve / Close + Bottom Drag & Resize Bar)
        drawWindowChrome(win, model, viewProj, isHovered)
    }

    private fun drawWindowChrome(
        win: SpatialWindow,
        winModel: FloatArray,
        viewProj: FloatArray,
        isHovered: Boolean
    ) {
        val barH = 0.085f
        val gap = 0.025f
        val halfW = win.widthMeters * 0.5f
        val halfH = win.heightMeters * 0.5f
        val topY = halfH + gap + barH * 0.5f
        val botY = -halfH - gap - barH * 0.5f
        val btnW = minOf(0.18f, win.widthMeters * 0.22f)
        val resizeW = minOf(0.20f, win.widthMeters * 0.25f)

        val hoveredReg = if (isHovered) inputController.hoveredRegion else null

        // Top-left: Back
        drawLocalLabelButton(
            winModel, viewProj,
            -halfW + btnW * 0.5f, topY, btnW, barH,
            "BACK", 0xFF334155.toInt(), hoveredReg == HitRegion.BTN_BACK
        )
        // Top-center title pill (also draggable)
        val titleW = (win.widthMeters - btnW * 3.4f).coerceAtLeast(0.18f)
        drawLocalLabelButton(
            winModel, viewProj,
            -btnW * 0.55f, topY, titleW, barH * 0.85f,
            win.title.take(14), 0xFF0F172A.toInt(), hoveredReg == HitRegion.TITLE_BAR
        )
        // Top-right-1: Curve toggle
        drawLocalLabelButton(
            winModel, viewProj,
            halfW - btnW * 1.625f, topY, btnW, barH,
            if (win.curved) "FLAT" else "CURVE",
            if (win.curved) 0xFF0284C7.toInt() else 0xFF334155.toInt(),
            hoveredReg == HitRegion.BTN_CURVE
        )
        // Top-right-2: Close
        drawLocalLabelButton(
            winModel, viewProj,
            halfW - btnW * 0.5f, topY, btnW, barH,
            "CLOSE", 0xFFDC2626.toInt(), hoveredReg == HitRegion.BTN_CLOSE
        )

        // Bottom grab bar
        val grabW = (win.widthMeters - resizeW - 0.04f).coerceAtLeast(0.25f)
        drawLocalLabelButton(
            winModel, viewProj,
            -resizeW * 0.5f, botY, grabW, barH * 0.72f,
            "DRAG TO MOVE", 0xFF1E293B.toInt(), hoveredReg == HitRegion.TITLE_BAR
        )
        // Bottom-right resize handle
        drawLocalLabelButton(
            winModel, viewProj,
            halfW - resizeW * 0.5f, botY, resizeW, barH * 0.85f,
            "SIZE", 0xFF0EA5E9.toInt(), hoveredReg == HitRegion.RESIZE_HANDLE
        )
    }

    private fun drawSpatialDock(viewProj: FloatArray) {
        val dockModel = dockOrient.toMatrix4(dockCenter)
        val btnW = 0.21f
        val gap = 0.025f
        val totalW = dockButtons.size * btnW + (dockButtons.size - 1) * gap
        val startX = -totalW * 0.5f

        // Backing bar
        val bgModel = FloatArray(16)
        System.arraycopy(dockModel, 0, bgModel, 0, 16)
        Matrix.translateM(bgModel, 0, 0f, 0f, -0.005f)
        Matrix.scaleM(bgModel, 0, totalW + 0.08f, 0.14f, 1f)
        drawSolidUnitQuad(Math3D.multiplyMat4(viewProj, bgModel), floatArrayOf(0.05f, 0.09f, 0.16f, 0.82f))

        for (i in dockButtons.indices) {
            val spec = dockButtons[i]
            val cx = startX + i * (btnW + gap) + btnW * 0.5f
            val hovered = inputController.hoveredDockAction == spec.action
            val label = when (spec.action) {
                DockAction.TOGGLE_VR_MODE -> if (stereoVrMode) "VR:ON" else "FULL"
                DockAction.TOGGLE_TRANSPARENT -> if (transparentWindows) "GLASS" else "SOLID"
                DockAction.TOGGLE_FOLLOW -> if (followHeadMode) "FOLLOW" else "ROOM"
                else -> spec.label
            }
            drawLocalLabelButton(
                dockModel, viewProj,
                cx, 0f, btnW, 0.105f,
                label, spec.accentHex, hovered
            )
        }
    }

    private fun drawLocalLabelButton(
        parentModel: FloatArray,
        viewProj: FloatArray,
        localX: Float,
        localY: Float,
        w: Float,
        h: Float,
        label: String,
        bgColor: Int,
        highlighted: Boolean
    ) {
        val m = FloatArray(16)
        System.arraycopy(parentModel, 0, m, 0, 16)
        Matrix.translateM(m, 0, localX, localY, 0.004f)
        val scale = if (highlighted) 1.07f else 1.0f
        Matrix.scaleM(m, 0, w * scale, h * scale, 1f)
        val finalMvp = Math3D.multiplyMat4(viewProj, m)

        val texId = getOrCreateLabelTexture(label, bgColor, highlighted)
        GLES20.glUseProgram(progTex2d)
        val mvpLoc = GLES20.glGetUniformLocation(progTex2d, "uMvpMatrix")
        val samplerLoc = GLES20.glGetUniformLocation(progTex2d, "uTexture")
        val alphaLoc = GLES20.glGetUniformLocation(progTex2d, "uAlpha")
        val posLoc = GLES20.glGetAttribLocation(progTex2d, "aPosition")
        val uvLoc = GLES20.glGetAttribLocation(progTex2d, "aTexCoord")

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glUniform1i(samplerLoc, 0)
        GLES20.glUniform1f(alphaLoc, 0.96f)
        GLES20.glUniformMatrix4fv(mvpLoc, 1, false, finalMvp, 0)

        unitQuadVerts.position(0)
        unitQuadUvs.position(0)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 3, GLES20.GL_FLOAT, false, 0, unitQuadVerts)
        GLES20.glEnableVertexAttribArray(uvLoc)
        GLES20.glVertexAttribPointer(uvLoc, 2, GLES20.GL_FLOAT, false, 0, unitQuadUvs)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(uvLoc)
    }

    private fun drawCursorReticle(viewProj: FloatArray, viewMat: FloatArray, projMat: FloatArray) {
        val invViewProj = Math3D.invertMat4(Math3D.multiplyMat4(projMat, viewMat)) ?: return
        val ray = Math3D.rayFromNdc(inputController.cursorNdcX, inputController.cursorNdcY, invViewProj)
        val hitDist = inputController.cursorHitDistance.coerceIn(0.4f, 6.0f)
        val hitPoint = ray.origin + ray.direction * hitDist
        val camPos = Math3D.extractCameraPosition(viewMat)

        val cursorOrient = Quat.facingDirection(camPos - hitPoint)
        val model = cursorOrient.toMatrix4(hitPoint)
        val radius = if (inputController.isPointerPressed) 0.022f else 0.032f
        Matrix.scaleM(model, 0, radius, radius, 1f)
        val cursorMvp = Math3D.multiplyMat4(viewProj, model)

        val color = when {
            inputController.isPointerPressed -> floatArrayOf(0.16f, 0.92f, 0.55f, 0.95f)
            inputController.activeSource == SpatialInputController.SourceMode.HAND -> floatArrayOf(0.22f, 0.85f, 1.0f, 0.9f)
            inputController.activeSource == SpatialInputController.SourceMode.MOUSE -> floatArrayOf(1.0f, 0.95f, 0.35f, 0.9f)
            else -> floatArrayOf(1.0f, 1.0f, 1.0f, 0.78f)
        }
        drawSolidUnitQuad(cursorMvp, color)
    }

    private fun drawCenterVrDivider() {
        val identity = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
        Matrix.scaleM(identity, 0, 0.004f, 2.0f, 1f)
        drawSolidUnitQuad(identity, floatArrayOf(0.02f, 0.02f, 0.04f, 0.92f))
    }

    private fun drawSolidUnitQuad(mvp: FloatArray, rgba: FloatArray) {
        GLES20.glUseProgram(progSolid)
        val mvpLoc = GLES20.glGetUniformLocation(progSolid, "uMvpMatrix")
        val colLoc = GLES20.glGetUniformLocation(progSolid, "uColor")
        val posLoc = GLES20.glGetAttribLocation(progSolid, "aPosition")
        GLES20.glUniformMatrix4fv(mvpLoc, 1, false, mvp, 0)
        GLES20.glUniform4fv(colLoc, 1, rgba, 0)
        unitQuadVerts.position(0)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 3, GLES20.GL_FLOAT, false, 0, unitQuadVerts)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(posLoc)
    }

    private data class CurvedMesh(val verts: FloatBuffer, val uvs: FloatBuffer, val vertexCount: Int)

    private val curvedMeshes = mutableMapOf<String, CurvedMesh>()

    private fun getOrBuildCurvedMesh(winId: Int, widthM: Float, heightM: Float): CurvedMesh {
        val key = "$winId:${(widthM * 100).toInt()}:${(heightM * 100).toInt()}"
        curvedMeshes[key]?.let { return it }

        val segs = 28
        val radius = Math3D.curvedRadiusForWidth(widthM)
        val halfAngle = (widthM * 0.5f) / radius
        val halfH = heightM * 0.5f

        val verts = FloatArray((segs + 1) * 2 * 3)
        val uvs = FloatArray((segs + 1) * 2 * 2)
        var vi = 0
        var ui = 0

        for (i in 0..segs) {
            val u = i.toFloat() / segs.toFloat()
            val angle = -halfAngle + u * (2f * halfAngle)
            val x = radius * sin(angle)
            val z = radius * (1f - cos(angle))

            // Bottom vertex
            verts[vi++] = x; verts[vi++] = -halfH; verts[vi++] = z
            uvs[ui++] = u; uvs[ui++] = 1f

            // Top vertex
            verts[vi++] = x; verts[vi++] = halfH; verts[vi++] = z
            uvs[ui++] = u; uvs[ui++] = 0f
        }

        val mesh = CurvedMesh(floatBuf(verts), floatBuf(uvs), (segs + 1) * 2)
        curvedMeshes[key] = mesh
        return mesh
    }

    private fun getOrCreateLabelTexture(label: String, bgColor: Int, highlighted: Boolean): Int {
        val key = "$label|$bgColor|$highlighted"
        buttonTextureCache[key]?.let { return it }

        val w = 256
        val h = 96
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.TRANSPARENT)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = bgColor
            alpha = if (highlighted) 250 else 210
        }
        val rect = RectF(6f, 6f, w - 6f, h - 6f)
        canvas.drawRoundRect(rect, 24f, 24f, bgPaint)

        if (highlighted) {
            val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 5f
                color = Color.WHITE
            }
            canvas.drawRoundRect(rect, 24f, 24f, stroke)
        }

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 31f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val fm = textPaint.fontMetrics
        val baseline = h * 0.5f - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(label, w * 0.5f, baseline, textPaint)

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        bmp.recycle()

        buttonTextureCache[key] = tex[0]
        return tex[0]
    }

    private fun processWindowQueues() {
        while (true) {
            val win = pendingInitQueue.poll() ?: break
            val texId = genOesTexture()
            val st = SurfaceTexture(texId).apply {
                setDefaultBufferSize(win.surfaceWidthPx, win.surfaceHeightPx)
                setOnFrameAvailableListener { win.hasNewFrame.set(true) }
            }
            val surf = Surface(st)
            win.oesTextureId = texId
            win.surfaceTexture = st
            win.surface = surf

            placeInFrontOfCamera(win, offsetIndex = synchronized(windows) { windows.size })
            synchronized(windows) { windows.add(win) }
            onWindowSurfaceReady(win)
        }

        while (true) {
            val win = pendingRemoveQueue.poll() ?: break
            synchronized(windows) { windows.remove(win) }
            runCatching { win.arAnchor?.detach() }
            win.arAnchor = null
            runCatching { win.surface?.release() }
            runCatching { win.surfaceTexture?.release() }
            if (win.oesTextureId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(win.oesTextureId), 0)
                win.oesTextureId = 0
            }
            win.releaseHandler?.invoke()
        }
    }

    private fun computeAimForwardAndRight(): Pair<Vec3, Vec3> {
        val rawForward = Math3D.extractCameraForward(centerViewMat)
        val useHoriz = kotlin.math.abs(rawForward.y) < 0.68f
        val forward = if (useHoriz) {
            Vec3(rawForward.x, 0f, rawForward.z).let {
                if (it.lengthSquared() < 1e-4f) Vec3.FORWARD else it.normalized()
            }
        } else {
            rawForward.normalized()
        }
        val right = forward.cross(Vec3.UP).let {
            if (it.lengthSquared() < 1e-4f) Vec3(1f, 0f, 0f) else it.normalized()
        }
        return forward to right
    }

    private fun updateFollowPose(snapshot: List<SpatialWindow>) {
        val camPos = Math3D.extractCameraPosition(centerViewMat)
        val (forward, right) = computeAimForwardAndRight()

        val targetDock = camPos + forward * 1.45f + Vec3(0f, -0.56f, 0f)
        dockCenter = dockCenter.lerp(targetDock, 0.08f)
        dockOrient = Quat.slerp(dockOrient, Quat.facingDirection(camPos - dockCenter), 0.08f)

        val activeWindows = snapshot.filter { !it.isClosed }
        activeWindows.forEachIndexed { idx, win ->
            if (inputController.hoveredWindowId == win.id && inputController.isPointerPressed) return@forEachIndexed
            val offset = (idx - (activeWindows.size - 1) * 0.5f) * 1.25f
            val dist = if (win.curved) 2.25f else 1.85f
            val targetPos = camPos + forward * dist + right * offset + Vec3(0f, 0.04f, 0f)
            val targetOrient = Quat.facingDirection(camPos - targetPos)
            win.arAnchor?.detach()
            win.arAnchor = null
            win.worldPosition = win.worldPosition.lerp(targetPos, 0.07f)
            win.worldOrientation = Quat.slerp(win.worldOrientation, targetOrient, 0.07f)
        }
    }

    fun placeInFrontOfCamera(win: SpatialWindow, offsetIndex: Int = 0) {
        val camPos = Math3D.extractCameraPosition(centerViewMat)
        val (forward, right) = computeAimForwardAndRight()
        val lateralOffset = when (offsetIndex % 3) {
            0 -> 0f
            1 -> 0.45f
            else -> -0.45f
        }
        val dist = if (win.curved) 2.25f else 1.75f
        val targetPos = camPos + forward * dist + right * lateralOffset + Vec3(0f, 0.04f, 0f)
        val orient = Quat.facingDirection(camPos - targetPos)
        win.arAnchor?.detach()
        win.arAnchor = trackingProvider.createWorldAnchor(targetPos, orient)
        win.worldPosition = targetPos
        win.worldOrientation = orient
    }

    private fun recenterAllToCurrentView() {
        val camPos = Math3D.extractCameraPosition(centerViewMat)
        val (forward, right) = computeAimForwardAndRight()

        dockCenter = camPos + forward * 1.45f + Vec3(0f, -0.56f, 0f)
        dockOrient = Quat.facingDirection(camPos - dockCenter)

        val snapshot = synchronized(windows) { windows.filter { !it.isClosed } }
        snapshot.forEachIndexed { idx, win ->
            val offset = (idx - (snapshot.size - 1) * 0.5f) * 1.30f
            val dist = if (win.curved) 2.25f else 1.75f
            val pos = camPos + forward * dist + right * offset + Vec3(0f, 0.04f, 0f)
            val orient = Quat.facingDirection(camPos - pos)
            win.arAnchor?.detach()
            win.arAnchor = trackingProvider.createWorldAnchor(pos, orient)
            win.worldPosition = pos
            win.worldOrientation = orient
        }
    }

    fun updateAnchorForWindow(win: SpatialWindow) {
        val pos = win.worldPosition
        val orient = win.worldOrientation
        win.arAnchor?.detach()
        win.arAnchor = trackingProvider.createWorldAnchor(pos, orient)
    }

    private fun genOesTexture(): Int {
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return tex[0]
    }

    private fun floatBuf(arr: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(arr.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(arr)
                position(0)
            }
}
