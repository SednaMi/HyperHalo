# HyperHalo 待办清单（Bug / Feature / Task）

本文档用于集中记录 HyperHalo 当前已知 Bug、计划开发的新功能（Feature）以及日常维护任务（Task），作为后续版本（如 `v0.6.2`）的排期依据。

状态说明：
- `[ ]` 待处理
- `[~]` 排查 / 验证中
- `[x]` 已完成

---

## Bug 列表

### `[P1]` 部分未勾选作用域的短视频应用触发抓取后误触发一次返回
- **状态**：`[ ]` 待修复（计划合入 `v0.6.2`）
- **反馈现象**：在抖音极速版（`com.ss.android.ugc.aweme.lite`）、快手（`com.smile.gifmaker`）等应用内长按触发抓取后，应用会额外收到一次返回操作（退出当前页或提示再按一次退出）。
- **根因定位**：
  - 相关代码：[`SystemServerHook.kt`](../app/src/main/java/com/hyperhalo/xposed/SystemServerHook.kt)（`captureActionDownWindowBaseline`、`hasNewlyAppearedDismissiblePopup`、`dismissRecentAppPopupFromSystem`）、[`PortalOverlayController.kt`](../app/src/main/java/com/hyperhalo/overlay/PortalOverlayController.kt)（`dismissRecentAppPopup`）。
  - 未勾选作用域的应用在接管长按后，会走系统层 `dismissRecentAppPopupFromSystem` 注入一次全局 `KEYCODE_BACK`，原本用于关闭宿主弹出的原生长按菜单。
  - 抖音极速版、快手这类短视频应用在触摸被接管（`ACTION_CANCEL`）时，长按菜单或倍速浮层往往已经自行收起（或原本 `alpha=0` 的浮层淡入被误判为新弹窗），导致延迟到达的 `KEYCODE_BACK` 直接落到主 Activity 上。
- **修复方向**：
  - 窗口基线采集时纳入不可见/`alpha=0` 的既有窗口，避免原有 HUD/倍速层淡入被误判为新弹窗。
  - 对未勾选作用域的全局返回兜底收紧触发条件（例如仅在明确存在阻塞式弹窗且未因 `ACTION_CANCEL` 消失时才触发，或在设置中提供「接管时自动关闭原生长按菜单」开关及应用级豁免）。
- **临时规避**：若暂不需要在抖音极速版/快手触发抓取，可先在模块黑名单中屏蔽对应应用。

### `[P2]` 设置页「检查更新」在共用出口 IP 下偶发 HTTP 403
- **状态**：`[ ]` 待修复（计划合入 `v0.6.2`）
- **反馈现象**：在设置页点击「检查更新」时弹出 `HTTP 403`。
- **根因定位**：[`UpdateChecker.kt`](../app/src/main/java/com/hyperhalo/core/UpdateChecker.kt) 当前以游客身份直接请求 `https://api.github.com/repos/SednaMi/HyperHalo/releases/latest`，容易触碰 GitHub 未登录 API 每小时 60 次/IP 的限流（共用代理节点或运营商 NAT 场景下尤为常见）。
- **修复方向**：当 `api.github.com` 返回 `403` / `429` 时，自动降级请求网页地址 `https://github.com/SednaMi/HyperHalo/releases/latest`（关闭重定向并解析 `Location` 中的最新 tag），绕开接口限流。

### `[待反馈]` GitHub Issue 外部验证跟踪
- **状态**：`[~]` 等待反馈者确认
- `#1`：WhatsApp 图片拖拽适配（已在 `v0.6.0` 回复，等待反馈者实测确认）。
- `#2`：Xiaomi 18 图片分享与长图清晰度问题（已在 `v0.6.0` 回复，等待反馈者实测确认）。

---

## Feature（计划中的新功能）

- `[ ]` **支持实况图（Live Photo）抓取与转发**：优先调研小红书、酷安的实况图静态帧 + 视频流结构。
- `[ ]` **长按菜单关闭策略可控化**：允许用户在设置中按需关闭系统层自动发返回键，或按应用配置长按接管行为。
- `[ ]` **更多第三方应用适配**：根据 GitHub `[适配]` Issue 持续补充常用应用的动图抓取、多卡片收集与搜词路由。

---

## Task（工程与维护任务）

- `[ ]` **整理并发布 `v0.6.2` 维护版**：汇总首批 `v0.6.1` 用户反馈，打包修复短视频误返回与检查更新 403 降级后再统一发版。
- `[ ]` **补充 JVM 单元测试**：
  - `SystemServerHook`：`alpha=0 -> >0` 既有窗口与短视频浮层不误触发返回键的回归测试。
  - `UpdateChecker`：`403/429` 自动降级解析网页重定向 tag 的单元测试。
- `[ ]` **跟进并收口旧 Issue**：待 `#1`、`#2` 反馈者确认无问题后关闭对应 Issue。
- `[ ]` **同步更新 Notion 进度页**：待 `v0.6.2` 推进时统一更新开发记录与待办状态。
