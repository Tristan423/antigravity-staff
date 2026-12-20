# HANDOFF — Task #2 端云连接体检、抓帧状态胶囊、单次采图与 `AGENTS.md`

- **任务编号**：Task #2（端云连接体检、悬浮状态胶囊、5 秒单次采图上传与 `AGENTS.md` 落地）
- **分支 / Commit**：`feat/observability-hud-status` @ `0e2f188`（基于最新 `main` @ `665ef10`）
- **PR 链接**：https://github.com/Tristan423/antigravity-staff/pull/8 （待合入）
- **单测结果**：`python-brain` `pytest -v` 72 passed（本地 2.96s / CI 0.77s）；`android-agent` `:app:testDebugUnitTest` 33 passed（新增 8 项纯 JVM 单测）；`deploy_vps.sh` `bash -n` 与 `shellcheck -S style` 零告警
- **Actions Run**：https://github.com/Tristan423/antigravity-staff/actions/runs/50638980724 （双 Job 全绿：`python-brain-test` 20s、`android-agent-build` 1m6s，APK 产物 `simcity-agent-debug-28` 4,187,195 bytes）
- **核心交付**：新增 `AGENTS.md`、鉴权 `GET /v1/status`、更新 `deploy_vps.sh` Caddy 白名单；安卓端新增顶部连接状态卡（Host/4+4 Token 脱敏/一键体检/控制台入口）、`StatusHudOverlay` 与 `OledShieldOverlay` 统一 60ms 抓帧避让、通知栏摘要、最新帧缩略图与最近 20 条回执及 5 秒单次采图上传
- **相对 SPEC 微调**：保持 `Protocol v1`（`GET /health` 与 `POST /v1/agent/tick`）100% 兼容；新增只读 `GET /v1/status`、端侧共享单调持久化 `seq_id`，Caddy 预放行 Task #3 `/console` 与 `/v1/admin/*`
- **阻塞项 / 下一步**：无阻塞，已停机待命；合入 PR #8 后由用户在 VPS 拉取更新并重载 Caddy，手机安装 `simcity-agent-debug-28` 验证体检与单次采图，随后激活 Task #3
