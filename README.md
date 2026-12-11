# SimCity Auto (`antigravity-staff`)

SimCity BuildIt 端云分离低功耗自动化框架（薄 Android APK 终端 + FastAPI Python 大脑）。完整工程规范以根目录 [`SPEC.md`](SPEC.md) 为唯一事实来源。

## 目录结构

- `android-agent/`：Kotlin 薄壳执行终端（Gradle Kotlin DSL，MinSDK 26 / TargetSDK 35）
- `python-brain/`：FastAPI 决策与状态服务（Python 3.11+，Pydantic v2）
- `.github/workflows/build-apk.yml`：Python 单测与 Android Debug APK 自动编译流水线

## 本地快速验证（Phase 1）

### `python-brain`

```bash
cd python-brain
pip install -e ".[dev]"
pytest -v
```

### `android-agent`

```bash
cd android-agent
gradle :app:testDebugUnitTest
gradle :app:assembleDebug
```

产物输出路径：`android-agent/app/build/outputs/apk/debug/app-debug.apk`（也可直接在 GitHub Actions 产物中下载）。

## 实机权限说明（后续 Phase 2 联调）

1. **无障碍服务**：系统设置 → 无障碍 → 开启 `SimCity Agent Gesture Service`（用于注入归一化坐标手势）。
2. **屏幕录制授权**：运行时授权 `MediaProjection` 前台服务（Android 14+ 需先启前台服务再获取投影）。
3. **通知权限**：Android 13+ 授予通知权限以保持前台服务状态可见。
4. **悬浮窗权限（可选）**：仅启用 OLED 全黑防烧屏浮层时授予 `SYSTEM_ALERT_WINDOW`。
