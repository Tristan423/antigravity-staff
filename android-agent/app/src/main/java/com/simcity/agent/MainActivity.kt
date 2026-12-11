package com.simcity.agent

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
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
import com.simcity.agent.overlay.OledShieldOverlay
import com.simcity.agent.protocol.AgentAction
import com.simcity.agent.protocol.CaptureOptions
import com.simcity.agent.runtime.AgentLoopController
import com.simcity.agent.runtime.AgentLoopSnapshot
import com.simcity.agent.runtime.AgentLoopState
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

                // 1. Capture a single on-demand WebP frame on Dispatchers.IO if MediaProjection is active.
                val captureSummary = if (CaptureForegroundService.isActive) {
                    val frame = OledShieldOverlay.withCaptureAvoidance {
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
 * Minimal configuration, permission guidance, and local 5-second delayed drag self-test Activity.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var prefs: AgentPrefs
    private var uiScope: CoroutineScope? = null

    private lateinit var accessibilityStatusText: TextView
    private lateinit var captureStatusText: TextView
    private lateinit var notificationStatusText: TextView
    private lateinit var overlayStatusText: TextView
    private lateinit var oledShieldCheckBox: CheckBox
    private lateinit var openOverlaySettingsButton: Button
    private lateinit var serverUrlInput: EditText
    private lateinit var apiTokenInput: EditText
    private lateinit var toggleCaptureButton: Button
    private lateinit var requestNotificationButton: Button
    private lateinit var toggleRemoteLoopButton: Button
    private lateinit var loopStateText: TextView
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
        oledShieldCheckBox.isChecked = prefs.oledShieldEnabled && OledShieldOverlay.canDrawOverlay(this)
        if (prefs.oledShieldEnabled && !OledShieldOverlay.canDrawOverlay(this)) {
            prefs.oledShieldEnabled = false
        }
        refreshPermissionTexts()
        renderLoopSnapshot(AgentLoopController.snapshotFlow.value)
        renderSelfTestState(LocalSelfTestRunner.stateFlow.value)
    }

    override fun onStart() {
        super.onStart()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        uiScope = scope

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
            AgentLoopController.snapshotFlow.collect { snapshot ->
                renderLoopSnapshot(snapshot)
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
        if (prefs.oledShieldEnabled && !OledShieldOverlay.canDrawOverlay(this)) {
            prefs.oledShieldEnabled = false
            oledShieldCheckBox.isChecked = false
        }
        refreshPermissionTexts()
        renderLoopSnapshot(AgentLoopController.snapshotFlow.value)
    }

    override fun onStop() {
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

        root.addView(sectionTitle("1. 权限状态与引导"))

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

        openOverlaySettingsButton = actionButton(getString(R.string.btn_open_overlay_settings)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName"),
            )
            startActivity(intent)
        }
        root.addView(openOverlaySettingsButton)

        root.addView(sectionTitle("2. 远端大脑配置与循环控制"))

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
                Toast.makeText(
                    this,
                    "配置已保存（Device ID: ${prefs.deviceId}）",
                    Toast.LENGTH_SHORT,
                ).show()
            },
        )

        toggleRemoteLoopButton = actionButton(getString(R.string.btn_start_remote_loop)) {
            if (AgentLoopController.isRunning) {
                AgentLoopController.stop("用户手动停止")
                Toast.makeText(this, "已停止远端自动化循环", Toast.LENGTH_SHORT).show()
            } else {
                saveInputsToPrefs()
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
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        root.addView(loopStateText)

        root.addView(sectionTitle("3. 独立手势与截屏自测（无需后端）"))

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
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(10), dp(8), dp(10))
        }
        root.addView(selfTestLogText)

        return ScrollView(this).apply {
            addView(root)
        }
    }

    private fun saveInputsToPrefs() {
        prefs.serverUrl = serverUrlInput.text?.toString().orEmpty()
        prefs.apiToken = apiTokenInput.text?.toString().orEmpty()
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
        overlayStatusText.text = when {
            shieldActive -> "OLED 防烧屏浮层：已开启覆盖 ✓"
            overlayGranted && prefs.oledShieldEnabled -> "OLED 防烧屏浮层：已就绪（循环运行时自动覆盖） ✓"
            overlayGranted -> "悬浮窗权限：已授予 ✓（浮层当前关闭）"
            else -> "悬浮窗权限：未授予（可选，仅启用 OLED 浮层时需要）"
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

    private fun renderSelfTestState(state: SelfTestUiState) {
        localDragTestButton.isEnabled = !state.isRunning
        val display = when {
            state.statusText.isNotBlank() -> state.statusText
            prefs.lastSelfTestSummary.isNotBlank() -> "上次测试记录：\n${prefs.lastSelfTestSummary}"
            else -> "点击上方按钮后，5 秒内切入游戏，将自动从屏幕中下向中上执行一次三阶段贝塞尔拖拽并保存本地截屏日志。"
        }
        selfTestLogText.text = display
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
}
