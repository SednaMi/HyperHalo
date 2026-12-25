# 参与贡献 / Contributing

感谢你对 **HyperHalo** 的关注！无论是反馈 Bug、补充应用适配需求，还是提交代码修复，都非常欢迎。

## 开发环境

- **JDK 17**
- **Android Studio**（或命令行 Gradle Wrapper，需配置 `compileSdk 37` / `minSdk 31`）
- 具备 Root 与 **libxposed API 102** 环境的 HyperOS 4 真机（用于验证 Hook 与悬浮窗效果）

## 代码与设计规范

1. **UI 组件规范**：应用界面严格使用 **Miuix Compose**（`top.yukonga.miuix.kmp`），请勿混用 Material3 组件。
2. **安全与隐私**：
   - 严禁提交 `local.properties`、签名密钥（`*.jks` / `*.keystore`）或个人调试日志。
   - 新增 `system_server` 中继接口时必须校验调用方 UID 与方法白名单。
3. **测试要求**：提交 PR 前请确认本地 JVM 单元测试全部通过：
   ```bash
   ./gradlew :app:testDebugUnitTest
   ```
4. **提交信息**：推荐使用简洁的 Conventional Commits 前缀，如 `feat:`、`fix:`、`perf:`、`docs:`、`chore:`。

## 开源协议

提交至本仓库的代码均视为同意按 [GNU General Public License v3.0 (GPL-3.0)](LICENSE) 协议开源。
