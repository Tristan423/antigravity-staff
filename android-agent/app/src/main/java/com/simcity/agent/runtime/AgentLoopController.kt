package com.simcity.agent.runtime

import android.content.Context
import android.os.BatteryManager
import android.os.SystemClock
import com.simcity.agent.capture.CaptureForegroundService
import com.simcity.agent.capture.FrameCapturer
import com.simcity.agent.config.AgentPrefs
import com.simcity.agent.gesture.AgentAccessibilityService
import com.simcity.agent.overlay.CaptureOverlayCoordinator
import com.simcity.agent.overlay.HudTone
import com.simcity.agent.overlay.OledShieldOverlay
import com.simcity.agent.overlay.StatusHudOverlay
import com.simcity.agent.protocol.ActionExecutionStatus
import com.simcity.agent.protocol.AgentAction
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Random
import kotlin.math.min

enum class AgentLoopState {
    IDLE,
    PERMISSION_CHECK,
    CAPTURING,
    UPLOADING,
    EXECUTING,
    SLEEPING,
    BACKOFF_RETRY,
}

data class AgentLoopSnapshot(
    val state: AgentLoopState = AgentLoopState.IDLE,
    val seqId: Long = 0L,
    val lastStateLabel: String = "-",
    val lastActionId: String? = null,
    val consecutiveFailures: Int = 0,
    val statusMessage: String = "未启动",
)

/**
 * Pure JVM helpers for Section 4.5 exponential backoff and Section 5.1 sleep scheduling.
 */
object LoopSchedulingMath {
    val BACKOFF_STEPS_MS: LongArray = longArrayOf(
        2_000L,
        4_000L,
        8_000L,
        16_000L,
        30_000L,
    )
    const val MAX_JITTER_MS = 1_000L

    /**
     * Computes exponential backoff delay: 2s -> 4s -> 8s -> 16s -> 30s (capped at 30s + jitter).
     */
    fun computeBackoffDelayMs(
        failureAttempt: Int,
        random: Random = Random(),
        maxJitterMs: Long = MAX_JITTER_MS,
    ): Long {
        val index = (failureAttempt - 1).coerceIn(0, BACKOFF_STEPS_MS.lastIndex)
        val base = BACKOFF_STEPS_MS[index]
        val jitter = if (maxJitterMs > 0L) {
            (random.nextDouble() * maxJitterMs).toLong().coerceIn(0L, maxJitterMs)
        } else {
            0L
        }
        return base + jitter
    }

    /**
     * Computes the SLEEPING duration per SPEC Section 5.1:
     * max(next_tick_delay_ms, max SLEEP action duration_ms).
     */
    fun computeSleepDelayMs(
        nextTickDelayMs: Int,
        actions: List<AgentAction>,
    ): Long {
        val baseDelay = nextTickDelayMs.toLong().coerceAtLeast(0L)
        val sleepActionMax = actions
            .filterIsInstance<AgentAction.Sleep>()
            .maxOfOrNull { it.durationMs.toLong() }
            ?: 0L
        return maxOf(baseDelay, sleepActionMax)
    }

    /**
     * Clamps Android battery capacity reading into Protocol v1 valid range [0, 100].
     */
    fun normalizeBatteryPct(rawPct: Int): Int {
        if (rawPct < 0) return 100
        return min(rawPct, 100)
    }
}

/**
 * Core end-to-end agent scheduling state machine (SPEC Section 5.1).
 *
 * State flow:
 * IDLE -> PERMISSION_CHECK -> CAPTURING -> UPLOADING -> EXECUTING -> SLEEPING -> PERMISSION_CHECK
 *                           (or UPLOADING -> BACKOFF_RETRY -> PERMISSION_CHECK on network/5xx)
 *                           (or UPLOADING -> IDLE immediately on HTTP 401/403)
 */
object AgentLoopController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val apiClient = ApiClient()
    private val random = Random()

    private val _snapshot = MutableStateFlow(AgentLoopSnapshot())
    val snapshotFlow: StateFlow<AgentLoopSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var loopJob: Job? = null

    val isRunning: Boolean
        get() = loopJob?.isActive == true

    fun start(context: Context): Boolean {
        if (isRunning) return false
        if (SingleShotCaptureRunner.isRunning) {
            updateSnapshot(
                state = AgentLoopState.IDLE,
                message = "启动失败：单次采图任务正在进行，请稍候完成后再启动循环",
            )
            return false
        }

        val appContext = context.applicationContext
        val prefs = AgentPrefs(appContext)
        val serverUrl = prefs.serverUrl
        val apiToken = prefs.apiToken
        val deviceId = prefs.deviceId

        if (ApiClient.buildEndpointUrl(serverUrl, "/v1/agent/tick") == null) {
            updateSnapshot(
                state = AgentLoopState.IDLE,
                message = "启动失败：请填写以 http:// 或 https:// 开头的后端 URL",
            )
            return false
        }
        if (apiToken.isBlank()) {
            updateSnapshot(
                state = AgentLoopState.IDLE,
                message = "启动失败：请填写 Bearer API Token",
            )
            return false
        }

        // Safely stop polling if MediaProjection is revoked by the system (SPEC Section 3.2).
        CaptureForegroundService.onProjectionStoppedListener = {
            stop("录屏权限被系统回收，已安全停止循环")
        }

        loopJob = scope.launch {
            runLoop(
                appContext = appContext,
                serverUrl = serverUrl,
                apiToken = apiToken,
                deviceId = deviceId,
            )
        }
        return true
    }

    fun stop(reason: String = "用户手动停止") {
        val job = loopJob
        loopJob = null
        job?.cancel()
        CaptureForegroundService.onProjectionStoppedListener = null
        scope.launch {
            OledShieldOverlay.hide()
            if (StatusHudOverlay.isShowing) {
                StatusHudOverlay.update("待命 | 已停止", HudTone.IDLE)
            }
        }
        val prev = _snapshot.value
        _snapshot.value = prev.copy(
            state = AgentLoopState.IDLE,
            statusMessage = reason,
        )
        CaptureForegroundService.updateStatusNotification("空闲：$reason")
    }

    private suspend fun CoroutineScope.runLoop(
        appContext: Context,
        serverUrl: String,
        apiToken: String,
        deviceId: String,
    ) {
        val prefs = AgentPrefs(appContext)
        var seqId = _snapshot.value.seqId
        var consecutiveFailures = 0
        var captureOptions = CaptureOptions()
        var lastActionResult = LastActionResult(status = ActionExecutionStatus.NONE)
        var lastStateLabel = "-"
        var lastActionId: String? = null

        try {
            while (isActive) {
                // 1. PERMISSION_CHECK
                updateSnapshot(
                    state = AgentLoopState.PERMISSION_CHECK,
                    seqId = seqId,
                    lastStateLabel = lastStateLabel,
                    lastActionId = lastActionId,
                    consecutiveFailures = consecutiveFailures,
                    message = "校验无障碍与录屏权限...",
                )
                val accessibility = AgentAccessibilityService.instance
                if (accessibility == null || !CaptureForegroundService.isActive) {
                    val missing = buildList {
                        if (accessibility == null) add("无障碍服务")
                        if (!CaptureForegroundService.isActive) add("录屏服务")
                    }.joinToString("、")
                    val msg = "权限缺失（$missing），已回退 IDLE"
                    updateSnapshot(
                        state = AgentLoopState.IDLE,
                        seqId = seqId,
                        lastStateLabel = lastStateLabel,
                        lastActionId = lastActionId,
                        consecutiveFailures = consecutiveFailures,
                        message = msg,
                    )
                    StatusHudOverlay.update("权限缺失($missing)", HudTone.ERROR)
                    CaptureForegroundService.updateStatusNotification(msg)
                    return
                }

                // Sync optional OLED burn-in shield (never requests overlay permission when disabled).
                if (prefs.oledShieldEnabled && OledShieldOverlay.canDrawOverlay(appContext)) {
                    if (!OledShieldOverlay.isShowing) {
                        OledShieldOverlay.show(appContext)
                    }
                } else if (OledShieldOverlay.isShowing) {
                    OledShieldOverlay.hide()
                }

                // Sync optional lightweight floating StatusHudOverlay (independent toggle).
                if (prefs.statusHudEnabled && StatusHudOverlay.canDrawOverlay(appContext)) {
                    if (!StatusHudOverlay.isShowing) {
                        StatusHudOverlay.show(appContext, "循环运行中...", HudTone.ACTIVE)
                    }
                } else if (StatusHudOverlay.isShowing) {
                    StatusHudOverlay.hide()
                }

                // 2. CAPTURING (unified overlay avoidance -> delay(60ms) -> captureWebP on Dispatchers.IO -> restore)
                seqId = prefs.allocateNextSeqId()
                updateSnapshot(
                    state = AgentLoopState.CAPTURING,
                    seqId = seqId,
                    lastStateLabel = lastStateLabel,
                    lastActionId = lastActionId,
                    consecutiveFailures = consecutiveFailures,
                    message = "按需抓取单帧 WebP (seq=$seqId)...",
                )
                StatusHudOverlay.update("抓帧中 #$seqId...", HudTone.ACTIVE)

                val frame = CaptureOverlayCoordinator.withCaptureAvoidance {
                    CaptureForegroundService.captureWebP(captureOptions)
                }
                val capturedAtMs = System.currentTimeMillis()
                if (frame != null) {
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
                            source = TickSource.REMOTE_LOOP,
                        ),
                    )
                }

                val display = FrameCapturer.readDisplaySnapshot(appContext)
                val screenInfo = if (frame != null) {
                    ScreenInfo(
                        physW = frame.physWidth,
                        physH = frame.physHeight,
                        captureW = frame.captureWidth,
                        captureH = frame.captureHeight,
                        rotation = frame.rotationDegrees,
                    )
                } else {
                    val fallbackW = CaptureForegroundService.stateFlow.value.captureWidth
                        .coerceAtLeast(1)
                    val fallbackH = CaptureForegroundService.stateFlow.value.captureHeight
                        .coerceAtLeast(1)
                    ScreenInfo(
                        physW = display.physWidth,
                        physH = display.physHeight,
                        captureW = fallbackW,
                        captureH = fallbackH,
                        rotation = display.rotationDegrees,
                    )
                }

                val meta = TickMeta(
                    protocolVersion = PROTOCOL_VERSION,
                    deviceId = deviceId,
                    seqId = seqId,
                    timestampMs = capturedAtMs,
                    screen = screenInfo,
                    batteryPct = readBatteryPct(appContext),
                    lastActionResult = lastActionResult,
                )

                // 3. UPLOADING (runs on Dispatchers.IO inside ApiClient)
                val frameBytesSize = frame?.webpBytes?.size ?: 0
                val frameWidth = frame?.captureWidth ?: 0
                val frameHeight = frame?.captureHeight ?: 0
                updateSnapshot(
                    state = AgentLoopState.UPLOADING,
                    seqId = seqId,
                    lastStateLabel = lastStateLabel,
                    lastActionId = lastActionId,
                    consecutiveFailures = consecutiveFailures,
                    message = "上传 tick #$seqId (${TickSummaryFormatter.formatKbRounded(frameBytesSize)})...",
                )
                StatusHudOverlay.update("上传中 #$seqId...", HudTone.ACTIVE)

                val callResult = apiClient.postTick(
                    baseUrl = serverUrl,
                    apiToken = apiToken,
                    meta = meta,
                    frameWebp = frame?.webpBytes,
                )

                val tickFinishedMs = System.currentTimeMillis()
                val tickResponse = when (callResult) {
                    is TickCallResult.Success -> {
                        consecutiveFailures = 0
                        callResult.response
                    }
                    is TickCallResult.AuthError -> {
                        val record = TickHistoryRecord(
                            seqId = seqId,
                            timestampMs = tickFinishedMs,
                            source = TickSource.REMOTE_LOOP,
                            captureWidth = frameWidth,
                            captureHeight = frameHeight,
                            frameBytesSize = frameBytesSize,
                            httpCode = callResult.httpCode,
                            rttMs = callResult.rttMs,
                            stateLabel = "AUTH_ERROR",
                            nextWaitMs = null,
                            succeeded = false,
                            summaryNote = callResult.message,
                        )
                        TickTelemetryStore.recordTick(record)
                        val msg = "鉴权失败 HTTP ${callResult.httpCode}，已立即停止循环"
                        updateSnapshot(
                            state = AgentLoopState.IDLE,
                            seqId = seqId,
                            lastStateLabel = lastStateLabel,
                            lastActionId = lastActionId,
                            consecutiveFailures = consecutiveFailures,
                            message = msg,
                        )
                        StatusHudOverlay.update(TickSummaryFormatter.formatHudReceipt(record), HudTone.ERROR)
                        CaptureForegroundService.updateStatusNotification(
                            TickSummaryFormatter.formatNotificationSummary(record),
                        )
                        return
                    }
                    is TickCallResult.RetryableError -> {
                        consecutiveFailures += 1
                        val backoffMs = LoopSchedulingMath.computeBackoffDelayMs(
                            failureAttempt = consecutiveFailures,
                            random = random,
                        )
                        val record = TickHistoryRecord(
                            seqId = seqId,
                            timestampMs = tickFinishedMs,
                            source = TickSource.REMOTE_LOOP,
                            captureWidth = frameWidth,
                            captureHeight = frameHeight,
                            frameBytesSize = frameBytesSize,
                            httpCode = callResult.httpCode,
                            rttMs = callResult.rttMs,
                            stateLabel = "RETRY",
                            nextWaitMs = backoffMs,
                            succeeded = false,
                            summaryNote = callResult.message,
                        )
                        TickTelemetryStore.recordTick(record)
                        val msg = "网络/服务端异常 (${callResult.message})，${backoffMs}ms 后重试 (#$consecutiveFailures)"
                        updateSnapshot(
                            state = AgentLoopState.BACKOFF_RETRY,
                            seqId = seqId,
                            lastStateLabel = lastStateLabel,
                            lastActionId = lastActionId,
                            consecutiveFailures = consecutiveFailures,
                            message = msg,
                        )
                        StatusHudOverlay.update(TickSummaryFormatter.formatHudReceipt(record), HudTone.WARN)
                        CaptureForegroundService.updateStatusNotification(
                            TickSummaryFormatter.formatNotificationSummary(record),
                        )
                        delay(backoffMs)
                        continue
                    }
                    is TickCallResult.ClientError -> {
                        consecutiveFailures += 1
                        val backoffMs = LoopSchedulingMath.computeBackoffDelayMs(
                            failureAttempt = consecutiveFailures,
                            random = random,
                        )
                        val record = TickHistoryRecord(
                            seqId = seqId,
                            timestampMs = tickFinishedMs,
                            source = TickSource.REMOTE_LOOP,
                            captureWidth = frameWidth,
                            captureHeight = frameHeight,
                            frameBytesSize = frameBytesSize,
                            httpCode = callResult.httpCode,
                            rttMs = callResult.rttMs,
                            stateLabel = "CLIENT_ERR",
                            nextWaitMs = backoffMs,
                            succeeded = false,
                            summaryNote = callResult.message,
                        )
                        TickTelemetryStore.recordTick(record)
                        val msg = "请求响应异常 (${callResult.message})，${backoffMs}ms 后重试"
                        updateSnapshot(
                            state = AgentLoopState.BACKOFF_RETRY,
                            seqId = seqId,
                            lastStateLabel = lastStateLabel,
                            lastActionId = lastActionId,
                            consecutiveFailures = consecutiveFailures,
                            message = msg,
                        )
                        StatusHudOverlay.update(TickSummaryFormatter.formatHudReceipt(record), HudTone.WARN)
                        CaptureForegroundService.updateStatusNotification(
                            TickSummaryFormatter.formatNotificationSummary(record),
                        )
                        delay(backoffMs)
                        continue
                    }
                }

                val successCall = callResult as TickCallResult.Success
                captureOptions = tickResponse.captureOptions
                lastStateLabel = tickResponse.stateLabel
                lastActionId = tickResponse.actionId
                val sleepMs = LoopSchedulingMath.computeSleepDelayMs(
                    nextTickDelayMs = tickResponse.nextTickDelayMs,
                    actions = tickResponse.actions,
                )

                val successRecord = TickHistoryRecord(
                    seqId = seqId,
                    timestampMs = tickFinishedMs,
                    source = TickSource.REMOTE_LOOP,
                    captureWidth = frameWidth,
                    captureHeight = frameHeight,
                    frameBytesSize = frameBytesSize,
                    httpCode = successCall.httpCode,
                    rttMs = successCall.rttMs,
                    stateLabel = lastStateLabel,
                    nextWaitMs = sleepMs,
                    succeeded = true,
                )
                TickTelemetryStore.recordTick(successRecord)
                StatusHudOverlay.update(TickSummaryFormatter.formatHudReceipt(successRecord), HudTone.OK)
                CaptureForegroundService.updateStatusNotification(
                    TickSummaryFormatter.formatNotificationSummary(successRecord),
                )

                // 4. EXECUTING
                updateSnapshot(
                    state = AgentLoopState.EXECUTING,
                    seqId = seqId,
                    lastStateLabel = lastStateLabel,
                    lastActionId = lastActionId,
                    consecutiveFailures = 0,
                    message = "执行 ${tickResponse.stateLabel} (${tickResponse.actions.size} 步)...",
                )

                val execStartedMs = SystemClock.elapsedRealtime()
                var executedCount = 0
                var batchStatus = ActionExecutionStatus.OK
                var batchError: String? = null

                for (action in tickResponse.actions) {
                    val activeAccessibility = AgentAccessibilityService.instance
                    if (activeAccessibility == null) {
                        batchStatus = ActionExecutionStatus.PERMISSION_LOST
                        batchError = "ACCESSIBILITY_LOST"
                        break
                    }
                    if (action is AgentAction.Sleep) {
                        executedCount += 1
                        continue
                    }
                    val stepResult = activeAccessibility.executeAction(action)
                    if (stepResult.status == ActionExecutionStatus.OK) {
                        executedCount += 1
                    } else {
                        batchStatus = stepResult.status
                        batchError = stepResult.errorCode
                        // SPEC Section 5.1: abort remaining batch immediately on CANCELLED or PERMISSION_LOST.
                        break
                    }
                }

                val execElapsedMs = (SystemClock.elapsedRealtime() - execStartedMs).coerceAtLeast(0L)
                lastActionResult = LastActionResult(
                    actionId = tickResponse.actionId,
                    status = batchStatus,
                    executedCount = executedCount,
                    elapsedMs = execElapsedMs,
                    errorCode = batchError,
                )

                if (batchStatus == ActionExecutionStatus.PERMISSION_LOST) {
                    val msg = "执行期间无障碍服务断开，已回退 IDLE"
                    updateSnapshot(
                        state = AgentLoopState.IDLE,
                        seqId = seqId,
                        lastStateLabel = lastStateLabel,
                        lastActionId = lastActionId,
                        consecutiveFailures = 0,
                        message = msg,
                    )
                    StatusHudOverlay.update("无障碍断开，已停机", HudTone.ERROR)
                    CaptureForegroundService.updateStatusNotification(msg)
                    return
                }

                // 5. SLEEPING
                val sleepMsg = "休眠 ${sleepMs}ms（状态: $lastStateLabel, 回执: $batchStatus $executedCount/${tickResponse.actions.size}）"
                updateSnapshot(
                    state = AgentLoopState.SLEEPING,
                    seqId = seqId,
                    lastStateLabel = lastStateLabel,
                    lastActionId = lastActionId,
                    consecutiveFailures = 0,
                    message = sleepMsg,
                )
                val hasExplicitSleep = tickResponse.actions.any { it is AgentAction.Sleep }
                if (hasExplicitSleep) {
                    StatusHudOverlay.update(
                        "休眠 ${TickSummaryFormatter.formatShortWait(sleepMs)} | #$seqId",
                        HudTone.SLEEP,
                    )
                } else {
                    StatusHudOverlay.update(
                        TickSummaryFormatter.formatHudReceipt(successRecord),
                        HudTone.OK,
                    )
                }
                CaptureForegroundService.updateStatusNotification(
                    TickSummaryFormatter.formatNotificationSummary(successRecord),
                )
                delay(sleepMs)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val msg = "调度循环异常停止: ${t.javaClass.simpleName}: ${t.message}"
            updateSnapshot(
                state = AgentLoopState.IDLE,
                seqId = seqId,
                lastStateLabel = lastStateLabel,
                lastActionId = lastActionId,
                consecutiveFailures = consecutiveFailures,
                message = msg,
            )
            StatusHudOverlay.update("循环异常停机", HudTone.ERROR)
            CaptureForegroundService.updateStatusNotification(msg)
        } finally {
            OledShieldOverlay.hide()
            if (loopJob?.isActive != true) {
                CaptureForegroundService.onProjectionStoppedListener = null
            }
        }
    }

    private fun readBatteryPct(context: Context): Int {
        val manager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val raw = manager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
        return LoopSchedulingMath.normalizeBatteryPct(raw)
    }

    private fun updateSnapshot(
        state: AgentLoopState,
        seqId: Long = _snapshot.value.seqId,
        lastStateLabel: String = _snapshot.value.lastStateLabel,
        lastActionId: String? = _snapshot.value.lastActionId,
        consecutiveFailures: Int = _snapshot.value.consecutiveFailures,
        message: String,
    ) {
        _snapshot.value = AgentLoopSnapshot(
            state = state,
            seqId = seqId,
            lastStateLabel = lastStateLabel,
            lastActionId = lastActionId,
            consecutiveFailures = consecutiveFailures,
            statusMessage = message,
        )
    }
}
