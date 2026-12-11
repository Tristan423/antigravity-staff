package com.simcity.agent.gesture

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.simcity.agent.protocol.ActionExecutionStatus
import com.simcity.agent.protocol.AgentAction
import com.simcity.agent.protocol.GlobalActionKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Low-overhead accessibility service entry point for normalized gesture injection
 * and global navigation actions (BACK / HOME).
 */
class AgentAccessibilityService : AccessibilityService() {

    private var gestureExecutor: BezierGestureExecutor? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        gestureExecutor = BezierGestureExecutor(this)
        instance = this
        _isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally no-op: only typeWindowStateChanged is subscribed to keep CPU overhead minimal.
    }

    override fun onInterrupt() {
        // No continuous audio/haptic feedback to interrupt.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearInstance()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearInstance()
        super.onDestroy()
    }

    fun currentScreenBounds(): ScreenBounds {
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            ScreenBounds(
                width = bounds.width().coerceAtLeast(1),
                height = bounds.height().coerceAtLeast(1),
            )
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            ScreenBounds(
                width = metrics.widthPixels.coerceAtLeast(1),
                height = metrics.heightPixels.coerceAtLeast(1),
            )
        }
    }

    suspend fun executeTap(action: AgentAction.Tap): GestureExecutionResult {
        val executor = gestureExecutor ?: return GestureExecutionResult(
            status = ActionExecutionStatus.PERMISSION_LOST,
            elapsedMs = 0L,
            errorCode = "ACCESSIBILITY_NOT_CONNECTED",
        )
        return executor.executeTap(action, currentScreenBounds())
    }

    suspend fun executeBezierDrag(action: AgentAction.BezierDrag): GestureExecutionResult {
        val executor = gestureExecutor ?: return GestureExecutionResult(
            status = ActionExecutionStatus.PERMISSION_LOST,
            elapsedMs = 0L,
            errorCode = "ACCESSIBILITY_NOT_CONNECTED",
        )
        return executor.executeBezierDrag(action, currentScreenBounds())
    }

    fun executeGlobalAction(key: GlobalActionKey): GestureExecutionResult {
        val startedAt = SystemClock.elapsedRealtime()
        val actionId = when (key) {
            GlobalActionKey.BACK -> GLOBAL_ACTION_BACK
            GlobalActionKey.HOME -> GLOBAL_ACTION_HOME
        }
        val ok = performGlobalAction(actionId)
        val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
        return if (ok) {
            GestureExecutionResult(status = ActionExecutionStatus.OK, elapsedMs = elapsed)
        } else {
            GestureExecutionResult(
                status = ActionExecutionStatus.EXECUTION_ERROR,
                elapsedMs = elapsed,
                errorCode = "GLOBAL_ACTION_${key.name}_FAILED",
            )
        }
    }

    suspend fun executeAction(action: AgentAction): GestureExecutionResult {
        return when (action) {
            is AgentAction.Tap -> executeTap(action)
            is AgentAction.BezierDrag -> executeBezierDrag(action)
            is AgentAction.GlobalAction -> executeGlobalAction(action.key)
            is AgentAction.Wait -> {
                val startedAt = SystemClock.elapsedRealtime()
                delay(action.durationMs.toLong())
                GestureExecutionResult(
                    status = ActionExecutionStatus.OK,
                    elapsedMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L),
                )
            }
            is AgentAction.Sleep -> {
                GestureExecutionResult(status = ActionExecutionStatus.OK, elapsedMs = 0L)
            }
        }
    }

    private fun clearInstance() {
        gestureExecutor = null
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
    }

    companion object {
        @Volatile
        var instance: AgentAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnectedFlow: StateFlow<Boolean> = _isConnected.asStateFlow()

        val isConnected: Boolean
            get() = instance != null && _isConnected.value
    }
}
