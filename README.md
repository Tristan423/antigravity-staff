# SimCity Auto (`antigravity-staff`)

面向安卓端《模拟城市：我是市长》（SimCity BuildIt）的端云分离、低功耗自动化框架（薄 Android APK 执行端 + FastAPI Python 决策大脑）。工程规范以根目录 [`SPEC.md`](SPEC.md) 为唯一事实来源。

## 1. Monorepo 目录结构

- `android-agent/`：Kotlin 薄壳执行终端（Gradle 8.9 / AGP 8.7.3 / Kotlin 2.0.21，MinSDK 26 / TargetSDK 35）
  - Android 14+ 合规 `MediaProjection` 按需单帧 WebP 采集（复用单次 Token，支持横竖屏就地 `resize`）
  - API 26+ `continueStroke` 三阶段贝塞尔拖拽与归一化坐标映射
  - 状态机循环（指数退避、HTTP 401/403 立即停机）、连接体检卡片、抓帧自动避让悬浮状态胶囊、5 秒单次采图上传、最新帧缩略图与最近 20 条回执历史、离线 5 秒延迟自测与可选 OLED 纯黑防烧屏浮层
- `python-brain/`：FastAPI 决策与状态服务（Python 3.11+，Pydantic v2 + SQLite + OpenCV）
  - `GET /health`、`GET /v1/status`（Bearer 鉴权体检）、`POST /v1/agent/tick`（Bearer 鉴权、`seq_id` 幂等保护与可选 `DEBUG_SAVE_FRAMES_DIR` 样张落盘）
  - [手机采图工作台](#42-手机采图工作台task-3)（样张管理、触控裁剪与独立离线回放）
  - P0–P4 决策优先级树、连续未知死锁保护、可配置 OpenAI 兼容 VLM 兜底适配器与 `templates.json` 模板清单加载
- `AGENTS.md`：双代理调控与 Google Drive 三文件协作规范
- `.github/workflows/build-apk.yml`：Python 单测与 Android 单测 / Debug APK 自动构建流水线

## 2. 本地验证

```bash
# 1) Python 服务端单测
cd python-brain
pip install -e ".[dev]"
pytest -v

# 2) Android 端单测与 Debug APK 编译
cd ../android-agent
gradle :app:testDebugUnitTest
gradle :app:assembleDebug
# 产物路径：android-agent/app/build/outputs/apk/debug/app-debug.apk
```

## 3. Linux VPS 部署 `python-brain` 指南

### 3.1 安装与环境变量配置

```bash
cd python-brain
python3 -m venv .venv
source .venv/bin/activate
pip install --upgrade pip
pip install .

cp .env.example .env
# 生成强随机 Bearer Token（切勿将真实 .env、Token 或服务器 IP 提交至仓库）
python3 -c "import secrets; print(secrets.token_urlsafe(32))"
```

编辑 `python-brain/.env`：

| 变量名 | 必填 | 说明 |
| :--- | :--- | :--- |
| `API_TOKEN` | 是 | 所有 `/v1/*` 接口的 `Authorization: Bearer` 鉴权密钥；留空时服务端默认拒绝 `/v1/*`（HTTP 401） |
| `DB_PATH` | 否 | SQLite 路径，默认 `./data/simcity_brain.sqlite3` |
| `TEMPLATES_DIR` | 否 | UI 模板目录，默认 `./assets/templates` |
| `HOST` / `PORT` | 否 | 建议仅监听 `127.0.0.1:8000`，由反向代理对外暴露 HTTPS |
| `VLM_API_BASE_URL` / `VLM_API_KEY` | 否 | 可选 OpenAI 兼容多模态兜底接口（连续 `>= 3` 轮 `UNKNOWN` 时触发）；任一留空时保持安全 `NoopVlmFallback` 不外发请求 |
| `VLM_MODEL` / `VLM_TIMEOUT_SEC` / `VLM_MIN_INTERVAL_SEC` | 否 | 默认 `gpt-4o-mini` / `10.0`s / `60.0`s 每设备限流 |
| `DEBUG_SAVE_FRAMES_DIR` / `DEBUG_SAVE_FRAMES_MAX` | 否 | 可选同源 720p WebP 样张落盘目录（默认空关闭）与目录内 `.webp` 上限（默认 `50` 张防爆盘） |

### 3.2 启动服务与 HTTPS 建议

```bash
# 监听本机回环端口
uvicorn app.main:app --host 127.0.0.1 --port 8000 --workers 1
```

> 建议搭配 `systemd` 保活，并使用 **Caddy** 或 **Nginx + Let's Encrypt** 终止 TLS（443 → `127.0.0.1:8000`）。
>
> **安全说明**：`android-agent` 的正式构建（`app/src/main/res/xml/network_security_config.xml`）强制禁用公网明文 HTTP，仅 `debug` 构建（`app/src/debug/res/xml/network_security_config.xml`）放行明文以方便局域网 / Tailscale 联调。公网移动网络挂机务必使用 HTTPS，避免明文泄露 Bearer Token。

### 3.3 更换 VPS 一键部署与迁移（Debian 12+）

仓库提供幂等脚本 [`python-brain/scripts/deploy_vps.sh`](python-brain/scripts/deploy_vps.sh)，自动安装系统依赖与 Caddy、配置 `127.0.0.1:8000` 的 `simcity-brain.service`，并以默认 `HTTPS_PORT=8443` + 严格路径白名单（放行 `GET/HEAD /health`、`GET/HEAD /v1/status`、`POST /v1/agent/tick`，放行 Web 控制台 `/console`、`/console/*` 与 Bearer 鉴权 `/v1/admin/*`，其余路径一律 `abort`）暴露 HTTPS。

```bash
# 1) 全新部署（自动探测公网 IPv4 拼装 *.sslip.io 域名，并生成随机 API_TOKEN）
./python-brain/scripts/deploy_vps.sh

# 2) 更换 VPS 并复用旧 API_TOKEN（免改手机端 Token，可按需覆盖 DOMAIN / HTTPS_PORT / DATA_DIR）
API_TOKEN="<your-existing-token>" HTTPS_PORT=8443 ./python-brain/scripts/deploy_vps.sh
# 若公网 IP 探测受限，可手动指定域名：
# DOMAIN="brain.example.com" API_TOKEN="<your-existing-token>" ./python-brain/scripts/deploy_vps.sh

# 3) 可选：迁移旧 VPS 的 SQLite 状态库 state.db（保留建筑倒计时与每日奖励冷却）
# 在旧 VPS 停服后拷出，再传至新 VPS 的 $DATA_DIR（默认 /root/simcity-data 或 $HOME/simcity-data）：
scp <old-vps-host>:/root/simcity-data/state.db /root/simcity-data/state.db
sudo systemctl restart simcity-brain
```

> 重复执行脚本时，若 `python-brain/.env` 已存在则默认保留原有配置不覆盖；已有非空 `/etc/caddy/Caddyfile` 会在写入前自动备份为带时间戳的 `.bak` 文件。请确保 VPS 防火墙放行 TCP `80`（ACME 自动签发证书）与 `${HTTPS_PORT}`（默认 `8443`）。

## 4. Android 实机权限开启清单与观测工具

1. **解锁“受限设置”（Android 13 / 14+ 侧载 APK 必做）**：
   - 安装 `app-debug.apk` 后，若系统设置中无障碍开关呈灰色并提示“受限设置”，进入 **设置 → 应用 → SimCity Agent → 右上角 `⋮` 菜单 → 允许受限设置**（验证锁屏密码），再返回无障碍开启。
2. **无障碍服务（必需）**：
   - **设置 → 无障碍 → 已下载的应用 → 开启 `SimCity Agent Gesture Service`**（仅监听 `typeWindowStateChanged` 并用于注入归一化手势）。
3. **通知权限（Android 13+ 建议）**：
   - 在 App 内点击“授予通知权限”，确保前台服务常驻通知实时摘要（seq、分辨率与横/竖屏、KB、HTTP 状态码、耗时及下次等待时间）正常显示。
4. **屏幕录制授权（必需，Android 14+ 避坑）**：
   - 点击“授权并启动录屏服务”后，在系统弹窗中务必选择 **“整个屏幕（Entire screen）”**，切勿选择“单个应用”，否则切入游戏后无法采集游戏画面。
   - 授权期间单次 Token 长期复用；若锁屏或系统通知栏手动中止录屏，App 会自动停止循环，重新点击授权即可恢复。
5. **悬浮窗权限、OLED 浮层与悬浮状态胶囊（可选）**：
   - 仅当需要开启 **OLED 全黑防烧屏浮层** 或 **悬浮状态胶囊** 时，才需授予 `SYSTEM_ALERT_WINDOW`；两项均可独立开关，关闭或未授权时绝不阻塞主流程。
   - 开启后每次抓帧前会在主线程**同步隐藏两层浮层并等待 `60ms`**，抓帧结束后在 `finally` 中立即恢复并刷新状态，确保游戏截图零污染。
6. **电池优化白名单（长时挂机建议）**：
   - **设置 → 应用 → SimCity Agent → 电池 → 不受限制**，防止息屏或移动网络切换时被系统后台查杀。

### 4.1 连接体检、状态胶囊与 5 秒单次采图

- **顶部连接状态卡**：实时展示解析后的目标 Host（URL 非法时标红）、前 4 后 4 位脱敏 Token 掩码与状态灯；点击 **“一键测试连接”** 将在 `Dispatchers.IO` 依次探测 `GET /health`（测 RTT 与 TLS/端口可达性）和 `GET /v1/status`（精确区分 401/403 鉴权失败与全链路正常，并展示已启用模板数及 `saved_frames_count`）。点击 **“打开服务端控制台”** 可直接用系统浏览器打开 `<baseUrl>/console`。
- **5 秒后单次采图上传**：授权录屏并配置 URL/Token 后，点击该按钮并在 5 秒内切入游戏，应用级协程将自动执行一次“避让隐藏 → 抓帧 → 上传 `/v1/agent/tick`”，回执同步显示在状态胶囊、通知栏、主页缩略图（标注宽×高与横/竖屏，便于一眼识别废片）及最近 20 条历史中，**不执行屏幕点击/拖拽动作也不进入长循环**，适合零风险补采 720p 游戏样张。

### 4.2 手机采图工作台（Task #3）

服务端更新后，点 App 里的「打开服务端控制台」或在手机浏览器访问 `https://<你的服务地址>/console`。已具备该按钮的 App 无需重新安装。页面和脚本从本机服务加载，私有数据由 `/v1/admin/*` 提供。管理操作与 App 共用 `API_TOKEN`，持有它就能查看和删除样张，请勿分享。只通过 HTTPS 或本机回环地址调试，令牌只在当前页面内存中使用，请勿放进网址。

1. **采一张图。** 配置独立的 `DEBUG_SAVE_FRAMES_DIR` 与正数上限。确认保存开启、容量有余、连续循环停止，再用 App 的单次采图切入游戏。刷新后检查缩略图、时间、尺寸和体积。上传成功仅表示服务收到请求，仍需核对新图是否保存。
2. **整理样张。** 暂停只阻止新图写入，旧样张仍可浏览。单个服务进程（`--workers 1`）内开关立即生效，重启后以环境配置为准。停写时 `/v1/status` 沿用 v1 约定返回 0 张。删除单张会永久移除原图，先检查选中项再确认。
3. **框选特征。** 选择对应模板，在原图上拖动，或输入原图像素。虚线表示已有搜索区域，选框必须落在其中。界面拒绝纯色和越界框，最小 4 × 4 像素。保存后显示同图得分，此值仅检验裁剪与匹配流程。
4. **换图回放。** 选择另一张有效样张及一张不应命中的画面，分别核对命中框、计划点击、拖拽方向和 JSON。每次使用新的内存数据库并关闭外部视觉模型，不改变设备序号、计时器或手机画面。现有 P3 在缺少商品模板时可能使用默认坐标，回放会明确提示。看到提示请先补图，勿开启自动循环。

**模板与恢复。** 草稿保存在 `TEMPLATES_DIR/.console/templates.json` 和同目录的带版本 PNG 中。回放叠加草稿，同名草稿优先。在线 `tick` 仍使用原有配置。确认替换时保留原 PNG 和 `before-*.json`，如需恢复，暂停编辑、备份草稿目录，再把目标旧清单复制为该目录的 `templates.json`。定期检查草稿占用，样张数量上限只适用于 WebP。请勿提交私人图片、配置或密钥。

**升级核对。** 记录旧提交，备份配置、Caddyfile、状态库及模板。部署批准的版本并重启单进程服务。使用旧 Caddy 规则时，对照部署脚本核实 `/console`、`/console/*` 和 `/v1/admin/*` 的放行范围，验证配置再重载。确认健康检查成功，未授权管理请求返回 401，手机可以完成上述四步。异常时恢复旧应用版本与代理配置，重启并复查 `/health` 和 `/v1/status`。本次没有数据库迁移。

## 5. `assets/templates/` 截图采集与命名规范

### 5.1 基准分辨率与采集方法

1. 在真机上开启录屏服务，切入《模拟城市：我是市长》（横屏），可使用 App 内的 **“5 秒后单次采图上传”**（配合服务端 `DEBUG_SAVE_FRAMES_DIR` 直接将 720p WebP 样张落盘至 VPS）或 **“本地 5 秒延迟拖拽测试”**（`Android/data/com.simcity.agent/files/captures/selftest_*.webp`）获取同源采帧原图（默认长边 `<= 720px`，典型横屏分辨率为 `720x324`）。
2. **务必直接基于 720p 采帧图裁切 UI 图标模板**（存为 `.png`），不要从 1080p/2K 原始系统截屏直接裁切，避免模板与运行帧尺度不一致导致匹配得分偏低。
3. 将裁切好的模板图片放入 `python-brain/assets/templates/`，并在 [`python-brain/assets/templates/templates.json`](python-brain/assets/templates/templates.json) 中核对文件名、阈值与可选归一化 `roi: [x1, y1, x2, y2]`。

### 5.2 标准模板名称与优先级映射

| 模板 `name` | 默认文件名 | 优先级 | 建议 `roi` | 用途 |
| :--- | :--- | :--- | :--- | :--- |
| `network_retry` | `network_retry.png` | P0 | `[0.25, 0.35, 0.75, 0.75]` | 断网重连弹窗重试按钮 |
| `close_x` | `close_x.png` | P1 | `[0.70, 0.02, 0.99, 0.30]` | 限时礼包/活动弹窗右上角关闭叉号 |
| `daily_bonus` | `daily_bonus.png` | P2 | `null` | 每日奖励/宝箱图标（配合 SQLite 24h 冷却） |
| `tax_bubble` | `tax_bubble.png` | P2 | `null` | 主城市政厅税收气泡 |
| `production_panel` | `production_panel.png` | P3 | `[0.0, 0.50, 1.0, 1.0]` | 工厂/商店 2D 生产面板底部特征 |
| `free_slot` | `free_slot.png` | P3 | `[0.15, 0.25, 0.85, 0.65]` | 生产队列空闲槽位（拖拽落点） |
| `prod_item` | `prod_item.png` | P3 | `[0.05, 0.60, 0.95, 0.98]` | 货架待排产原料/商品（拖拽起点） |
| `next_arrow` | `next_arrow.png` | P3 | `[0.65, 0.02, 0.98, 0.28]` | 顶部右侧切换箭头（`>`，2D 遍历同类建筑） |

> 若某模板图片尚未采集，启动时 `TemplateMatcher` 会安全跳过缺失文件并记录在 `missing_files` 中，不会影响服务启动。
