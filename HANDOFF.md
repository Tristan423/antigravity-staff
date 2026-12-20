# HANDOFF — 同源样张采集开关（`DEBUG_SAVE_FRAMES_DIR`）

- **分支 / Commit**：`feat/debug-frame-capture` @ `e4d1c22`（基于已合入 PR #5 的 `main`）
- **单测验证**：`python-brain` `pytest -v` 70 passed（本地 1.49s / CI Python 3.11 0.78s，新增 3 项用例覆盖默认关闭不写盘、环境变量加载、原样 WebP 落盘与 `DEBUG_SAVE_FRAMES_MAX` 上限保护、重复 `seq_id`/无效帧过滤及 I/O 异常降级）；`android-agent` 既有单测与 Debug APK 编译未受破坏
- **核心交付**：在 `python-brain/app/config.py` 与 `.env.example` 新增 `DEBUG_SAVE_FRAMES_DIR`（默认 `""`）和 `DEBUG_SAVE_FRAMES_MAX`（默认 `50`）；在 `POST /v1/agent/tick` 校验幂等且成功解码有效帧后，加锁自动建目录并将原始 WebP 字节落盘为 `<device_id>_<seq_id>_<timestamp_ms>.webp`（含 `device_id` 路径安全清洗、达到 `.webp` 数量上限自动停写、写入异常仅记录 warning 不中断主流程）。
- **GitHub Actions 状态**：Run `50632837503` 双 Job 全绿（`python-brain-test` 20s、`android-agent-build` 54s），产物 `simcity-agent-debug-21`（`app-debug.apk`，4,126,621 bytes）已上传。
- **验收链接**：https://github.com/Tristan423/antigravity-staff/actions/runs/50632837503
- **阻塞项 / 状态**：无阻塞，已创建 PR 待合入。
