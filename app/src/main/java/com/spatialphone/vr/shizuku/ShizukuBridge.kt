package com.spatialphone.vr.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Surface
import com.spatialphone.vr.BuildConfig
import com.spatialphone.vr.ISpatialShellService
import rikka.shizuku.Shizuku

/**
 * Manages Shizuku binder lifecycle, runtime permission, and UserService binding.
 */
class ShizukuBridge(
    private val context: Context,
    private val onStateChanged: (State) -> Unit
) {
    sealed class State {
        data object Unavailable : State()
        data object PermissionRequired : State()
        data object Connecting : State()
        data class Connected(val diagnostics: String) : State()
        data class Error(val message: String) : State()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var service: ISpatialShellService? = null
    private var bound = false
    private var lastState: State = State.Unavailable

    val isConnected: Boolean
        get() = service?.asBinder()?.pingBinder() == true

    private val userServiceArgs = Shizuku.UserServiceArgs(
        ComponentName(BuildConfig.APPLICATION_ID, SpatialShellService::class.java.name)
    )
        .daemon(false)
        .processNameSuffix("spatialshell")
        .tag("SpatialShellServiceTag")
        .version(BuildConfig.VERSION_CODE)
        .debuggable(BuildConfig.DEBUG)

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refresh()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        service = null
        bound = false
        emit(State.Unavailable)
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQ_CODE_SHIZUKU) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                bindService()
            } else {
                emit(State.PermissionRequired)
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder != null && binder.pingBinder()) {
                service = ISpatialShellService.Stub.asInterface(binder)
                bound = true
                val diag = runCatching { service?.diagnostics ?: "Connected" }.getOrDefault("Connected")
                emit(State.Connected(diag))
            } else {
                emit(State.Error("Shizuku service binder died"))
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
            emit(State.Unavailable)
        }
    }

    fun start() {
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionListener)
        refresh()
    }

    fun stop() {
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        if (bound) {
            runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
            bound = false
        }
        service = null
    }

    fun refresh() {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            emit(State.Unavailable)
            return
        }
        if (Shizuku.isPreV11()) {
            emit(State.Error("Shizuku v11+ required"))
            return
        }
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) {
            emit(State.PermissionRequired)
            return
        }
        if (!isConnected) {
            bindService()
        } else {
            val diag = runCatching { service?.diagnostics ?: "Connected" }.getOrDefault("Connected")
            emit(State.Connected(diag))
        }
    }

    fun requestPermissionOrBind() {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            emit(State.Unavailable)
            return
        }
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) {
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                emit(State.PermissionRequired)
            }
            runCatching { Shizuku.requestPermission(REQ_CODE_SHIZUKU) }
        } else {
            bindService()
        }
    }

    private fun bindService() {
        emit(State.Connecting)
        runCatching {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        }.onFailure { t ->
            emit(State.Error("Bind failed: ${t.message}"))
        }
    }

    fun createAppDisplay(tag: String, width: Int, height: Int, dpi: Int, surface: Surface): Int {
        val svc = service ?: return -1
        return runCatching { svc.createAppDisplay(tag, width, height, dpi, surface) }.getOrDefault(-1)
    }

    fun launchAppOnDisplay(displayId: Int, packageName: String, activityName: String): Boolean {
        val svc = service ?: return false
        return runCatching { svc.launchAppOnDisplay(displayId, packageName, activityName) }.getOrDefault(false)
    }

    fun resizeDisplay(displayId: Int, width: Int, height: Int, dpi: Int) {
        runCatching { service?.resizeDisplay(displayId, width, height, dpi) }
    }

    fun injectTouch(displayId: Int, action: Int, x: Float, y: Float, downTime: Long, eventTime: Long) {
        runCatching { service?.injectTouch(displayId, action, x, y, downTime, eventTime) }
    }

    fun injectScroll(displayId: Int, x: Float, y: Float, vScroll: Float) {
        runCatching { service?.injectScroll(displayId, x, y, vScroll) }
    }

    fun injectKey(displayId: Int, keyCode: Int) {
        runCatching { service?.injectKey(displayId, keyCode) }
    }

    fun injectText(displayId: Int, text: String) {
        runCatching { service?.injectText(displayId, text) }
    }

    fun destroyDisplay(displayId: Int) {
        runCatching { service?.destroyDisplay(displayId) }
    }

    fun getLastDiagnostics(): String {
        return runCatching { service?.diagnostics ?: "" }.getOrDefault("")
    }

    private fun emit(state: State) {
        lastState = state
        mainHandler.post { onStateChanged(state) }
    }

    companion object {
        private const val REQ_CODE_SHIZUKU = 4102
    }
}
