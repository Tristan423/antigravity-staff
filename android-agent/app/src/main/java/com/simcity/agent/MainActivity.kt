package com.simcity.agent

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.simcity.agent.capture.CaptureForegroundService
import com.simcity.agent.capture.FrameCapturer
import com.simcity.agent.config.AgentPrefs
import com.simcity.agent.gesture.AgentAccessibilityService
import com.simcity.agent.overlay.CaptureOverlayCoordinator
import com.simcity.agent.overlay.HudTone
import com.simcity.agent.overlay.OledShieldOverlay
import com.simcity.agent.overlay.StatusHudOverlay
import com.simcity.agent.protocol.AgentAction
import com.simcity.agent.protocol.CaptureOptions
import com.simcity.agent.runtime.AgentLoopController
import com.simcity.agent.runtime.AgentLoopSnapshot
import com.simcity.agent.runtime.AgentLoopState
import com.simcity.agent.runtime.ApiClient
import com.simcity.agent.runtime.ConnectionCheckReport
import com.simcity.agent.runtime.ConnectionFormatting
import com.simcity.agent.runtime.ConnectionIndicatorState
import com.simcity.agent.runtime.LatestFramePreview
import com.simcity.agent.runtime.SingleShotCaptureRunner
import com.simcity.agent.runtime.SingleShotUiState
import com.simcity.agent.runtime.TickHistoryRecord
import com.simcity.agent.runtime.TickSummaryFormatter
import com.simcity.agent.runtime.TickTelemetryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SelfTestUiState(
    val isRunning: Boolean = false,
    val statusText: String = "",
)

data class ConnectionTestUiState(
    val isChecking: Boolean = false,
    val report: ConnectionCheckReport? = null,
)

/**
 * Application-scoped holder for one-click connection check so in-flight /health + /v1/status
 * diagnostics survive configuration changes and always execute strictly on Dispatchers.IO.
 */
object ConnectionCheckManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val apiClient = ApiClient()

    private val _state = MutableStateFlow(ConnectionTestUiState())
    val stateFlow: StateFlow<ConnectionTestUiState> = _state.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    fun triggerCheck(baseUrl: String, apiToken: String): Boolean {
        if (activeJob?.isActive == true) return false
        _state.value = _state.value.copy(isChecking = true)
        activeJob = scope.launch {
            val report = apiClient.runConnectionCheck(
                baseUrl = baseUrl,
                apiToken = apiToken,
            )
            _state.value = ConnectionTestUiState(
                isChecking = false,
                report = report,
            )
        }
        return true
    }

    fun clearReportIfStale() {
        val current = _state.value
        if (!current.isChecking && current.report != null) {
            _state.value = ConnectionTestUiState(isChecking = false, report = null)
        }
    }
}

/**
 * Application-scoped runner for the offline 5-second delayed drag & capture self-test (SPEC Section 3.5).
 * Survives MainActivity backgrounding when the user switches into SimCity BuildIt.
 */
object LocalSelfTestRunner {
    private const val COUNTDOWN_SECONDS = 5
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow(SelfTestUiState())
    val stateFlow: StateFlow<SelfTestUiState> = _state.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    fun triggerDelayedTest(context: Context): Boolean {
        if (activeJob?.isActive == true) return false
        val appContext = context.applicationContext
        val prefs = AgentPrefs(appContext)

        activeJob = scope.launch {
            _state.value = SelfTestUiState(
                isRunning = true,
                statusText = "5 秒后执行本地拖拽与截屏测试，请立即切入游戏界面...",
            )

            try {
                for (sec in COUNTDOWN_SECONDS downTo 1) {
                    val msg = "本地自测倒计时 ${sec}s（请保持游戏在前台）..."
                    _state.value = SelfTestUiState(isRunning = true, statusText = msg)
                    CaptureForegroundService.updateStatusNotification(msg)
                    delay(1000L)
                }

                val accessibility = AgentAccessibilityService.instance
                if (accessibility == null) {
                    val failSummary = formatTimestamped("失败：无障碍服务未连接，请先开启无障碍权限。")
                    prefs.lastSelfTestSummary = failSummary
                    _state.value = SelfTestUiState(isRunning = false, statusText = failSummary)
                    return@launch
                }

                val bounds = accessibility.currentScreenBounds()
                CaptureForegroundService.updateStatusNotification("正在执行本地测试截屏与拖拽...")

                // 1. Capture a single on-demand WebP frame on Dispatchers.IO with unified overlay avoidance.
                val captureSummary = if (CaptureForegroundService.isActive) {
                    val frame = CaptureOverlayCoordinator.withCaptureAvoidance {
                        CaptureForegroundService.captureWebP(CaptureOptions())
                    }
                    if (frame != null) {
                        val savedFile = FrameCapturer.saveFrameToDisk(
                            context = appContext,
                            frame = frame,
                            filePrefix = "selftest",
                        )
                        val kb = String.format(Locale.US, "%.1f", frame.webpBytes.size / 1024.0)
                        "截屏成功: ${frame.captureWidth}x${frame.captureHeight} WebP (${kb} KB)\n文件: ${savedFile.absolutePath}"
                    } else {
                        "截屏未获取到帧（屏幕可能静止或投影已回收）"
                    }
                } else {
                    "未启动录屏服务（跳过截屏，仅验证无障碍手势）"
                }

                // 2. Execute 3-stage Bezier drag from lower-center [0.50, 0.78] to upper-center [0.50, 0.32].
                val testDrag = AgentAction.BezierDrag(
                    start = listOf(0.50f, 0.78f),
                    end = listOf(0.50f, 0.32f),
                    pickupHoldMs = 70,
                    durationMs = 480,
                    hoverHoldMs = 110,
                    curvature = 0.12f,
                )
                val gestureResult = accessibility.executeBezierDrag(testDrag)

                val summary = formatTimestamped(
                    buildString {
                        appendLine("拖拽结果: ${gestureResult.status} (${gestureResult.elapsedMs}ms)")
                        if (gestureResult.errorCode != null) {
                            appendLine("错误码: ${gestureResult.errorCode}")
                        }
                        appendLine("物理屏幕: ${bounds.width}x${bounds.height}")
                        append(captureSummary)
                    },
                )

                appendSelfTestLog(appContext, summary)
                prefs.lastSelfTestSummary = summary
                _state.value = SelfTestUiState(isRunning = false, statusText = summary)
                CaptureForegroundService.updateStatusNotification(
                    "本地自测完成: ${gestureResult.status}",
                )
            } catch (t: Throwable) {
                val err = formatTimestamped("本地自测异常: ${t.javaClass.simpleName}: ${t.message}")
                prefs.lastSelfTestSummary = err
                _state.value = SelfTestUiState(isRunning = false, statusText = err)
            }
        }
        return true
    }

    private suspend fun appendSelfTestLog(context: Context, entry: String) =
        withContext(Dispatchers.IO) {
            runCatching {
                val dir = context.getExternalFilesDir("captures")
                    ?: File(context.filesDir, "captures")
                if (!dir.exists()) {
                    dir.mkdirs()
                }
                val logFile = File(dir, "selftest.log")
                logFile.appendText("$entry\n---\n")
            }
        }

    private fun formatTimestamped(body: String): String {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        return "[$ts]\n$body"
    }
}

/**
 * Configuration, connection health diagnostics, overlay controls, observability preview/history,
 * 5-second single-shot sample capture, and local drag self-test Activity.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var prefs: AgentPrefs
    private lateinit var defaultTextColors: ColorStateList
    private var uiScope: CoroutineScope? = null
    private var thumbnailDecodeJob: Job? = null
    private var lastDecodedFrameStamp: Long = -1L

    // Connection status card views
    private lateinit var connectionDotView: View
    private lateinit var connectionStatusTitleText: TextView
    private lateinit var connectionHostText: TextView
    private lateinit var connectionTokenText: TextView
    private lateinit var connectionDetailText: TextView
    private lateinit var testConnectionButton: Button
    private lateinit var openConsoleButton: Button

    // Permission & overlay views
    private lateinit var accessibilityStatusText: TextView
    private lateinit var captureStatusText: TextView
    private lateinit var notificationStatusText: TextView
    private lateinit var overlayStatusText: TextView
    private lateinit var oledShieldCheckBox: CheckBox
    private lateinit var statusHudCheckBox: CheckBox
    private lateinit var openOverlaySettingsButton: Button

    // Remote brain config & controls
    private lateinit var serverUrlInput: EditText
    private lateinit var apiTokenInput: EditText
    private lateinit var toggleCaptureButton: Button
    private lateinit var requestNotificationButton: Button
    private lateinit var toggleRemoteLoopButton: Button
    private lateinit var singleShotCaptureButton: Button
    private lateinit var singleShotStatusText: TextView
    private lateinit var loopStateText: TextView

    // Observability: latest frame preview & last 20 tick history
    private lateinit var latestFrameCaptionText: TextView
    private lateinit var latestFrameImageView: ImageView
    private lateinit var tickHistoryText: TextView

    // Local offline drag self-test
    private lateinit var localDragTestButton: Button
    private lateinit var selfTestLogText: TextView

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        refreshPermissionTexts()
        val msg = if (granted) "已授予通知权限" else "未授予通知权限，前台通知可能不显示"
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            CaptureForegroundService.start(
                context = this,
                resultCode = result.resultCode,
                resultData = data,
            )
            Toast.makeText(this, "正在启动录屏前台服务...", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "已取消录屏授权", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = AgentPrefs(this)
        setContentView(buildLayout())
        serverUrlInput.setText(prefs.serverUrl)
        apiTokenInput.setText(prefs.apiToken)
        syncOverlayCheckboxesWithPermission()
        attachInputWatchers()
        renderConnectionCard(ConnectionCheckManager.stateFlow.value)
        refreshPermissionTexts()
        renderLoopSnapshot(AgentLoopController.snapshotFlow.value)
        renderSingleShotState(SingleShotCaptureRunner.stateFlow.value)
        renderTickHistory(TickTelemetryStore.historyFlow.value)
        renderSelfTestState(LocalSelfTestRunner.stateFlow.value)
    }

    override fun onStart() {
        super.onStart()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        uiScope = scope

        scope.launch {
            ConnectionCheckManager.stateFlow.collect { state ->
                renderConnectionCard(state)
            }
        }
        scope.launch {
            AgentAccessibilityService.isConnectedFlow.collect {
                refreshPermissionTexts()
            }
        }
        scope.launch {
            CaptureForegroundService.stateFlow.collect {
                refreshPermissionTexts()
            }
        }
        scope.launch {
            OledShieldOverlay.isShowingFlow.collect {
                refreshPermissionTexts()
            }
        }
        scope.launch {
            StatusHudOverlay.isShowingFlow.collect {
                refreshPermissionTexts()
            }
        }
        scope.launch {
            AgentLoopController.snapshotFlow.collect { snapshot ->
                renderLoopSnapshot(snapshot)
            }
        }
        scope.launch {
            SingleShotCaptureRunner.stateFlow.collect { state ->
                renderSingleShotState(state)
            }
        }
        scope.launch {
            TickTelemetryStore.historyFlow.collect { records ->
                renderTickHistory(records)
            }
        }
        scope.launch {
            TickTelemetryStore.latestFrameFlow.collect { preview ->
                renderLatestFramePreview(preview)
            }
        }
        scope.launch {
            LocalSelfTestRunner.stateFlow.collect { state ->
                renderSelfTestState(state)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        syncOverlayCheckboxesWithPermission()
        renderConnectionCard(ConnectionCheckManager.stateFlow.value)
        refreshPermissionTexts()
        renderLoopSnapshot(AgentLoopController.snapshotFlow.value)
    }

    override fun onStop() {
        thumbnailDecodeJob?.cancel()
        thumbnailDecodeJob = null
        uiScope?.cancel()
        uiScope = null
        super.onStop()
    }

    private fun buildLayout(): ScrollView {
        val pad = dp(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        // Top Card: Current Connection Status & One-Click Diagnostics
        root.addView(buildConnectionStatusCard())

        // Section 1: Permissions & Optional Overlays
        root.addView(sectionTitle("1. 权限状态与浮层开关"))

        accessibilityStatusText = statusLabel()
        root.addView(accessibilityStatusText)
        root.addView(
            actionButton(getString(R.string.btn_open_accessibility)) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            },
        )

        notificationStatusText = statusLabel()
        root.addView(notificationStatusText)
        requestNotificationButton = actionButton(getString(R.string.btn_request_notification)) {
            requestNotificationPermissionIfNeeded()
        }
        root.addView(requestNotificationButton)

        captureStatusText = statusLabel()
        root.addView(captureStatusText)
        toggleCaptureButton = actionButton(getString(R.string.btn_start_capture)) {
            if (CaptureForegroundService.isActive) {
                AgentLoopController.stop("录屏服务手动停止")
                CaptureForegroundService.stop(this)
            } else {
                requestScreenCapture()
            }
        }
        root.addView(toggleCaptureButton)

        overlayStatusText = statusLabel()
        root.addView(overlayStatusText)
        oledShieldCheckBox = CheckBox(this).apply {
            text = getString(R.string.label_oled_shield_toggle)
            setOnCheckedChangeListener { buttonView, checked ->
                if (!checked) {
                    prefs.oledShieldEnabled = false
                    uiScope?.launch { OledShieldOverlay.hide() }
                    refreshPermissionTexts()
                    return@setOnCheckedChangeListener
                }
                if (!OledShieldOverlay.canDrawOverlay(this@MainActivity)) {
                    buttonView.isChecked = false
                    prefs.oledShieldEnabled = false
                    Toast.makeText(
                        this@MainActivity,
                        "开启 OLED 浮层需先授予悬浮窗权限（关闭本开关则无需该权限）",
                        Toast.LENGTH_LONG,
                    ).show()
                    refreshPermissionTexts()
                    return@setOnCheckedChangeListener
                }
                prefs.oledShieldEnabled = true
                refreshPermissionTexts()
            }
        }
        root.addView(oledShieldCheckBox)

        statusHudCheckBox = CheckBox(this).apply {
            text = getString(R.string.label_status_hud_toggle)
            setOnCheckedChangeListener { buttonView, checked ->
                if (!checked) {
                    prefs.statusHudEnabled = false
                    uiScope?.launch { StatusHudOverlay.hide() }
                    refreshPermissionTexts()
                    return@setOnCheckedChangeListener
                }
                if (!StatusHudOverlay.canDrawOverlay(this@MainActivity)) {
                    buttonView.isChecked = false
                    prefs.statusHudEnabled = false
                    Toast.makeText(
                        this@MainActivity,
                        "开启悬浮状态胶囊需先授予悬浮窗权限（关闭或无权限不阻塞主流程）",
                        Toast.LENGTH_LONG,
                    ).show()
                    refreshPermissionTexts()
                    return@setOnCheckedChangeListener
                }
                prefs.statusHudEnabled = true
                uiScope?.launch {
                    StatusHudOverlay.show(this@MainActivity, "状态胶囊已开启 | 待命", HudTone.IDLE)
                    refreshPermissionTexts()
                }
            }
        }
        root.addView(statusHudCheckBox)

        openOverlaySettingsButton = actionButton(getString(R.string.btn_open_overlay_settings)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName"),
            )
            startActivity(intent)
        }
        root.addView(openOverlaySettingsButton)

        // Section 2: Remote Brain Config, Loop & 5s Single-Shot Capture
        root.addView(sectionTitle("2. 远端大脑配置与采图/循环控制"))

        serverUrlInput = EditText(this).apply {
            hint = getString(R.string.hint_server_url)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }
        root.addView(serverUrlInput)

        apiTokenInput = EditText(this).apply {
            hint = getString(R.string.hint_api_token)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
        }
        root.addView(apiTokenInput)

        root.addView(
            actionButton(getString(R.string.btn_save_config)) {
                saveInputsToPrefs()
                renderConnectionCard(ConnectionCheckManager.stateFlow.value)
                Toast.makeText(
                    this,
                    "配置已保存（Device ID: ${prefs.deviceId}）",
                    Toast.LENGTH_SHORT,
                ).show()
            },
        )

        singleShotCaptureButton = actionButton(getString(R.string.btn_single_shot_capture)) {
            saveInputsToPrefs()
            renderConnectionCard(ConnectionCheckManager.stateFlow.value)
            val started = SingleShotCaptureRunner.triggerFiveSecondCapture(this)
            if (started) {
                Toast.makeText(this, "5 秒后执行单次采图上传，请立即切入游戏！", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(
                    this,
                    SingleShotCaptureRunner.stateFlow.value.statusText.ifBlank { "单次采图任务正在进行" },
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
        root.addView(singleShotCaptureButton)

        singleShotStatusText = TextView(this).apply {
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(4), dp(8), dp(6))
        }
        root.addView(singleShotStatusText)

        toggleRemoteLoopButton = actionButton(getString(R.string.btn_start_remote_loop)) {
            if (AgentLoopController.isRunning) {
                AgentLoopController.stop("用户手动停止")
                Toast.makeText(this, "已停止远端自动化循环", Toast.LENGTH_SHORT).show()
            } else {
                saveInputsToPrefs()
                renderConnectionCard(ConnectionCheckManager.stateFlow.value)
                if (!AgentAccessibilityService.isConnected || !CaptureForegroundService.isActive) {
                    Toast.makeText(
                        this,
                        "请先开启无障碍服务并授权录屏服务",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@actionButton
                }
                val started = AgentLoopController.start(this)
                if (started) {
                    Toast.makeText(this, "远端循环已启动，请切入游戏", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(
                        this,
                        AgentLoopController.snapshotFlow.value.statusMessage,
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
        root.addView(toggleRemoteLoopButton)

        loopStateText = TextView(this).apply {
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(6), dp(8), dp(8))
        }
        root.addView(loopStateText)

        // Section 3: Latest Frame Thumbnail Preview & Last 20 Tick History
        root.addView(sectionTitle("3. 最新帧缩略图与最近 20 条回执历史"))

        latestFrameCaptionText = TextView(this).apply {
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(4), dp(4), dp(4), dp(6))
            text = "最新帧预览：暂无抓帧记录"
        }
        root.addView(latestFrameCaptionText)

        latestFrameImageView = ImageView(this).apply {
            adjustViewBounds = true
            maxHeight = dp(220)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(0xFF111827.toInt())
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(8)
            }
        }
        root.addView(latestFrameImageView)

        tickHistoryText = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(0x12000000)
                setStroke(dp(1).coerceAtLeast(1), 0x22000000)
            }
        }
        root.addView(tickHistoryText)

        // Section 4: Offline Local Drag Self-Test
        root.addView(sectionTitle("4. 独立手势与截屏自测（无需后端）"))

        localDragTestButton = actionButton(getString(R.string.btn_local_drag_test)) {
            if (!AgentAccessibilityService.isConnected) {
                Toast.makeText(
                    this,
                    "请先开启「${getString(R.string.accessibility_service_label)}」无障碍服务",
                    Toast.LENGTH_LONG,
                ).show()
                return@actionButton
            }
            if (!CaptureForegroundService.isActive) {
                Toast.makeText(
                    this,
                    "提示：录屏未授权，将仅测试拖拽（授权录屏可同时验证 WebP 截屏）",
                    Toast.LENGTH_LONG,
                ).show()
            }
            val started = LocalSelfTestRunner.triggerDelayedTest(this)
            if (started) {
                Toast.makeText(this, "5 秒后触发测试拖拽，请切入游戏！", Toast.LENGTH_LONG).show()
            }
        }
        root.addView(localDragTestButton)

        selfTestLogText = TextView(this).apply {
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(10), dp(8), dp(10))
        }
        root.addView(selfTestLogText)

        return ScrollView(this).apply {
            addView(root)
        }
    }

    private fun buildConnectionStatusCard(): LinearLayout {
        val cardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12).toFloat()
            setColor(0x101E293B)
            setStroke(dp(1).coerceAtLeast(1), 0x3364748B)
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(8)
            }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        connectionDotView = View(this).apply {
            background = buildDotDrawable(COLOR_GRAY)
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply {
                marginEnd = dp(8)
            }
        }
        connectionStatusTitleText = TextView(this).apply {
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            text = "当前连接状态：未检测"
        }
        defaultTextColors = connectionStatusTitleText.textColors
        headerRow.addView(connectionDotView)
        headerRow.addView(connectionStatusTitleText)
        card.addView(headerRow)

        connectionHostText = TextView(this).apply {
            textSize = 13.5f
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(6), 0, dp(2))
        }
        card.addView(connectionHostText)

        connectionTokenText = TextView(this).apply {
            textSize = 13.5f
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(2), 0, dp(4))
        }
        card.addView(connectionTokenText)

        connectionDetailText = TextView(this).apply {
            textSize = 12.5f
            setPadding(0, dp(2), 0, dp(8))
        }
        card.addView(connectionDetailText)

        testConnectionButton = actionButton(getString(R.string.btn_test_connection)) {
            saveInputsToPrefs()
            val url = prefs.serverUrl
            val token = prefs.apiToken
            val started = ConnectionCheckManager.triggerCheck(url, token)
            if (!started) {
                Toast.makeText(this, "正在执行连接体检，请稍候...", Toast.LENGTH_SHORT).show()
            }
        }
        card.addView(testConnectionButton)

        openConsoleButton = actionButton(getString(R.string.btn_open_console)) {
            saveInputsToPrefs()
            val target = ConnectionFormatting.parseServerTarget(prefs.serverUrl)
            val consoleUrl = target.consoleUrl
            if (!target.isValid || consoleUrl == null) {
                Toast.makeText(
                    this,
                    "无法打开控制台：${target.errorMessage ?: "请先填写合法的后端 URL"}",
                    Toast.LENGTH_LONG,
                ).show()
                return@actionButton
            }
            val opened = runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(consoleUrl)))
            }.isSuccess
            if (!opened) {
                Toast.makeText(this, "未找到可用的系统浏览器：$consoleUrl", Toast.LENGTH_LONG).show()
            }
        }
        card.addView(openConsoleButton)

        return card
    }

    private fun attachInputWatchers() {
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                ConnectionCheckManager.clearReportIfStale()
                renderConnectionCard(ConnectionCheckManager.stateFlow.value)
            }
        }
        serverUrlInput.addTextChangedListener(watcher)
        apiTokenInput.addTextChangedListener(watcher)
    }

    private fun syncOverlayCheckboxesWithPermission() {
        val granted = OledShieldOverlay.canDrawOverlay(this)
        if (prefs.oledShieldEnabled && !granted) {
            prefs.oledShieldEnabled = false
        }
        if (prefs.statusHudEnabled && !granted) {
            prefs.statusHudEnabled = false
        }
        oledShieldCheckBox.isChecked = prefs.oledShieldEnabled && granted
        statusHudCheckBox.isChecked = prefs.statusHudEnabled && granted
    }

    private fun saveInputsToPrefs() {
        prefs.serverUrl = serverUrlInput.text?.toString().orEmpty()
        prefs.apiToken = apiTokenInput.text?.toString().orEmpty()
    }

    private fun renderConnectionCard(state: ConnectionTestUiState) {
        val currentUrl = serverUrlInput.text?.toString() ?: prefs.serverUrl
        val currentToken = apiTokenInput.text?.toString() ?: prefs.apiToken
        val target = ConnectionFormatting.parseServerTarget(currentUrl)
        val maskedToken = ConnectionFormatting.maskToken(currentToken)

        if (target.isValid) {
            connectionHostText.text = "目标 Host: ${target.hostDisplay}"
            connectionHostText.setTextColor(defaultTextColors)
        } else {
            val reason = target.errorMessage ?: "URL 非法"
            connectionHostText.text = "目标 Host: ${target.hostDisplay}（$reason）"
            connectionHostText.setTextColor(COLOR_RED)
        }

        connectionTokenText.text = "API Token: $maskedToken"
        if (maskedToken == "未配置") {
            connectionTokenText.setTextColor(COLOR_AMBER)
        } else {
            connectionTokenText.setTextColor(defaultTextColors)
        }

        testConnectionButton.isEnabled = !state.isChecking
        testConnectionButton.text = if (state.isChecking) {
            "正在测试连接 (/health + /v1/status)..."
        } else {
            getString(R.string.btn_test_connection)
        }

        val report = state.report
        if (state.isChecking) {
            connectionDotView.background = buildDotDrawable(COLOR_BLUE)
            connectionStatusTitleText.text = "当前连接状态：检测中..."
            connectionDetailText.text = "正在请求 GET /health 与 GET /v1/status..."
            return
        }

        if (report == null) {
            val indicator = if (!target.isValid && currentUrl.isNotBlank()) {
                ConnectionIndicatorState.NETWORK_ERROR
            } else {
                ConnectionIndicatorState.UNCHECKED
            }
            connectionDotView.background = buildDotDrawable(indicatorColor(indicator))
            connectionStatusTitleText.text = "当前连接状态：${indicator.label}"
            connectionDetailText.text = if (!target.isValid) {
                "请先在下方填写合法的后端地址（如 https://your-brain.example.com:8443）并点击测试连接。"
            } else {
                "点击下方“一键测试连接”校验域名、HTTPS 证书、Token 鉴权与后端采图/模板状态。"
            }
            return
        }

        connectionDotView.background = buildDotDrawable(indicatorColor(report.indicator))
        connectionStatusTitleText.text = "当前连接状态：${report.indicator.label} — ${report.summary}"
        val checkedAt = if (report.checkedAtMs > 0L) {
            SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(report.checkedAtMs))
        } else {
            "-"
        }
        connectionDetailText.text = "[$checkedAt] ${report.detail}"
    }

    private fun refreshPermissionTexts() {
        val accConnected = AgentAccessibilityService.isConnected
        accessibilityStatusText.text = if (accConnected) {
            "无障碍服务：已连接 ✓"
        } else {
            "无障碍服务：未开启（需在系统无障碍中手动启用）"
        }

        val notifGranted = hasNotificationPermission()
        notificationStatusText.text = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (notifGranted) "通知权限：已授予 ✓" else "通知权限：未授予（Android 13+ 建议开启）"
        } else {
            "通知权限：系统默认允许 ✓"
        }
        requestNotificationButton.isEnabled =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notifGranted

        val captureState = CaptureForegroundService.stateFlow.value
        captureStatusText.text = if (captureState.isActive) {
            "录屏服务：${captureState.statusMessage} ✓"
        } else {
            "录屏服务：${captureState.statusMessage}"
        }
        toggleCaptureButton.text = if (captureState.isActive) {
            getString(R.string.btn_stop_capture)
        } else {
            getString(R.string.btn_start_capture)
        }

        val overlayGranted = OledShieldOverlay.canDrawOverlay(this)
        val shieldActive = OledShieldOverlay.isShowing
        val hudActive = StatusHudOverlay.isShowing
        overlayStatusText.text = when {
            !overlayGranted -> "悬浮窗权限：未授予（可选，仅 OLED 浮层或状态胶囊需要）"
            shieldActive && hudActive -> "悬浮窗权限：已授予 ✓（OLED 浮层 + 状态胶囊均运行中）"
            hudActive -> "悬浮窗权限：已授予 ✓（悬浮状态胶囊运行中）"
            shieldActive -> "悬浮窗权限：已授予 ✓（OLED 浮层运行中）"
            prefs.oledShieldEnabled || prefs.statusHudEnabled -> "悬浮窗权限：已授予 ✓（已勾选浮层将在运行时生效）"
            else -> "悬浮窗权限：已授予 ✓（浮层当前均关闭）"
        }
    }

    private fun renderLoopSnapshot(snapshot: AgentLoopSnapshot) {
        val running = AgentLoopController.isRunning || snapshot.state != AgentLoopState.IDLE
        toggleRemoteLoopButton.text = if (running) {
            getString(R.string.btn_stop_remote_loop)
        } else {
            getString(R.string.btn_start_remote_loop)
        }
        loopStateText.text = buildString {
            appendLine("状态机: ${snapshot.state.name}")
            appendLine("Device ID: ${prefs.deviceId} | Seq: ${snapshot.seqId}")
            appendLine("最近状态: ${snapshot.lastStateLabel} | 连续失败: ${snapshot.consecutiveFailures}")
            append("详情: ${snapshot.statusMessage}")
        }
    }

    private fun renderSingleShotState(state: SingleShotUiState) {
        singleShotCaptureButton.isEnabled = !state.isRunning
        singleShotStatusText.text = state.statusText.ifBlank {
            "点击上方按钮后 5 秒内切入游戏，将隐藏浮层抓取单帧并上传 /v1/agent/tick（不执行点击/拖拽动作）。"
        }
    }

    private fun renderLatestFramePreview(preview: LatestFramePreview?) {
        if (preview == null) {
            latestFrameCaptionText.text = "最新帧预览：暂无抓帧记录"
            latestFrameCaptionText.setTextColor(defaultTextColors)
            latestFrameImageView.setImageDrawable(null)
            latestFrameImageView.visibility = View.GONE
            lastDecodedFrameStamp = -1L
            return
        }

        latestFrameCaptionText.text = TickSummaryFormatter.formatPreviewCaption(preview)
        if (preview.captureHeight > preview.captureWidth) {
            latestFrameCaptionText.setTextColor(COLOR_AMBER)
        } else {
            latestFrameCaptionText.setTextColor(defaultTextColors)
        }

        if (lastDecodedFrameStamp == preview.capturedAtMs && latestFrameImageView.drawable != null) {
            latestFrameImageView.visibility = View.VISIBLE
            return
        }

        val stamp = preview.capturedAtMs
        val bytesCopy = preview.webpBytes
        thumbnailDecodeJob?.cancel()
        thumbnailDecodeJob = uiScope?.launch {
            val bitmap: Bitmap? = withContext(Dispatchers.Default) {
                runCatching {
                    BitmapFactory.decodeByteArray(bytesCopy, 0, bytesCopy.size)
                }.getOrNull()
            }
            if (bitmap != null) {
                lastDecodedFrameStamp = stamp
                latestFrameImageView.setImageBitmap(bitmap)
                latestFrameImageView.visibility = View.VISIBLE
            }
        }
    }

    private fun renderTickHistory(records: List<TickHistoryRecord>) {
        if (records.isEmpty()) {
            tickHistoryText.text = "最近 20 条 tick 回执：暂无记录"
            return
        }
        tickHistoryText.text = records.joinToString("\n") { record ->
            TickSummaryFormatter.formatHistoryLine(record)
        }
    }

    private fun renderSelfTestState(state: SelfTestUiState) {
        localDragTestButton.isEnabled = !state.isRunning
        val display = when {
            state.statusText.isNotBlank() -> state.statusText
            prefs.lastSelfTestSummary.isNotBlank() -> "上次测试记录：\n${prefs.lastSelfTestSummary}"
            else -> "点击上方按钮后，5 秒内切入游戏，将自动从屏幕中下向中上执行一次三阶段贝塞尔拖拽并保存本地截屏日志。"
        }
        selfTestLogText.text = display
    }

    private fun indicatorColor(state: ConnectionIndicatorState): Int = when (state) {
        ConnectionIndicatorState.UNCHECKED -> COLOR_GRAY
        ConnectionIndicatorState.CONNECTED -> COLOR_GREEN
        ConnectionIndicatorState.AUTH_FAILED -> COLOR_RED
        ConnectionIndicatorState.NETWORK_ERROR -> COLOR_RED
    }

    private fun buildDotDrawable(colorInt: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(colorInt)
    }

    private fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission()) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun requestScreenCapture() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 16f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(14), 0, dp(6))
    }

    private fun statusLabel(): TextView = TextView(this).apply {
        textSize = 14f
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun actionButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val COLOR_GRAY = 0xFF94A3B8.toInt()
        private const val COLOR_GREEN = 0xFF16A34A.toInt()
        private const val COLOR_RED = 0xFFDC2626.toInt()
        private const val COLOR_AMBER = 0xFFD97706.toInt()
        private const val COLOR_BLUE = 0xFF0284C7.toInt()
    }
}
