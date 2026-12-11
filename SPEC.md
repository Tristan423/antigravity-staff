# SPEC.md — SimCity BuildIt 端云分离低功耗自动化系统工程规范

## 0. 项目定位与核心设计原则

本项目构建一套面向安卓端《模拟城市：我是市长》（SimCity BuildIt）的低发热、脱离 Wi-Fi（支持 4G/5G 移动网络）长时挂机自动化框架，采用“薄终端（Android APK）+ 外部大脑（FastAPI Python 服务）”架构。

### 0.1 核心架构原则

- **事件驱动按需采帧（零持续视频流）**：端侧不运行 H.264 持续推流或本地解码。`MediaProjection` 维持低分辨率 `VirtualDisplay` 常驻，仅在调度器触发 tick 时按需读取单帧并压缩为 WebP，空闲期端侧 CPU 近似零负载。
- **归一化坐标契约（彻底解耦采集分辨率与物理屏幕）**：所有跨端通信坐标统一采用相对当前屏幕方向的归一化浮点坐标 `(x, y)`，取值区间 `[0.0, 1.0]`。服务端基于收到图像的宽高计算归一化坐标；安卓端执行手势前将其映射至当前物理显示尺寸（`WindowManager`），严禁将 720p 截屏像素坐标直接传入无障碍手势。
- **短批原子指令（降低移动网 RTT）**：服务端单次响应允许下发一小段确定性原子动作序列（如“点击切换箭头 → 等待 350ms → 贝塞尔拖拽”），减少 4G/5G 网络往返次数。
- **严格非目标（Non-Goals）**：
  - 不依赖 Root、Xposed 或 USB/无线 ADB 隧道。
  - 不在安卓端集成 OpenCV、PyTorch、ONNX 等重型视觉推理库。
  - 不在代码库中硬编码服务器地址、API Token 或任何私密凭据。

## 1. 仓库目录结构（Monorepo）

```text
simcity-auto/
├── SPEC.md                               # 本规范文档（唯一事实来源）
├── README.md                             # 部署与实机权限开启说明
├── .gitignore
├── .github/
│   └── workflows/
│       └── build-apk.yml                 # Python 单测 + Debug APK 自动编译流水线
├── android-agent/                        # Kotlin 薄壳执行终端
│   ├── settings.gradle.kts
│   ├── build.gradle.kts
│   ├── gradle.properties
│   └── app/
│       ├── build.gradle.kts
│       └── src/
│           ├── main/
│           │   ├── AndroidManifest.xml
│           │   ├── res/
│           │   │   ├── xml/accessibility_service_config.xml
│           │   │   └── values/strings.xml
│           │   └── java/com/simcity/agent/
│           │       ├── MainActivity.kt               # 极简配置页（URL/Token/权限开关/本地拖拽自测）
│           │       ├── config/AgentPrefs.kt          # SharedPreferences 持久化配置
│           │       ├── protocol/ProtocolModels.kt    # kotlinx.serialization 协议 DTO
│           │       ├── capture/
│           │       │   ├── CaptureForegroundService.kt  # MediaProjection 前台服务与生命周期
│           │       │   └── FrameCapturer.kt             # ImageReader rowStride 修正与 WebP 编码
│           │       ├── gesture/
│           │       │   ├── AgentAccessibilityService.kt # 无障碍服务入口与全局操作
│           │       │   └── BezierGestureExecutor.kt     # 三阶段 continueStroke 贝塞尔拖拽封装
│           │       ├── overlay/OledShieldOverlay.kt  # 可选全黑防烧屏悬浮窗（抓帧避让）
│           │       └── runtime/
│           │           ├── ApiClient.kt              # OkHttp multipart 上传与鉴权
│           │           └── AgentLoopController.kt    # 核心调度协程与指数退避重试
│           └── test/java/com/simcity/agent/
│               └── BezierGestureMathTest.kt          # 坐标映射与贝塞尔控制点纯 JVM 单测
└── python-brain/                         # FastAPI 决策与状态服务
    ├── pyproject.toml                    # 依赖与 pytest 配置
    ├── .env.example                      # 环境变量模板（API_TOKEN, DB_PATH 等）
    ├── app/
    │   ├── main.py                       # FastAPI 应用入口与 Bearer 鉴权中间件
    │   ├── config.py                     # Pydantic Settings
    │   ├── schemas.py                    # 通信协议 Pydantic v2 模型
    │   ├── storage/
    │   │   └── state_store.py            # SQLite 设备会话、建筑倒计时与异常计数存储
    │   ├── vision/
    │   │   ├── template_matcher.py       # OpenCV 模板匹配与 ROI 像素校验
    │   │   └── vlm_fallback.py           # 异常弹窗兜底 VLM 抽象接口（MVP 先留可注入 Stub）
    │   └── planner/
    │       ├── state_machine.py          # 核心决策优先级树（异常 -> 弹窗 -> 收益 -> 排产 -> 休眠）
    │       └── simcity_actions.py        # 动作序列构造器（2D 箭头遍历、拖拽排产）
    ├── assets/templates/                 # 存放按基准分辨率裁剪的 UI 模板图与元信息
    └── tests/
        ├── test_protocol.py              # Tick 请求/响应 Schema 校验测试
        ├── test_state_store.py           # SQLite 倒计时与状态读写测试
        └── test_planner.py               # 决策优先级与死锁保护测试
```

## 2. 技术栈与版本基线

### 2.1 `android-agent`

- **语言与构建**：Kotlin 2.0.x、Gradle Kotlin DSL（建议 Gradle 8.9+ / AGP 8.7+，确保与 JDK 17 兼容）。
- **SDK 约束**：
  - `minSdk = 26`（必须，依赖 API 26 `GestureDescription.StrokeDescription.continueStroke`）。
  - `compileSdk = 35`，`targetSdk = 35`（若 CI 镜像默认 Android SDK 仅含 34，可同步降为 34）。
- **核心依赖（保持极简）**：
  - `androidx.core:core-ktx`、`androidx.appcompat:appcompat`
  - `org.jetbrains.kotlinx:kotlinx-coroutines-android`
  - `org.jetbrains.kotlinx:kotlinx-serialization-json`
  - `com.squareup.okhttp3:okhttp:4.12.0`
  - 单测：`junit:junit:4.13.2`

### 2.2 `python-brain`

- **运行环境**：Python 3.11+。
- **核心依赖**：`fastapi`、`uvicorn[standard]`、`pydantic>=2.7`、`pydantic-settings`、`python-multipart`、`opencv-python-headless`、`numpy`、`Pillow`、`httpx`、`pytest`。

## 3. 模块规范：`android-agent`（Kotlin 薄壳终端）

### 3.1 Manifest 权限与服务声明（强制项）

1. 必须声明权限：
   - `android.permission.INTERNET`
   - `android.permission.FOREGROUND_SERVICE`
   - `android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION`
   - `android.permission.POST_NOTIFICATIONS`（Android 13+ 前台通知显示）
   - `android.permission.SYSTEM_ALERT_WINDOW`（可选，仅启用 OLED 全黑省电浮层时申请）
2. `CaptureForegroundService` 必须声明：`android:foregroundServiceType="mediaProjection"`。
3. `AgentAccessibilityService` 对应 `accessibility_service_config.xml` 必须配置：
   - `android:canPerformGestures="true"`
   - `android:accessibilityFeedbackType="feedbackGeneric"`
   - `android:accessibilityEventTypes="typeWindowStateChanged"`（不监听高频内容变化，降低系统开销）

### 3.2 Android 14+ MediaProjection 合规红线（严禁违反）

1. **先启动前台服务，再获取投影对象**：在 `CaptureForegroundService.onStartCommand` 中，必须先调用 `startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)`，随后才能调用 `mediaProjectionManager.getMediaProjection(resultCode, data)`，否则 Android 14+ 必抛 `SecurityException`。
2. **先注册回调，再创建虚拟屏**：调用 `mediaProjection.createVirtualDisplay(...)` 前，必须先执行 `mediaProjection.registerCallback(callback, handler)`，否则 Android 14+ 必抛 `IllegalStateException`。
3. **长会话复用单次 Token**：授权期间保持 `MediaProjection` 与低分辨率 `VirtualDisplay`（长边缩放至 `<= 720px`，维持原屏幕宽高比）存活，不要在每次截屏后销毁重建。当系统触发 `Callback.onStop()` 时，安全停止轮询并更新 UI 状态。
4. **行对齐与资源释放**：`ImageReader` 使用 `PixelFormat.RGBA_8888`、`maxImages = 2`，不注册高频 `OnImageAvailableListener`。调用 `acquireLatestImage()` 后必须计算 `rowPadding = rowStride - pixelStride * width` 裁剪多余对齐列，且必须在 `finally` 块中调用 `image.close()`。

### 3.3 坐标映射与三阶段贝塞尔拖拽

1. **归一化坐标转换**：
   - 获取当前屏幕物理边界：API 30+ 使用 `WindowManager.currentWindowMetrics.bounds`，API 26–29 回退 `DisplayMetrics`。
   - 合法性钳位：`nx = x.coerceIn(0.005f, 0.995f)`，`px = nx * bounds.width()`（`y` 同理），防止越界手势被系统静默丢弃。
2. **`TAP` 实现**：在目标点叠加高斯微扰（`sigma <= 3px`），使用 `Path().moveTo(x, y)` 配合 `40~90ms` 随机按压时长。
3. **`BEZIER_DRAG` 三阶段链式手势**（解决游戏排产起手拾取与落点吸附）：
   - Stage 1（起手按住）：`moveTo(x0, y0) -> lineTo(x0 + 0.5f, y0)`（加入 `0.5px` 微位移防止部分 ROM 忽略零长度 Path），时长 `pickup_hold_ms`（默认 `55~85ms`），`willContinue = true`。
   - Stage 2（三阶贝塞尔移动）：严格从 Stage 1 终点衔接，`cubicTo(c1x, c1y, c2x, c2y, x3, y3)`，控制点沿起止连线法向量偏移 `curvature` 比例，时长 `duration_ms`（默认 `420~560ms`），`willContinue = true`。
   - Stage 3（落点悬停释放）：`moveTo(x3, y3) -> lineTo(x3 - 0.5f, y3)`，时长 `hover_hold_ms`（默认 `90~140ms`），`willContinue = false`。
   - 必须通过 `GestureResultCallback.onCompleted` 串行衔接三段 `continueStroke`，任一段触发 `onCancelled` 立即中止并上报 `CANCELLED`。

### 3.4 可选 OLED 全黑防烧屏浮层（`OledShieldOverlay`）

- 启用时创建一个纯黑 `#000000` 全屏 View，窗口标志设置为 `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_LAYOUT_IN_SCREEN`。
- 抓帧避让时序：抓帧前切回主线程将浮层设为 `View.GONE` → `delay(60)` 等待 SurfaceFlinger 刷新至少 2 帧 → 执行 `captureWebP()` → 立即恢复 `View.VISIBLE`。

### 3.5 `MainActivity` 最小调试能力

- 必须提供独立于远端服务器的“本地 5 秒延迟拖拽测试”按钮：点击后用户切入游戏，5 秒后自动执行一次屏幕中下到中上的三阶段贝塞尔拖拽，并保存一张本地测试截屏日志，便于实机阶段独立验证权限与手势，无需先部署服务端。

## 4. 通信协议规范（Protocol v1）

端云间默认采用无状态 `HTTP/1.1 + multipart/form-data`（比长连接 WebSocket 更抗 4G/5G 基站切换与 NAT 静默断链，且避免 Base64 带来的 33% 流量膨胀）。

### 4.1 鉴权与端点

- **Header**：所有 `/v1/*` 请求必须携带 `Authorization: Bearer <API_TOKEN>`。
- **健康检查**：`GET /health` -> `200 OK {"status": "ok", "protocol_version": "1.0"}`。
- **核心步进接口**：`POST /v1/agent/tick`
  - `Content-Type: multipart/form-data`
  - Part 1 `meta`（`application/json`）：设备元信息与上一轮动作执行回执（将回执合并进下一轮 tick，减少一半 RTT）。
  - Part 2 `frame`（`image/webp`，可选）：当前按需采集的 WebP 帧（质量默认 70，目标单帧体积 `15~45 KB`）。

### 4.2 请求体 `meta` JSON Schema

```json
{
  "protocol_version": "1.0",
  "device_id": "pixel-simcity-01",
  "seq_id": 1042,
  "timestamp_ms": 1765440000000,
  "screen": {
    "phys_w": 1080,
    "phys_h": 2400,
    "capture_w": 324,
    "capture_h": 720,
    "rotation": 90
  },
  "battery_pct": 82,
  "last_action_result": {
    "action_id": "act_9f82c1",
    "status": "OK",
    "executed_count": 2,
    "elapsed_ms": 940,
    "error_code": null
  }
}
```

`last_action_result.status` 枚举：`OK | CANCELLED | PERMISSION_LOST | EXECUTION_ERROR | NONE`（首轮）。

### 4.3 响应体 JSON Schema

```json
{
  "protocol_version": "1.0",
  "action_id": "act_9f82c2",
  "state_label": "PRODUCTION_PANEL",
  "actions": [
    {
      "type": "BEZIER_DRAG",
      "start": [0.22, 0.78],
      "end": [0.51, 0.42],
      "pickup_hold_ms": 70,
      "duration_ms": 480,
      "hover_hold_ms": 110,
      "curvature": 0.12
    },
    {
      "type": "WAIT",
      "duration_ms": 350
    },
    {
      "type": "TAP",
      "pos": [0.89, 0.14],
      "hold_ms": 60,
      "jitter_px": 2.5
    }
  ],
  "next_tick_delay_ms": 1200,
  "capture_options": {
    "webp_quality": 70,
    "max_side_px": 720,
    "roi": null
  }
}
```

### 4.4 原子动作联合类型（`actions[]`）

| `type` | 必填字段 | 可选字段 | 端侧执行语义 |
| :--- | :--- | :--- | :--- |
| `TAP` | `pos: [nx, ny]` | `hold_ms`, `jitter_px` | 归一化坐标单点点击 |
| `BEZIER_DRAG` | `start: [nx, ny]`, `end: [nx, ny]` | `pickup_hold_ms`, `duration_ms`, `hover_hold_ms`, `curvature` | 三阶段链式贝塞尔拖拽 |
| `WAIT` | `duration_ms` | — | 动作批内协程挂起 |
| `GLOBAL_ACTION` | `key`（`"BACK"` 或 `"HOME"`） | — | 调用 `performGlobalAction` |
| `SLEEP` | `duration_ms` | `reason` | 释放当前轮次并长休眠，期间不采帧不请求 |

### 4.5 弱网与容错约束

- **OkHttp 超时**：`connectTimeout = 10s`、`writeTimeout = 15s`、`readTimeout = 20s`。
- **指数退避**：网络异常或 HTTP 5xx 时，端侧按 `2s -> 4s -> 8s -> 16s -> 30s`（上限 `30s + 随机抖动`）退避重连，不崩溃退出前台服务。
- **幂等保护**：服务端记录每个 `device_id` 的最近 `seq_id`，若收到重复或回退的 `seq_id`，返回安全的 `WAIT(1500)` 防止重复扣点或重复拖拽。

## 5. 核心状态流转规范

### 5.1 安卓端循环状态机（`AgentLoopController`）

1. **`IDLE`**：服务未启动。
2. **`PERMISSION_CHECK`**：校验无障碍服务已绑定且 `MediaProjection` 存活；任一缺失则回退 `IDLE` 并更新通知栏提示。
3. **`CAPTURING`**：若开启 OLED 浮层则先避让隐藏，按 `capture_options` 抓取单帧 WebP，立即恢复浮层。
4. **`UPLOADING`**：发送 `POST /v1/agent/tick`（携带上一轮回执）。若网络失败进入 `BACKOFF_RETRY`；若 HTTP 401/403 直接停止循环防止无限无效请求。
5. **`EXECUTING`**：按顺序串行执行 `actions[]`。任一步骤返回 `CANCELLED` 或 `PERMISSION_LOST` 时立刻中断剩余批次，记录 `executed_count` 供下一轮上报。
6. **`SLEEPING`**：协程挂起 `next_tick_delay_ms`（若动作含 `SLEEP` 则以两者较大值为准），醒来回到 `PERMISSION_CHECK`。

### 5.2 服务端决策优先级树（`python-brain/app/planner/state_machine.py`）

每次收到新帧按严格优先级从高到低评估，命中即返回动作批：

1. **P0 — 异常与死锁恢复（`RECOVERY`）**：识别到断网重连弹窗则点击重试；同一设备连续 `>= 3` 轮命中 `UNKNOWN` 时先调用 `vlm_fallback` 钩子，无兜底或失败则下发 `GLOBAL_ACTION(BACK)` 或安全 `SLEEP(60000)` 避免盲点消耗绿钞。
2. **P1 — 突发性弹窗清理（`POPUP_CLEAR`）**：模板匹配限时礼包/活动关闭叉号（`close_x`）→ 下发 `TAP` 关闭。
3. **P2 — 定时收益收割（`TIMED_REWARD`）**：查询 SQLite `daily_bonus_next_ts` 已到期或主城可见税收/宝箱标识 → 下发领取路径并更新下一次 24h 时间戳。
4. **P3 — 2D 面板遍历排产（`PRODUCTION_CYCLE`）**：若当前已处于工厂或商店生产面板，识别空闲槽位并生成 `BEZIER_DRAG` 排产序列；填满后点击顶部左右切换箭头（`<` / `>`）进入下一座同类建筑，避免在 3D 地图上寻路；全部遍历完毕后写入 SQLite 预计完工时间戳。
5. **P4 — 节能休眠（`COOLDOWN_SLEEP`）**：计算 SQLite 中最近一个待收割时间戳与当前时间差，下发 `SLEEP`（单次建议分段上限 `300_000ms` 以便保活与人工随时干预）。

## 6. GitHub Actions CI/CD 工作流规范（`.github/workflows/build-apk.yml`）

工作流必须在每次 `push`、`pull_request` 以及手动 `workflow_dispatch` 时运行，包含两个独立 Job：

### 6.1 Job 1：`python-brain-test`

- Runner：`ubuntu-latest`
- 使用 `actions/checkout@v4`、`actions/setup-python@v5`（Python 3.11）。
- 在 `python-brain/` 下安装依赖并运行 `pytest -v`，全部通过才算绿色。

### 6.2 Job 2：`android-agent-build`

- Runner：`ubuntu-latest`
- 使用 `actions/checkout@v4`。
- 使用 `actions/setup-java@v4`（`distribution: 'temurin'`, `java-version: '17'`）。
- **关键防坑**：使用 `gradle/actions/setup-gradle@v4` 并显式指定 `gradle-version: '8.9'`（若仓库尚未提交二进制 `gradle-wrapper.jar`，直接执行 `gradle` 命令而非 `./gradlew`；若已提交有效 wrapper 则执行 `./gradlew`）。
- 工作目录 `android-agent/` 下依次执行：
  1. 单元测试：`gradle :app:testDebugUnitTest`
  2. 编译 Debug APK：`gradle :app:assembleDebug`
- 使用 `actions/upload-artifact@v4` 上传产物：
  - `name: simcity-agent-debug-${{ github.run_number }}`
  - `path: android-agent/app/build/outputs/apk/debug/app-debug.apk`
  - `retention-days: 14`

## 7. 给编程代理（Antigravity）的分阶段实施与验收指令

请严格按以下 4 个阶段推进，每一阶段完成后必须跑通对应验证门槛再进入下一阶段，避免一次性生成大量未编译代码：

1. **Phase 1 — 工程脚手架与 CI 跑通**：
   - 生成完整目录、Gradle 配置、`AndroidManifest.xml`、协议 DTO（Kotlin + Pydantic）以及 `.github/workflows/build-apk.yml`。
   - 验收门槛：`python-brain` 的 `test_protocol.py` 通过；GitHub Actions 能成功编译并产出可下载的 `app-debug.apk`。
2. **Phase 2 — 安卓端核心采集与手势闭环**：
   - 实现 `CaptureForegroundService`（严格遵守 Section 3.2 的 Android 14+ 启动与回调顺序）、`FrameCapturer`（含 `rowStride` 修正）、`AgentAccessibilityService`、`BezierGestureExecutor` 以及 `MainActivity` 中的“本地 5 秒延迟拖拽测试”按钮。
   - 验收门槛：`BezierGestureMathTest` 单测通过；CI 编出 APK，供实机独立验证截屏与拖拽。
3. **Phase 3 — 端云 `POST /v1/agent/tick` 全链路联调**：
   - 实现 `ApiClient`、`AgentLoopController`（含指数退避）、FastAPI `/v1/agent/tick` 路由、Bearer 鉴权、SQLite `StateStore` 及基础 `StateMachine`（含死锁保护与模板匹配框架）。
   - 验收门槛：`pytest` 全套单测（协议、SQLite、规划器优先级、幂等 `seq_id`）100% 通过。
4. **Phase 4 — 省电强化与业务模板扩展**：
   - 补齐 `OledShieldOverlay` 抓帧避让逻辑与 `vlm_fallback.py` 外部接口适配，预留 `assets/templates/` 加载配置与文档说明。

### 7.1 编程代理硬性约束

- 修改或新增协议字段时，必须同步更新 `ProtocolModels.kt` 与 `schemas.py`，并在测试中校验序列化互通性。
- 禁止在仓库内提交任何真实 Token、私钥、签名 keystore 或个人服务器 IP。
- 所有耗时 I/O（网络请求、Bitmap 压缩）严禁运行在 Android 主线程，必须切至 `Dispatchers.IO`。
- 每个 Phase 完工或遇到阻塞时，在仓库根目录更新简短的 `HANDOFF.md`（若对 `antigravity-staff-drive` 具备写权限，同步写入同名交接文档），仅记录分支/Commit、单测与 CI 状态、相对 SPEC 的微调项及阻塞点。
