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
import android.widget.HorizontalScrollView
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
    private lateinit var topBarScroller: HorizontalScrollView
    private lateinit var exitVrPill: Button
    private lateinit var setupDrawer: LinearLayout

    private lateinit var btnModeToggle: Button
    private lateinit var btnGlassToggle: Button
    private lateinit var btnFollowToggle: Button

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

        // Keep Hand Tracking opt-in by default so Camera2 + Gyro runs at full 60 FPS with zero lag
        handTrackingManager = HandTrackingManager(this).apply {
            enabled = false
            initializeAsync()
        }

        trackingProvider = PassthroughTrackingProvider(
            activity = this,
            handTrackingManager = handTrackingManager,
            onFirstTrackingReady = {
                if (::renderer.isInitialized) {
                    renderer.requestRecenter()
                }
            }
        )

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

        // Compact non-blocking top bar for Full Screen Mode
        val barRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12, 10, 12, 10)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#BF0B1120"))
                cornerRadius = 32f
                setStroke(2, Color.parseColor("#38BDF8"))
            }
        }

        btnModeToggle = makeBarChip("Mode: Full Screen", "#F59E0B") {
            setVrMode(!renderer.stereoVrMode)
        }
        btnGlassToggle = makeBarChip("View: Solid", "#06B6D4") {
            renderer.transparentWindows = !renderer.transparentWindows
            syncUiControls()
        }
        btnFollowToggle = makeBarChip("Pin: Room", "#6366F1") {
            renderer.followHeadMode = !renderer.followHeadMode
            if (!renderer.followHeadMode) renderer.requestRecenter()
            syncUiControls()
        }
        val btnYt = makeBarChip("+ YouTube", "#DC2626") {
            windowManager.openYouTubeCinema()
        }
        val btnBrowser = makeBarChip("+ Browser", "#0284C7") {
            windowManager.openBrowser()
        }
        val btnApps = makeBarChip("All Apps", "#7C3AED") {
            windowManager.toggleAppLauncher()
        }
        val btnKeys = makeBarChip("Keys", "#0D9488") {
            windowManager.toggleKeyboard()
        }
        val btnRecenter = makeBarChip("Recenter", "#10B981") {
            inputController.resetCursorToCenter()
            renderer.requestRecenter()
        }
        val btnSettings = makeBarChip("Settings", "#334155") {
            toggleSetupDrawer()
        }

        val chips = listOf(
            btnModeToggle, btnGlassToggle, btnFollowToggle,
            btnYt, btnBrowser, btnApps, btnKeys, btnRecenter, btnSettings
        )
        chips.forEachIndexed { i, btn ->
            barRow.addView(
                btn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 72).apply {
                    if (i < chips.lastIndex) rightMargin = 8
                }
            )
        }

        topBarScroller = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(barRow, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        rootContainer.addView(
            topBarScroller,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                setMargins(16, 14, 16, 0)
            }
        )

        // Subtle tiny exit button in VR Mode (never crosses the eye center line)
        exitVrPill = makeBarChip("Exit VR (Vol-)", "#990F172A").apply {
            visibility = View.GONE
            setOnClickListener { setVrMode(false) }
        }
        rootContainer.addView(
            exitVrPill,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 64).apply {
                gravity = Gravity.TOP or Gravity.START
                setMargins(12, 10, 0, 0)
            }
        )

        setupDrawer = buildSetupDrawer().apply {
            visibility = View.GONE
        }
        rootContainer.addView(
            setupDrawer,
            FrameLayout.LayoutParams(780, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                setMargins(20, 102, 20, 20)
            }
        )

        setContentView(rootContainer)
        syncUiControls()
        refreshStatusLabels()
    }

    private fun buildSetupDrawer(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 20, 24, 20)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EB0B1120"))
                cornerRadius = 26f
                setStroke(2, Color.parseColor("#38BDF8"))
            }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val header = TextView(this).apply {
            text = "SpatialPhone VR • Advanced Settings"
            setTextColor(Color.WHITE)
            textSize = 16f
        }
        val closeBtn = makeBarChip("Close", "#475569") {
            setupDrawer.visibility = View.GONE
        }
        headerRow.addView(header, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(closeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 64))

        statusLabel = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 12f
            setPadding(0, 6, 0, 10)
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
        shizukuConnectBtn = makeBarChip("Connect Shizuku", "#0284C7") {
            if (shizukuBridge.isConnected) {
                Toast.makeText(this, shizukuBridge.getLastDiagnostics(), Toast.LENGTH_LONG).show()
            } else {
                shizukuBridge.requestPermissionOrBind()
            }
        }
        val openShizukuAppBtn = makeBarChip("Open App", "#334155") {
            val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
            if (launch != null) startActivity(launch)
            else Toast.makeText(this, "Shizuku app not installed", Toast.LENGTH_SHORT).show()
        }
        shizukuRow.addView(shizukuStatusLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        shizukuRow.addView(shizukuConnectBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 68).apply { rightMargin = 8 })
        shizukuRow.addView(openShizukuAppBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 68))

        // Toggles row
        val togglesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 12, 0, 8)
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
                if (checked && renderer.stereoVrMode) requestMouseCapture() else glView.releasePointerCapture()
            }
        }
        val arCoreSwitch = Switch(this).apply {
            text = "6DoF ARCore "
            isChecked = trackingProvider.arCore6DofEnabled
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { sw, checked ->
                val ok = trackingProvider.setArCore6Dof(checked)
                if (!ok) {
                    sw.isChecked = false
                    Toast.makeText(this@MainActivity, "ARCore not installed — using smooth Gyro", Toast.LENGTH_SHORT).show()
                }
                refreshStatusLabels()
            }
        }
        togglesRow.addView(handSwitch, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        togglesRow.addView(mouseLockSwitch, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        togglesRow.addView(arCoreSwitch, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // Background dim & IPD sliders
        val dimLabel = TextView(this).apply {
            text = "Background Dim (Solid Mode): 0%"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
        }
        val dimSeek = SeekBar(this).apply {
            max = 85
            progress = 0
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    renderer.passthroughDimLevel = p / 100f
                    dimLabel.text = "Background Dim (Solid Mode): $p%"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) = Unit
            })
        }

        val ipdLabel = TextView(this).apply {
            text = "VR Eye Distance (IPD): 64 mm"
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
                    ipdLabel.text = "VR Eye Distance (IPD): $mm mm"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) = Unit
            })
        }

        card.addView(headerRow)
        card.addView(statusLabel)
        card.addView(shizukuRow)
        card.addView(togglesRow)
        card.addView(dimLabel)
        card.addView(dimSeek)
        card.addView(ipdLabel)
        card.addView(ipdSeek)
        return card
    }

    private fun makeBarChip(text: String, hexColor: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            isAllCaps = false
            textSize = 12f
            setPadding(22, 4, 22, 4)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(hexColor))
                cornerRadius = 24f
            }
            setOnClickListener { onClick() }
        }
    }

    private fun setVrMode(vrEnabled: Boolean) {
        renderer.stereoVrMode = vrEnabled
        setupDrawer.visibility = View.GONE
        syncUiControls()
        if (vrEnabled) {
            if (pointerCapturePreferred) requestMouseCapture()
            Toast.makeText(this, "VR Mode ON • Vol- to exit VR", Toast.LENGTH_SHORT).show()
        } else {
            glView.releasePointerCapture()
        }
        renderer.requestRecenter()
    }

    private fun syncUiControls() {
        val isVr = renderer.stereoVrMode
        topBarScroller.visibility = if (isVr) View.GONE else View.VISIBLE
        exitVrPill.visibility = if (isVr) View.VISIBLE else View.GONE

        btnModeToggle.text = if (isVr) "Mode: VR 2-Side" else "Mode: Full Screen"
        btnGlassToggle.text = if (renderer.transparentWindows) "View: Transparent" else "View: Solid"
        btnFollowToggle.text = if (renderer.followHeadMode) "Pin: Follow" else "Pin: Room"
    }

    private fun handleDockAction(action: DockAction) {
        when (action) {
            DockAction.NEW_YOUTUBE -> windowManager.openYouTubeCinema()
            DockAction.NEW_BROWSER -> windowManager.openBrowser()
            DockAction.TOGGLE_APPS -> windowManager.toggleAppLauncher()
            DockAction.TOGGLE_KEYBOARD -> windowManager.toggleKeyboard()
            DockAction.TOGGLE_VR_MODE -> setVrMode(!renderer.stereoVrMode)
            DockAction.TOGGLE_TRANSPARENT -> {
                renderer.transparentWindows = !renderer.transparentWindows
                syncUiControls()
            }
            DockAction.TOGGLE_FOLLOW -> {
                renderer.followHeadMode = !renderer.followHeadMode
                syncUiControls()
            }
            DockAction.RECENTER -> {
                inputController.resetCursorToCenter()
                renderer.requestRecenter()
            }
        }
    }

    private fun toggleSetupDrawer() {
        if (setupDrawer.visibility == View.VISIBLE) {
            setupDrawer.visibility = View.GONE
        } else {
            setupDrawer.visibility = View.VISIBLE
            glView.releasePointerCapture()
            refreshStatusLabels()
        }
    }

    private fun requestMouseCapture() {
        glView.requestFocus()
        glView.requestPointerCapture()
    }

    private fun refreshStatusLabels() {
        if (!::statusLabel.isInitialized) return
        val handTxt = if (!handTrackingManager.enabled) "Hands: Off" else handTrackingManager.statusText
        statusLabel.text = "${trackingProvider.statusSummary}  •  $handTxt"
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
                if (renderer.stereoVrMode) {
                    setVrMode(false)
                } else {
                    toggleSetupDrawer()
                }
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (setupDrawer.visibility == View.VISIBLE) {
                    setupDrawer.visibility = View.GONE
                } else if (renderer.stereoVrMode) {
                    setVrMode(false)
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
