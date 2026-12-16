package com.spatialphone.vr.ui

import android.content.Context
import android.opengl.GLSurfaceView
import android.view.InputDevice
import android.view.MotionEvent
import com.spatialphone.vr.input.SpatialInputController
import com.spatialphone.vr.renderer.SpatialGlRenderer

/**
 * Fullscreen GLSurfaceView handling Stereo VR Pointer Capture (Bluetooth Mouse),
 * Mono AR direct touch, Cardboard trigger clicks, and scroll wheel events.
 */
class SpatialGlSurfaceView(
    context: Context,
    private val inputController: SpatialInputController,
    private val renderer: SpatialGlRenderer,
    private val onSecondaryClickBack: () -> Unit
) : GLSurfaceView(context) {

    init {
        setEGLContextClientVersion(2)
        setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        preserveEGLContextOnPause = true
        isFocusable = true
        isFocusableInTouchMode = true
        setRenderer(renderer)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    override fun onCapturedPointerEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_HOVER_MOVE -> {
                var dx = event.x
                var dy = event.y
                if (dx == 0f && dy == 0f) {
                    dx = event.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
                    dy = event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
                }
                inputController.onCapturedMouseMove(dx, dy)
            }
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_BUTTON_PRESS -> {
                if ((event.buttonState and MotionEvent.BUTTON_SECONDARY) != 0) {
                    onSecondaryClickBack()
                } else {
                    inputController.onMouseButton(true)
                }
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_BUTTON_RELEASE -> {
                inputController.onMouseButton(false)
            }
            MotionEvent.ACTION_SCROLL -> {
                val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                inputController.onMouseScroll(vScroll)
            }
        }
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if ((event.source and InputDevice.SOURCE_CLASS_POINTER) != 0) {
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_MOVE -> {
                    val w = width.coerceAtLeast(1).toFloat()
                    val h = height.coerceAtLeast(1).toFloat()
                    val nx = if (renderer.stereoVrMode) {
                        ((event.x % (w * 0.5f)) / (w * 0.5f))
                    } else {
                        event.x / w
                    }
                    inputController.onAbsolutePointerMove(nx, event.y / h)
                    return true
                }
                MotionEvent.ACTION_SCROLL -> {
                    inputController.onMouseScroll(event.getAxisValue(MotionEvent.AXIS_VSCROLL))
                    return true
                }
            }
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val isMouse = (event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE)
        if (renderer.stereoVrMode && !isMouse) {
            // In Stereo VR Box mode, screen tap acts as Cardboard capacitive/magnet trigger click
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> inputController.onGazeButton(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> inputController.onGazeButton(false)
            }
            return true
        }

        val w = width.coerceAtLeast(1).toFloat()
        val h = height.coerceAtLeast(1).toFloat()
        val nx = if (renderer.stereoVrMode) {
            ((event.x % (w * 0.5f)) / (w * 0.5f))
        } else {
            event.x / w
        }
        val ny = event.y / h

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                inputController.onAbsolutePointerMove(nx, ny)
                inputController.onMouseButton(true)
            }
            MotionEvent.ACTION_MOVE -> {
                inputController.onAbsolutePointerMove(nx, ny)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                inputController.onAbsolutePointerMove(nx, ny)
                inputController.onMouseButton(false)
            }
        }
        return true
    }
}
