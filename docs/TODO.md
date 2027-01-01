# HyperHalo 待办清单（Bug / Feature / Task）

本文档用于集中记录 HyperHalo 当前已知 Bug、计划开发的新功能（Feature）以及日常维护任务（Task），作为后续版本的排期依据。

状态说明：
- `[ ]` 待处理
- `[~]` 排查 / 验证中
- `[x]` 已完成

---

## Bug 列表

### `[P1]` 打开应用点「路由规则」直接闪退
- **状态**：`[x]` 已修复（2027-01-01）
- **反馈现象**：直接打开 HyperHalo 应用程序，再点「路由规则」，会直接闪退。
- **修复内容**：抓包定位堆栈为 `IllegalArgumentException: Corner size in Px can't be negative`——[`RoutesScreen.kt`](../app/src/main/java/com/hyperhalo/ui/screens/RoutesScreen.kt) 中 `topCornerRadius`/`bottomCornerRadius` 的 `animateDpAsState` 使用了欠阻尼弹簧（`dampingRatio = 0.86f`），从 `16.dp` 收敛到 `0.dp` 时轻微超调成负值。已改为无回弹弹簧 `Spring.DampingRatioNoBouncy` 并在传入 `RoundedCornerShape` 前统一 `.coerceAtLeast(0.dp)`（同时保护 `dragElevation`）。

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

### `[P2]` 酷安评论区小图抓取拿不到原图、大图无法抓取
- **状态**：`[x]` 已修复（2026-12-31）
- **反馈现象**：在酷安抓取评论区小图片时，抓到的是 60.79KB、720x1565px 的压缩图，而不是点击下载原图得到的 1200x2608px 原图；点开酷安大图后又无法抓取。
- **修复内容**：[`AnimatedMediaExtractor.kt`](../app/src/main/java/com/hyperhalo/xposed/AnimatedMediaExtractor.kt) 扩展酷安缩略图后缀与查询串剥离规则（`.s/.m/.xs/.n/.t/.l` + `.jpg/.webp`），并在确认抓取时支持 `extractCoolapkOriginalStaticFromView`（优先命中原图磁盘缓存，未命中时带超时与清晰度校验拉取原图 URL）；[`ContentCaptureHook.kt`](../app/src/main/java/com/hyperhalo/xposed/ContentCaptureHook.kt) 扩展酷安大图查看器 Activity/View 类名识别、补齐 Compose 大图长按接管与快照回退。

### `[P2]` 抖音长按侧边加速时误触发抓图并抓到空图
- **状态**：`[x]` 已修复（2026-12-31）
- **反馈现象**：在抖音长按侧边加速时，会莫名其妙地触发抓图，然后抓了一张空图。
- **修复内容**：[`PortalContentFilter.kt`](../app/src/main/java/com/hyperhalo/core/PortalContentFilter.kt) 新增 `isDouyinFullscreenEdgeSpeedZone`；[`ContentCaptureHook.kt`](../app/src/main/java/com/hyperhalo/xposed/ContentCaptureHook.kt) 在 `ACTION_DOWN` 和 `ACTION_MOVE` 中检测抖音全屏侧边加速区与相邻/祖先视频 Surface，禁止调度大图长按抢占；同时新增 `isEffectivelyEmptyBitmapPixels` / `isEffectivelyEmptyBitmap` 在 `writeRawBitmapViaBridge` 写入前拦截全透明与纯色空图。

### `[P2]` 修复抖音 GIF 图抓取
- **状态**：`[x]` 已修复（2027-01-01，待真机复核）
- **反馈现象**：抖音 GIF 图抓取不正常，需修复（评论区 GIF / 聊天表情等）。
- **修复内容**：[`AnimatedMediaExtractor.kt`](../app/src/main/java/com/hyperhalo/xposed/AnimatedMediaExtractor.kt) 扩展抖音 IM/表情 Fresco 缓存目录与 `getCustomImageDiskCacheMap` 查询、补齐混淆 `CloseableReference` 与 `AnimationBackend` 反射回退、为小尺寸抖音聊天/评论视图放开父 ViewHolder 元数据扫描（`shouldSkipParentScan`），并新增 API 28+ `AnimatedImageDrawable` / `WebpDrawable` / `APNGDrawable` 限时采样编码兜底。

### `[P2]` 抓图光圈已识别正确边框却闪退回圆形回退光圈
- **状态**：`[x]` 已修复（2027-01-01）
- **反馈现象**：抓图时光圈明明已经识别到了图片正确的边框，但还会闪一下，最后变成回退方案——在手底下形成一个圆形的光圈。
- **修复内容**：[`PortalOverlayController.kt`](../app/src/main/java/com/hyperhalo/overlay/PortalOverlayController.kt) 新增 `activeChargingHasLockedRect` 与 `resolveChargingRestartDecision` / `mergeChargingPayload`，一旦识别到有效边框即锁定结果，同次会话后续无边框触发仅原地合并更高优先级载荷、不再闪退回圆形光圈（反向：圆形回退光圈可升级为新识别边框）；[`ContentCaptureHook.kt`](../app/src/main/java/com/hyperhalo/xposed/ContentCaptureHook.kt) 新增 `captureViewScreenRect` 在图片/动图/实况抓取分支同步携带 `contentRect`。

### `[P2]` 抖音聊天已发送动图转发到 TIM 变静止、贴边表情呼不出转发侧边栏
- **状态**：`[x]` 已修复（2027-01-01，待真机复核）
- **反馈现象**：抖音聊天界面已发送动图转发到 TIM 静止，收藏表情栏正常；贴近屏幕两侧的表情无法弹出转发侧边栏。
- **修复内容**：① [`PortalContentFilter.kt`](../app/src/main/java/com/hyperhalo/core/PortalContentFilter.kt) 新增 `shouldBlockTaplusEdgeSpeedZone`，[`MiuiContentExtensionHook.kt`](../app/src/main/java/com/hyperhalo/xposed/MiuiContentExtensionHook.kt) 接入尺寸感知的边缘判定，放行贴边小表情与聊天气泡（保留全屏视频 2x 加速防误触）；② [`ContentCaptureHook.kt`](../app/src/main/java/com/hyperhalo/xposed/ContentCaptureHook.kt) 扩展聊天/表情容器与视图识别，并在 240ms 静止长按后补做一次实时动图帧采样兜底；③ [`AnimatedMediaConverter.kt`](../app/src/main/java/com/hyperhalo/core/AnimatedMediaConverter.kt) 转发 TIM/QQ/微信时同步支持 APNG/动态 PNG 转码 GIF。

### `[P2]` 大爆炸「按词/按句」切换在浅色背景下看不清
- **状态**：`[x]` 已修复（2027-01-01）
- **反馈现象**：文字大爆炸的「按词 / 按句」切换都是白色的，浅色背景下看不清楚；深色背景还差不多。
- **修复内容**：[`LiveBackdropLumaClient.kt`](../app/src/main/java/com/hyperhalo/core/LiveBackdropLumaClient.kt) 新增 `WATCH_BIGBANG_TOP`；[`BigBangPanelController.kt`](../app/src/main/java/com/hyperhalo/overlay/BigBangPanelController.kt) 新增 `resolveModeHeaderPalette(useLightInk)` 并接入实时背景亮度监听，浅色背景自动切换为深色文字、高对比白底滑动胶囊与 `0.75dp` 描边/阴影，深色背景保持明亮透白，词块配色同步跟随实际背景亮度。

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
- `[x]` **QQ/微信 GIF 轻量抓取替代方案**（零 Hook QQ、不走 AES，2026-12-31 已实现）：
  - ① **QQ 外部缓存原图自动匹配**：新增 [`QqWeChatCacheGifResolver.kt`](../app/src/main/java/com/hyperhalo/core/QqWeChatCacheGifResolver.kt)，通过 Root 只读扫描 `nt_qq_*/Emoji/emoji-recv/Ori`、`QQ_Favorite` 等目录，支持 `.emotionsm` 头解码并基于 64 位 dHash + 宽高比匹配无损原版 GIF/WebP/APNG，自动原地升级浮层卡片。
  - ② **系统层局部连拍录动图**：新增纯 Kotlin GIF89a 编码器 [`SimpleGifEncoder.kt`](../app/src/main/java/com/hyperhalo/core/SimpleGifEncoder.kt) 与区域连拍录制器 [`RegionGifRecorder.kt`](../app/src/main/java/com/hyperhalo/core/RegionGifRecorder.kt)（按选区流式读取 `screencap` 行并去重静止帧），并在 [`ScreenRegionCaptureController.kt`](../app/src/main/java/com/hyperhalo/overlay/ScreenRegionCaptureController.kt) 选框外侧增加「录为 GIF」悬浮按钮（指示框严格绘制在录制区域外）。
  - ③ **系统分享兜底**：新增 [`ShareReceiveActivity.kt`](../app/src/main/java/com/hyperhalo/ui/ShareReceiveActivity.kt) 并注册 `ACTION_SEND` / `ACTION_SEND_MULTIPLE`（`image/*`、`text/plain`），支持从 QQ/微信分享直达中转站或浮层。
  - ④ **彻底零 Hook 化（2027-01-01）**：从 [`scope.list`](../app/src/main/resources/META-INF/xposed/scope.list)、[`ProcessFilter.kt`](../app/src/main/java/com/hyperhalo/core/ProcessFilter.kt)、[`ContentCaptureHook.kt`](../app/src/main/java/com/hyperhalo/xposed/ContentCaptureHook.kt) 及 [`PortalBridgeProvider.kt`](../app/src/main/java/com/hyperhalo/core/PortalBridgeProvider.kt) 移除对 `com.tencent.mobileqq` / `com.tencent.tim` 的一切进程内 Hook、生命周期回调与按需等待，彻底避免 QQ 风控掉登录（保留转发/分享到 QQ/TIM 的能力）。

- `[~]` **支持实况图（Live Photo）抓取与转发**（待真机验证：酷安 / 小红书 / 抖音 / 微信 / 相册）：
  - 新增 [`MotionPhotoMuxer.kt`](../app/src/main/java/com/hyperhalo/core/MotionPhotoMuxer.kt)（`MVIMG_*.jpg`，标准 APP1 XMP `GCamera:MotionPhoto="1"` + `Container:Directory` + `MicroVideo` 与 O(1) `ftyp` 校验）。
  - 新增 [`LivePhotoExtractor.kt`](../app/src/main/java/com/hyperhalo/xposed/LivePhotoExtractor.kt)：支持酷安 / 小红书 / 抖音 / 抖音极速版封面 + MP4 匹配与校验（`resolveCoverJpegBytes` 支持 JPEG SOI / `BitmapDrawable` / 安全 UI 快照回退，递归检测嵌套 `TextureView`/`SurfaceView`，扩展 `.exo`/`preload-fmp4`/`wk_inner_video` 缓存扫描，接入 `TTVideoEngine` hooks，带有限速/上限 HTTPS 下载兜底与诊断日志）。
  - [`GallerySaver.kt`](../app/src/main/java/com/hyperhalo/core/GallerySaver.kt) 与 [`AnimatedMediaConverter.kt`](../app/src/main/java/com/hyperhalo/core/AnimatedMediaConverter.kt) 无损保留 `MVIMG_*.jpg`（微信原生支持实况图，不降级为 GIF）。
  - [`PortalBridgeProvider.kt`](../app/src/main/java/com/hyperhalo/core/PortalBridgeProvider.kt) 支持 `MVIMG_` / `crop_` 白名单与分配；浮层卡片左上角新增玻璃态 `实况` 角标。
- `[~]` **动图抓取增强（酷安 / 小红书 / 抖音 & 抖音极速版）**：已新增 APNG 检测（`acTL` 先于 `IDAT`）、API 28+ `ImageDecoder.decodeDrawable` 源捕获（`drawableSourceFiles` / `drawableSourceBytes`）、Glide/WebP/混淆 Drawable 有界反射扫描、`apng`/`webp` 转码 GIF 兜底及 Fresco 缓存深度扩展；抖音冷启动 GIF 优化新增 `warmCacheRootsAsync`、调整 `PRE_EXTRACT_DELAY_MS = 110L`、`PENDING_WAIT_TIMEOUT_MS = 3200L`、`RECENT_MEDIA_TTL_MS = 3500L`；待 LSPosed 作用域内真机验证。
- `[x]` **卡片角标材质跟随边框**：[`HyperMaterialHelper.kt`](../app/src/main/java/com/hyperhalo/core/HyperMaterialHelper.kt) 新增 `createMediaBadgeStyle` / `createCardBorderDrawable` 与光学边框绘制器，[`PortalOverlayController.kt`](../app/src/main/java/com/hyperhalo/overlay/PortalOverlayController.kt) 让抓图卡片边框与左上角「GIF / 实况」角标默认直接跟随侧边栏全局材质（HyperLight SFG / 系统材质风格），不增加多余独立选项。（2027-01-01 已实现）
- `[x]` **GIF 录制框样式优化与可打断**：新增 [`GifRecordAuroraOverlay.kt`](../app/src/main/java/com/hyperhalo/overlay/GifRecordAuroraOverlay.kt) 将红色录制框替换为选区外侧「识屏同款」底部流光光圈（`clipOutRect(safeRect)` 严格不污染录制像素），并在选区外侧悬浮「录制动图中 · 取消」进度胶囊支持点击与返回键/侧滑打断；[`RegionGifRecorder.kt`](../app/src/main/java/com/hyperhalo/core/RegionGifRecorder.kt) 补齐协作式取消与临时文件清理。（2027-01-01 已实现）
- `[x]` **QQ 外部缓存 GIF 匹配修复（2027-01-01）**：基于真机（QQ 9.5.0）实测重构 [`QqWeChatCacheGifResolver.kt`](../app/src/main/java/com/hyperhalo/core/QqWeChatCacheGifResolver.kt)：使用单次 `find -exec head -v -c 64 {} +`（跳过 `chatthumb` 约 415ms 扫全，带 15s 扫描缓存）覆盖 `.sticker_recommended_pics`、`chatpic`（`chatraw`/`chatimg`）、`.emotionsm`、`QQ_Favorite`、`nt_data/Emoji` 与 `diskcache`；独立低优先级后台线程解码，采用 16×16 RGB 零均值归一化互相关（NCC）+ 平均像素差 + 64 槽位颜色直方图 + 角点背景色推断与两阶段流水线（第 1 阶段仅帧 0 `BitmapFactory`，第 2 阶段仅对前 5 个色板相近 GIF 跑 `Movie` 关键帧），消除首抓卡顿与白底误匹配。
- `[x]` **抖音评论区抓错图修复（2027-01-01）**：[`ImageDeduplicator.kt`](../app/src/main/java/com/hyperhalo/core/ImageDeduplicator.kt) 新增 `computeDHash(Bitmap/ByteArray)` 与 `isVisuallyConsistentImageUpgrade`；[`AnimatedMediaExtractor.kt`](../app/src/main/java/com/hyperhalo/xposed/AnimatedMediaExtractor.kt) 改为优先只取当前视图自身 Fresco `DraweeController` URL 并在原图缓存/下载升级前校验宽高比与 dHash 一致性，[`PortalOverlayController.kt`](../app/src/main/java/com/hyperhalo/overlay/PortalOverlayController.kt) 原地升级图片前同样校验视觉一致性。
- `[x]` **气压计按压触发识别框（实验性开关，默认关闭）**：新增纯 Kotlin 状态机 [`BarometerPressTracker.kt`](../app/src/main/java/com/hyperhalo/xposed/BarometerPressTracker.kt)，在 [`SystemServerHook.kt`](../app/src/main/java/com/hyperhalo/xposed/SystemServerHook.kt) 中实现触摸门控短时气压采样（仅单指按住期间注册 `Sensor.TYPE_PRESSURE`，松手/滑动/超时立即注销、零常驻耗电，排除底部小白条与锁屏/输入法场景），并在 [`SettingsScreen.kt`](../app/src/main/java/com/hyperhalo/ui/screens/SettingsScreen.kt) 新增默认关闭的实验性开关、触发动作切换（`呼出识屏框` / `直抓当前图文（免长按）`，直抓命中后以独立叠加层复刻多抓同款 `GlowHaloView` 边框光圈确认，未命中或未勾选作用域自动回退识屏框）及 3 档灵敏度（轻按 `0.30` / 标准 `0.45` / 重按 `0.70 hPa`）。已在连接设备 `M610BB` 验证存在 `bosch_bmp5 Pressure Sensor`（25Hz）。（2027-01-01 已实现，需重启系统框架生效）
- `[x]` **单指按词多卡片时下滑滚动屏幕**：[`BigBangPanelController.kt`](../app/src/main/java/com/hyperhalo/overlay/BigBangPanelController.kt) 将按句边缘自动滚动升级为按词/按句通用的 `sweepHoldRunnable` + `computeSweepAutoScrollStepPx`，支持长按 180ms 或横滑进入划选后上下推至/越过卡片边缘自动渐进滚动并连续扩选，配合 `findNearestChipIndex` 防止行间空隙卡顿。（2027-01-01 已实现）
- `[x]` **抓卡片动画：边框亮起后缩小变形到手指底下堆叠**：[`GlowHaloView.kt`](../app/src/main/java/com/hyperhalo/overlay/GlowHaloView.kt) 新增 `innerFillGlowAlpha` 与 `whiteCoreBoost` 实现三段式光学锁定高光；[`PortalOverlayController.kt`](../app/src/main/java/com/hyperhalo/overlay/PortalOverlayController.kt) 在全屏 `backdrop` 上托管边框→卡片变形动画（目标在指下走 `SHRINK_IN_PLACE` 原位缩小，远端目标走 `CURVED_FLIGHT` 曲线飞入堆叠，并同步初次抓起变形），彻底避免窗口裁切。（2027-01-01 已实现）
- `[x]` **长文本滑动选词时内容同步滚动**：[`BigBangPanelController.kt`](../app/src/main/java/com/hyperhalo/overlay/BigBangPanelController.kt) 为底部预选文本卡片新增 `previewScrollToEnd` 跟随逻辑，前向划选/点选时平滑滚动到底部展示最新选词，反向划选时平滑回到顶部。（2027-01-01 已实现）
- `[x]` **气压计重按与抓取堆叠的震动反馈**：[`SystemServerHook.kt`](../app/src/main/java/com/hyperhalo/xposed/SystemServerHook.kt) 在气压计首抓及按住重按触发瞬间通过缓存的 `Vibrator` 立即触发 `EFFECT_HEAVY_CLICK` 第一拍震动；[`PortalOverlayController.kt`](../app/src/main/java/com/hyperhalo/overlay/PortalOverlayController.kt) 在变形卡片落入堆叠瞬间触发 `HapticFeedbackConstants.CONFIRM` 第二拍震动。（2027-01-01 已实现，需重启系统框架生效）
- `[ ]` **更多第三方应用适配**：根据 GitHub `[适配]` Issue 持续补充常用应用的动图抓取、多卡片收集与搜词路由。

---

## Task（工程与维护任务）

- `[ ]` **跟进并收口旧 Issue**：待 `#1`、`#2` 反馈者确认无问题后关闭对应 Issue。
- `[ ]` **同步更新 Notion 进度页**：待后续版本推进时统一更新开发记录与待办状态。
