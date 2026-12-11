# HyperPortal（HyperOS 4 任意门 Root 模块）— AGY 接力开发计划书

> 面向 Antigravity (AGY) 的工程交接与迭代指南。项目位置：`D:\Workspace\Projects\HyperPortal`

---

## 1. 项目定位与核心设计原则

- **目标平台**：HyperOS 4（Android 15/16+）+ Root（LSPosed API 93+）。
- **UI 规范**：严格使用 **Miuix Compose**（`top.yukonga.miuix.kmp:miuix-ui` / `miuix-preference`），**严禁混用 Material3 组件**。
- **核心交互准则**：
  1. **双侧开门 + 边缘触发条 + 松手悬停**：支持长按拖拽呼出，也支持屏幕左/右边缘轻量触发条轻点/内滑呼出「剪贴板 + 一键截屏识屏」。
  2. **零延迟两级异步路由**：
     - **Stage 1（< 30ms）**：本地正则与已安装应用优先排序，立刻弹出侧边栏。
     - **Stage 2（异步）**：多模态 LLM 提纯复杂语义与整屏截图，平滑刷新推荐排序与顶部 **AI 行动卡片**。
  3. **自由小窗直达**：在 `system_server` 中拦截模块专属 Intent Extra，强制以 HyperOS 原生自由小窗（Freeform）拉起目标 App。

---

## 2. 已完成能力清单

| 模块 | 文件路径 | 已实现能力 |
| :--- | :--- | :--- |
| **LSPosed 入口** | `xposed/HyperPortalEntry.kt` | 模块激活自检 (`isModuleActivated`)、黑名单过滤、分发系统框架/传送门/第三方 App Hook |
| **系统框架 Hook** | `xposed/SystemServerHook.kt` | `ActivityStarter.executeRequest` 写回 `SafeActivityOptions` 强制 Freeform、`BackgroundActivityStartController` BAL 放行、`AppsFilter` 包可见性放行 |
| **底层内容抓取** | `xposed/ContentCaptureHook.kt` | `WeakHashMap` 独立触摸状态、防冲突 `ACTION_CANCEL`、Glide `GifDrawable` 原始动图保留、通过 `PortalBridgeProvider` 跨应用安全写图与触发 |
| **传送门联动** | `xposed/MiuiContentExtensionHook.kt` | 监听 `com.miui.contentextension` 启动并提取文本 Extra 导入 HyperPortal |
| **跨应用安全桥** | `core/PortalBridgeProvider.kt` | 统一写入 `cacheDir/portal_images/` 并直接进程内直连 `PortalOverlayService.openFromBridge` |
| **Root 截屏识屏** | `core/RootScreenCapture.kt` | `su -c screencap -p` 内存流解码缩放并写入缓存，支持全局一键识屏 |
| **意图路由引擎** | `core/IntentRouter.kt` | 8 大类 19 个内置规则 + 自定义规则、已安装应用权重过滤、Stage 2 合并与 URL 编码 |
| **多模态 AI 引擎** | `core/AiAssistantEngine.kt` | OpenAI 兼容接口（文本 + Base64 整图）、鲁棒 JSON 提取、`testConnection()` 测通、无 Key 离线兜底 |
| **小窗启动器** | `core/HyperFreeformLauncher.kt` | 修复 `MiuiMultiWindowUtils` 目标包名传入、Android 14+ BAL 选项、安全 Scheme 白名单 `launchDirectUri` |
| **双侧悬浮门** | `overlay/PortalOverlayService.kt` | 边缘触发条（可调高度）、滑入动画、点外部关闭、图片缩略图预览、AI 加载/直达/重试、一键截屏与复制 |
| **Miuix 设置台** | `ui/MainActivity.kt`、`ui/screens/*.kt` | 总览（LSPosed/悬浮窗/Root 状态 + 边缘条开关 + 截屏测试）、路由规则（新增/JSON 导入导出/删除）、设置（AI 测通 + 防误触黑名单管理） |
| **JVM 单元测试** | `app/src/test/java/com/hyperportal/core/*Test.kt` | 覆盖 `IntentRouter` 匹配/降权/合并与 `AiAssistantEngine` JSON 解析/离线启发式 |

---

## 3. 剩余真机联调清单（需连接 HyperOS 实机）

1. **安装测试包**：`adb install -r app/build/outputs/apk/debug/app-debug.apk`，在 LSPosed 中勾选作用域并重启系统框架。
2. **验证 `SystemServerHook` 日志**：通过 `adb logcat -s LSPosed-Bridge` 确认以下三条均无异常：
   - `HyperPortal.SystemServer: ActivityStarter freeform hook installed`
   - `HyperPortal.SystemServer: BackgroundActivityStartController hook installed`
   - `HyperPortal.SystemServer: AppsFilter... visibility hook installed`
3. **验证核心闭环**：
   - 边缘条点击「截屏」→ 确认 Root 截屏与多模态 AI 识别正常；
   - 微信/小红书内长按文字或图片横滑 → 确认图片正常显示缩略图且能小窗转发；
   - 逐一实测高德/淘宝/京东/小红书/B 站 DeepLink 在当前 HyperOS 版本下是否正常直达。

---

## 4. 关键环境备忘

- **本地工具链**：`compileSdk = 37`、`AGP = 9.4.0`、`Kotlin = 2.4.10`、`Miuix = 0.9.4-rc01`、`JDK 17`（`D:\Workspace\Envirment\jdk-17.0.20.1+1`）、`Android SDK`（`D:\Workspace\Envirment\Android\Sdk`）。
- **UI 约束**：严禁引入 `androidx.compose.material3.*` 或 `material-icons-extended`。
