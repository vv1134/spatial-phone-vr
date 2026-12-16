package com.spatialphone.vr.windows

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.KeyEvent
import android.widget.Toast
import com.spatialphone.vr.renderer.SpatialGlRenderer
import com.spatialphone.vr.shizuku.ShizukuBridge
import com.spatialphone.vr.spatial.SpatialWindow
import com.spatialphone.vr.spatial.WindowKind

/**
 * Coordinates lifecycle of all floating SpatialWindows (both zero-permission Presentation Web/UI
 * windows and Shizuku-backed native Android app VirtualDisplays).
 */
class SpatialWindowManager(
    private val context: Context,
    private val shizukuBridge: ShizukuBridge,
    private val onStatusToast: (String) -> Unit
) {
    lateinit var renderer: SpatialGlRenderer
    private val mainHandler = Handler(Looper.getMainLooper())
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

    private var launcherWindow: SpatialWindow? = null
    private var launcherPresentation: AppLauncherPresentation? = null
    private var keyboardWindow: SpatialWindow? = null
    private var lastFocusedWindow: SpatialWindow? = null
    private var latestShizukuState: ShizukuBridge.State = ShizukuBridge.State.Unavailable

    fun onShizukuStateChanged(state: ShizukuBridge.State) {
        latestShizukuState = state
        launcherPresentation?.updateShizukuState(state)
    }

    fun openDefaultWorkspace() {
        toggleAppLauncher()
    }

    fun openYouTubeCinema(url: String = "https://m.youtube.com") {
        val win = SpatialWindow(
            id = SpatialWindow.allocateId(),
            title = "YouTube Cinema",
            kind = WindowKind.YOUTUBE,
            initialUrl = url,
            surfaceWidthPx = 1280,
            surfaceHeightPx = 720,
            widthMeters = 2.4f,
            heightMeters = 1.35f,
            curved = true
        )
        lastFocusedWindow = win
        renderer.enqueueAddWindow(win)
    }

    fun openBrowser(url: String = "https://www.google.com", title: String = "Browser", curved: Boolean = false) {
        val win = SpatialWindow(
            id = SpatialWindow.allocateId(),
            title = title,
            kind = WindowKind.BROWSER,
            initialUrl = url,
            surfaceWidthPx = 1280,
            surfaceHeightPx = 800,
            widthMeters = 1.75f,
            heightMeters = 1.1f,
            curved = curved
        )
        lastFocusedWindow = win
        renderer.enqueueAddWindow(win)
    }

    fun toggleAppLauncher() {
        val existing = launcherWindow
        if (existing != null && !existing.isClosed) {
            closeWindow(existing)
            launcherWindow = null
            launcherPresentation = null
            return
        }
        val win = SpatialWindow(
            id = SpatialWindow.allocateId(),
            title = "Spatial Apps",
            kind = WindowKind.APP_LAUNCHER,
            surfaceWidthPx = 1080,
            surfaceHeightPx = 1240,
            widthMeters = 1.35f,
            heightMeters = 1.55f,
            curved = false
        )
        launcherWindow = win
        renderer.enqueueAddWindow(win)
    }

    fun toggleKeyboard() {
        val existing = keyboardWindow
        if (existing != null && !existing.isClosed) {
            closeWindow(existing)
            keyboardWindow = null
            return
        }
        val win = SpatialWindow(
            id = SpatialWindow.allocateId(),
            title = "VR Keyboard",
            kind = WindowKind.KEYBOARD,
            surfaceWidthPx = 1200,
            surfaceHeightPx = 520,
            widthMeters = 1.35f,
            heightMeters = 0.58f,
            curved = false
        )
        keyboardWindow = win
        renderer.enqueueAddWindow(win)
    }

    fun launchAndroidApp(packageName: String, activityName: String, label: String) {
        if (!shizukuBridge.isConnected) {
            onStatusToast("Shizuku required for native Android apps — requesting permission...")
            shizukuBridge.requestPermissionOrBind()
            return
        }
        // Portrait virtual phone dimensions anchored in 3D space (resizable up to cinema size)
        val win = SpatialWindow(
            id = SpatialWindow.allocateId(),
            title = label,
            kind = WindowKind.ANDROID_APP,
            packageName = packageName,
            activityName = activityName,
            surfaceWidthPx = 900,
            surfaceHeightPx = 1600,
            widthMeters = 0.88f,
            heightMeters = 1.56f,
            curved = false
        )
        lastFocusedWindow = win
        renderer.enqueueAddWindow(win)
    }

    fun closeWindow(win: SpatialWindow) {
        if (win === launcherWindow) {
            launcherWindow = null
            launcherPresentation = null
        }
        if (win === keyboardWindow) {
            keyboardWindow = null
        }
        if (win === lastFocusedWindow) {
            lastFocusedWindow = null
        }
        renderer.enqueueRemoveWindow(win)
    }

    /**
     * Called once the GL thread has created the OES texture, SurfaceTexture, and Surface for [win].
     * Attaches the corresponding Presentation or Shizuku VirtualDisplay on the Main Thread.
     */
    fun attachWindowContentOnMainThread(win: SpatialWindow) {
        mainHandler.post {
            if (win.isClosed) return@post
            val surf = win.surface ?: return@post
            when (win.kind) {
                WindowKind.YOUTUBE, WindowKind.BROWSER -> attachWebPresentation(win, surf)
                WindowKind.APP_LAUNCHER -> attachLauncherPresentation(win, surf)
                WindowKind.KEYBOARD -> attachKeyboardPresentation(win, surf)
                WindowKind.ANDROID_APP -> attachShizukuAppDisplay(win, surf)
            }
        }
    }

    private fun attachWebPresentation(win: SpatialWindow, surface: android.view.Surface) {
        val vd = createPrivateDisplay("web_${win.id}", win.surfaceWidthPx, win.surfaceHeightPx, surface)
        if (vd == null) {
            onStatusToast("Could not create web VirtualDisplay")
            closeWindow(win)
            return
        }
        win.virtualDisplayId = vd.display.displayId
        val pres = WebSpatialPresentation(
            outerContext = context,
            display = vd.display,
            initialUrl = win.initialUrl ?: "https://m.youtube.com",
            onTitleChanged = { title -> win.title = title }
        )
        pres.show()
        win.isInitialized = true
        win.touchHandler = { action, nx, ny, downTime, eventTime ->
            mainHandler.post {
                lastFocusedWindow = win
                pres.dispatchNormalizedTouch(action, nx, ny, downTime, eventTime)
            }
        }
        win.scrollHandler = { _, _, vScroll ->
            mainHandler.post { pres.dispatchScroll(vScroll) }
        }
        win.backHandler = {
            mainHandler.post { pres.goBack() }
        }
        win.keyCodeHandler = { code ->
            mainHandler.post { pres.injectKeyCode(code) }
        }
        win.textHandler = { txt ->
            mainHandler.post { pres.injectText(txt) }
        }
        win.releaseHandler = {
            mainHandler.post {
                pres.cleanup()
                runCatching { vd.release() }
            }
        }
    }

    private fun attachLauncherPresentation(win: SpatialWindow, surface: android.view.Surface) {
        val vd = createPrivateDisplay("launcher_${win.id}", win.surfaceWidthPx, win.surfaceHeightPx, surface)
        if (vd == null) {
            onStatusToast("Could not create Launcher VirtualDisplay")
            closeWindow(win)
            return
        }
        win.virtualDisplayId = vd.display.displayId
        val pres = AppLauncherPresentation(
            outerContext = context,
            display = vd.display,
            onLaunchAndroidApp = { pkg, act, lbl -> launchAndroidApp(pkg, act, lbl) },
            onOpenWebPreset = { title, url, curved ->
                if (url.contains("youtube")) openYouTubeCinema(url)
                else openBrowser(url, title, curved)
            },
            onRequestShizuku = { shizukuBridge.requestPermissionOrBind() }
        )
        pres.show()
        pres.updateShizukuState(latestShizukuState)
        launcherPresentation = pres
        win.isInitialized = true
        win.touchHandler = { action, nx, ny, downTime, eventTime ->
            mainHandler.post { pres.dispatchNormalizedTouch(action, nx, ny, downTime, eventTime) }
        }
        win.scrollHandler = { _, _, vScroll ->
            mainHandler.post { pres.dispatchScroll(vScroll) }
        }
        win.releaseHandler = {
            mainHandler.post {
                pres.cleanup()
                runCatching { vd.release() }
            }
        }
    }

    private fun attachKeyboardPresentation(win: SpatialWindow, surface: android.view.Surface) {
        val vd = createPrivateDisplay("kbd_${win.id}", win.surfaceWidthPx, win.surfaceHeightPx, surface)
        if (vd == null) {
            closeWindow(win)
            return
        }
        win.virtualDisplayId = vd.display.displayId
        val pres = SpatialKeyboardPresentation(
            outerContext = context,
            display = vd.display,
            onText = { txt -> lastFocusedWindow?.textHandler?.invoke(txt) },
            onKeyCode = { code -> lastFocusedWindow?.keyCodeHandler?.invoke(code) },
            onHide = { closeWindow(win) }
        )
        pres.show()
        win.isInitialized = true
        win.touchHandler = { action, nx, ny, downTime, eventTime ->
            mainHandler.post { pres.dispatchNormalizedTouch(action, nx, ny, downTime, eventTime) }
        }
        win.releaseHandler = {
            mainHandler.post {
                pres.cleanup()
                runCatching { vd.release() }
            }
        }
    }

    private fun attachShizukuAppDisplay(win: SpatialWindow, surface: android.view.Surface) {
        val pkg = win.packageName ?: return
        val act = win.activityName ?: ""
        val displayId = shizukuBridge.createAppDisplay(
            tag = "app_${win.id}",
            width = win.surfaceWidthPx,
            height = win.surfaceHeightPx,
            dpi = 320,
            surface = surface
        )
        if (displayId <= 0) {
            val diag = shizukuBridge.getLastDiagnostics().ifBlank { "Shizuku VirtualDisplay denied by ROM" }
            onStatusToast(diag)
            closeWindow(win)
            return
        }
        win.virtualDisplayId = displayId
        val launched = shizukuBridge.launchAppOnDisplay(displayId, pkg, act)
        if (!launched) {
            onStatusToast("Could not launch ${win.title} on display #$displayId")
        }
        win.isInitialized = true
        win.touchHandler = { action, nx, ny, downTime, eventTime ->
            lastFocusedWindow = win
            val px = nx.coerceIn(0f, 1f) * win.surfaceWidthPx
            val py = ny.coerceIn(0f, 1f) * win.surfaceHeightPx
            shizukuBridge.injectTouch(displayId, action, px, py, downTime, eventTime)
        }
        win.scrollHandler = { nx, ny, vScroll ->
            val px = nx.coerceIn(0f, 1f) * win.surfaceWidthPx
            val py = ny.coerceIn(0f, 1f) * win.surfaceHeightPx
            shizukuBridge.injectScroll(displayId, px, py, vScroll)
        }
        win.backHandler = {
            shizukuBridge.injectKey(displayId, KeyEvent.KEYCODE_BACK)
        }
        win.keyCodeHandler = { code ->
            shizukuBridge.injectKey(displayId, code)
        }
        win.textHandler = { txt ->
            shizukuBridge.injectText(displayId, txt)
        }
        win.releaseHandler = {
            shizukuBridge.destroyDisplay(displayId)
        }
    }

    private fun createPrivateDisplay(
        name: String,
        w: Int,
        h: Int,
        surface: android.view.Surface
    ): VirtualDisplay? {
        return runCatching {
            displayManager.createVirtualDisplay(
                name,
                w,
                h,
                DisplayMetrics.DENSITY_HIGH,
                surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            )
        }.getOrNull()
    }

    fun sendKeyToFocusedWindow(keyCode: Int) {
        lastFocusedWindow?.keyCodeHandler?.invoke(keyCode)
    }

    fun sendTextToFocusedWindow(text: String) {
        lastFocusedWindow?.textHandler?.invoke(text)
    }

    fun releaseAll() {
        val snapshot = if (::renderer.isInitialized) renderer.getWindowsSnapshot() else emptyList()
        snapshot.forEach { win ->
            win.isClosed = true
            runCatching { win.arAnchor?.detach() }
            win.arAnchor = null
            win.releaseHandler?.invoke()
            runCatching { win.surface?.release() }
            runCatching { win.surfaceTexture?.release() }
        }
        launcherWindow = null
        launcherPresentation = null
        keyboardWindow = null
        lastFocusedWindow = null
    }
}
