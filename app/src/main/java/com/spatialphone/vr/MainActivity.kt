package com.spatialphone.vr

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.spatialphone.vr.input.HandTrackingManager
import com.spatialphone.vr.input.SpatialInputController
import com.spatialphone.vr.renderer.PassthroughTrackingProvider
import com.spatialphone.vr.renderer.SpatialGlRenderer
import com.spatialphone.vr.shizuku.ShizukuBridge
import com.spatialphone.vr.spatial.DockAction
import com.spatialphone.vr.ui.SpatialGlSurfaceView
import com.spatialphone.vr.windows.SpatialWindowManager

class MainActivity : AppCompatActivity() {

    private lateinit var rootContainer: FrameLayout
    private lateinit var glView: SpatialGlSurfaceView
    private lateinit var hudTogglePill: Button
    private lateinit var setupDrawer: LinearLayout
    private lateinit var statusLabel: TextView
    private lateinit var shizukuStatusLabel: TextView
    private lateinit var shizukuConnectBtn: Button

    private lateinit var handTrackingManager: HandTrackingManager
    private lateinit var trackingProvider: PassthroughTrackingProvider
    private lateinit var shizukuBridge: ShizukuBridge
    private lateinit var windowManager: SpatialWindowManager
    private lateinit var inputController: SpatialInputController
    private lateinit var renderer: SpatialGlRenderer

    private var cameraGranted = false
    private var pointerCapturePreferred = false
    private var defaultWorkspaceSpawned = false

    private val requestCameraLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            cameraGranted = granted
            if (granted) {
                trackingProvider.onResume()
                if (!defaultWorkspaceSpawned) {
                    defaultWorkspaceSpawned = true
                    windowManager.openDefaultWorkspace()
                }
            } else {
                Toast.makeText(this, "Camera permission is required for AR/VR Passthrough", Toast.LENGTH_LONG).show()
            }
            refreshStatusLabels()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyFullscreen()

        handTrackingManager = HandTrackingManager(this).apply { initializeAsync() }
        trackingProvider = PassthroughTrackingProvider(this, handTrackingManager)

        shizukuBridge = ShizukuBridge(this) { state ->
            windowManager.onShizukuStateChanged(state)
            updateShizukuUi(state)
        }

        windowManager = SpatialWindowManager(this, shizukuBridge) { msg ->
            runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
        }

        inputController = SpatialInputController(
            onDockAction = { action -> runOnUiThread { handleDockAction(action) } },
            onRequestWindowClose = { win -> windowManager.closeWindow(win) },
            onRequestAnchorUpdate = { win -> renderer.updateAnchorForWindow(win) }
        )

        renderer = SpatialGlRenderer(
            context = this,
            trackingProvider = trackingProvider,
            handTrackingManager = handTrackingManager,
            inputController = inputController,
            onWindowSurfaceReady = { win -> windowManager.attachWindowContentOnMainThread(win) }
        )
        windowManager.renderer = renderer

        buildUi()
        shizukuBridge.start()
        ensureCameraPermission()
    }

    private fun buildUi() {
        rootContainer = FrameLayout(this)
        glView = SpatialGlSurfaceView(
            context = this,
            inputController = inputController,
            renderer = renderer,
            onSecondaryClickBack = {
                windowManager.sendKeyToFocusedWindow(KeyEvent.KEYCODE_BACK)
            }
        )
        rootContainer.addView(
            glView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        hudTogglePill = Button(this).apply {
            text = "VR Setup"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setPadding(24, 8, 24, 8)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#B00F172A"))
                cornerRadius = 40f
                setStroke(2, Color.parseColor("#38BDF8"))
            }
            setOnClickListener { toggleSetupDrawer() }
        }
        rootContainer.addView(
            hudTogglePill,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.START
                setMargins(22, 18, 0, 0)
            }
        )

        setupDrawer = buildSetupDrawer()
        rootContainer.addView(
            setupDrawer,
            FrameLayout.LayoutParams(820, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                setMargins(24, 24, 24, 24)
            }
        )

        setContentView(rootContainer)
        refreshStatusLabels()
    }

    private fun buildSetupDrawer(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 22, 28, 22)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E60B1120"))
                cornerRadius = 28f
                setStroke(2, Color.parseColor("#38BDF8"))
            }
        }

        val header = TextView(this).apply {
            text = "SpatialPhone VR • Mixed Reality Control"
            setTextColor(Color.WHITE)
            textSize = 17f
            setPadding(0, 0, 0, 6)
        }
        statusLabel = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 12f
            setPadding(0, 0, 0, 10)
        }

        // Shizuku status + connect row
        val shizukuRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16, 10, 16, 10)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#162033"))
                cornerRadius = 18f
            }
        }
        shizukuStatusLabel = TextView(this).apply {
            text = "Shizuku: Checking..."
            setTextColor(Color.WHITE)
            textSize = 12f
        }
        shizukuConnectBtn = makePillButton("Connect Shizuku", "#0284C7") {
            if (shizukuBridge.isConnected) {
                Toast.makeText(this, shizukuBridge.getLastDiagnostics(), Toast.LENGTH_LONG).show()
            } else {
                shizukuBridge.requestPermissionOrBind()
            }
        }
        val openShizukuAppBtn = makePillButton("Open App", "#334155") {
            val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
            if (launch != null) startActivity(launch)
            else Toast.makeText(this, "Shizuku app not installed", Toast.LENGTH_SHORT).show()
        }
        shizukuRow.addView(shizukuStatusLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        shizukuRow.addView(shizukuConnectBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 76).apply { rightMargin = 8 })
        shizukuRow.addView(openShizukuAppBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 76))

        // Toggles row
        val togglesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 12, 0, 8)
        }
        val vrSwitch = Switch(this).apply {
            text = "VR Box SBS "
            isChecked = renderer.stereoVrMode
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, checked ->
                renderer.stereoVrMode = checked
                if (checked && pointerCapturePreferred) requestMouseCapture()
            }
        }
        val handSwitch = Switch(this).apply {
            text = "Hand Pinch "
            isChecked = handTrackingManager.enabled
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, checked ->
                handTrackingManager.enabled = checked
                refreshStatusLabels()
            }
        }
        val mouseLockSwitch = Switch(this).apply {
            text = "Mouse Lock "
            isChecked = pointerCapturePreferred
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, checked ->
                pointerCapturePreferred = checked
                if (checked) requestMouseCapture() else glView.releasePointerCapture()
            }
        }
        togglesRow.addView(vrSwitch, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        togglesRow.addView(handSwitch, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        togglesRow.addView(mouseLockSwitch, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // IPD slider
        val ipdLabel = TextView(this).apply {
            text = "Eye Distance (IPD): 64 mm"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
        }
        val ipdSeek = SeekBar(this).apply {
            max = 20 // 54mm to 74mm
            progress = 10
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val mm = 54 + p
                    renderer.ipdMeters = mm / 1000f
                    ipdLabel.text = "Eye Distance (IPD): $mm mm"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) = Unit
            })
        }

        // Quick action buttons
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 10, 0, 0)
        }
        val btnYt = makePillButton("+ YouTube", "#DC2626") {
            windowManager.openYouTubeCinema()
            hideSetupDrawerForVr()
        }
        val btnBrowser = makePillButton("+ Browser", "#0284C7") {
            windowManager.openBrowser()
            hideSetupDrawerForVr()
        }
        val btnApps = makePillButton("All Apps", "#7C3AED") {
            windowManager.toggleAppLauncher()
            hideSetupDrawerForVr()
        }
        val btnRecenter = makePillButton("Recenter", "#0D9488") {
            renderer.requestRecenter()
        }
        val btnEnterVr = makePillButton("Hide & Put in VR Box", "#16A34A") {
            hideSetupDrawerForVr()
        }

        actionRow.addView(btnYt, LinearLayout.LayoutParams(0, 82, 1f).apply { rightMargin = 8 })
        actionRow.addView(btnBrowser, LinearLayout.LayoutParams(0, 82, 1f).apply { rightMargin = 8 })
        actionRow.addView(btnApps, LinearLayout.LayoutParams(0, 82, 1f).apply { rightMargin = 8 })
        actionRow.addView(btnRecenter, LinearLayout.LayoutParams(0, 82, 1f).apply { rightMargin = 8 })
        actionRow.addView(btnEnterVr, LinearLayout.LayoutParams(0, 82, 1.35f))

        card.addView(header)
        card.addView(statusLabel)
        card.addView(shizukuRow)
        card.addView(togglesRow)
        card.addView(ipdLabel)
        card.addView(ipdSeek)
        card.addView(actionRow)
        return card
    }

    private fun makePillButton(text: String, hexColor: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            isAllCaps = false
            textSize = 12f
            setPadding(14, 6, 14, 6)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(hexColor))
                cornerRadius = 18f
            }
            setOnClickListener { onClick() }
        }
    }

    private fun handleDockAction(action: DockAction) {
        when (action) {
            DockAction.NEW_YOUTUBE -> windowManager.openYouTubeCinema()
            DockAction.NEW_BROWSER -> windowManager.openBrowser()
            DockAction.TOGGLE_APPS -> windowManager.toggleAppLauncher()
            DockAction.TOGGLE_KEYBOARD -> windowManager.toggleKeyboard()
            DockAction.TOGGLE_VR_MODE -> {
                renderer.stereoVrMode = !renderer.stereoVrMode
                Toast.makeText(
                    this,
                    if (renderer.stereoVrMode) "Stereo VR Box Mode" else "Mono AR Test Mode",
                    Toast.LENGTH_SHORT
                ).show()
            }
            DockAction.TOGGLE_HANDS -> {
                handTrackingManager.enabled = !handTrackingManager.enabled
                refreshStatusLabels()
            }
            DockAction.CYCLE_DIM -> {
                renderer.passthroughDimLevel = when {
                    renderer.passthroughDimLevel < 0.25f -> 0.45f
                    renderer.passthroughDimLevel < 0.65f -> 0.80f
                    else -> 0.10f
                }
            }
            DockAction.RECENTER -> {
                inputController.resetCursorToCenter()
                renderer.requestRecenter()
            }
        }
    }

    private fun toggleSetupDrawer() {
        if (setupDrawer.visibility == View.VISIBLE) {
            hideSetupDrawerForVr()
        } else {
            setupDrawer.visibility = View.VISIBLE
            glView.releasePointerCapture()
            refreshStatusLabels()
        }
    }

    private fun hideSetupDrawerForVr() {
        setupDrawer.visibility = View.GONE
        if (pointerCapturePreferred) {
            requestMouseCapture()
        }
    }

    private fun requestMouseCapture() {
        glView.requestFocus()
        glView.requestPointerCapture()
    }

    private fun refreshStatusLabels() {
        if (!::statusLabel.isInitialized) return
        val handTxt = if (!handTrackingManager.enabled) "Hands: Off" else handTrackingManager.statusText
        statusLabel.text = "${trackingProvider.statusSummary}  •  $handTxt  •  Vol- = Setup, Vol+ = Click"
    }

    private fun updateShizukuUi(state: ShizukuBridge.State) {
        if (!::shizukuStatusLabel.isInitialized) return
        when (state) {
            is ShizukuBridge.State.Connected -> {
                shizukuStatusLabel.text = "Shizuku Active • Native Android Apps Ready"
                shizukuConnectBtn.text = "Diag"
            }
            is ShizukuBridge.State.PermissionRequired -> {
                shizukuStatusLabel.text = "Shizuku Running • Tap to Grant Permission"
                shizukuConnectBtn.text = "Grant"
            }
            is ShizukuBridge.State.Connecting -> {
                shizukuStatusLabel.text = "Connecting Shizuku service..."
                shizukuConnectBtn.text = "..."
            }
            is ShizukuBridge.State.Unavailable -> {
                shizukuStatusLabel.text = "Shizuku Off (YouTube & Web still work!)"
                shizukuConnectBtn.text = "Retry"
            }
            is ShizukuBridge.State.Error -> {
                shizukuStatusLabel.text = "Shizuku Error: ${state.message}"
                shizukuConnectBtn.text = "Retry"
            }
        }
    }

    private fun ensureCameraPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            cameraGranted = true
            trackingProvider.onResume()
            if (!defaultWorkspaceSpawned) {
                defaultWorkspaceSpawned = true
                windowManager.openDefaultWorkspace()
            }
        } else {
            requestCameraLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_BUTTON_A -> {
                inputController.onGazeButton(true)
                return true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                toggleSetupDrawer()
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (setupDrawer.visibility == View.VISIBLE) {
                    hideSetupDrawerForVr()
                } else {
                    windowManager.sendKeyToFocusedWindow(KeyEvent.KEYCODE_BACK)
                }
                return true
            }
            KeyEvent.KEYCODE_DEL,
            KeyEvent.KEYCODE_ENTER -> {
                windowManager.sendKeyToFocusedWindow(keyCode)
                return true
            }
        }
        val unicode = event.unicodeChar
        if (unicode != 0 && !event.isSystem) {
            windowManager.sendTextToFocusedWindow(unicode.toChar().toString())
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_BUTTON_A -> {
                inputController.onGazeButton(false)
                return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun applyFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onResume() {
        super.onResume()
        applyFullscreen()
        glView.onResume()
        if (cameraGranted) {
            trackingProvider.onResume()
        }
        shizukuBridge.refresh()
        refreshStatusLabels()
    }

    override fun onPause() {
        super.onPause()
        glView.onPause()
        trackingProvider.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        windowManager.releaseAll()
        shizukuBridge.stop()
        trackingProvider.onDestroy()
        handTrackingManager.release()
    }
}
