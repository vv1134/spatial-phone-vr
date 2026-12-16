package com.spatialphone.vr.windows

import android.app.Presentation
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Display
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.spatialphone.vr.BuildConfig
import com.spatialphone.vr.shizuku.ShizukuBridge
import java.util.concurrent.Executors

/**
 * Spatial Phone App Drawer rendered inside a 3D floating window.
 * Lists all installed Android apps on the phone and opens them either as native VirtualDisplays
 * via Shizuku or via built-in web shortcuts.
 */
class AppLauncherPresentation(
    outerContext: Context,
    display: Display,
    private val onLaunchAndroidApp: (packageName: String, activityName: String, label: String) -> Unit,
    private val onOpenWebPreset: (title: String, url: String, curved: Boolean) -> Unit,
    private val onRequestShizuku: () -> Unit
) : Presentation(outerContext, display) {

    data class AppEntry(
        val label: String,
        val packageName: String,
        val activityName: String,
        val iconBitmap: Bitmap
    )

    private lateinit var rootLayout: LinearLayout
    private lateinit var shizukuBanner: TextView
    private lateinit var shizukuActionBtn: Button
    private lateinit var scrollView: ScrollView
    private lateinit var appGrid: GridLayout
    private val loaderExecutor = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
        val ctx = context

        rootLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1120"))
            setPadding(24, 20, 24, 20)
        }

        // Header + Shizuku status row
        val statusCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(20, 16, 20, 16)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#162033"))
                cornerRadius = 22f
            }
        }

        shizukuBanner = TextView(ctx).apply {
            text = "Checking Shizuku VirtualDisplay..."
            setTextColor(Color.WHITE)
            textSize = 15f
        }

        shizukuActionBtn = Button(ctx).apply {
            text = "Connect Shizuku"
            setTextColor(Color.WHITE)
            isAllCaps = false
            textSize = 14f
            setPadding(20, 8, 20, 8)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0284C7"))
                cornerRadius = 16f
            }
            setOnClickListener { onRequestShizuku() }
        }

        statusCard.addView(shizukuBanner, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statusCard.addView(shizukuActionBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Quick spatial shortcuts row (work even without Shizuku)
        val quickRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 14, 0, 14)
        }
        quickRow.addView(
            makeQuickChip(ctx, "YouTube Cinema", "#DC2626") {
                onOpenWebPreset("YouTube Cinema", "https://m.youtube.com", true)
            },
            LinearLayout.LayoutParams(0, 62, 1f).apply { rightMargin = 10 }
        )
        quickRow.addView(
            makeQuickChip(ctx, "Web Browser", "#0EA5E9") {
                onOpenWebPreset("Spatial Browser", "https://www.google.com", false)
            },
            LinearLayout.LayoutParams(0, 62, 1f).apply { rightMargin = 10 }
        )
        quickRow.addView(
            makeQuickChip(ctx, "WhatsApp Web", "#16A34A") {
                onOpenWebPreset("WhatsApp Web", "https://web.whatsapp.com", false)
            },
            LinearLayout.LayoutParams(0, 62, 1f)
        )

        val sectionTitle = TextView(ctx).apply {
            text = "Installed Phone Apps (Requires Shizuku for Native 3D Windows)"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 13f
            setPadding(4, 4, 4, 10)
        }

        appGrid = GridLayout(ctx).apply {
            columnCount = 4
            useDefaultMargins = false
        }

        scrollView = ScrollView(ctx).apply {
            addView(appGrid, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        rootLayout.addView(statusCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        rootLayout.addView(quickRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        rootLayout.addView(sectionTitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        rootLayout.addView(scrollView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(rootLayout)
        loadInstalledApps()
    }

    private fun makeQuickChip(ctx: Context, label: String, colorHex: String, onClick: () -> Unit): Button {
        return Button(ctx).apply {
            text = label
            setTextColor(Color.WHITE)
            isAllCaps = false
            textSize = 14f
            background = GradientDrawable().apply {
                setColor(Color.parseColor(colorHex))
                cornerRadius = 16f
            }
            setOnClickListener { onClick() }
        }
    }

    fun updateShizukuState(state: ShizukuBridge.State) {
        if (!::shizukuBanner.isInitialized) return
        when (state) {
            is ShizukuBridge.State.Connected -> {
                shizukuBanner.text = "Shizuku Ready • Tap any app to launch in 3D space"
                shizukuActionBtn.text = "Active"
                shizukuActionBtn.background = GradientDrawable().apply {
                    setColor(Color.parseColor("#16A34A"))
                    cornerRadius = 16f
                }
            }
            is ShizukuBridge.State.PermissionRequired -> {
                shizukuBanner.text = "Shizuku found • Grant permission to run native apps"
                shizukuActionBtn.text = "Grant"
                shizukuActionBtn.background = GradientDrawable().apply {
                    setColor(Color.parseColor("#D97706"))
                    cornerRadius = 16f
                }
            }
            is ShizukuBridge.State.Connecting -> {
                shizukuBanner.text = "Connecting Shizuku VirtualDisplay service..."
                shizukuActionBtn.text = "..."
            }
            is ShizukuBridge.State.Unavailable -> {
                shizukuBanner.text = "Shizuku not running • Start Shizuku for native apps"
                shizukuActionBtn.text = "Retry"
                shizukuActionBtn.background = GradientDrawable().apply {
                    setColor(Color.parseColor("#0284C7"))
                    cornerRadius = 16f
                }
            }
            is ShizukuBridge.State.Error -> {
                shizukuBanner.text = "Shizuku error: ${state.message}"
                shizukuActionBtn.text = "Retry"
            }
        }
    }

    private fun loadInstalledApps() {
        val pm = context.packageManager
        loaderExecutor.execute {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            @Suppress("DEPRECATION")
            val resolved = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            val entries = resolved
                .filter { it.activityInfo.packageName != BuildConfig.APPLICATION_ID }
                .distinctBy { it.activityInfo.packageName }
                .map { info ->
                    AppEntry(
                        label = info.loadLabel(pm).toString(),
                        packageName = info.activityInfo.packageName,
                        activityName = info.activityInfo.name,
                        iconBitmap = drawableToSmallBitmap(info.loadIcon(pm))
                    )
                }
                .sortedBy { it.label.lowercase() }

            rootLayout.post { populateGrid(entries) }
        }
    }

    private fun populateGrid(entries: List<AppEntry>) {
        appGrid.removeAllViews()
        val ctx = context
        for (entry in entries) {
            val tile = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(12, 16, 12, 16)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#131D31"))
                    cornerRadius = 20f
                }
                setOnClickListener {
                    onLaunchAndroidApp(entry.packageName, entry.activityName, entry.label)
                }
            }

            val iconView = ImageView(ctx).apply {
                setImageBitmap(entry.iconBitmap)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val labelView = TextView(ctx).apply {
                text = entry.label
                setTextColor(Color.WHITE)
                textSize = 13f
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, 8, 0, 0)
            }

            tile.addView(iconView, LinearLayout.LayoutParams(78, 78))
            tile.addView(labelView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            val params = GridLayout.LayoutParams().apply {
                width = 0
                height = ViewGroup.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(8, 8, 8, 8)
            }
            appGrid.addView(tile, params)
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

    fun dispatchScroll(vScroll: Float) {
        if (!::scrollView.isInitialized) return
        scrollView.smoothScrollBy(0, (-vScroll * 160f).toInt())
    }

    private fun drawableToSmallBitmap(drawable: Drawable): Bitmap {
        val size = 72
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(canvas)
        return bmp
    }

    fun cleanup() {
        loaderExecutor.shutdownNow()
        runCatching { dismiss() }
    }
}
