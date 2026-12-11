# HyperPortal — HyperOS 4 任意门 Root 模块

基于 **LSPosed + Miuix (Compose)** 构建的 HyperOS 4 跨应用任意门模块，面向具备 Root 权限的设备，综合荣耀任意门的语义理解与双侧悬停交互、以及 OV 的丝滑跟手体验。

## 核心特性

1. **双侧开门 + 松手悬停**：支持屏幕左/右两侧呼出任意门，拖入后可松手悬停继续选择，避免单手跨度过大或死按屏幕。
2. **两级异步意图路由**：
   - **Stage 1（< 30ms 本地规则）**：毫秒级匹配淘口令、京东口令、链接、地址、图片/GIF，立刻弹出侧边栏无时延。
   - **Stage 2（异步多模态 AI 语义提纯）**：支持配置 OpenAI / Gemini / DeepSeek 兼容接口，解析多地址真实目的地、模糊购物需求，并支持整屏截图投喂与行动卡片（Action Card）。
3. **HyperOS 4 自由小窗直达**：在 `system_server` 中拦截模块发出的小窗标记，反射调用 `MiuiMultiWindowUtils`（兜底 AOSP `WINDOWING_MODE_FREEFORM`）以自由小窗拉起目标 App。
4. **底层内容抓取（LSPosed）**：Hook 常见 `TextView` / `ImageView` 长按拖拽，绕过部分 App（如小红书）的长按保存限制。
5. **纯原生 Miuix UI**：严格遵循 HyperOS 设计规范（Miuix `0.9.3`），无 Material3 混用。

## 启用步骤

1. 使用 Android Studio 或命令行构建安装：`./gradlew assembleDebug`
2. 在 **LSPosed** 中启用 **HyperPortal**，勾选默认作用域（`系统框架 (android)`、`系统界面 (com.android.systemui)` 以及需要增强抓取的 App，如微信、小红书、网易云音乐等）。
3. 重启设备（或软重启系统框架）。
4. 打开 HyperPortal，授予「悬浮窗权限」，在「AI 与设置」中按需配置大模型 API，即可在任意页面长按拖拽或通过总览页测试区体验。
