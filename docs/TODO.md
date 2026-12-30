# HyperHalo 待办清单（Bug / Feature / Task）

本文档用于集中记录 HyperHalo 当前已知 Bug、计划开发的新功能（Feature）以及日常维护任务（Task），作为后续版本的排期依据。

状态说明：
- `[ ]` 待处理
- `[~]` 排查 / 验证中

---

## Bug 列表

### `[P1]` 新测试版工具箱收纳后中转站入口不出现
- **状态**：`[ ]` 待处理（2026-12-29 Dennis 在 OS4.0.100.4 测试版实测发现）
- **反馈现象**：新测试版系统中，视频/游戏工具箱被收纳进一个单独的小按钮，按动才会展开二级菜单。中转站只有二级菜单出现时才会出现，二级菜单隐藏时什么都没有。
- **待排查**：中转站贴边入口的显示是否依赖旧侧边栏/工具箱展开状态，需适配新的收纳按钮形态，存了东西时入口应能独立出现。

### `[P2]` 水波纹动画有时候会缺失
- **状态**：`[ ]` 待处理（2026-12-29 Dennis 记录）
- **反馈现象**：水波纹动画偶发不出现，具体触发场景待复现确认。

### `[待反馈]` GitHub Issue 外部验证跟踪
- **状态**：`[~]` 等待反馈者确认
- `#1`：WhatsApp 图片拖拽适配（已在 `v0.6.0` 回复，等待反馈者实测确认）。
- `#2`：Xiaomi 18 图片分享与长图清晰度问题（已在 `v0.6.0` 回复，等待反馈者实测确认）。

---

## Feature（计划中的新功能）

- `[ ]` **侧边栏应用列表补全**：读取应用列表，尽量把常用的应用都塞到侧边栏列表里面。（2026-12-29 Dennis 记录）
- `[ ]` **转发规则进二级菜单**：读取应用注册的转发规则，然后塞到侧边栏应用二级菜单里面。（2026-12-29 Dennis 记录）
- `[ ]` **抓取去重**：抓过的图片如果再抓就不要重复抓了，避免误触。（2026-12-30 Dennis 记录）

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
