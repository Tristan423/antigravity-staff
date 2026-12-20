package com.simcity.agent.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

enum class HudTone(val dotColorHex: Int) {
    IDLE(0xFF94A3B8.toInt()),
    ACTIVE(0xFF38BDF8.toInt()),
    OK(0xFF22C55E.toInt()),
    SLEEP(0xFFA78BFA.toInt()),
    WARN(0xFFF59E0B.toInt()),
    ERROR(0xFFEF4444.toInt()),
}

/**
 * Pure JVM coordinator implementing unified zero-pollution capture avoidance for both
 * OledShieldOverlay and StatusHudOverlay:
 * 1. Snapshot which overlays are attached/visible.
 * 2. Hide all visible overlays simultaneously on the main thread (View.GONE).
 * 3. Wait 60ms for SurfaceFlinger composition to settle.
 * 4. Run captureBlock().
 * 5. Guaranteed in finally: restore visibility of only the overlays that were previously visible.
 */
object UnifiedOverlayAvoidanceCoordinator {
    const val CAPTURE_AVOIDANCE_DELAY_MS = OledAvoidanceCoordinator.CAPTURE_AVOIDANCE_DELAY_MS

    suspend fun <T> runWithAvoidance(
        isOledVisible: suspend () -> Boolean,
        isHudVisible: suspend () -> Boolean,
        setOledVisible: suspend (Boolean) -> Unit,
        setHudVisible: suspend (Boolean) -> Unit,
        waitMillis: suspend (Long) -> Unit = { ms -> delay(ms) },
        settleDelayMs: Long = CAPTURE_AVOIDANCE_DELAY_MS,
        captureBlock: suspend () -> T,
    ): T {
        val hideOled = isOledVisible()
        val hideHud = isHudVisible()
        if (!hideOled && !hideHud) {
            return captureBlock()
        }

        if (hideOled) {
            setOledVisible(false)
        }
        if (hideHud) {
            setHudVisible(false)
        }

        return try {
            waitMillis(settleDelayMs)
            captureBlock()
        } finally {
            if (hideOled) {
                setOledVisible(true)
            }
            if (hideHud) {
                setHudVisible(true)
            }
        }
    }
}

/**
 * Unified Android entry point that ensures BOTH OledShieldOverlay and StatusHudOverlay
 * are hidden together before any MediaProjection frame capture and restored in finally.
 */
object CaptureOverlayCoordinator {
    suspend fun <T> withCaptureAvoidance(
        settleDelayMs: Long = UnifiedOverlayAvoidanceCoordinator.CAPTURE_AVOIDANCE_DELAY_MS,
        captureBlock: suspend () -> T,
    ): T {
        return UnifiedOverlayAvoidanceCoordinator.runWithAvoidance(
            isOledVisible = {
                withContext(Dispatchers.Main.immediate) {
                    OledShieldOverlay.isAttachedAndVisibleOnMain()
                }
            },
            isHudVisible = {
                withContext(Dispatchers.Main.immediate) {
                    StatusHudOverlay.isAttachedAndVisibleOnMain()
                }
            },
            setOledVisible = { visible ->
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    OledShieldOverlay.setVisibleOnMain(visible)
                }
            },
            setHudVisible = { visible ->
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    StatusHudOverlay.setSuppressedForCaptureOnMain(!visible)
                }
            },
            settleDelayMs = settleDelayMs,
            captureBlock = captureBlock,
        )
    }
}

/**
 * Lightweight, translucent, click-through single-line floating status pill.
 *
 * Reuses SYSTEM_ALERT_WINDOW when independently enabled by the user; never blocks the main loop
 * when disabled or when overlay permission has not been granted.
 * Window flags: FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_LAYOUT_IN_SCREEN (API 28+ cutout-safe).
 */
object StatusHudOverlay {

    private val _isShowing = MutableStateFlow(false)
    val isShowingFlow: StateFlow<Boolean> = _isShowing.asStateFlow()

    val isShowing: Boolean
        get() = _isShowing.value

    private var windowManager: WindowManager? = null
    private var containerView: LinearLayout? = null
    private var dotView: View? = null
    private var labelView: TextView? = null

    @Volatile
    private var suppressedForCapture: Boolean = false

    @Volatile
    private var latestText: String = "待命"

    @Volatile
    private var latestTone: HudTone = HudTone.IDLE

    fun canDrawOverlay(context: Context): Boolean = Settings.canDrawOverlays(context)

    suspend fun show(
        context: Context,
        initialText: String? = null,
        initialTone: HudTone? = null,
    ): Boolean = withContext(Dispatchers.Main.immediate) {
        val appContext = context.applicationContext
        if (!Settings.canDrawOverlays(appContext)) {
            _isShowing.value = false
            return@withContext false
        }

        if (initialText != null) latestText = initialText
        if (initialTone != null) latestTone = initialTone

        val existing = containerView
        if (existing != null && existing.isAttachedToWindow) {
            applyContentOnMain(latestText, latestTone)
            if (!suppressedForCapture) {
                existing.visibility = View.VISIBLE
            }
            _isShowing.value = true
            return@withContext true
        }

        val density = appContext.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val pillBackground = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12).toFloat()
            setColor(0xBD0F172A.toInt())
            setStroke(dp(1).coerceAtLeast(1), 0x55FFFFFF)
        }

        val statusDot = View(appContext).apply {
            background = buildDotDrawable(latestTone.dotColorHex)
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginEnd = dp(6)
            }
        }

        val textView = TextView(appContext).apply {
            text = latestText
            setTextColor(0xFFF8FAFC.toInt())
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            maxWidth = (appContext.resources.displayMetrics.widthPixels * 0.78f).toInt()
        }

        val container = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBackground
            setPadding(dp(8), dp(4), dp(9), dp(4))
            addView(statusDot)
            addView(textView)
            visibility = if (suppressedForCapture) View.GONE else View.VISIBLE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(10)
            y = dp(28)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        try {
            wm.addView(container, params)
            windowManager = wm
            containerView = container
            dotView = statusDot
            labelView = textView
            _isShowing.value = true
            true
        } catch (_: Throwable) {
            windowManager = null
            containerView = null
            dotView = null
            labelView = null
            _isShowing.value = false
            false
        }
    }

    suspend fun update(text: String, tone: HudTone) {
        latestText = text
        latestTone = tone
        withContext(Dispatchers.Main.immediate) {
            if (containerView?.isAttachedToWindow == true) {
                applyContentOnMain(text, tone)
            }
        }
    }

    suspend fun hide() = withContext(NonCancellable + Dispatchers.Main.immediate) {
        val view = containerView
        val wm = windowManager
        containerView = null
        dotView = null
        labelView = null
        windowManager = null
        suppressedForCapture = false
        _isShowing.value = false
        if (view != null && wm != null) {
            runCatching {
                if (view.isAttachedToWindow) {
                    wm.removeViewImmediate(view)
                }
            }
        }
    }

    internal fun isAttachedAndVisibleOnMain(): Boolean {
        val view = containerView ?: return false
        return view.isAttachedToWindow && view.visibility == View.VISIBLE
    }

    internal fun setSuppressedForCaptureOnMain(suppressed: Boolean) {
        suppressedForCapture = suppressed
        val view = containerView ?: return
        if (!view.isAttachedToWindow) return
        if (suppressed) {
            view.visibility = View.GONE
        } else {
            applyContentOnMain(latestText, latestTone)
            view.visibility = View.VISIBLE
        }
    }

    private fun applyContentOnMain(text: String, tone: HudTone) {
        labelView?.text = text
        dotView?.background = buildDotDrawable(tone.dotColorHex)
    }

    private fun buildDotDrawable(colorInt: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(colorInt)
    }
}
