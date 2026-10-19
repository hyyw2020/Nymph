# Nymph

两个 Android **无障碍自动化**项目的源码与设计文档仓库。

| 目录 | 项目 | 定位 |
| --- | --- | --- |
| [`PureClick/`](PureClick/) | PureClick v1.1.0 | 前身项目：点击器（8 种手势引擎 / 行分隔脚本导入 / NCC 找图） |
| [`NymphAuto/`](NymphAuto/) | NymphAuto v1.0.0 | 复刻并扩展"自动精灵"全部功能的自动化脚本工具（本仓库主推） |
| [`docs/`](docs/) | 设计文档 | 两份评审/方案文档，见下 |

## 文档

- [docs/PureClick-架构分析与开发方向.md](docs/PureClick-架构分析与开发方向.md) —— PureClick 架构评审（31 文件/约 3260 行）：识别 12 项风险（引擎与 UI 脱节、导入脚本无分辨率映射、`stopForeground` API 等级问题等），给出 P0/P1/P2 开发路线图
- [docs/NymphAuto-复刻方案.md](docs/NymphAuto-复刻方案.md) —— NymphAuto 完整方案：功能矩阵（24 类动作 / 14 类条件 / 12 类变量 / 8 种滤镜 / 10 个监听时机）、截图降级链、API 26–37 兼容矩阵、权限从 28 项压到 7 项、M0–M5 里程碑、风险对策、本机出包验证记录

## NymphAuto 快速了解

对标自动精灵 v26.5.0 的**完全离线**复刻版，三条硬性约束：

1. **不与录屏抢权限** —— 零 `MediaProjection`；截图走无障碍 `takeScreenshot`（Android 11+），更低版本走节点树/文字通道，任何层级都与系统录屏共存
2. **完全离线** —— 无 INTERNET 权限（`tools:node="remove"` 剔除传递依赖）；无论坛/市场/登录/付费
3. **Android 8–17** —— minSdk 26 / targetSdk 36，纯 arm64-v8a

已验证：core 模块 Kotlin 2.0.21 零警告编译；**单测 55/55**（含 891KB 黄金样本 `.zjs` 的导入 round-trip 回归）；release APK **1.33 MB**（R8 混淆 + APK Signature Scheme v2/v3 签名）。APK 二进制不纳入 git，见 [Releases](../../releases) 与 [NymphAuto/README.md](NymphAuto/README.md) 的构建记录。

在三条硬约束之上，v1.0.0 补齐**回放侧闭环**：能力矩阵四档（FULL/DEGRADED/RESTRICTED/UNAVAILABLE）、预检（依赖清单事前拦截）、后置断言、检查点制闭环 + 漂移预算（单次 8px / 累计 40px）、五类失败归因、时间抖动（对数正态 ±6%，固定种子可复现）——失败可确认、可归因、可定点修复，详见 [NymphAuto/README.md](NymphAuto/README.md)。

### 构建

```bash
# 需要 JDK 17 + Android SDK 36 + Gradle 8.9+
cd NymphAuto
gradle :app:assembleRelease    # 产物 app/build/outputs/apk/release/
```

QuickJS 脚本引擎（`libquickjs.so` ~1MB）与 ML Kit OCR 为可选接入，未接入时 JS 动作走内存降级引擎；接入步骤见 [NymphAuto/README.md](NymphAuto/README.md)。

## 开源协议

[MIT](LICENSE)。仅作**功能与脚本格式层面的互操作**复刻，不含也不使用自动精灵的任何代码、资源与资产。

## 合规使用声明

本仓库项目定位为辅助个人合法的重复操作。**请勿**用于游戏外挂、抢单、刷量、侵犯他人隐私或任何违反当地法律法规及平台规则的用途。使用者需自行承担全部责任。
