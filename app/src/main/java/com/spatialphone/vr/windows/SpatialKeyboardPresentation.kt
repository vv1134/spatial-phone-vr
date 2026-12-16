package com.spatialphone.vr.windows

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Display
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout

/**
 * Floating 3D VR QWERTY Keyboard rendered onto an OpenGL SurfaceTexture.
 * Forwards typed characters and special keys directly to the most recently focused SpatialWindow.
 */
class SpatialKeyboardPresentation(
    outerContext: Context,
    display: Display,
    private val onText: (String) -> Unit,
    private val onKeyCode: (Int) -> Unit,
    private val onHide: () -> Unit
) : Presentation(outerContext, display) {

    private lateinit var rootLayout: LinearLayout
    private var shiftOn = false
    private val letterButtons = mutableListOf<Pair<Button, String>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
        val ctx = context

        rootLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(16, 16, 16, 16)
        }

        val rows = listOf(
            listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0", "DEL"),
            listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
            listOf("a", "s", "d", "f", "g", "h", "j", "k", "l", "/"),
            listOf("SHIFT", "z", "x", "c", "v", "b", "n", "m", ".", "?"),
            listOf(".com", "SPACE", "ENTER", "HIDE")
        )

        for (row in rows) {
            val rowLayout = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            for (key in row) {
                val weight = when (key) {
                    "SPACE" -> 3.0f
                    "ENTER", "SHIFT", "DEL" -> 1.5f
                    else -> 1.0f
                }
                val bgHex = when (key) {
                    "ENTER" -> "#0284C7"
                    "DEL", "HIDE" -> "#DC2626"
                    "SHIFT" -> "#334155"
                    else -> "#1E293B"
                }
                val btn = Button(ctx).apply {
                    text = key
                    setTextColor(Color.WHITE)
                    isAllCaps = false
                    textSize = 18f
                    setPadding(4, 4, 4, 4)
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor(bgHex))
                        cornerRadius = 14f
                    }
                    setOnClickListener { handleKeyPress(key) }
                }
                if (key.length == 1 && key[0].isLetter()) {
                    letterButtons.add(btn to key)
                }
                rowLayout.addView(
                    btn,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight).apply {
                        setMargins(5, 5, 5, 5)
                    }
                )
            }
            rootLayout.addView(
                rowLayout,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            )
        }
        setContentView(rootLayout)
    }

    private fun handleKeyPress(key: String) {
        when (key) {
            "DEL" -> onKeyCode(KeyEvent.KEYCODE_DEL)
            "ENTER" -> onKeyCode(KeyEvent.KEYCODE_ENTER)
            "SPACE" -> onText(" ")
            "HIDE" -> onHide()
            "SHIFT" -> {
                shiftOn = !shiftOn
                for ((btn, base) in letterButtons) {
                    btn.text = if (shiftOn) base.uppercase() else base.lowercase()
                }
            }
            else -> {
                val out = if (shiftOn && key.length == 1 && key[0].isLetter()) key.uppercase() else key
                onText(out)
            }
        }
    }

    fun dispatchNormalizedTouch(action: Int, normX: Float, normY: Float, downTime: Long, eventTime: Long) {
        if (!::rootLayout.isInitialized) return
        val w = rootLayout.width.coerceAtLeast(1)
        val h = rootLayout.height.coerceAtLeast(1)
        val ev = MotionEvent.obtain(downTime, eventTime, action, normX * w, normY * h, 0)
        ev.source = InputDevice.SOURCE_TOUCHSCREEN
        rootLayout.dispatchTouchEvent(ev)
        ev.recycle()
    }

    fun cleanup() {
        runCatching { dismiss() }
    }
}
