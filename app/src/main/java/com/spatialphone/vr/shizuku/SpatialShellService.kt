package com.spatialphone.vr.shizuku

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import com.spatialphone.vr.ISpatialShellService
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.system.exitProcess

/**
 * Privileged Shizuku UserService running with shell (UID 2000) or root (UID 0) permissions.
 * Creates public VirtualDisplays backed by OpenGL SurfaceTextures and launches real Android apps
 * onto them while forwarding touch, scroll, key, and text input to each target displayId.
 */
class SpatialShellService : ISpatialShellService.Stub {

    private val context: Context?
    private val displays = ConcurrentHashMap<Int, VirtualDisplay>()
    private val shellExecutor = Executors.newSingleThreadExecutor()

    private var lastDiagnostic: String = "Initialized (UID=${Process.myUid()})"

    private val motionSetDisplayIdMethod: Method? by lazy {
        runCatching {
            MotionEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
        }.getOrNull()
    }

    private val keySetDisplayIdMethod: Method? by lazy {
        runCatching {
            KeyEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
        }.getOrNull()
    }

    private var inputManagerObj: Any? = null
    private var injectInputMethod: Method? = null
    private var inputLookupAttempted = false

    constructor(context: Context) {
        this.context = context
        initHiddenApi()
    }

    constructor() {
        this.context = null
        initHiddenApi()
    }

    private fun initHiddenApi() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { HiddenApiBypass.addHiddenApiExemptions("L") }
        }
    }

    @SuppressLint("WrongConstant")
    override fun createAppDisplay(
        tag: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface?
    ): Int {
        if (surface == null || !surface.isValid) {
            lastDiagnostic = "createAppDisplay failed: invalid Surface"
            return -1
        }
        val ctx = resolveContext()
        val dm = ctx?.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        if (dm == null) {
            lastDiagnostic = "createAppDisplay failed: DisplayManager unavailable"
            return -1
        }

        val flagPublic = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
        val flagOwnContent = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        val flagSupportsTouch = 1 shl 6          // VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
        val flagRotates = 1 shl 7                // VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT
        val flagDestroyOnRemoval = 1 shl 8       // VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL
        val flagTrusted = 1 shl 10               // VIRTUAL_DISPLAY_FLAG_TRUSTED
        val flagOwnDisplayGroup = 1 shl 11       // VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP
        val flagAlwaysUnlocked = 1 shl 12        // VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED

        val flagCandidates = listOf(
            "trusted+public" to (flagPublic or flagOwnContent or flagSupportsTouch or flagRotates or flagDestroyOnRemoval or flagTrusted or flagOwnDisplayGroup or flagAlwaysUnlocked),
            "public+touch+rotates" to (flagPublic or flagOwnContent or flagSupportsTouch or flagRotates or flagDestroyOnRemoval),
            "public+touch" to (flagPublic or flagOwnContent or flagSupportsTouch),
            "public+own" to (flagPublic or flagOwnContent),
            "public" to flagPublic
        )

        var lastError: Throwable? = null
        for ((label, flags) in flagCandidates) {
            try {
                val vd = dm.createVirtualDisplay(
                    "SpatialVR_$tag",
                    width,
                    height,
                    dpi,
                    surface,
                    flags
                )
                if (vd != null) {
                    val displayId = vd.display.displayId
                    displays[displayId] = vd
                    lastDiagnostic = "Created display #$displayId ($label, ${width}x${height}@$dpi, UID=${Process.myUid()})"
                    Log.i(TAG, lastDiagnostic)
                    return displayId
                }
            } catch (t: Throwable) {
                lastError = t
                Log.w(TAG, "createVirtualDisplay($label) rejected: ${t.message}")
            }
        }

        lastDiagnostic = "Display creation blocked (${lastError?.javaClass?.simpleName}: ${lastError?.message})"
        Log.e(TAG, lastDiagnostic, lastError)
        return -1
    }

    override fun launchAppOnDisplay(
        displayId: Int,
        packageName: String,
        activityName: String
    ): Boolean {
        if (displayId <= 0) return false

        // Prefer `am start --display <id>` as shell UID 2000 because it consistently handles
        // Android 10-15 multi-display activity launch policies across OEM ROMs.
        val component = if (activityName.isNotBlank()) "$packageName/$activityName" else null
        val cmd = mutableListOf("am", "start", "--display", displayId.toString())
        if (component != null) {
            cmd.addAll(listOf("-n", component))
        } else {
            cmd.addAll(listOf("-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", packageName))
        }
        cmd.addAll(listOf("-f", "0x10000000")) // FLAG_ACTIVITY_NEW_TASK

        val amResult = runShell(cmd)
        if (amResult.first == 0 && !amResult.second.contains("Error:", ignoreCase = true)) {
            lastDiagnostic = "Launched $packageName on display #$displayId"
            return true
        }

        // Fallback via Context.startActivity with ActivityOptions.setLaunchDisplayId
        val ctx = resolveContext() ?: return false
        return try {
            val intent = if (activityName.isNotBlank()) {
                Intent().setComponent(ComponentName(packageName, activityName))
            } else {
                ctx.packageManager.getLaunchIntentForPackage(packageName)
            } ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
            ctx.startActivity(intent, options.toBundle())
            lastDiagnostic = "Launched $packageName via ActivityOptions on #$displayId"
            true
        } catch (t: Throwable) {
            lastDiagnostic = "Launch failed ($packageName): ${amResult.second.ifBlank { t.message }}"
            Log.e(TAG, lastDiagnostic, t)
            false
        }
    }

    override fun resizeDisplay(displayId: Int, width: Int, height: Int, dpi: Int) {
        val vd = displays[displayId] ?: return
        runCatching { vd.resize(width, height, dpi) }
    }

    override fun injectTouch(
        displayId: Int,
        action: Int,
        x: Float,
        y: Float,
        downTime: Long,
        eventTime: Long
    ) {
        if (displayId <= 0) return
        val event = MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            motionSetDisplayIdMethod?.invoke(event, displayId)
            if (!injectInputInternal(event)) {
                if (action == MotionEvent.ACTION_UP) {
                    shellExecutor.execute {
                        runShell(listOf("input", "-d", displayId.toString(), "tap", x.toInt().toString(), y.toInt().toString()))
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "injectTouch error: ${t.message}")
        } finally {
            event.recycle()
        }
    }

    override fun injectScroll(displayId: Int, x: Float, floatY: Float, vScroll: Float) {
        if (displayId <= 0) return
        val now = SystemClock.uptimeMillis()
        val props = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        }
        val coords = MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = floatY
            setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll)
        }
        val event = MotionEvent.obtain(
            now,
            now,
            MotionEvent.ACTION_SCROLL,
            1,
            arrayOf(props),
            arrayOf(coords),
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_MOUSE,
            0
        )
        try {
            motionSetDisplayIdMethod?.invoke(event, displayId)
            injectInputInternal(event)
        } catch (t: Throwable) {
            Log.w(TAG, "injectScroll error: ${t.message}")
        } finally {
            event.recycle()
        }
    }

    override fun injectKey(displayId: Int, keyCode: Int) {
        if (displayId <= 0) return
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
        val up = KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0)
        runCatching { keySetDisplayIdMethod?.invoke(down, displayId) }
        runCatching { keySetDisplayIdMethod?.invoke(up, displayId) }
        val okDown = injectInputInternal(down)
        val okUp = injectInputInternal(up)
        if (!okDown || !okUp) {
            shellExecutor.execute {
                runShell(listOf("input", "-d", displayId.toString(), "keyevent", keyCode.toString()))
            }
        }
    }

    override fun injectText(displayId: Int, text: String) {
        if (displayId <= 0 || text.isEmpty()) return
        shellExecutor.execute {
            val safe = text.replace(" ", "%s")
            runShell(listOf("input", "-d", displayId.toString(), "text", safe))
        }
    }

    override fun destroyDisplay(displayId: Int) {
        displays.remove(displayId)?.let { vd ->
            runCatching { vd.release() }
        }
    }

    override fun getDiagnostics(): String = lastDiagnostic

    override fun destroy() {
        displays.values.forEach { vd -> runCatching { vd.release() } }
        displays.clear()
        shellExecutor.shutdownNow()
        exitProcess(0)
    }

    private fun resolveContext(): Context? {
        if (context != null) return context
        return runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            val currentApp = atClass.getMethod("currentApplication").invoke(null) as? Context
            currentApp ?: run {
                val systemMain = atClass.getMethod("systemMain").invoke(null)
                atClass.getMethod("getSystemContext").invoke(systemMain) as? Context
            }
        }.getOrNull()
    }

    @Synchronized
    private fun ensureInputManager() {
        if (inputLookupAttempted) return
        inputLookupAttempted = true
        val classNames = listOf(
            "android.hardware.input.InputManagerGlobal",
            "android.hardware.input.InputManager"
        )
        for (clsName in classNames) {
            try {
                val cls = Class.forName(clsName)
                val instance = cls.getMethod("getInstance").invoke(null)
                val method = cls.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    Int::class.javaPrimitiveType
                )
                if (instance != null) {
                    inputManagerObj = instance
                    injectInputMethod = method
                    return
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun injectInputInternal(event: InputEvent): Boolean {
        ensureInputManager()
        val obj = inputManagerObj ?: return false
        val method = injectInputMethod ?: return false
        return try {
            val res = method.invoke(obj, event, 0 /* INJECT_INPUT_EVENT_MODE_ASYNC */)
            (res as? Boolean) ?: true
        } catch (t: Throwable) {
            false
        }
    }

    private fun runShell(args: List<String>): Pair<Int, String> {
        return try {
            val proc = ProcessBuilder(args).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            val code = proc.waitFor()
            code to out
        } catch (t: Throwable) {
            -1 to (t.message ?: "exec failed")
        }
    }

    companion object {
        private const val TAG = "SpatialShellService"
    }
}
