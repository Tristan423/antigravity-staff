package com.simcity.agent.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Pure JVM coordinator implementing SPEC Section 3.4 capture avoidance sequencing:
 * View.GONE -> delay(60ms) -> captureWebP() -> View.VISIBLE (guaranteed in finally).
 */
object OledAvoidanceCoordinator {
    const val CAPTURE_AVOIDANCE_DELAY_MS = 60L

    suspend fun <T> runWithAvoidance(
        isShieldAttached: suspend () -> Boolean,
        setShieldVisible: suspend (Boolean) -> Unit,
        waitMillis: suspend (Long) -> Unit = { ms -> delay(ms) },
        settleDelayMs: Long = CAPTURE_AVOIDANCE_DELAY_MS,
        captureBlock: suspend () -> T,
    ): T {
        if (!isShieldAttached()) {
            return captureBlock()
        }
        setShieldVisible(false)
        return try {
            waitMillis(settleDelayMs)
            captureBlock()
        } finally {
            setShieldVisible(true)
        }
    }
}

/**
 * Optional pure-black (#000000) full-screen OLED burn-in & power-saving shield (SPEC Section 3.4).
 *
 * Window flags strictly match Section 3.4:
 * FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_LAYOUT_IN_SCREEN.
 * Never requests SYSTEM_ALERT_WINDOW unless explicitly enabled by the user.
 */
object OledShieldOverlay {

    private val _isShowing = MutableStateFlow(false)
    val isShowingFlow: StateFlow<Boolean> = _isShowing.asStateFlow()

    val isShowing: Boolean
        get() = _isShowing.value

    private var windowManager: WindowManager? = null
    private var shieldView: View? = null

    fun canDrawOverlay(context: Context): Boolean = Settings.canDrawOverlays(context)

    suspend fun show(context: Context): Boolean = withContext(Dispatchers.Main.immediate) {
        val appContext = context.applicationContext
        if (!Settings.canDrawOverlays(appContext)) {
            _isShowing.value = false
            return@withContext false
        }

        val existing = shieldView
        if (existing != null && existing.isAttachedToWindow) {
            existing.visibility = View.VISIBLE
            _isShowing.value = true
            return@withContext true
        }

        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val blackView = View(appContext).apply {
            setBackgroundColor(Color.BLACK)
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.OPAQUE,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        try {
            wm.addView(blackView, params)
            windowManager = wm
            shieldView = blackView
            _isShowing.value = true
            true
        } catch (_: Throwable) {
            shieldView = null
            _isShowing.value = false
            false
        }
    }

    suspend fun hide() = withContext(NonCancellable + Dispatchers.Main.immediate) {
        val view = shieldView
        val wm = windowManager
        shieldView = null
        windowManager = null
        _isShowing.value = false
        if (view != null && wm != null) {
            runCatching {
                if (view.isAttachedToWindow) {
                    wm.removeViewImmediate(view)
                }
            }
        }
    }

    /**
     * Executes [captureBlock] with SPEC Section 3.4 capture avoidance:
     * main thread View.GONE -> delay(60ms) -> captureBlock() -> finally restore View.VISIBLE.
     */
    suspend fun <T> withCaptureAvoidance(
        settleDelayMs: Long = OledAvoidanceCoordinator.CAPTURE_AVOIDANCE_DELAY_MS,
        captureBlock: suspend () -> T,
    ): T {
        return OledAvoidanceCoordinator.runWithAvoidance(
            isShieldAttached = {
                withContext(Dispatchers.Main.immediate) {
                    shieldView?.isAttachedToWindow == true
                }
            },
            setShieldVisible = { visible ->
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    shieldView?.let { v ->
                        if (v.isAttachedToWindow) {
                            v.visibility = if (visible) View.VISIBLE else View.GONE
                        }
                    }
                }
            },
            settleDelayMs = settleDelayMs,
            captureBlock = captureBlock,
        )
    }
}
