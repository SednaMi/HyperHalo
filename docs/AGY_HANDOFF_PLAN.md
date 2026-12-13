# HyperHalo（HyperOS 4 任意门 Root 模块）— 项目架构与交接说明

> 项目位置：`D:\Workspace\Projects\HyperHalo`（GitHub：`https://github.com/SednaMi/HyperHalo`）

---

## 1. 项目定位与核心设计原则

- **目标平台**：HyperOS 4（Android 15/16+）+ Root（libxposed API 102）。
- **UI 规范**：严格使用 **Miuix Compose**（`top.yukonga.miuix.kmp:miuix-ui` / `miuix-preference`），**严禁混用 Material3 组件**。
- **核心交互准则**：
  1. **长按充能 + 单指连续拖拽**：保留宿主原生长按菜单的同时展示流光光圈，充能完成即在 `system_server` 接管指针并展开侧边栏。
  2. **单胶囊分割侧边栏 + HyperLight SFG 柔光玻璃**：官方同款 `20dp` 平滑超椭圆圆角 + 底层硬件 `MiGlass`（接入 `HyperLightSoftGlassClient`），上方自定义排序应用区，底部固定微磨砂「文字大爆炸 / 复制」区。
  3. **自由小窗直达与动图原图抓取**：支持 Gemini 两跳接力、防过审去表情网址直达、抖音/QQ/微信 GIF89a 提取以及相册/复制系统 Toast。

---

## 2. 核心模块清单

| 模块 | 文件路径 | 已实现能力 |
| :--- | :--- | :--- |
| **LSPosed 入口** | `xposed/HyperHaloEntry.kt` | API 102 模块入口、异常隔离、黑名单过滤、分发系统框架/传送门/第三方 App Hook |
| **系统框架 Hook** | `xposed/SystemServerHook.kt` | `ActivityStarter.executeRequest` 写回 `SafeActivityOptions` 强制 Freeform、`BackgroundActivityStartController` BAL 放行、`AppsFilter` 包可见性放行、`MiuiGestureEventDispatcher` 指针接管、`ACTION_SYSTEM_TOAST` |
| **传送门联动** | `xposed/MiuiContentExtensionHook.kt` | 适配 `TextContentExtensionService`、`hookAllMethods` 兼容签名变更、噪点过滤与去重 |
| **底层内容与动图抓取** | `xposed/ContentCaptureHook.kt`、`xposed/AnimatedMediaExtractor.kt`、`xposed/Gif89Encoder.kt` | 触摸状态隔离、微信/QQ/抖音动图与表情提取、GIF89a 编码、句柄释放回收 |
| **柔光玻璃与 SFG 同步** | `core/HyperLightSoftGlassClient.java`、`core/HyperMaterialHelper.kt`、`core/BootWarmupReceiver.kt` | 官方 `SOFT_GLASS_API` v1 接入、42 槽乘法缩放、`Scene.SIDEBAR`、attach/layout 后提交 `MiGlass` 与开机/桥接预热 |
| **跨应用安全桥** | `core/PortalBridgeProvider.kt` | 统一写入 `cacheDir/portal_images/`、近期动图交接与进程内直连 `PortalOverlayService.openFromBridge` |
| **悬浮侧边栏与大爆炸** | `overlay/PortalOverlayController.kt`、`overlay/BigBangPanelController.kt` | 单胶囊分割悬浮窗、深浅色微磨砂底衬与双层蚀刻分割线、渐进加速滚动、文字大爆炸滑动正反选词与二次炸词 |
| **意图路由与直达** | `core/IntentRouter.kt`、`core/UrlExtractor.kt`、`core/HyperFreeformLauncher.kt`、`core/GallerySaver.kt` | 自定义排序、智能置顶、防过审 Emoji 链接还原、动图/静图保存相册与系统 Toast |
| **Miuix 设置台与演示** | `ui/screens/*.kt`、`demo/` | 总览（SFG/LSPosed/悬浮窗/Root 状态）、侧边栏拖拽排序、黑名单与更新检查；配套 `:demo` 动画演示与真机沙盒 |
| **JVM 单元测试** | `app/src/test/java/com/hyperhalo/**/*Test.kt` | 覆盖 `HyperMaterialHelper`、`IntentRouter`、`BigBangTokenizer`、`UrlExtractor`、`GallerySaver`、`PortalOverlayScrollSpeed` 等 |
