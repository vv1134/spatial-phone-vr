package com.spatialphone.vr.input

import android.os.SystemClock
import android.view.MotionEvent
import com.spatialphone.vr.spatial.DockAction
import com.spatialphone.vr.spatial.DockButtonSpec
import com.spatialphone.vr.spatial.HitRegion
import com.spatialphone.vr.spatial.Math3D
import com.spatialphone.vr.spatial.PanelHit
import com.spatialphone.vr.spatial.Quat
import com.spatialphone.vr.spatial.Ray
import com.spatialphone.vr.spatial.SpatialWindow
import com.spatialphone.vr.spatial.Vec3
import kotlin.math.abs
import kotlin.math.max

/**
 * Unifies Bluetooth Mouse/Remote pointer, MediaPipe Camera Hand Pinching, and Head Gaze
 * into a single 3D raycast interaction system across windows and the floating Spatial Dock.
 */
class SpatialInputController(
    private val onDockAction: (DockAction) -> Unit,
    private val onRequestWindowClose: (SpatialWindow) -> Unit,
    private val onRequestAnchorUpdate: (SpatialWindow) -> Unit
) {
    enum class SourceMode { GAZE, MOUSE, HAND }

    @Volatile var activeSource: SourceMode = SourceMode.GAZE
        private set
    @Volatile var cursorNdcX: Float = 0f
        private set
    @Volatile var cursorNdcY: Float = 0f
        private set
    @Volatile var isPointerPressed: Boolean = false
        private set
    @Volatile var hoveredWindowId: Int = -1
        private set
    @Volatile var hoveredRegion: HitRegion? = null
        private set
    @Volatile var hoveredDockAction: DockAction? = null
        private set
    @Volatile var cursorHitDistance: Float = 2.0f
        private set
    @Volatile var lastHandState: HandState = HandState()
        private set

    private var mouseLastMoveMs = 0L
    private var mouseDown = false
    private var gazeTriggerDown = false

    private var activeDragWindow: SpatialWindow? = null
    private var activeDragRegion: HitRegion? = null
    private var activeDragDistance: Float = 1.8f
    private var activeResizeStartWidth: Float = 1.6f
    private var activeResizeStartHeight: Float = 0.9f
    private var activeResizeStartRay: Ray? = null
    private var contentDownTimeMs: Long = 0L
    private var activeContentWindow: SpatialWindow? = null

    private var pendingScrollDelta: Float = 0f

    fun onCapturedMouseMove(dx: Float, dy: Float, sensitivity: Float = 0.0022f) {
        cursorNdcX = (cursorNdcX + dx * sensitivity).coerceIn(-0.92f, 0.92f)
        cursorNdcY = (cursorNdcY - dy * sensitivity).coerceIn(-0.92f, 0.92f)
        mouseLastMoveMs = SystemClock.uptimeMillis()
        activeSource = SourceMode.MOUSE
    }

    fun onAbsolutePointerMove(normX: Float, normY: Float) {
        cursorNdcX = (normX * 2f - 1f).coerceIn(-0.95f, 0.95f)
        cursorNdcY = (1f - normY * 2f).coerceIn(-0.95f, 0.95f)
        mouseLastMoveMs = SystemClock.uptimeMillis()
        activeSource = SourceMode.MOUSE
    }

    fun onMouseButton(down: Boolean) {
        mouseDown = down
        mouseLastMoveMs = SystemClock.uptimeMillis()
        activeSource = SourceMode.MOUSE
    }

    fun onMouseScroll(vScroll: Float) {
        pendingScrollDelta += vScroll
        mouseLastMoveMs = SystemClock.uptimeMillis()
    }

    fun onGazeButton(down: Boolean) {
        gazeTriggerDown = down
        if (down && activeSource == SourceMode.GAZE) {
            cursorNdcX = 0f
            cursorNdcY = 0f
        }
    }

    fun resetCursorToCenter() {
        cursorNdcX = 0f
        cursorNdcY = 0f
        activeSource = SourceMode.GAZE
    }

    /**
     * Called once per rendered frame from the GL/render loop with current view/projection matrices,
     * floating windows, dock layout, and latest MediaPipe hand state.
     */
    fun updateFrame(
        eyeViewMatrix: FloatArray,
        eyeProjMatrix: FloatArray,
        windows: List<SpatialWindow>,
        dockCenter: Vec3,
        dockOrientation: Quat,
        dockButtons: List<DockButtonSpec>,
        handState: HandState
    ) {
        lastHandState = handState
        val now = SystemClock.uptimeMillis()
        val handFresh = handState.detected && (System.currentTimeMillis() - handState.timestampMs < 350L)
        val mouseRecent = mouseDown || (now - mouseLastMoveMs < 4000L)

        // Choose active pointer coordinates and pressed state
        val pressed: Boolean
        when {
            mouseDown || (mouseRecent && !handFresh) -> {
                activeSource = SourceMode.MOUSE
                pressed = mouseDown || gazeTriggerDown
            }
            handFresh -> {
                activeSource = SourceMode.HAND
                cursorNdcX = ((handState.pointerX - 0.5f) * 2.15f).coerceIn(-0.94f, 0.94f)
                cursorNdcY = ((0.5f - handState.pointerY) * 2.15f).coerceIn(-0.94f, 0.94f)
                pressed = handState.isPinching || gazeTriggerDown
            }
            else -> {
                activeSource = SourceMode.GAZE
                cursorNdcX = 0f
                cursorNdcY = 0f
                pressed = gazeTriggerDown
            }
        }

        val viewProj = Math3D.multiplyMat4(eyeProjMatrix, eyeViewMatrix)
        val invViewProj = Math3D.invertMat4(viewProj) ?: return
        val worldRay = Math3D.rayFromNdc(cursorNdcX, cursorNdcY, invViewProj)

        val wasPressed = isPointerPressed
        val justPressed = pressed && !wasPressed
        val justReleased = !pressed && wasPressed
        isPointerPressed = pressed

        // Handle active drag / resize first
        val dragWin = activeDragWindow
        if (dragWin != null && pressed) {
            if (activeDragRegion == HitRegion.TITLE_BAR) {
                // Wheel changes depth while holding window
                if (abs(pendingScrollDelta) > 0.01f) {
                    activeDragDistance = (activeDragDistance + pendingScrollDelta * 0.18f).coerceIn(0.8f, 6.0f)
                    pendingScrollDelta = 0f
                }
                val newPos = worldRay.origin + worldRay.direction * activeDragDistance
                val camPos = Math3D.extractCameraPosition(eyeViewMatrix)
                dragWin.arAnchor?.detach()
                dragWin.arAnchor = null
                dragWin.worldPosition = newPos
                dragWin.worldOrientation = Quat.facingDirection(camPos - newPos)
                hoveredWindowId = dragWin.id
                hoveredRegion = HitRegion.TITLE_BAR
                cursorHitDistance = activeDragDistance
                return
            } else if (activeDragRegion == HitRegion.RESIZE_HANDLE) {
                val startRay = activeResizeStartRay
                if (startRay != null) {
                    val deltaYaw = (worldRay.direction.x - startRay.direction.x) * 3.0f
                    val deltaPitch = (startRay.direction.y - worldRay.direction.y) * 2.2f
                    val scaleDelta = (deltaYaw + deltaPitch) * 0.55f
                    val aspect = (activeResizeStartWidth / max(0.2f, activeResizeStartHeight)).coerceIn(0.4f, 2.6f)
                    val newW = (activeResizeStartWidth + scaleDelta).coerceIn(0.55f, 4.8f)
                    val newH = newW / aspect
                    dragWin.widthMeters = newW
                    dragWin.heightMeters = newH
                }
                hoveredWindowId = dragWin.id
                hoveredRegion = HitRegion.RESIZE_HANDLE
                return
            }
        }

        if (justReleased && dragWin != null) {
            onRequestAnchorUpdate(dragWin)
            activeDragWindow = null
            activeDragRegion = null
            activeResizeStartRay = null
        }

        // Raycast all spatial windows (closest hit wins)
        var closestWin: SpatialWindow? = null
        var closestHit: PanelHit? = null
        for (win in windows) {
            if (win.isClosed) continue
            val (pos, orient) = win.currentPose()
            val hit = Math3D.intersectWindow(
                worldRay = worldRay,
                windowPos = pos,
                windowOrient = orient,
                widthMeters = win.widthMeters,
                heightMeters = win.heightMeters,
                curved = win.curved
            )
            if (hit != null && (closestHit == null || hit.distance < closestHit.distance)) {
                closestHit = hit
                closestWin = win
            }
        }

        // Raycast Spatial Dock buttons
        val dockHit = intersectDock(worldRay, dockCenter, dockOrientation, dockButtons)
        val useDock = dockHit != null && (closestHit == null || dockHit.first < closestHit.distance)

        if (useDock && dockHit != null) {
            hoveredWindowId = -1
            hoveredRegion = null
            hoveredDockAction = dockHit.second
            cursorHitDistance = dockHit.first
            if (justPressed) {
                onDockAction(dockHit.second)
            }
            if (justReleased && activeContentWindow != null) {
                activeContentWindow?.touchHandler?.invoke(
                    MotionEvent.ACTION_UP, 0.5f, 0.5f, contentDownTimeMs, now
                )
                activeContentWindow = null
            }
            pendingScrollDelta = 0f
            return
        } else {
            hoveredDockAction = null
        }

        if (closestWin != null && closestHit != null) {
            hoveredWindowId = closestWin.id
            hoveredRegion = closestHit.region
            cursorHitDistance = closestHit.distance

            when (closestHit.region) {
                HitRegion.TITLE_BAR -> {
                    if (justPressed) {
                        activeDragWindow = closestWin
                        activeDragRegion = HitRegion.TITLE_BAR
                        activeDragDistance = closestHit.distance.coerceIn(0.8f, 6.0f)
                    }
                }
                HitRegion.RESIZE_HANDLE -> {
                    if (justPressed) {
                        activeDragWindow = closestWin
                        activeDragRegion = HitRegion.RESIZE_HANDLE
                        activeResizeStartWidth = closestWin.widthMeters
                        activeResizeStartHeight = closestWin.heightMeters
                        activeResizeStartRay = worldRay
                    }
                }
                HitRegion.BTN_BACK -> {
                    if (justPressed) closestWin.backHandler?.invoke()
                }
                HitRegion.BTN_CURVE -> {
                    if (justPressed) closestWin.curved = !closestWin.curved
                }
                HitRegion.BTN_CLOSE -> {
                    if (justPressed) onRequestWindowClose(closestWin)
                }
                HitRegion.CONTENT -> {
                    if (justPressed) {
                        contentDownTimeMs = now
                        activeContentWindow = closestWin
                        closestWin.touchHandler?.invoke(
                            MotionEvent.ACTION_DOWN,
                            closestHit.u,
                            closestHit.v,
                            contentDownTimeMs,
                            now
                        )
                    } else if (pressed && activeContentWindow === closestWin) {
                        closestWin.touchHandler?.invoke(
                            MotionEvent.ACTION_MOVE,
                            closestHit.u,
                            closestHit.v,
                            contentDownTimeMs,
                            now
                        )
                    } else if (justReleased && activeContentWindow === closestWin) {
                        closestWin.touchHandler?.invoke(
                            MotionEvent.ACTION_UP,
                            closestHit.u,
                            closestHit.v,
                            contentDownTimeMs,
                            now
                        )
                        activeContentWindow = null
                    }

                    if (abs(pendingScrollDelta) > 0.01f) {
                        closestWin.scrollHandler?.invoke(closestHit.u, closestHit.v, pendingScrollDelta)
                        pendingScrollDelta = 0f
                    }
                }
            }
        } else {
            hoveredWindowId = -1
            hoveredRegion = null
            cursorHitDistance = 2.2f
            if (justReleased && activeContentWindow != null) {
                activeContentWindow?.touchHandler?.invoke(
                    MotionEvent.ACTION_UP, 0.5f, 0.5f, contentDownTimeMs, now
                )
                activeContentWindow = null
            }
            pendingScrollDelta = 0f
        }
    }

    private fun intersectDock(
        worldRay: Ray,
        dockCenter: Vec3,
        dockOrientation: Quat,
        buttons: List<DockButtonSpec>
    ): Pair<Float, DockAction>? {
        if (buttons.isEmpty()) return null
        val invOrient = dockOrientation.conjugate()
        val localOrigin = invOrient.rotate(worldRay.origin - dockCenter)
        val localDir = invOrient.rotate(worldRay.direction).normalized()
        if (abs(localDir.z) < 1e-5f) return null
        val t = -localOrigin.z / localDir.z
        if (t <= 0.05f) return null
        val hx = localOrigin.x + localDir.x * t
        val hy = localOrigin.y + localDir.y * t

        val btnW = 0.21f
        val gap = 0.025f
        val totalW = buttons.size * btnW + (buttons.size - 1) * gap
        val halfH = 0.055f

        if (hy !in -halfH..halfH) return null
        val startX = -totalW * 0.5f
        for (i in buttons.indices) {
            val left = startX + i * (btnW + gap)
            val right = left + btnW
            if (hx in left..right) {
                return t to buttons[i].action
            }
        }
        return null
    }
}
