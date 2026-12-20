# HANDOFF — Task #1 只读核验与待命（`DEBUG_SAVE_FRAMES_DIR` 已合入 `main`）

- **任务编号**：Task #1（同源 720p 样张采集开关只读核验；已确认长期遵守《双代理调控管理流程》，将于下次代码 PR 补充 `AGENTS.md`）
- **分支 / Commit**：`main` @ `3e53969`（合入 `feat/debug-frame-capture` @ `e4d1c22` / `3c94f8f`，无代码改动）
- **PR 链接**：https://github.com/Tristan423/antigravity-staff/pull/6 （已合入）
- **单测结果**：`python-brain` `pytest -v` 70 passed（本地 1.57s）；`android-agent` 25 项 JVM 单测与 Debug APK 编译正常
- **Actions Run**：https://github.com/Tristan423/antigravity-staff/actions/runs/50633229316 （`main` 双 Job 全绿：`python-brain-test` 21s、`android-agent-build` 63s，产物 `simcity-agent-debug-24`）
- **安全边界核验**：`DEBUG_SAVE_FRAMES_DIR` 默认空不写盘、`DEBUG_SAVE_FRAMES_MAX` 默认 50 上限停写、`device_id` 正则清洗 + `is_relative_to` 防路径穿越、写盘异常仅记 warning 不阻断 `/v1/agent/tick` 均已生效
- **相对 SPEC 微调**：无协议变更（仅新增服务端可选调试环境变量，未改动 `Protocol v1` 与客户端行为）
- **阻塞项 / 下一步**：无阻塞，已停机待命；下一步由用户在 VPS 执行 `git pull`、临时开启 `DEBUG_SAVE_FRAMES_DIR` 采集同源 720p WebP 样张后激活 Task #2
