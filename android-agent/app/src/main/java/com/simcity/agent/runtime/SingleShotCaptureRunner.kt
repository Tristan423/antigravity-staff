package com.simcity.agent.runtime

import android.content.Context
import android.os.BatteryManager
import com.simcity.agent.capture.CaptureForegroundService
import com.simcity.agent.config.AgentPrefs
import com.simcity.agent.overlay.CaptureOverlayCoordinator
import com.simcity.agent.overlay.HudTone
import com.simcity.agent.overlay.StatusHudOverlay
import com.simcity.agent.protocol.ActionExecutionStatus
import com.simcity.agent.protocol.CaptureOptions
import com.simcity.agent.protocol.LastActionResult
import com.simcity.agent.protocol.PROTOCOL_VERSION
import com.simcity.agent.protocol.ScreenInfo
import com.simcity.agent.protocol.TickMeta
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class SingleShotUiState(
    val isRunning: Boolean = false,
    val statusText: String = "",
)

/**
 * Application-scoped runner for "5-second delayed single-shot capture & upload".
 *
 * Survives MainActivity backgrounding when switching into SimCity BuildIt.
 * Executes exactly one capture -> upload to POST /v1/agent/tick with overlay avoidance,
 * echoes receipts to StatusHudOverlay, notification bar, history list, and thumbnail preview,
 * and NEVER executes any returned screen clicks/drags or enters a continuous loop.
 */
object SingleShotCaptureRunner {
    private const val COUNTDOWN_SECONDS = 5
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val apiClient = ApiClient()

    private val _state = MutableStateFlow(SingleShotUiState())
    val stateFlow: StateFlow<SingleShotUiState> = _state.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    val isRunning: Boolean
        get() = activeJob?.isActive == true

    fun triggerFiveSecondCapture(context: Context): Boolean {
        if (isRunning) return false
        if (AgentLoopController.isRunning) {
            _state.value = SingleShotUiState(
                isRunning = false,
                statusText = "远端循环运行中，请先停止循环再执行单次采图。",
            )
            return false
        }

        val appContext = context.applicationContext
        val prefs = AgentPrefs(appContext)
        val serverUrl = prefs.serverUrl
        val apiToken = prefs.apiToken
        val deviceId = prefs.deviceId

        if (ApiClient.buildEndpointUrl(serverUrl, "/v1/agent/tick") == null) {
            _state.value = SingleShotUiState(
                isRunning = false,
                statusText = "无法开始：请先填写合法的 http:// 或 https:// 后端地址。",
            )
            return false
        }
        if (apiToken.isBlank()) {
            _state.value = SingleShotUiState(
                isRunning = false,
                statusText = "无法开始：请先填写 API Bearer Token。",
            )
            return false
        }
        if (!CaptureForegroundService.isActive) {
            _state.value = SingleShotUiState(
                isRunning = false,
                statusText = "无法开始：请先授权并启动录屏服务（选择“整个屏幕”）。",
            )
            return false
        }

        activeJob = scope.launch {
            _state.value = SingleShotUiState(
                isRunning = true,
                statusText = "5 秒后执行单次采图上传（不执行任何屏幕动作），请立即切入游戏...",
            )

            try {
                if (prefs.statusHudEnabled && StatusHudOverlay.canDrawOverlay(appContext)) {
                    StatusHudOverlay.show(appContext, "单次采图 5s...", HudTone.ACTIVE)
                }

                for (sec in COUNTDOWN_SECONDS downTo 1) {
                    val msg = "单次采图倒计时 ${sec}s（请保持游戏在前台）..."
                    _state.value = SingleShotUiState(isRunning = true, statusText = msg)
                    StatusHudOverlay.update("单次采图 ${sec}s...", HudTone.ACTIVE)
                    CaptureForegroundService.updateStatusNotification(msg)
                    delay(1000L)
                }

                if (!CaptureForegroundService.isActive) {
                    val failMsg = "单次采图取消：录屏服务已停止或权限被回收。"
                    StatusHudOverlay.update("单次采图失败(无录屏)", HudTone.ERROR)
                    CaptureForegroundService.updateStatusNotification(failMsg)
                    _state.value = SingleShotUiState(isRunning = false, statusText = failMsg)
                    return@launch
                }

                val seqId = prefs.allocateNextSeqId()
                StatusHudOverlay.update("抓帧中 #$seqId...", HudTone.ACTIVE)
                CaptureForegroundService.updateStatusNotification("单次抓帧中 #$seqId...")

                val frame = CaptureOverlayCoordinator.withCaptureAvoidance {
                    CaptureForegroundService.captureWebP(CaptureOptions())
                }

                if (frame == null) {
                    val now = System.currentTimeMillis()
                    val record = TickHistoryRecord(
                        seqId = seqId,
                        timestampMs = now,
                        source = TickSource.SINGLE_SHOT,
                        captureWidth = 0,
                        captureHeight = 0,
                        frameBytesSize = 0,
                        httpCode = null,
                        rttMs = 0L,
                        stateLabel = "NO_FRAME",
                        nextWaitMs = null,
                        succeeded = false,
                        summaryNote = "未获取到有效画面（屏幕静止或投影已回收）",
                    )
                    TickTelemetryStore.recordTick(record)
                    StatusHudOverlay.update("单次 #$seqId 无画面", HudTone.WARN)
                    CaptureForegroundService.updateStatusNotification(
                        TickSummaryFormatter.formatNotificationSummary(record),
                    )
                    _state.value = SingleShotUiState(
                        isRunning = false,
                        statusText = "单次采图 #$seqId 未获取到帧（请确认游戏画面有刷新且录屏未中断）。",
                    )
                    return@launch
                }

                val capturedAtMs = System.currentTimeMillis()
                TickTelemetryStore.updateLatestFrame(
                    LatestFramePreview(
                        webpBytes = frame.webpBytes,
                        captureWidth = frame.captureWidth,
                        captureHeight = frame.captureHeight,
                        physWidth = frame.physWidth,
                        physHeight = frame.physHeight,
                        rotationDegrees = frame.rotationDegrees,
                        capturedAtMs = capturedAtMs,
                        seqId = seqId,
                        source = TickSource.SINGLE_SHOT,
                    ),
                )

                val kbText = TickSummaryFormatter.formatKbRounded(frame.webpBytes.size)
                StatusHudOverlay.update("上传中 #$seqId ($kbText)...", HudTone.ACTIVE)
                _state.value = SingleShotUiState(
                    isRunning = true,
                    statusText = "单次 #$seqId 已抓帧 (${frame.captureWidth}x${frame.captureHeight} $kbText)，正在上传...",
                )

                val meta = TickMeta(
                    protocolVersion = PROTOCOL_VERSION,
                    deviceId = deviceId,
                    seqId = seqId,
                    timestampMs = capturedAtMs,
                    screen = ScreenInfo(
                        physW = frame.physWidth,
                        physH = frame.physHeight,
                        captureW = frame.captureWidth,
                        captureH = frame.captureHeight,
                        rotation = frame.rotationDegrees,
                    ),
                    batteryPct = readBatteryPct(appContext),
                    lastActionResult = LastActionResult(status = ActionExecutionStatus.NONE),
                )

                val callResult = apiClient.postTick(
                    baseUrl = serverUrl,
                    apiToken = apiToken,
                    meta = meta,
                    frameWebp = frame.webpBytes,
                )

                val completedAtMs = System.currentTimeMillis()
                val record = when (callResult) {
                    is TickCallResult.Success -> TickHistoryRecord(
                        seqId = seqId,
                        timestampMs = completedAtMs,
                        source = TickSource.SINGLE_SHOT,
                        captureWidth = frame.captureWidth,
                        captureHeight = frame.captureHeight,
                        frameBytesSize = frame.webpBytes.size,
                        httpCode = callResult.httpCode,
                        rttMs = callResult.rttMs,
                        stateLabel = callResult.response.stateLabel,
                        nextWaitMs = null,
                        succeeded = true,
                        summaryNote = "已跳过 ${callResult.response.actions.size} 步动作",
                    )
                    is TickCallResult.AuthError -> TickHistoryRecord(
                        seqId = seqId,
                        timestampMs = completedAtMs,
                        source = TickSource.SINGLE_SHOT,
                        captureWidth = frame.captureWidth,
                        captureHeight = frame.captureHeight,
                        frameBytesSize = frame.webpBytes.size,
                        httpCode = callResult.httpCode,
                        rttMs = callResult.rttMs,
                        stateLabel = "AUTH_ERROR",
                        nextWaitMs = null,
                        succeeded = false,
                        summaryNote = callResult.message,
                    )
                    is TickCallResult.RetryableError -> TickHistoryRecord(
                        seqId = seqId,
                        timestampMs = completedAtMs,
                        source = TickSource.SINGLE_SHOT,
                        captureWidth = frame.captureWidth,
                        captureHeight = frame.captureHeight,
                        frameBytesSize = frame.webpBytes.size,
                        httpCode = callResult.httpCode,
                        rttMs = callResult.rttMs,
                        stateLabel = "NET_ERROR",
                        nextWaitMs = null,
                        succeeded = false,
                        summaryNote = callResult.message,
                    )
                    is TickCallResult.ClientError -> TickHistoryRecord(
                        seqId = seqId,
                        timestampMs = completedAtMs,
                        source = TickSource.SINGLE_SHOT,
                        captureWidth = frame.captureWidth,
                        captureHeight = frame.captureHeight,
                        frameBytesSize = frame.webpBytes.size,
                        httpCode = callResult.httpCode,
                        rttMs = callResult.rttMs,
                        stateLabel = "CLIENT_ERROR",
                        nextWaitMs = null,
                        succeeded = false,
                        summaryNote = callResult.message,
                    )
                }

                TickTelemetryStore.recordTick(record)
                val hudTone = if (record.succeeded) HudTone.OK else HudTone.ERROR
                StatusHudOverlay.update(TickSummaryFormatter.formatHudReceipt(record), hudTone)
                CaptureForegroundService.updateStatusNotification(
                    TickSummaryFormatter.formatNotificationSummary(record),
                )

                val orientation = TickSummaryFormatter.orientationTag(
                    frame.captureWidth,
                    frame.captureHeight,
                )
                val finalUiText = if (record.succeeded) {
                    "单次采图成功 #$seqId：${frame.captureWidth}x${frame.captureHeight}($orientation) " +
                        "${TickSummaryFormatter.formatKbDecimal(frame.webpBytes.size)} | " +
                        "HTTP ${record.httpCode} | ${record.rttMs}ms | 状态 ${record.stateLabel}（未执行动作）"
                } else {
                    "单次采图上传失败 #$seqId：HTTP ${record.httpCode ?: "网络异常"} | " +
                        "${record.rttMs}ms | ${record.summaryNote}"
                }
                _state.value = SingleShotUiState(isRunning = false, statusText = finalUiText)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val err = "单次采图异常: ${t.javaClass.simpleName}: ${t.message}"
                StatusHudOverlay.update("单次采图异常", HudTone.ERROR)
                CaptureForegroundService.updateStatusNotification(err)
                _state.value = SingleShotUiState(isRunning = false, statusText = err)
            }
        }
        return true
    }

    private fun readBatteryPct(context: Context): Int {
        val manager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val raw = manager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
        return LoopSchedulingMath.normalizeBatteryPct(raw)
    }
}
