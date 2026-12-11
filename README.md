# HyperPortal — HyperOS 4 任意门 Root 模块

基于 **LSPosed + Miuix (Compose)** 构建的 HyperOS 4 跨应用任意门模块，面向具备 Root 权限的设备。接入系统传送门抓取与底层指针接管，实现长按即提、单指连续拖拽、实时硬件磨砂玻璃侧边栏与多应用自由小窗直达。

## 核心特性

1. **双阶段可中断长按触发 + 超级小爱流光光圈**：
   - 接入 `com.miui.contentextension` 精准获取长按文字/图片内容及实际组件边界。
   - 先保留目标 App 原生长按菜单，同时在内容外框亮起可中断的流光充能光圈；移动手指或提前松手立即取消，充能完成后无缝接管触摸。
2. **单指连续拖拽 + 实时硬件磨砂玻璃材质**：
   - 在 `system_server` 拦截指针事件并动态接管，长按充能完毕无需松手即可直接单指拖拽卡片到侧边栏。
   - 侧边栏与拖起文字卡片均使用 Android 原生 `Window.setBackgroundBlurRadius()` 硬件实时磨砂模糊（并兼容 HyperLight SFG 材质联动），无常驻前台通知。
3. **跨应用自由小窗直达（含 Gemini 两跳接力）**：
   - 在 `system_server` 中通过 `MiuiMultiWindowUtils`（兜底 AOSP Freeform）以自由小窗拉起目标 App。
   - 专门修复了 `com.google.android.apps.bard` → `com.google.android.googlequicksearchbox` 两跳接力中的 `callingPackage` 与 URI 授权保持，支持图文拖入 Gemini 自动填充。
4. **本地意图路由 + 异步 AI 扩展**：
   - 内置微信、小红书、淘宝、京东、闲鱼、拼多多、抖音、网易云音乐、酷安、大众点评、DeepSeek、豆包、Gemini、QQ、小米笔记等常用应用路由规则。
   - 支持系统划词菜单（`ACTION_PROCESS_TEXT`）、侧边栏手势呼出及可选大模型语义卡片。
5. **纯原生 Miuix UI**：
   - 严格遵循 HyperOS 设计规范（Miuix Compose），内置应用黑名单、长按阈值、侧边栏位置与路由规则管理。

## 构建与启用

1. 使用 Android Studio 或命令行构建安装：
   ```bash
   ./gradlew assembleDebug
   ```
2. 在 **LSPosed** 中启用 **HyperPortal**，勾选作用域：
   - `系统框架`（`android`）
   - `传送门`（`com.miui.contentextension`）
   - 以及需要增强抓取的第三方应用（如需要）。
3. 重启设备以使系统框架与传送门 Hook 生效。
4. 打开 HyperPortal，授予「悬浮窗权限」，即可在任意支持长按识别的页面长按拖拽体验。
