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

### `[P2]` 传送门云端黑名单绕过没生效
- **状态**：`[ ]` 待处理（2026-12-30 Dennis 感觉内置白名单/绕过没用，Nami 对比 TaplusEnhance 代码后定位）
- **现状**：`MiuiContentExtensionHook.hookCloudBlacklistBypass` 已拦 `BlacklistUtils` 的 `getBlackListFromCloud` / `getBlacklistFromAssets` / `getBlacklistFromCloudOrAssets` / `getBlackListFromSP` / `getAllBlacklist` 等读名单方法，作用域含 `com.miui.contentextension`，开关 `bypass_taplus_cloud_blacklist` 默认开，不是空壳。
- **疑似根因**：漏拦 `getBlacklistIfNeed(Context)`——它负责去云端拉名单并写回 `Settings.Global` 的 `taplus_blacklist`，部分放行判定读的是系统设置里那份，不经过已拦的读方法，云端名单照样生效。TaplusEnhance 的 `BlacklistHook` 正是只拦 `getBlacklistFromCloudOrAssets`、`getBlackListFromCloud`、`getBlacklistIfNeed` 三个。
- **修复方向**：补拦 `getBlacklistIfNeed` 跳过云端拉取；清理已写入 `Settings.Global(taplus_blacklist)` 的存量云端名单（注意保留用户本地勾选那份）；检查读名单方法的返回类型匹配是否过严导致静默跳过。另需确认验证方式：该绕过只影响原生传送门触发，HyperHalo 自身长按接管不查小米黑名单，不能拿自家抓取验证。

### `[P2]` 桌面长按小白条触发识屏后侧边手势无法返回
- **状态**：`[ ]` 待处理（2026-12-30 Dennis 记录）
- **反馈现象**：手机在桌面时长按小白条（手势条）触发识屏后，无法通过侧边手势返回。
- **待排查**：识屏浮层在桌面场景下是否吞掉/拦截了侧边返回手势，或返回手势的窗口层级、焦点状态异常；需确认是浮层未释放手势区域，还是桌面本身的手势冲突。

### `[P2]` 大图状态长按总触发自带二级菜单、无法触发模块
- **状态**：`[ ]` 待处理（2026-12-30 Dennis 记录）
- **反馈现象**：大图状态下长按总是触发应用自带的二级菜单，无法触发模块抓取；小图状态能触发，但抓到的又不是原图。
- **待排查**：大图页长按的接管时机/手势冲突——应用自带长按菜单抢先弹出，模块未能接管；同时小图抓取应尽量拿到原图（原图 URL/高清源），避免只能抓缩略图。

### `[P2]` 酷安评论区小图抓取拿不到原图、大图无法抓取
- **状态**：`[ ]` 待处理（2026-12-30 Dennis 实测记录）
- **反馈现象**：在酷安抓取评论区小图片时，抓到的是 60.79KB、720x1565px 的压缩图，而不是点击下载原图得到的 1200x2608px 原图；点开酷安大图后又无法抓取。
- **待排查**：评论区小图应尽量解析原图 URL/高清源再抓取，避免只拿界面显示的压缩图；大图页长按接管失败与「大图状态长按总触发自带二级菜单」一条相关，需一并确认酷安大图页的长按冲突与接管时机。

### `[P2]` 抖音长按侧边加速时误触发抓图并抓到空图
- **状态**：`[ ]` 待处理（2026-12-31 Dennis 实测记录）
- **反馈现象**：在抖音长按侧边加速时，会莫名其妙地触发抓图，然后抓了一张空图。
- **待排查**：侧边长按加速的手势与模块长按接管判定冲突，误判为抓取触发；且抓取结果为空图，应在触发判定上排除加速手势区域/模式，或对空图结果做拦截不生成卡片。

### `[待反馈]` GitHub Issue 外部验证跟踪
- **状态**：`[~]` 等待反馈者确认
- `#1`：WhatsApp 图片拖拽适配（已在 `v0.6.0` 回复，等待反馈者实测确认）。
- `#2`：Xiaomi 18 图片分享与长图清晰度问题（已在 `v0.6.0` 回复，等待反馈者实测确认）。

---

## Feature（计划中的新功能）

- `[ ]` **侧边栏应用列表补全**：读取应用列表，尽量把常用的应用都塞到侧边栏列表里面。（2026-12-29 Dennis 记录）
- `[ ]` **转发规则进二级菜单**：读取应用注册的转发规则，然后塞到侧边栏应用二级菜单里面。（2026-12-29 Dennis 记录）
- `[ ]` **抓取去重**：抓过的图片如果再抓就不要重复抓了，避免误触。（2026-12-30 Dennis 记录）
- `[ ]` **智能识别正则规则可读性整理**：现在的正则规则太乱了，给人看不懂；需整理默认规则的命名、分组与说明，让用户能看懂每条规则是干什么的。（2026-12-30 Dennis 记录）
- `[ ]` **QQ/微信 GIF 抓取替代方案**（2026-12-30 讨论记录）：HyperPortal 靠 AES 在系统底层截数据抓原图，HyperHalo 轻量路线不走 AES；直接 hook QQ 会触发风控掉登录。替代方案按优先级：① 逐帧录制选中区域合成 APNG/GIF（参考 TaplusEnhance，不 hook QQ、不掉登录，清晰度受显示尺寸限制）；② 深挖缓存目录扫描命中率（微信 WXGF 需转码）；③ 注册为分享目标借 QQ/微信自带分享拿原文件作兜底；④ AES 做成独立可选附加包压箱底（HyperPortal 与 HyperHalo 同为 GPL-3.0，可借鉴需署名），不进主线。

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
