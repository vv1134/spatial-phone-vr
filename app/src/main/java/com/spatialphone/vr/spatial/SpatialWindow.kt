package com.spatialphone.vr.spatial

import android.graphics.SurfaceTexture
import android.view.Surface
import com.google.ar.core.Anchor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class WindowKind {
    YOUTUBE,
    BROWSER,
    APP_LAUNCHER,
    KEYBOARD,
    ANDROID_APP
}

/**
 * Represents a floating, spatially anchored 3D window (either a built-in Presentation
 * WebView/Launcher/Keyboard or a Shizuku VirtualDisplay running any installed Android app).
 */
class SpatialWindow(
    val id: Int,
    var title: String,
    val kind: WindowKind,
    val packageName: String? = null,
    val activityName: String? = null,
    val initialUrl: String? = null,
    var surfaceWidthPx: Int = 1024,
    var surfaceHeightPx: Int = 640,
    var widthMeters: Float = 1.6f,
    var heightMeters: Float = 0.9f,
    var curved: Boolean = false
) {
    @Volatile var worldPosition: Vec3 = Vec3(0f, 0f, -1.75f)
    @Volatile var worldOrientation: Quat = Quat.IDENTITY
    @Volatile var arAnchor: Anchor? = null

    @Volatile var oesTextureId: Int = 0
    @Volatile var surfaceTexture: SurfaceTexture? = null
    @Volatile var surface: Surface? = null
    val hasNewFrame = AtomicBoolean(false)
    @Volatile var virtualDisplayId: Int = -1
    @Volatile var isInitialized: Boolean = false
    @Volatile var isClosed: Boolean = false

    val texTransformMatrix = FloatArray(16).apply {
        this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f
    }

    var touchHandler: ((action: Int, normX: Float, normY: Float, downTime: Long, eventTime: Long) -> Unit)? = null
    var scrollHandler: ((normX: Float, normY: Float, vScroll: Float) -> Unit)? = null
    var backHandler: (() -> Unit)? = null
    var keyCodeHandler: ((keyCode: Int) -> Unit)? = null
    var textHandler: ((text: String) -> Unit)? = null
    var releaseHandler: (() -> Unit)? = null

    fun currentPose(): Pair<Vec3, Quat> {
        val anchor = arAnchor
        if (anchor != null) {
            val pose = anchor.pose
            val p = Vec3(pose.tx(), pose.ty(), pose.tz())
            val q = Quat(pose.qx(), pose.qy(), pose.qz(), pose.qw())
            worldPosition = p
            worldOrientation = q
            return p to q
        }
        return worldPosition to worldOrientation
    }

    companion object {
        private val nextId = AtomicInteger(1)
        fun allocateId(): Int = nextId.getAndIncrement()
    }
}

enum class DockAction {
    NEW_YOUTUBE,
    NEW_BROWSER,
    TOGGLE_APPS,
    TOGGLE_KEYBOARD,
    TOGGLE_VR_MODE,
    TOGGLE_TRANSPARENT,
    TOGGLE_FOLLOW,
    RECENTER
}

data class DockButtonSpec(
    val action: DockAction,
    val label: String,
    val accentHex: Int
)
