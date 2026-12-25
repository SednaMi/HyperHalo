<div align="center">

<img src="docs/assets/logo.svg" width="96" height="96" alt="HyperHalo Logo" />

# HyperHalo

**HyperOS 4 任意门与多卡片中转站 LSPosed Root 模块**

*长按即提 · 单指拖拽 · 文字大爆炸 · 动图原图抓取 · HyperLight 柔光玻璃侧边栏 · 自由小窗直达*

<p>
  <a href="https://github.com/SednaMi/HyperHalo/releases/latest">
    <img src="https://img.shields.io/github/v/release/SednaMi/HyperHalo?style=flat-square&color=38BDF8&label=Release" alt="Latest Release" />
  </a>
  <a href="https://github.com/SednaMi/HyperHalo/releases">
    <img src="https://img.shields.io/github/downloads/SednaMi/HyperHalo/total?style=flat-square&color=A78BFA&label=Downloads" alt="Downloads" />
  </a>
  <a href="https://github.com/SednaMi/HyperHalo/stargazers">
    <img src="https://img.shields.io/github/stars/SednaMi/HyperHalo?style=flat-square&color=FF6B8B&label=Stars" alt="Stars" />
  </a>
  <a href="LICENSE">
    <img src="https://img.shields.io/github/license/SednaMi/HyperHalo?style=flat-square&color=FF9A44&label=License" alt="License" />
  </a>
  <img src="https://img.shields.io/badge/HyperOS%204-libxposed%20API%20102-0F172C?style=flat-square&logo=xiaomi&logoColor=FF6900" alt="HyperOS 4 · API 102" />
</p>

<p>
  <a href="#-核心特性">核心特性</a> •
  <a href="#-安装与启用">安装与启用</a> •
  <a href="#-常见问题">常见问题</a> •
  <a href="#-从源码构建">源码构建</a> •
  <a href="CHANGELOG.md">更新日志</a> •
  <a href="https://github.com/SednaMi/HyperHalo/releases/latest">立即下载</a>
</p>

<br />

<img src="docs/assets/hero-banner.png" width="100%" alt="HyperHalo Hero Banner" />

</div>

---

## ✨ 核心特性

基于 **LSPosed（libxposed API 102）+ Miuix Compose** 构建，面向具备 Root 权限的 HyperOS 4 设备（原 `HyperPortal`）。深度接入系统传送门与底层指针接管，把跨应用拖拽、收集、识词与小窗流转融进一套丝滑手势里。

<p align="center">
  <img src="docs/assets/showcase-features.png" width="100%" alt="HyperHalo Feature Showcase" />
</p>

| 能力 | 亮点说明 |
| :--- | :--- |
| **🌈 双阶段流光充能 & 单指拖拽** | 接入 `com.miui.contentextension` 精准识别图文与组件边界；先保留原生长按菜单并点亮可中断的流光充能光圈，移动或松手即刻取消，充能完成后无缝接管指针单指拖出。 |
| **🗂️ 多卡片中转站 & 侧边栏联动** | 支持在 QQ、微信、小红书等应用内连续抓取多张图片、GIF 与文本，统一汇总进轻量中转站悬浮球，联动系统侧边栏自然贴边落位，一键批量拖拽发送。 |
| **🫧 HyperLight 柔光玻璃 & 智感握持** | 完整接入 **HyperLight SFG API v1** 与澎湃 OS 4 硬件 `MiGlass` 柔光玻璃，`20dp` 平滑超椭圆圆角 + 蚀刻分割线；自动根据手势方向与位置在左右侧切换弹出，支持拖拽排序与 JSON 规则导入导出。 |
| **💥 文字大爆炸 & 悬浮快捷胶囊** | 拖入大爆炸自动智能分词并高亮 URL，支持单指连选与回滑取消、二次炸词；悬浮胶囊内置 **汇率/单位换算、中英快译、离线二维码解码、验证码/取件码/日程提取** 以及 **防过审 Emoji 链接清洗直达**。 |
| **🎞️ 跨应用动图原图抓取 & 零残留清理** | 支持微信、QQ、抖音动图/表情无损直出或 GIF89a 转码保存相册，系统级 Toast 提示；分享与拖拽产生的临时 MediaStore 图片会在离开目标应用后尽早清理（20 秒兜底自动清除）。 |
| **🪟 自由小窗直达 & HMA 隐藏兼容** | 在 `system_server` 内通过 `MiuiMultiWindowUtils` 拉起自由小窗（突破 `MIUIOP(10021)` 后台弹窗拦截），支持 Gemini 两跳接力与主流应用搜词直达；`v0.6.1+` 通过系统层安全中继，**无需取消 HMA 隐藏**即可在 QQ、微信内正常多抓。 |

---

## 🧩 架构概览

<details>
<summary>点击展开 4 层工作流示意图</summary>

```mermaid
flowchart LR
    A["宿主长按 / 系统传送门<br/>(ContentCaptureHook · MiuiContentExtensionHook)"] --> B["system_server 接管与中继<br/>(SystemServerHook · HMA Relay · Freeform)"]
    B --> C["HyperHalo 悬浮层<br/>(GlowHalo · HyperLight 侧边栏 · 中转站 · 大爆炸)"]
    C --> D["目标动作执行<br/>(自由小窗直达 · 动图保存 · 快捷胶囊 · 临时图清理)"]
```

- **现代模块规范**：采用 `META-INF/xposed/*`（libxposed API 102）声明与 `XposedServiceHelper` 远程配置同步，支持开机/覆盖安装自动预热。
- **隐私与安全**：全部识词、二维码、转码与中转流程均在本地完成；`system_server` 中继严格校验调用方 UID 与方法白名单。

</details>

---

## 🚀 安装与启用

### 环境要求

- **系统**：HyperOS 4（Android 12 / API 31 及以上；推荐搭配支持 HyperLight SFG 的机型以获得完整柔光玻璃效果）
- **权限**：已 Root（KernelSU / KernelSU Next / Magisk / APatch）
- **框架**：支持 **libxposed API 102** 的新版 LSPosed

### 快速上手

1. 前往 [Releases](https://github.com/SednaMi/HyperHalo/releases/latest) 下载最新的正式签名 APK 并安装。
2. 打开 **LSPosed**，启用 **HyperHalo**，按下方表格勾选作用域。
3. **重启手机**，使 `system_server`、系统传送门与宿主应用 Hook 全部生效。
4. 打开 **HyperHalo**，授予「悬浮窗权限」，即可在支持的页面长按体验流光充能与单指拖拽。

> [!IMPORTANT]
> - 每次更新涉及系统侧修复的版本（例如 `v0.6.1`）或修改 LSPosed 作用域后，**请重启一次手机**让改动生效。
> - 若此前安装过旧包名 `com.hyperhalo` 的 **`v0.4.0` 及更早版本**，请先在旧版中导出规则并卸载，再安装当前 `io.github.sednami.hyperhalo` 正式包。

### 推荐 LSPosed 作用域

与 [`scope.list`](app/src/main/resources/META-INF/xposed/scope.list) 保持一致：

| 分类 | 应用 / 组件 | 包名 | 作用 |
| :--- | :--- | :--- | :--- |
| **核心必选** | 系统框架 | `system` | 指针接管、自由小窗拉起、HMA 中继、系统 Toast、临时图定时清理 |
| **核心必选** | 传送门 | `com.miui.contentextension` | 长按图文识别与组件边界回传 |
| **推荐勾选** | 手机管家 | `com.miui.securitycenter` | 系统侧边栏位置识别与中转站自然贴边 |
| **按需勾选** | 微信 | `com.tencent.mm` | 多卡片抓取、动图/表情抓取、扫码联动 |
| **按需勾选** | QQ / TIM | `com.tencent.mobileqq`、`com.tencent.tim` | 轻量安全模式多卡片抓取与动图提取 |
| **按需勾选** | 小红书 | `com.xingin.xhs` | 多卡片抓取与长按增强 |
| **按需勾选** | 抖音 | `com.ss.android.ugc.aweme` | 动图原图抓取（自动过滤加载动画与占位层） |
| **按需勾选** | 哔哩哔哩 | `tv.danmaku.bili` | 长按增强与多卡片抓取 |
| **按需勾选** | 网易云音乐 | `com.netease.cloudmusic` | 长按增强与多卡片抓取 |
| **按需勾选** | 知乎 | `com.zhihu.android` | 长按增强与多卡片抓取 |
| **按需勾选** | 微博 | `com.sina.weibo` | 长按增强与多卡片抓取 |

---

## ❓ 常见问题

<details>
<summary><b>1. 用了 HMA（隐藏应用列表）把 HyperHalo 藏起来了，QQ/微信还能多抓吗？</b></summary>

可以！从 `v0.6.1` 开始，模块在检测到直连桥接被 HMA 拦截时，会自动切换至 `system_server` 安全中继通道，**无需取消对 QQ/微信的隐藏**，直接正常使用多卡片抓取。

</details>

<details>
<summary><b>2. 在设置里点「检查更新」弹出 HTTP 403 是怎么回事？</b></summary>

这通常是**当前网络出口 IP 撞到了 GitHub 接口限流**（未登录状态下 `api.github.com` 限制每个 IP 每小时 60 次请求）。如果您正在使用多人共用的代理节点，切换一个用的人少一点的节点或换用移动数据重试即可恢复。

</details>

<details>
<summary><b>3. 分享图片到其他应用后，相册里会不会留下临时文件？</b></summary>

不会长期残留。模块会在离开目标应用后尝试提前清理，并由 `system_server` 在 **20 秒** 后兜底唤醒清理临时 MediaStore 图片（即使 HyperHalo 进程已被系统后台回收也能正常完成清理）。

</details>

<details>
<summary><b>4. 遇到 Bug 怎么反馈最容易被快速修好？</b></summary>

打开 **HyperHalo → 设置 → 导出诊断日志**，然后前往 [Issues](https://github.com/SednaMi/HyperHalo/issues/new/choose) 选择对应的模板提交，附上截图/录屏与关键日志（注意遮挡个人隐私）。

</details>

---

## 🛠️ 从源码构建

环境要求：**JDK 17** + **Android SDK**（`compileSdk 37` / `minSdk 31`）。

```bash
# 运行 JVM 单元测试
./gradlew :app:testDebugUnitTest

# 构建 Release APK（未配置签名环境变量时自动回退 debug 签名）
./gradlew :app:assembleRelease
```

---

## 🤝 参与贡献与安全说明

- 📝 版本变更记录：[CHANGELOG.md](CHANGELOG.md)
- 🛠️ 参与开发与提交规范：[CONTRIBUTING.md](CONTRIBUTING.md)
- 🔒 隐私边界与漏洞反馈：[SECURITY.md](SECURITY.md)
- 🐛 Bug 反馈 / 应用适配 / 功能建议：[GitHub Issues](https://github.com/SednaMi/HyperHalo/issues/new/choose)

## 📄 开源协议与致谢

本项目基于 **[GNU General Public License v3.0 (GPL-3.0)](LICENSE)** 开源。任何引用、修改或二次分发本项目代码的衍生作品，均须注明出处并以兼容的 GPL-3.0 协议开源。

感谢以下开源项目与组件：
[Miuix](https://github.com/compose-miuix-ui/miuix) · [libxposed](https://github.com/libxposed/api) · [ZXing](https://github.com/zxing/zxing) · HyperLight SFG API
