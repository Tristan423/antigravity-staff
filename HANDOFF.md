# HANDOFF — VPS 一键快速部署脚本（Debian 12+）

- **分支 / Commit**：`chore/vps-quick-deploy` @ `cd5e8db`（基于已合入 PR #4 的 `main`）
- **静态检查与单测**：`bash -n` 与 `shellcheck -S style` 零告警通过；`python-brain` `pytest -v` 67 passed（本地 2.16s / CI Python 3.11 0.64s）；`android-agent` 既有 25 项 JVM 单测与 Debug APK 编译未受破坏
- **核心交付**：新增可执行幂等脚本 `python-brain/scripts/deploy_vps.sh`（严格对齐 `app/config.py` 的 `API_TOKEN` 与 `DB_PATH` 环境变量，支持 `REPO_DIR`/`DATA_DIR`/`APP_PORT`/`HTTPS_PORT`/`DOMAIN`/`API_TOKEN` 覆写、多源公网 IPv4 探测拼装 `*.sslip.io`、保留已有 `.env` 并设 `600` 权限、配置仅监听 `127.0.0.1` 的 `simcity-brain.service`、自动备份既有 Caddyfile 并配置仅放行 `GET/HEAD /health` 与 `POST /v1/agent/tick` 且其余 `abort` 的 `8443` HTTPS 代理）；同步在 `README.md` 补充 3.3 节“更换 VPS 一键部署与迁移”。
- **GitHub Actions 状态**：Run `48811354186` 双 Job 全绿（`python-brain-test` 17s、`android-agent-build` 1m15s），产物 `simcity-agent-debug-17`（`app-debug.apk`，4,126,618 bytes）已上传。
- **验收链接**：https://github.com/Tristan423/antigravity-staff/actions/runs/48811354186
- **阻塞项 / 状态**：无阻塞，等待验收与 PR 合入。
