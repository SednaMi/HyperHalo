# HyperHalo 待办清单（Bug / Feature / Task）

本文档用于集中记录 HyperHalo 当前已知 Bug、计划开发的新功能（Feature）以及日常维护任务（Task），作为后续版本（如 `v0.6.2`）的排期依据。

状态说明：
- `[ ]` 待处理
- `[~]` 排查 / 验证中
- `[x]` 已完成

---

## Bug 列表

### `[P1]` 部分未勾选作用域的短视频应用触发抓取后误触发一次返回
- **状态**：`[x]` 已修复（待合入 `v0.6.2`）
- **反馈现象**：在抖音极速版（`com.ss.android.ugc.aweme.lite`）、快手（`com.smile.gifmaker`）等应用内长按触发抓取后，应用会额外收到一次返回操作（退出当前页或提示再按一次退出）。
- **根因定位**：
  - 相关代码：[`SystemServerHook.kt`](../app/src/main/java/com/hyperhalo/xposed/SystemServerHook.kt)（`captureActionDownWindowBaseline`、`hasNewlyAppearedDismissiblePopup`、`dismissRecentAppPopupFromSystem`）、[`PortalOverlayController.kt`](../app/src/main/java/com/hyperhalo/overlay/PortalOverlayController.kt)（`dismissRecentAppPopup`）、[`ContentCaptureHook.kt`](../app/src/main/java/com/hyperhalo/xposed/ContentCaptureHook.kt)（`handleDismissRecentPopup`）。
  - 未勾选作用域的应用在接管长按后，会走系统层 `dismissRecentAppPopupFromSystem` 注入一次全局 `KEYCODE_BACK`，原本用于关闭宿主弹出的原生长按菜单。
  - 抖音极速版、快手这类短视频应用在触摸被接管（`ACTION_CANCEL`）时，长按菜单或倍速浮层往往已经自行收起（或原本 `alpha=0` 的浮层淡入被误判为新弹窗），导致延迟到达的 `KEYCODE_BACK` 直接落到主 Activity 上。
- **修复内容**：
  - `captureActionDownWindowBaseline` 记录所有 `vis==0` 窗口（不再忽略 `alpha=0`），并新增 `isWindowExitingOrDestroying` 跳过正在退出/销毁的窗口。
  - `hasNewlyAppearedDismissiblePopup` 严格要求 `focusedWindowHash != 0` 且匹配非基线的可聚焦/可触摸窗口，同时对 `PortalContentFilter.VIDEO_SPEED_APPS` 拒绝 `TYPE_APPLICATION` 窗口。
  - 新增全局开关 `autoDismissNativePopup`（`PortalPrefs` / `SettingsScreen`「接管时自动关闭原生长按菜单」，默认开启），并接入 `PortalOverlayController.dismissRecentAppPopup`。
  - `ContentCaptureHook.handleDismissRecentPopup()` 增加 `lastDismissedBaselineAtMs` 去重保护，避免同一基线重复触发 `KEYCODE_BACK`。
  - 已补充/更新单元测试：`SystemServerPopupDismissTest` 与 `PerformanceGuardTest`。
- **临时规避**：若暂不需要在抖音极速版/快手触发抓取，也可在模块黑名单中屏蔽对应应用或在设置中关闭「接管时自动关闭原生长按菜单」。

### `[P2]` 设置页「检查更新」在共用出口 IP 下偶发 HTTP 403
- **状态**：`[x]` 已修复（待合入 `v0.6.2`）
- **反馈现象**：在设置页点击「检查更新」时弹出 `HTTP 403`。
- **根因定位**：[`UpdateChecker.kt`](../app/src/main/java/com/hyperhalo/core/UpdateChecker.kt) 当前以游客身份直接请求 `https://api.github.com/repos/SednaMi/HyperHalo/releases/latest`，容易触碰 GitHub 未登录 API 每小时 60 次/IP 的限流（共用代理节点或运营商 NAT 场景下尤为常见）。
- **修复内容**：引入 `HttpStatusException`、`noRedirectClient` 与 `checkLatestReleaseWithFetchers`；当 `api.github.com` 返回 `403` / `429` 时，自动降级请求网页地址 `https://github.com/SednaMi/HyperHalo/releases/latest`（关闭重定向并严格校验 `Location` 中的 GitHub tag 路径）构造 fallback `UpdateInfo`，非限流错误与协程取消行为保持不变。已补充 `UpdateCheckerTest` 覆盖解析、降级与 500 不降级场景。

### `[P2]` 中转站文字卡片拖入大爆炸后显示重叠 / 侧边错位
- **状态**：`[x]` 已修复（待合入 `v0.6.2`）
- **修复内容**：
  - [`BigBangPanelController.kt`](../app/src/main/java/com/hyperhalo/overlay/BigBangPanelController.kt) 抽取纯函数 `computeHorizontalBounds`，按静止态 Dock 边界夹紧横向位置并接入 `show()`。
  - [`PortalOverlayController.kt`](../app/src/main/java/com/hyperhalo/overlay/PortalOverlayController.kt) 将 `activeDockSide` 前移至 `executeStashTarget` 之前并在纯文本与 OCR 分支统一使用；`directBigBangMode` 下初始化 `x=dp(11)` 与纯 alpha 入场动画；进入 `showBigBangWithText` 时取消待执行槽位动画、重置 alpha/scale/translationY，并调用 `startDockPinnedLumaWatches(resetCache = true)`。
  - 已补充单元测试：`BigBangLayoutGeometryTest`。

### `[待反馈]` GitHub Issue 外部验证跟踪
- **状态**：`[~]` 等待反馈者确认
- `#1`：WhatsApp 图片拖拽适配（已在 `v0.6.0` 回复，等待反馈者实测确认）。
- `#2`：Xiaomi 18 图片分享与长图清晰度问题（已在 `v0.6.0` 回复，等待反馈者实测确认）。

---

## Feature（计划中的新功能）

- `[~]` **支持实况图（Live Photo）抓取与转发**（待真机验证：酷安 / 小红书 / 抖音 / 微信 / 相册）：
  - 新增 [`MotionPhotoMuxer.kt`](../app/src/main/java/com/hyperhalo/core/MotionPhotoMuxer.kt)（`MVIMG_*.jpg`，标准 APP1 XMP `GCamera:MotionPhoto="1"` + `Container:Directory` + `MicroVideo` 与 O(1) `ftyp` 校验）。
  - 新增 [`LivePhotoExtractor.kt`](../app/src/main/java/com/hyperhalo/xposed/LivePhotoExtractor.kt)：支持酷安 / 小红书 / 抖音 / 抖音极速版封面 + MP4 匹配与校验（`resolveCoverJpegBytes` 支持 JPEG SOI / `BitmapDrawable` / 安全 UI 快照回退，递归检测嵌套 `TextureView`/`SurfaceView`，扩展 `.exo`/`preload-fmp4`/`wk_inner_video` 缓存扫描，接入 `TTVideoEngine` hooks，带有限速/上限 HTTPS 下载兜底与诊断日志）。
  - [`GallerySaver.kt`](../app/src/main/java/com/hyperhalo/core/GallerySaver.kt) 与 [`AnimatedMediaConverter.kt`](../app/src/main/java/com/hyperhalo/core/AnimatedMediaConverter.kt) 无损保留 `MVIMG_*.jpg`（微信原生支持实况图，不降级为 GIF）。
  - [`PortalBridgeProvider.kt`](../app/src/main/java/com/hyperhalo/core/PortalBridgeProvider.kt) 支持 `MVIMG_` / `crop_` 白名单与分配；浮层卡片左上角新增玻璃态 `实况` 角标。
- `[x]` **长按手势提示线识屏（接管小爱，唯一识屏入口）**：[`SystemServerHook.kt`](../app/src/main/java/com/hyperhalo/xposed/SystemServerHook.kt) 接入 [`GestureBarHoldTracker.kt`](../app/src/main/java/com/hyperhalo/xposed/GestureBarHoldTracker.kt)（`120ms` grace → `340ms` 可中断底部向上流光过渡），并 hook 7 参数 `AMS.startService` 精准拦截 `NavLongPress` / `long_press_fullscreen_gesture_line`（保留双击与电源键呼出小爱）；通过 [`PortalPrefs.kt`](../app/src/main/java/com/hyperhalo/core/PortalPrefs.kt) `gestureBarScreenCapture` 与设置页开关实时生效，不再受普通长按黑名单限制。
- `[x]` **无光晕洁净截屏 + 贴边跑马灯 + 划线自动吸附卡片 + 延后侧栏**：[`PortalBridgeProvider.kt`](../app/src/main/java/com/hyperhalo/core/PortalBridgeProvider.kt)（`gesture_bar_charge_start` / `gesture_bar_charge_cancel` / `alloc_screen_capture` / `open_screen_capture`）在 `captureDisplay` 前同步隐藏并刷新过渡光晕（零光晕残留进截图）；[`GlowHaloView.kt`](../app/src/main/java/com/hyperhalo/overlay/GlowHaloView.kt) 新增 `edgeMarquee = true` 与 `edgeRevealFraction` 实现由底部手势条向上铺开的贴边流光跑马灯；[`ScreenRegionCaptureController.kt`](../app/src/main/java/com/hyperhalo/overlay/ScreenRegionCaptureController.kt)（震动定格 + 彩虹拖尾划线 + 可取消动画退出）与 [`ScreenRegionSnapper.kt`](../app/src/main/java/com/hyperhalo/overlay/ScreenRegionSnapper.kt) 实现图标/卡片/文字行自动吸附与 `190ms` 弹性锁定动画，裁剪完成后再以 `startPointerSession = false` 浮起卡片并按相反侧展开 Halo Dock。
- `[x]` **图片大爆炸复制/中转站图标反转修复**：[`PortalOverlayController.kt`](../app/src/main/java/com/hyperhalo/overlay/PortalOverlayController.kt) 向 `rebuildPinnedTargets` 传入 `inBigBangOverride = true` 并在进入大爆炸后调用 `morphCopySlotIcon(false, false)`，确保分词卡片默认显示「复制」，悬停后才切换为「中转站」。
- `[x]` **中转站唤醒稳定性优化**：[`SystemServerHook.kt`](../app/src/main/java/com/hyperhalo/xposed/SystemServerHook.kt) 将 `stashLikelyHasItems` 与 `activeStashMessengerRef` 解耦，避免后台 `binderDied` 误清提示状态；[`SecurityCenterSidebarHook.kt`](../app/src/main/java/com/hyperhalo/xposed/SecurityCenterSidebarHook.kt) 将空暂存退避缩短至 `800ms` 并在新侧栏打开/附着时立即清零；[`PortalOverlayController.kt`](../app/src/main/java/com/hyperhalo/overlay/PortalOverlayController.kt) 信任 `exact = true` 实时侧栏边界并支持强制重注册观察者；[`BootWarmupReceiver.kt`](../app/src/main/java/com/hyperhalo/core/BootWarmupReceiver.kt) 在暂存非空时主动预热浮层观察者。
- `[x]` **微信小程序链接识别与直达打开**：[`SmartEntityExtractor.kt`](../app/src/main/java/com/hyperhalo/core/SmartEntityExtractor.kt) 提取 `#小程序://name/token`、`weixin://dl/business/...`、`https://wxaurl.cn/...`（含全角符号归一化）；[`CardTopHint.kt`](../app/src/main/java/com/hyperhalo/core/CardTopHint.kt) 新增 `WECHAT_MINIPROGRAM` 顶栏提示，[`IntentRouter.kt`](../app/src/main/java/com/hyperhalo/core/IntentRouter.kt) 将微信置顶（`pinPriority = 112`）；[`HyperFreeformLauncher.kt`](../app/src/main/java/com/hyperhalo/core/HyperFreeformLauncher.kt) 与 [`WeChatScanHook.kt`](../app/src/main/java/com/hyperhalo/xposed/WeChatScanHook.kt) 自动拉起 `AppBrandCheckWxaShortLinkUI`（动态查找 `WxaShortLinkScene` 枚举并提供剪贴板兜底）。
- `[x]` **原图高清保真抓取与预览**：[`AnimatedMediaExtractor.kt`](../app/src/main/java/com/hyperhalo/xposed/AnimatedMediaExtractor.kt) 新增 `extractOriginalStaticImageFromView` 并经 [`ContentCaptureHook.kt`](../app/src/main/java/com/hyperhalo/xposed/ContentCaptureHook.kt) 无损回传缓存原图（`PayloadType.IMAGE`，上限 `4096px`，JPEG `q=96`）；[`SystemServerHook.kt`](../app/src/main/java/com/hyperhalo/xposed/SystemServerHook.kt) 双指截屏上限提至 `2560px`（`q=95`）；[`TransferStationStore.kt`](../app/src/main/java/com/hyperhalo/overlay/TransferStationStore.kt) 保留 `LIVE_PHOTO`，[`TransferStationController.kt`](../app/src/main/java/com/hyperhalo/overlay/TransferStationController.kt) 将缩略图解码升至 `220dp` / `320dp`（`ARGB_8888`）。
- `[x]` **长按菜单关闭策略可控化**：已新增全局开关 `autoDismissNativePopup`（设置页「接管时自动关闭原生长按菜单」）；按应用粒度的独立策略可作为后续可选增强。
- `[~]` **动图抓取增强（酷安 / 小红书 / 抖音 & 抖音极速版）**：已新增 APNG 检测（`acTL` 先于 `IDAT`）、API 28+ `ImageDecoder.decodeDrawable` 源捕获（`drawableSourceFiles` / `drawableSourceBytes`）、Glide/WebP/混淆 Drawable 有界反射扫描、`apng`/`webp` 转码 GIF 兜底及 Fresco 缓存深度扩展；抖音冷启动 GIF 优化新增 `warmCacheRootsAsync`、调整 `PRE_EXTRACT_DELAY_MS = 110L`、`PENDING_WAIT_TIMEOUT_MS = 3200L`、`RECENT_MEDIA_TTL_MS = 3500L`；待 LSPosed 作用域内真机验证。
- `[ ]` **更多第三方应用适配**：根据 GitHub `[适配]` Issue 持续补充常用应用的动图抓取、多卡片收集与搜词路由。

---

## Task（工程与维护任务）

- `[ ]` **整理并发布 `v0.6.2` 维护版**：汇总首批 `v0.6.1` 用户反馈，打包修复短视频误返回与检查更新 403 降级后再统一发版。
- `[x]` **补充 JVM 单元测试**：已完成并全量通过（`42 suites, 317 tests, 0 failures, 0 errors, 0 skipped`）：
  - `SystemServerHook`：`SystemServerPopupDismissTest` 与 `PerformanceGuardTest` 覆盖 `alpha=0 -> >0` 既有窗口、焦点校验与短视频浮层不误触发返回键。
  - `UpdateChecker`：`UpdateCheckerTest` 覆盖 `403/429` 自动降级解析网页重定向 tag、非法 URL 拒绝与 `500` 不降级。
  - `BigBangPanelController` / `AnimatedMediaExtractor`：`BigBangLayoutGeometryTest` 与 `AnimatedMediaExtractorTest` 覆盖布局夹紧、APNG/动图识别与混淆扫描。
  - `GestureBarHoldTracker` / `ScreenRegionCaptureController`：`GestureBarHoldTrackerTest`（5 条，替代已移除的 `TwoFingerHoldDetectorTest`）与 `ScreenRegionCropGeometryTest`（5 条）覆盖底部手势条按住状态机与框选裁剪几何计算。
  - `MotionPhotoMuxer` / `LivePhotoExtractor` / `GallerySaver`：`MotionPhotoMuxerTest`、`LivePhotoExtractorTest` 及 `GallerySaverTest` 实况图识别测试（+9 条）覆盖 XMP 封装、实况图配对与 `MVIMG_` 格式检测。
  - `WeChatMiniProgram`：`WeChatMiniProgramLinkTest` 与 `WeChatMiniProgramHookTest`（+2 suites / +10 条）覆盖小程序短链/Scheme/URL 提取、顶栏提示、微信置顶路由、场景枚举选择与静态原图格式检测。
  - `GestureBarTakeover` / `ScreenRegionSnapper`：`GestureBarTakeoverTest` 与 `ScreenRegionSnapperTest`（+2 suites / +10 条）覆盖小白条长按接管匹配/排除规则与划线自动吸附几何/文本行桥接。
- `[ ]` **跟进并收口旧 Issue**：待 `#1`、`#2` 反馈者确认无问题后关闭对应 Issue。
- `[ ]` **同步更新 Notion 进度页**：待 `v0.6.2` 推进时统一更新开发记录与待办状态。
