package com.simcity.agent.capture

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.simcity.agent.MainActivity
import com.simcity.agent.R
import com.simcity.agent.protocol.CaptureOptions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class CaptureServiceState(
    val isActive: Boolean = false,
    val captureWidth: Int = 0,
    val captureHeight: Int = 0,
    val statusMessage: String = "未启动",
)

/**
 * Foreground service hosting the long-lived MediaProjection session.
 *
 * Strictly obeys Android 14+ MediaProjection red lines (SPEC Section 3.2):
 * 1. Calls startForeground(NOTIF_ID, notification, FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
 *    BEFORE calling mediaProjectionManager.getMediaProjection(resultCode, data).
 * 2. Registers MediaProjection.Callback BEFORE createVirtualDisplay() inside FrameCapturer.
 * 3. Reuses a single authorized projection token across the session and safely stops on onStop().
 */
class CaptureForegroundService : Service() {

    private var frameCapturer: FrameCapturer? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            teardownAndStop("录屏服务已停止")
            return START_NOT_STICKY
        }

        // Red line #1 (SPEC 3.2): MUST call startForeground with FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        // BEFORE calling mediaProjectionManager.getMediaProjection(resultCode, data).
        val initialNotification = buildNotification(getString(R.string.capture_notif_running))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIF_ID, initialNotification)
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
        if (resultCode != Activity.RESULT_OK || resultData == null) {
            teardownAndStop("录屏授权参数无效")
            return START_NOT_STICKY
        }

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            projectionManager.getMediaProjection(resultCode, resultData)
        } catch (se: SecurityException) {
            teardownAndStop("MediaProjection 授权失败: ${se.message}")
            return START_NOT_STICKY
        }

        if (projection == null) {
            teardownAndStop("系统未返回有效 MediaProjection")
            return START_NOT_STICKY
        }

        val maxSidePx = intent.getIntExtra(EXTRA_MAX_SIDE_PX, CaptureMath.DEFAULT_MAX_SIDE_PX)
        frameCapturer?.stop()
        val capturer = FrameCapturer(
            context = applicationContext,
            onProjectionStopped = {
                onSystemProjectionStopped()
            },
        )

        try {
            capturer.start(projection, maxSidePx = maxSidePx)
        } catch (t: Throwable) {
            capturer.stop()
            teardownAndStop("虚拟屏初始化失败: ${t.message}")
            return START_NOT_STICKY
        }

        frameCapturer = capturer
        instance = this
        val statusText = "录屏就绪 (${capturer.captureWidth}x${capturer.captureHeight})"
        _state.value = CaptureServiceState(
            isActive = true,
            captureWidth = capturer.captureWidth,
            captureHeight = capturer.captureHeight,
            statusMessage = statusText,
        )
        updateNotification(statusText)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        frameCapturer?.stop()
        frameCapturer = null
        if (instance === this) {
            instance = null
        }
        if (_state.value.isActive) {
            _state.value = CaptureServiceState(
                isActive = false,
                statusMessage = "录屏服务已停止",
            )
        }
        super.onDestroy()
    }

    suspend fun captureSingleFrame(options: CaptureOptions = CaptureOptions()): CapturedFrame? {
        val capturer = frameCapturer ?: return null
        val frame = capturer.captureWebP(options)
        if (frame != null) {
            _state.value = CaptureServiceState(
                isActive = capturer.isActive,
                captureWidth = capturer.captureWidth,
                captureHeight = capturer.captureHeight,
                statusMessage = "录屏就绪 (${capturer.captureWidth}x${capturer.captureHeight})",
            )
        }
        return frame
    }

    fun updateNotification(contentText: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIF_ID, buildNotification(contentText))
    }

    private fun onSystemProjectionStopped() {
        frameCapturer = null
        if (instance === this) {
            instance = null
        }
        _state.value = CaptureServiceState(
            isActive = false,
            statusMessage = "录屏权限已由系统回收，请重新授权",
        )
        onProjectionStoppedListener?.invoke()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun teardownAndStop(reason: String) {
        frameCapturer?.stop()
        frameCapturer = null
        if (instance === this) {
            instance = null
        }
        _state.value = CaptureServiceState(
            isActive = false,
            statusMessage = reason,
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.capture_notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.capture_notif_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    companion object {
        const val NOTIF_ID = 1001
        private const val CHANNEL_ID = "simcity_agent_capture"
        private const val ACTION_START = "com.simcity.agent.action.START_CAPTURE"
        private const val ACTION_STOP = "com.simcity.agent.action.STOP_CAPTURE"
        private const val EXTRA_RESULT_CODE = "extra_result_code"
        private const val EXTRA_RESULT_DATA = "extra_result_data"
        private const val EXTRA_MAX_SIDE_PX = "extra_max_side_px"

        @Volatile
        var instance: CaptureForegroundService? = null
            private set

        @Volatile
        var onProjectionStoppedListener: (() -> Unit)? = null

        private val _state = MutableStateFlow(CaptureServiceState())
        val stateFlow: StateFlow<CaptureServiceState> = _state.asStateFlow()

        val isActive: Boolean
            get() = instance != null && _state.value.isActive

        fun start(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            maxSidePx: Int = CaptureMath.DEFAULT_MAX_SIDE_PX,
        ) {
            val intent = Intent(context, CaptureForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
                putExtra(EXTRA_MAX_SIDE_PX, maxSidePx)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, CaptureForegroundService::class.java))
        }

        suspend fun captureWebP(options: CaptureOptions = CaptureOptions()): CapturedFrame? {
            return instance?.captureSingleFrame(options)
        }

        fun updateStatusNotification(text: String) {
            instance?.updateNotification(text)
        }
    }
}
