# AGENTS.md — SimCity Auto 双代理调控与协作规范

本项目（`Tristan423/antigravity-staff`）长期采用 **三方闭环协作模式**，所有新会话启动前必须先读取并严格遵守本文件与 Google Drive 调度文档。

## 1. 角色分工

- **Gemini（架构与调控端）**：负责架构推演、任务拆解、验收复审，并维护 Google Drive 中的总规范与滚动任务单。
- **Antigravity（工程执行端）**：负责读取任务单并在 GitHub 仓库实现代码、运行单元测试、提交 Pull Request 与跟踪 CI，完工后回写交接单。
- **用户（最终决策与实机端）**：负责审批合入 PR、执行 VPS/真机验证，并触发下一轮任务流转。

## 2. Google Drive 三文件唯一事实来源（`antigravity-staff-drive` 根目录）

每次开工前必须通过已连接的 Google Drive 工具检查 `antigravity-staff-drive` 根目录下的三个核心文档：

1. **`simcity-auto-SPEC`**：长期架构总规范（只读参考，除非当前任务单明确授权修订；已同步至仓库根目录 `SPEC.md`）。
2. **`simcity-auto-TASK`**：唯一任务派发与调控流程文档（由 Gemini 维护，**每次启动必读**，仅执行当前激活任务，严禁擅自提前开发后续队列任务）。
3. **`simcity-auto-HANDOFF`**：唯一阶段交接回执单（由 Antigravity 每次完工后**原地覆盖更新**）。

### Drive 目录治理红线

- **原地更新、严禁新建副本**：更新交接单时必须直接覆盖编辑已有的 `simcity-auto-HANDOFF`，严禁在目录内新建同名副本或零散汇报文档。
- **完全忽略 `_archive/` 目录**：过期或重复文件由 Gemini 移入子目录 `_archive/`；执行任务时必须完全忽略 `_archive/` 内的全部内容，且不得擅自删除 Drive 文件（除非任务单明确授权）。

## 3. 代码工程与安全红线

- 始终基于最新 `main` 拉取新分支开发，推送后创建指向 `main` 的 Pull Request（切勿直接向 `main` 强推）。
- 严禁向仓库提交任何真实 Token、密钥、keystore、个人服务器 IP 或调试生成的临时截屏。
- 推送前必须在沙箱跑通 `python-brain` 的 `pytest -v`；改动 `android-agent` 时必须确保纯 JVM 单测与 GitHub Actions 双 Job（`python-brain-test` + `android-agent-build`）全部绿灯。

## 4. 强制交接回写与停机等待

- 每轮任务完成或遇到阻塞时，必须同步更新仓库根目录 `HANDOFF.md`，并**原地覆盖更新** Drive 的 `simcity-auto-HANDOFF`（控制在 **10 行以内**，包含：任务编号、分支/Commit Hash、PR 链接、单测结果、Actions Run 链接、相对 SPEC 的微调、阻塞项或下一步建议）。
- 回写完成后**立即停机待命**，等待用户与 Gemini 验收并激活下一条任务。
