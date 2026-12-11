# HyperPortal（HyperOS 4 任意门 Root 模块）— AGY 接力开发计划书

> 面向 Antigravity (AGY) 的工程交接与迭代指南。项目位置：`D:\Workspace\Projects\HyperPortal`

---

## 1. 项目定位与核心设计原则

- **目标平台**：HyperOS 4（Android 15/16+）+ Root（LSPosed API 93+）。
- **UI 规范**：严格使用 **Miuix Compose**（`top.yukonga.miuix.kmp:miuix-ui` / `miuix-preference`），**严禁混用 Material3 组件**（`Button`、`Dialog`、`Card`、`SwitchPreference`、`TopAppBar`、`NavigationBar` 全部使用 `top.yukonga.miuix.kmp.*`）。
- **核心交互准则（融合荣耀任意门 + OV 丝滑体验）**：
  1. **双侧开门 + 松手悬停**：支持屏幕左/右任意边缘呼出；拖入侧边栏后可松手悬停，自由滑动或点击目标 App，无需全程死按。
  2. **零延迟两级异步路由**：
     - **Stage 1（< 30ms）**：本地正则与类型匹配，立刻弹出侧边栏，零开门卡顿。
     - **Stage 2（异步 200~800ms）**：调用多模态 LLM 提纯复杂语义（如多地址真实目的地、模糊购物需求、整屏截图），平滑刷新推荐排序与顶部 **AI 行动卡片**。
  3. **自由小窗直达**：在 `system_server` 中拦截模块专属 Intent Extra，强制以 HyperOS 原生自由小窗（Freeform）拉起目标 App，查完/点完即走。

---

## 2. 当前已完成的基础设施（MVP 骨架）

| 模块 | 文件路径 | 已实现能力 |
| :--- | :--- | :--- |
| **LSPosed 入口** | `xposed/HyperPortalEntry.kt` | 模块激活自检 (`isModuleActivated`)、按 `XSharedPreferences` 黑名单过滤宿主进程 |
| **系统框架 Hook** | `xposed/SystemServerHook.kt` | Hook `ActivityStarter.executeRequest`，识别小窗标记并注入 `WINDOWING_MODE_FREEFORM (5)`，剥离私有 Extra |
| **底层内容抓取** | `xposed/ContentCaptureHook.kt` | Hook `View.dispatchTouchEvent`，长按 (>420ms) + 横向拖拽读取 `TextView` 文本或 `ImageView` 内存 `Bitmap`，绕过 App 禁保存限制 |
| **意图路由引擎** | `core/IntentRouter.kt` | 内置 8 大类 19 个高频路由规则（高德/百度/携程/飞猪/淘宝/京东/拼多多/美团/饿了么/B站/爱奇艺/优酷/QQ音乐/番茄/小红书/知乎/微信/浏览器/AI）与 Stage 2 合并逻辑 |
| **多模态 AI 引擎** | `core/AiAssistantEngine.kt` | OpenAI 兼容接口（支持文本与 Base64 整图），内置结构化 JSON 提示词与无 Key 离线多地址启发式兜底 |
| **小窗启动器** | `core/HyperFreeformLauncher.kt` | 优先反射 `android.util.MiuiMultiWindowUtils.getActivityOptions`，兜底 AOSP `launchBounds` + Freeform 模式；支持 `FileProvider` 传图与口令自动剪贴板写入 |
| **双侧悬浮门** | `overlay/PortalOverlayService.kt` | 前台服务托管 `TYPE_APPLICATION_OVERLAY` 悬浮侧边栏，支持左右切换、悬停锁定、AI 行动卡片异步渲染 |
| **Miuix 设置台** | `ui/MainActivity.kt`、`ui/screens/*.kt` | 总览（激活状态、悬浮窗授权、交互开关、**实时文案呼出测试区**）、路由规则开关页、Hook 与 AI API 配置页 |

---

## 3. AGY 接力任务清单（按优先级排序）

### P0：验证编译与真机闭环联调
1. 确认 `app/build/outputs/apk/debug/app-debug.apk` 成功生成并安装到测试机（HyperOS 4 + LSPosed）。
2. **真机调优 `SystemServerHook.kt`**：
   - 在 HyperOS 4 实机上验证 `ActivityStarter.executeRequest` 字段名与 `MiuiMultiWindowUtils.getActivityOptions` 签名；
   - 补充确认 `PortalOverlayService` 在后台拉起第三方 App 时是否被 HyperOS 后台启动拦截（BAL），必要时在 `ActivityStarter` / `BackgroundActivityStartController` 放行 `callingPackage == "com.hyperportal"`。
3. **真机调优 `ContentCaptureHook.kt`**：
   - 实测微信聊天气泡（RecyclerView 子 View 结构）、小红书图片详情页（手势冲突）和网易云播放页，优化命中目标与防误触阈值。

### P1：高价值交互与抓取补全（对标视频评测满分项）
1. **全局边缘手势 & 圈选截屏 OCR（「一键转文字」）**
   - 在 `system_server` 注册全局指针/指关节或由模块提供悬浮球手势入口；
   - 触发后调用系统截屏（`ScreenCapture.captureDisplay` 或 Root `screencap`）拿到整屏画面，弹出圈选蒙层；
   - 接入端侧 **ML Kit 中文识别 / PaddleOCR**，圈选后直接提供「一键转文字」与「整图拖入任意门」。
2. **Live Photo / GIF 动图原格式保留**
   - 针对小红书/微博动图，在 `ContentCaptureHook` 中补充 Hook 图片加载框架（Glide `GifDrawable` / Fresco `AnimatedImage`）以导出原始 `.gif` 文件，而非压缩成静态 `.jpg`。
3. **联动 HyperOS 原生传送门 (`com.miui.contentextension`)**
   - 逆向分析 `com.miui.contentextension` 触发后的内容提取结果，作为辅助内容源导入 HyperPortal，快速获得系统级分词与冷门 App 视图树适配。

### P2：路由生态与用户体验完善
1. **AI 行动卡片升级（Compose Overlay）**
   - 目前 `PortalOverlayService` 使用原生 `LinearLayout` 保证轻量与零延迟；可将「AI 行动卡片详情弹窗」（路线耗时预览 + 一键导航、餐厅/酒店推荐跳转、美团套餐直达）接入 `ComposeView` + `MiuixTheme`，提供统一视觉体验。
2. **自定义 JSON 路由规则导入/导出 & 应用黑名单管理页**
   - 在 `RoutesScreen` 增加「新增 / 导入 JSON 规则」弹窗（使用 `OverlayDialog`）；
   - 在 `SettingsScreen` 增加「防误触黑名单应用列表」选择器（读取已安装应用列表，支持屏蔽游戏与全屏播放器）。
3. **跨 App 图搜适配增强**
   - 验证淘宝、拼多多、小红书、浏览器在收到 `ACTION_SEND (image/*)` 时是否直接进入识图页；对不支持标准 Share Intent 的 App，补充对应的深度链接或辅助点击方案。

---

## 4. 关键环境与踩坑备忘

- **本地工具链**：`compileSdk = 37`、`AGP = 9.4.0`、`Kotlin = 2.4.10`、`Miuix = 0.9.4-rc01`、`JDK 17`（`D:\Workspace\Envirment\jdk-17.0.20.1+1`）、`Android SDK`（`D:\Workspace\Envirment\Android\Sdk`）。
- **Miuix 避坑**：
  - `ArrowPreference` / `SwitchPreference` 在 `top.yukonga.miuix.kmp.preference` 包下；
  - 严禁引入 `material-icons-extended`，图标统一维护在 `ui/theme/AppIcons.kt`。
- **LSPosed 配置同步**：`PortalPrefs` 已使用 `MODE_WORLD_READABLE`（由 LSPosed New XSharedPreferences 接管），模块内修改开关后宿主进程会在下次 `XSharedPreferences.reload()` 生效。
