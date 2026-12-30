# HyperHalo 待办清单（Bug / Feature / Task）

本文档用于集中记录 HyperHalo 当前已知 Bug、计划开发的新功能（Feature）以及日常维护任务（Task），作为后续版本的排期依据。

状态说明：
- `[ ]` 待处理
- `[~]` 排查 / 验证中

---

## Bug 列表

### `[P1]` 新测试版工具箱收纳后中转站入口不出现
- **状态**：`[x]` 已修复（2026-12-30）
- **反馈现象**：新测试版系统中，视频/游戏工具箱被收纳进一个单独的小按钮，按动才会展开二级菜单。中转站只有二级菜单出现时才会出现，二级菜单隐藏时什么都没有。
- **修复内容**：[`NativeSidebarGeometry.kt`](../app/src/main/java/com/hyperhalo/core/NativeSidebarGeometry.kt) 新增 `isCollapsedToolboxButtonRect` 与 `isVisibleSidebarOrCollapsedToolboxRect`；[`SecurityCenterSidebarHook.kt`](../app/src/main/java/com/hyperhalo/xposed/SecurityCenterSidebarHook.kt) 与 [`SystemServerHook.kt`](../app/src/main/java/com/hyperhalo/xposed/SystemServerHook.kt) 在 `tool_box_show_state == 0` 时也识别可触摸的边缘收纳按钮并独立上报锚点，中转站有内容时入口可常驻出现。

### `[P2]` 水波纹动画有时候会缺失
- **状态**：`[x]` 已修复（2026-12-30）
- **反馈现象**：水波纹动画偶发不出现，具体触发场景待复现确认。
- **修复内容**：[`ScreenRegionCaptureController.kt`](../app/src/main/java/com/hyperhalo/overlay/ScreenRegionCaptureController.kt) 新增 `scheduleEntranceWhenLaidOut` 等待视图 attach 且有非零宽高后再经过一帧启动水波纹；AGSL `RuntimeShader` 绘制增加 `isHardwareAccelerated` 检查与 `runCatching` 自动降级；当系统动画缩放为 0 时回退到单调 `postOnAnimation` 帧驱动，确保波纹稳定播放。

### `[P2]` 传送门云端黑名单绕过没生效
- **状态**：`[x]` 已修复（2026-12-30）
- **修复内容**：[`MiuiContentExtensionHook.kt`](../app/src/main/java/com/hyperhalo/xposed/MiuiContentExtensionHook.kt) 补拦 `BlacklistUtils.getBlacklistIfNeed` 跳过云端拉取；新增 `cleanCloudTaplusBlacklistJson` 与一次性清理逻辑清除 `Settings.Global(taplus_blacklist)` 中存量云端名单（保留用户本地黑名单）；新增 `emptyResultForBlacklistReturnType` 兼容 `List`/`Set`/`Array`/`String`/`Map` 等多种返回类型。

### `[P2]` 桌面长按小白条触发识屏后侧边手势无法返回
- **状态**：`[x]` 已修复（2026-12-30）
- **修复内容**：[`SystemServerHook.kt`](../app/src/main/java/com/hyperhalo/xposed/SystemServerHook.kt) 移除 `BackNavigationController.startBackNavigation` 对 `isFocusedWindowHyperHalo()` 的早退，并在全局手势监听器中新增 `handleOverlayEdgeBackGesture` / `shouldTriggerOverlayEdgeBack`，确保桌面场景侧边滑返稳定收起识屏浮层。

### `[P2]` 大图状态长按总触发自带二级菜单、无法触发模块
- **状态**：`[x]` 已修复（2026-12-30）
- **修复内容**：[`ContentCaptureHook.kt`](../app/src/main/java/com/hyperhalo/xposed/ContentCaptureHook.kt) 扩展大图查看器类名识别（`PhotoView`、`SubsamplingScaleImageView`、`WxImageView` 等）并新增 `isLargeImageViewerBounds` 与 `resolveBigImageHoldTimeoutMs`（280–380ms，抢先宿主 400–500ms 二级菜单并取消根 `DecorView` 手势）；[`AnimatedMediaExtractor.kt`](../app/src/main/java/com/hyperhalo/xposed/AnimatedMediaExtractor.kt) 新增 `upgradeThumbnailUrlToOriginal`（酷安/微博/小红书/B站/知乎）优先命中原图缓存并下调清晰内存图回退阈值。

### `[待反馈]` GitHub Issue 外部验证跟踪
- **状态**：`[~]` 等待反馈者确认
- `#1`：WhatsApp 图片拖拽适配（已在 `v0.6.0` 回复，等待反馈者实测确认）。
- `#2`：Xiaomi 18 图片分享与长图清晰度问题（已在 `v0.6.0` 回复，等待反馈者实测确认）。

---

## Feature（计划中的新功能）

- `[x]` **侧边栏应用列表补全**：新增 [`ShareTargetScanner.kt`](../app/src/main/java/com/hyperhalo/core/ShareTargetScanner.kt) 自动扫描系统 `ACTION_SEND`（`image/*`、`text/plain`）应用并过滤系统工具包，接入 [`IntentRouter.kt`](../app/src/main/java/com/hyperhalo/core/IntentRouter.kt)、[`PortalOverlayController.kt`](../app/src/main/java/com/hyperhalo/overlay/PortalOverlayController.kt) 与 [`RoutesScreen.kt`](../app/src/main/java/com/hyperhalo/ui/screens/RoutesScreen.kt)（可开关、可排序，并同步升级已覆盖应用图片分享能力）。（2026-12-30 已实现）
- `[x]` **转发规则进二级菜单**：按应用归类并排序去重 `ACTION_SEND` 入口，接入 [`SecondaryActions.kt`](../app/src/main/java/com/hyperhalo/core/SecondaryActions.kt) 与 [`HyperFreeformLauncher.kt`](../app/src/main/java/com/hyperhalo/core/HyperFreeformLauncher.kt) 支持精准拉起指定 `ComponentName`；同时重构 [`SecondaryCapsule.kt`](../app/src/main/java/com/hyperhalo/overlay/SecondaryCapsule.kt) 为竖排（1–4 项）/ 双列网格（5–8 项，上限 8）+ 二维命中判定，避免多入口应用拉成一长条气泡。（2026-12-30 已实现）
- `[x]` **抓取去重**：新增 [`ImageDeduplicator.kt`](../app/src/main/java/com/hyperhalo/core/ImageDeduplicator.kt)（SHA-256 + 64 位 dHash 感知哈希 + LRU 缓存），接入 [`TransferStationStore.kt`](../app/src/main/java/com/hyperhalo/core/TransferStationStore.kt) 与 [`PortalOverlayController.kt`](../app/src/main/java/com/hyperhalo/overlay/PortalOverlayController.kt)，避免重复抓取/重复入站/多选重复收集相同图片。（2026-12-30 已实现）
- `[x]` **智能识别正则规则可读性整理**：新增 [`RegexRuleDescriber.kt`](../app/src/main/java/com/hyperhalo/core/RegexRuleDescriber.kt) 并在 `RouteRule` / `UrlCleanRule` 中增加 `description` 字段；[`RoutesScreen.kt`](../app/src/main/java/com/hyperhalo/ui/screens/RoutesScreen.kt) 新增「智能识别与正则规则」独立分组卡片（内置识别说明 + 正则直达 + 网址清洗，用通俗中文替代晦涩正则）。（2026-12-30 已实现）

- `[~]` **支持实况图（Live Photo）抓取与转发**（待真机验证：酷安 / 小红书 / 抖音 / 微信 / 相册）：
  - 新增 [`MotionPhotoMuxer.kt`](../app/src/main/java/com/hyperhalo/core/MotionPhotoMuxer.kt)（`MVIMG_*.jpg`，标准 APP1 XMP `GCamera:MotionPhoto="1"` + `Container:Directory` + `MicroVideo` 与 O(1) `ftyp` 校验）。
  - 新增 [`LivePhotoExtractor.kt`](../app/src/main/java/com/hyperhalo/xposed/LivePhotoExtractor.kt)：支持酷安 / 小红书 / 抖音 / 抖音极速版封面 + MP4 匹配与校验（`resolveCoverJpegBytes` 支持 JPEG SOI / `BitmapDrawable` / 安全 UI 快照回退，递归检测嵌套 `TextureView`/`SurfaceView`，扩展 `.exo`/`preload-fmp4`/`wk_inner_video` 缓存扫描，接入 `TTVideoEngine` hooks，带有限速/上限 HTTPS 下载兜底与诊断日志）。
  - [`GallerySaver.kt`](../app/src/main/java/com/hyperhalo/core/GallerySaver.kt) 与 [`AnimatedMediaConverter.kt`](../app/src/main/java/com/hyperhalo/core/AnimatedMediaConverter.kt) 无损保留 `MVIMG_*.jpg`（微信原生支持实况图，不降级为 GIF）。
  - [`PortalBridgeProvider.kt`](../app/src/main/java/com/hyperhalo/core/PortalBridgeProvider.kt) 支持 `MVIMG_` / `crop_` 白名单与分配；浮层卡片左上角新增玻璃态 `实况` 角标。
- `[~]` **动图抓取增强（酷安 / 小红书 / 抖音 & 抖音极速版）**：已新增 APNG 检测（`acTL` 先于 `IDAT`）、API 28+ `ImageDecoder.decodeDrawable` 源捕获（`drawableSourceFiles` / `drawableSourceBytes`）、Glide/WebP/混淆 Drawable 有界反射扫描、`apng`/`webp` 转码 GIF 兜底及 Fresco 缓存深度扩展；抖音冷启动 GIF 优化新增 `warmCacheRootsAsync`、调整 `PRE_EXTRACT_DELAY_MS = 110L`、`PENDING_WAIT_TIMEOUT_MS = 3200L`、`RECENT_MEDIA_TTL_MS = 3500L`；待 LSPosed 作用域内真机验证。
- `[ ]` **更多第三方应用适配**：根据 GitHub `[适配]` Issue 持续补充常用应用的动图抓取、多卡片收集与搜词路由。

---

## Task（工程与维护任务）

- `[ ]` **跟进并收口旧 Issue**：待 `#1`、`#2` 反馈者确认无问题后关闭对应 Issue。
- `[ ]` **同步更新 Notion 进度页**：待后续版本推进时统一更新开发记录与待办状态。
