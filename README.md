<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/banner-dark.png" />
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/banner-light.png" />
  <img alt="HyperHalo" src="docs/assets/banner-light.png" width="100%" />
</picture>

<p>
  <a href="https://github.com/SednaMi/HyperHalo/releases/latest">
    <img src="https://img.shields.io/github/v/release/SednaMi/HyperHalo?style=flat-square&color=111318&label=Release" alt="Release" />
  </a>
  <a href="https://github.com/SednaMi/HyperHalo/releases">
    <img src="https://img.shields.io/github/downloads/SednaMi/HyperHalo/total?style=flat-square&color=4B5563&label=Downloads" alt="Downloads" />
  </a>
  <a href="LICENSE">
    <img src="https://img.shields.io/github/license/SednaMi/HyperHalo?style=flat-square&color=4B5563&label=License" alt="License" />
  </a>
</p>

HyperHalo 是一个面向 Root 设备的 HyperOS 4 跨应用任意门模块，基于 **LSPosed（libxposed API 102）** 与 **Miuix Compose** 构建。它在保留宿主应用原生长按菜单的同时，把长按识别、单指拖拽、多卡片收集、文字大爆炸与自由小窗串联成一次连贯操作。

- [下载最新版本](https://github.com/SednaMi/HyperHalo/releases/latest) · [更新日志](CHANGELOG.md) · [反馈问题](https://github.com/SednaMi/HyperHalo/issues/new/choose)

## 实机预览

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/showcase-dark.png" />
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/showcase-light.png" />
  <img alt="HyperHalo 实机预览" src="docs/assets/showcase-light.png" width="100%" />
</picture>

## 工作方式

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/workflow-dark.png" />
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/workflow-light.png" />
  <img alt="HyperHalo 交互链路" src="docs/assets/workflow-light.png" width="100%" />
</picture>

## 主要能力

- **长按充能与单指接管**：接入系统传送门（`com.miui.contentextension`）与宿主边界识别。长按时先保留原生长按菜单，内容边缘亮起可中断光圈，移动手指或松手即取消；充能完成后由 `system_server` 接管触摸，单指即可拖出。
- **多卡片中转站与侧边栏联动**：支持在 QQ、微信、小红书等应用内连续抓取多张图片、动图和文字，统一收进悬浮中转站；拉出系统侧边栏时，中转站悬浮球会直接贴合在侧边栏下方，方便批量拖拽发送。
- **HyperLight 柔光玻璃与智感握持**：接入官方 HyperLight SFG API v1 与澎湃底层 `MiGlass` 柔光玻璃，支持 `ContentObserver` 跟随系统滑杆同步。侧边栏根据握持位置自动切换左右弹出，应用列表支持拖拽排序与 JSON 导入导出。
- **文字大爆炸与快捷胶囊**：拖入大爆炸后自动分词并高亮链接，支持单指滑动正反连选与二次炸词；悬浮胶囊内置汇率/单位换算、中英快译、离线二维码解码、验证码/取件码/日程提取，以及防过审 Emoji 链接清洗直达。
- **底部小白条长按识屏**：长按手势提示线触发由下向上推进的液态水波纹与无光晕洁净定格，划一道线即可自动吸附卡片、图标或文字块，支持微调边框与按住中间直接拖起（保留双击与电源键呼出小爱）。
- **跨应用实况图、动图与原图抓取**：支持小红书、抖音/抖音极速版、酷安、微信（聊天与朋友圈）实况图直抓（卡片带「实况」角标，保存相册及转发微信保持原生实况格式），以及 X（Twitter）、酷安、微信、QQ、抖音高清原图与 GIF 动图提取（带「GIF」角标）；建议实况图先点开待动态加载完成后抓取。分享或拖拽写入 MediaStore 的临时图片会在离开目标应用后尽早清理，并由系统在 20 秒后兜底唤醒删除。
- **自由小窗直达**：在 `system_server` 内拉起自由小窗并放行 `MIUIOP(10021)` 后台弹窗限制，支持 Gemini 两跳接力与主流应用搜词直达。

## 安装与启用

### 环境要求

- HyperOS 4（Android 12 / API 31 及以上）
- Root（KernelSU / KernelSU Next / Magisk / APatch）
- 支持 Modern libxposed API 102 的 LSPosed

### 步骤

1. 前往 [Releases](https://github.com/SednaMi/HyperHalo/releases/latest) 下载最新的正式签名 APK 并安装。
2. 在 **LSPosed** 中启用 **HyperHalo**，按下方表格勾选作用域。
3. **重启手机**，使系统框架、传送门与宿主 Hook 生效。
4. 打开 HyperHalo 授予「悬浮窗权限」，即可在支持的页面长按测试。

> [!NOTE]
> - 涉及 `system_server` 改动的版本更新或调整作用域后，需要重启一次手机。
> - 如果此前安装过旧包名 `com.hyperhalo`（`v0.4.0` 及以前），请先导出规则并卸载旧版，再安装当前 `io.github.sednami.hyperhalo` 正式包。

### 作用域说明

与 [`scope.list`](app/src/main/resources/META-INF/xposed/scope.list) 保持一致：

| 级别 | 应用 / 组件 | 包名 | 说明 |
| :--- | :--- | :--- | :--- |
| 必选 | 系统框架 | `system` | 指针接管、自由小窗、跨进程桥接、系统 Toast、临时图定时清理 |
| 必选 | 传送门 | `com.miui.contentextension` | 长按图文内容与组件边界回传 |
| 推荐 | 手机管家 | `com.miui.securitycenter` | 系统侧边栏位置识别与中转站贴边联动 |
| 按需 | 微信 | `com.tencent.mm` | 多卡片抓取、动图/表情提取、扫码联动 |
| 按需 | 小红书 | `com.xingin.xhs` | 多卡片抓取与长按增强 |
| 按需 | 抖音 | `com.ss.android.ugc.aweme` | 动图原图抓取（自动过滤加载动画与占位层） |
| 按需 | 酷安 | `com.coolapk.market` | 动态/大图页实况图与 GIF 动图提取 |
| 按需 | X（Twitter） | `com.twitter.android` | 信息流与大图页高清原图及 GIF 动图提取 |
| 按需 | 哔哩哔哩 | `tv.danmaku.bili` | 多卡片抓取与长按增强 |
| 按需 | 网易云音乐 | `com.netease.cloudmusic` | 多卡片抓取与长按增强 |
| 按需 | 知乎 | `com.zhihu.android` | 多卡片抓取与长按增强 |
| 按需 | 微博 | `com.sina.weibo` | 多卡片抓取与长按增强 |

> [!TIP]
> **QQ / TIM 无需勾选作用域**：已完全移除对 `com.tencent.mobileqq` / `com.tencent.tim` 的进程内 Hook（避免风控掉登录），改为纯外部方案（传送门 + Root 缓存原图匹配 + 局部录 GIF + 系统分享），在 LSPosed 中取消勾选即可。

## 常见问题

<details>
<summary>在设置里点「检查更新」提示 HTTP 403 怎么办？</summary>

GitHub 对未登录访问 `api.github.com` 限制每个出口 IP 每小时 60 次请求。如果手机连接了多人共用的代理节点，换一个较少人使用的节点或切回移动数据重试即可。

</details>

<details>
<summary>分享图片到其他应用后，相册里会不会留下临时文件？</summary>

不会长期残留。模块会在离开目标应用后尝试提前清理，同时由 `system_server` 在 20 秒后兜底唤醒清理，即使 HyperHalo 进程已被后台回收也能删干净。

</details>

<details>
<summary>遇到问题如何提交有效反馈？</summary>

在 **HyperHalo → 设置 → 导出诊断日志** 获取日志后，前往 [Issues](https://github.com/SednaMi/HyperHalo/issues/new/choose) 选择对应表单填写设备信息、版本号与复现步骤（上传前注意隐去个人隐私）。

</details>

## 从源码构建

需要 JDK 17 与 Android SDK（`compileSdk 37` / `minSdk 31`）：

```bash
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleRelease
```

## 相关文档与开源协议

- [更新日志 (CHANGELOG)](CHANGELOG.md)
- [待办与问题跟踪 (TODO)](docs/TODO.md)
- [参与贡献 (CONTRIBUTING)](CONTRIBUTING.md)
- [安全与隐私说明 (SECURITY)](SECURITY.md)

本项目基于 [GNU General Public License v3.0](LICENSE) 开源。任何引用、修改或二次分发本项目代码的衍生作品，均须注明出处并以兼容的 GPL-3.0 协议开源。

鸣谢：[Miuix](https://github.com/compose-miuix-ui/miuix) · [libxposed](https://github.com/libxposed/api) · [ZXing](https://github.com/zxing/zxing)
