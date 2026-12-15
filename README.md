# HyperHalo — HyperOS 4 任意门 Root 模块

基于 **LSPosed (libxposed API 102) + Miuix (Compose)** 构建的 HyperOS 4 跨应用任意门模块（原 `HyperPortal`），面向具备 Root 权限的设备。深度接入系统传送门抓取与底层指针接管，实现长按即提、单指连续拖拽、智感握持双侧弹出、文字大爆炸、跨应用动图原图抓取、**HyperLight SFG 柔光玻璃侧边栏**与多应用自由小窗直达。


## 核心特性

1. **Modern libxposed API 102 架构与开机预热**：
   - 采用 `META-INF/xposed/*` 现代模块声明与 `XposedServiceHelper` 远程配置同步，兼容最新 LSPosed（无 legacy API 警告）。
   - 支持开机/覆盖安装自动预热（`BootWarmupReceiver`）与应用内一键检查 GitHub Releases 更新（`UpdateChecker`）。
2. **双阶段可中断长按触发 + 超级小爱流光光圈**：
   - 接入 `com.miui.contentextension` 精准获取长按文字/图片内容及实际组件边界。
   - 先保留目标 App 原生长按菜单，同时在内容外框亮起可中断的流光充能光圈；移动手指或提前松手立即取消，充能完成后无缝接管触摸。
3. **智感握持双侧边栏 + HyperLight SFG 柔光玻璃**：
   - 完整接入官方 **HyperLight SFG API v1**（`HyperLightSoftGlassClient`）与澎湃 OS 4 底层硬件 `MiGlass` 柔光玻璃，外框 `20dp` 平滑超椭圆圆角 + `11/46` 同心图标圆角，无黑角裁切，支持 `ContentObserver` 实时跟随 HyperLight 预设/滑杆同步。
   - **智感握持**（`SmartHoldSideResolver`）：根据手势方向与位置自动决定左/右侧弹出，并支持拖拽中途带防抖迟滞切换侧边。
   - 底部用双层蚀刻玻璃分割线隔出固定微磨砂「文字大爆炸 / 复制」区；上方应用区支持自定义拖拽排序、规则启停、JSON 导入导出、高刷渐进加速滚动与上下边缘渐隐。
4. **文字大爆炸与防过审网址直达**：
   - 拖入「文字大爆炸」后自动智能分词并高亮 URL；支持单指滑动连选与回滑实时取消、高对比度已选词高亮、底部自适应预选预览卡片（`112dp`～`maxWidth`，最多 3 行）以及拖回大爆炸二次炸词。
   - 针对 HyperLight 玻璃模式提供高可读性面板调优与流畅的展开/弹出过渡动画。
   - 自动清洗因防过审而在链接中穿插的 Emoji / `[表情]` 隔断，拖给默认浏览器即可直达打开。
5. **跨应用动图原图抓取（抖音 / QQ / 微信）与系统 Toast**：
   - 支持抖音（Fresco / HEIF 序列，自动过滤评论区加载动画与占位层）、QQ（URLDrawable / Libra GIF）、微信（`MMAnimateView` / `MMGIFJNI` / `MMWXGFJNI`）动图无损直出或 GIF89a 转码保存至相册。
   - 保存到相册与复制文本均通过 `system_server` 稳定弹出系统 Toast。
6. **跨应用自由小窗直达**：
   - 在 `system_server` 中通过 `MiuiMultiWindowUtils`（兜底 AOSP Freeform）以自由小窗拉起目标 App，支持 Gemini 两跳接力与淘宝、京东、拼多多、网易云音乐、高德地图等搜词直达。

## 构建与启用

1. 使用 Android Studio 或命令行构建：
   ```bash
   ./gradlew :app:assembleRelease
   ```
2. 安装生成的 APK（若此前安装过旧包名 `com.hyperhalo` 的 `v0.4.0` 及以前版本，请先导出规则并卸载旧版，再安装当前 `io.github.sednami.hyperhalo` 正式包，以支持 LSPosed 官方仓库直接更新）。
3. 在 **LSPosed** 中启用 **HyperHalo**，勾选作用域：
   - `系统框架`（`system`）
   - `传送门`（`com.miui.contentextension`）
   - 抖音、QQ、微信等需要动图/长按增强抓取的第三方应用。
4. 重启设备以使系统框架与传送门 Hook 生效。
5. 打开 HyperHalo，授予「悬浮窗权限」，即可在任意支持长按识别的页面长按拖拽体验。

## 开源协议

本项目基于 [GNU General Public License v3.0 (GPL-3.0)](LICENSE) 开源。任何引用、修改或二次分发本项目代码的衍生作品，均须注明出处并以兼容的 GPL-3.0 协议开源。
