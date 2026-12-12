# HyperPortal — HyperOS 4 任意门 Root 模块

基于 **LSPosed (libxposed API 102) + Miuix (Compose)** 构建的 HyperOS 4 跨应用任意门模块，面向具备 Root 权限的设备。接入系统传送门抓取与底层指针接管，实现长按即提、单指连续拖拽、高刷可滚动实时磨砂玻璃侧边栏与多应用自由小窗直达。

## 核心特性

1. **Modern libxposed API 102 架构**：
   - 采用 `META-INF/xposed/*` 现代模块声明与 `XposedServiceHelper` 远程配置同步，兼容最新 LSPosed（无 legacy API 警告）。
2. **双阶段可中断长按触发 + 超级小爱流光光圈**：
   - 接入 `com.miui.contentextension` 精准获取长按文字/图片内容及实际组件边界。
   - 先保留目标 App 原生长按菜单，同时在内容外框亮起可中断的流光充能光圈；移动手指或提前松手立即取消，充能完成后无缝接管触摸。
3. **高刷可滚动磨砂玻璃侧边栏 + 单指连续拖拽**：
   - 在 `system_server` 拦截指针事件并动态接管，长按充能完毕无需松手即可直接单指拖拽卡片到侧边栏。
   - 侧边栏采用同心圆角实时硬件磨砂模糊（`Window.setBackgroundBlurRadius()`，兼容 HyperLight SFG），支持 `Choreographer` 同步屏幕刷新率、拖出侧边栏上下边缘仍可渐进加速滚动，以及上下边缘渐隐裁剪，无常驻前台通知。
4. **跨应用自由小窗直达（含 Gemini 两跳接力与搜词自动填充）**：
   - 在 `system_server` 中通过 `MiuiMultiWindowUtils`（兜底 AOSP Freeform）以自由小窗拉起目标 App。
   - 专门修复了 `com.google.android.apps.bard` → `com.google.android.googlequicksearchbox` 两跳接力中的 `callingPackage` 与 URI 授权保持，支持图文拖入 Gemini 自动填充。
   - 支持淘宝、京东、拼多多、网易云音乐、高德地图等场景直达搜词/导航并自动填入搜索内容。
5. **纯原生 Miuix UI**：
   - 严格遵循 HyperOS 设计规范（Miuix Compose），内置应用黑名单、长按阈值、侧边栏位置与路由规则管理。

## 构建与启用

1. 使用 Android Studio 或命令行构建：
   ```bash
   ./gradlew assembleDebug
   ```
2. 在 **LSPosed** 中启用 **HyperPortal**，勾选作用域：
   - `系统框架`（`system`）
   - `传送门`（`com.miui.contentextension`）
   - 以及需要增强抓取的第三方应用（如需要）。
3. 重启设备以使系统框架与传送门 Hook 生效。
4. 打开 HyperPortal，授予「悬浮窗权限」，即可在任意支持长按识别的页面长按拖拽体验。
