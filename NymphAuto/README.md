# NymphAuto

对标 **自动精灵 v26.5.0** 的离线自动化脚本工具复刻工程骨架。

**三条硬性约束（架构级保证，非"尽量"）：**
1. **不与安卓录屏抢权限** —— 全工程零 `MediaProjection` / `ACTION_MEDIA_PROJECTION`；截图走无障碍 `takeScreenshot`（Android 11+），更低版本走不依赖截图的节点/文字通道。
2. **完全离线** —— Manifest 无 `INTERNET` 权限（并 `tools:node="remove"` 剔除传递依赖）；无论坛/市场/登录/付费/广告/统计。
3. **兼容 Android 8–17，纯 arm64-v8a** —— minSdk 26 / targetSdk 36（预留 37）；`splits.abi` 仅打包 arm64-v8a。

## 工程结构

```
NymphAuto/
├── core/                         纯 JVM，零 Android 依赖，可 100% 单测
│   ├── model/Script.kt           领域模型：24 类动作 / 14 类条件 / 12 类变量 / 8 种滤镜 / 后置断言
│   ├── codec/ScriptCodec.kt      原生 JSON 编解码
│   ├── importer/                 多方言导入器（"完美兼容附件脚本"的载体）
│   │   ├── Importer.kt           路由 + 版本协商 + 明确报错
│   │   ├── ZdjlImporter.kt       自动精灵方言（中文动作名/嵌套条件/图片 base64/中英双轨枚举）
│   │   ├── ScriptBeanImporter.kt scriptBean 方言
│   │   └── LineImporter.kt       行分隔方言 + 截断 JSON 修复
│   ├── vision/
│   │   ├── ImageFinder.kt        NCC 模板匹配（积分图 + 多尺度 + 自适应降采样）
│   │   └── ImageFilters.kt       8 种滤镜（RGB/亮度/对比度/灰度/黑白/反相/颜色替换/轮廓）
│   ├── runner/                   回放侧闭环（纯逻辑，全部有单测）
│   │   ├── CapabilityMatrix.kt   能力矩阵四档：FULL / DEGRADED / RESTRICTED / UNAVAILABLE
│   │   ├── Preflight.kt          预检 + 依赖清单 + 五类失败归因 + 漂移预算 + 时间抖动
│   │   └── WaitStatus.kt         等待状态渲染（「目标」已等待 x s / 超时 y s）
│   └── expr/ExprEngine.kt        表达式引擎契约（QuickJS 在 app 层实现）
└── app/
    ├── engine/
    │   ├── ScreenSource.kt       截图源抽象 + 降级链 + 滤镜 + 能力探针（录屏兼容核心）
    │   ├── AutoClickService.kt   无障碍桥接：截图 + 节点树 + 全局动作 + 截图错误码
    │   ├── GestureEngine.kt      手势规划与串行派发 + 形态随机（亚像素 MOVE / 贝塞尔微弯）
    │   ├── NodeFinder.kt         不依赖截图的节点/文字查找 + 最小命中节点吸附 + 敏感节点检测
    │   └── ImeService.kt         脚本输入法（全按键 + 中文输入）
    ├── runner/
    │   ├── ScriptRunner.kt       执行器：动作/条件/监听/变量/跳转/子脚本 + 检查点闭环 + 断言归因
    │   ├── JsEngine.kt           QuickJS 封装 + zdjl.* 兼容 shim + 降级引擎
    │   └── VariableStore.kt       12 类型变量表
    ├── service/RunnerService.kt  前台服务 + 悬浮球/控制面板 + 状态机 + 能力档位/预检拦截
    ├── log/LogStore.kt           运行日志持久化（filesDir/logs，无网络）
    └── ui/                       MainActivity（脚本库 + 依赖摘要）/ FloatBall / BallPanel / LogActivity
```

core 另含：`log/RunLog.kt`（日志总线，环形缓冲 500 条 + 观察者）、`store/ScriptStore.kt`（脚本库持久化 + 依赖摘要推导）、`test/resources/golden_reashenghuo.zjs`（黄金样本：891KB 真实 .zjs 一个字节不改，作导入回归铁证）。

## 接入步骤

1. **Android SDK**：安装 SDK 36 + NDK（r26+，arm64），`local.properties` 配 `sdk.dir`。
2. **QuickJS**（脚本引擎）：`app/build.gradle.kts` 中取消对应绑定的注释（或把自编译的 `libquickjs.so` 放入 `app/src/main/jniLibs/arm64-v8a/`），实现 `QuickJsBinding` 接口后把 `RunnerService` 里的 `InMemoryEngine()` 换成 `QuickJsEngine(binding)`。
3. **OCR**（可选）：取消 ML Kit 中文识别依赖注释，在 `VisionPipeline` 上接 OCR 结果源。
4. **构建**：`./gradlew :app:assembleRelease`（产物仅 arm64）。

## 已验证移植的关键算法

- `ImageFinder`（NCC + 积分图 + 多尺度 + cost≤1e8 自适应降采样）从线上验证过的实现移植，返回命中坐标（支持"找图并点击其中心"——这是从点击器升级为自动化工具的关键能力）。
- `LineImporter.repairTruncated`（截断 JSON 括号栈补全 + 空 base64 回填）同样来自验证过的实现，配单测。

## 验证状态（本机实测）

- **core 模块编译**：Kotlin 2.0.21 零错误零警告通过（`kotlin-compiler-embeddable` + serialization 插件，minSdk 26 纯 JVM 部分）。
- **单测**：**55/55 通过**（Gradle `:core:test`）—— ImporterTest 6/6（zdjl 方言导入、版本协商拒绝未来版本、行分隔截断修复、空输入报错、.zjs 行分隔方言完整导入含 timeAfter/imageFilter、.zjs 版本协商）+ RunLogTest 4/4（保序、环形缓冲 500 上限、监听器绑定/解绑、导出文本）+ ScriptStoreTest 5/5（保存/列表/读取/删除往返、同名覆盖、坏文件跳过、文件名净化、目录自动创建）+ ImageFinderTest 7/7（NCC 匹配、积分图、多尺度、自适应降采样）+ ReplayChainTest 22/22（能力矩阵 5 / 依赖推导 2 / 预检 4 / 漂移预算 4 / 时间抖动 4 / 失败归因 2 / 等待渲染 1）+ GoldenScriptImportTest 11/11（黄金样本 round-trip，见下）。
- **APK 权限实测**（aapt2 转储）：生效 7 项系统权限 + 1 项 androidx 内部动态广播权限；**无 INTERNET、无 ACCESS_NETWORK_STATE**（`tools:node="remove"` 剔除传递依赖实测有效）；对比自动精灵 28 项。
- **静态核查**：`MediaProjection` 全工程仅出现在注释（零代码引用）。

## 交互能力（差评修复项）

| 能力 | 实现 |
| --- | --- |
| **脚本库持久化** | 导入即入库（`filesDir/scripts/*.json`），主界面列表展示名称/步数/保存时间，行内"运行/删除"；下次打开无需重新导入；同名覆盖、坏文件跳过、mtime 单调递增保证排序稳定 |
| **运行日志** | 导入/执行/异常/状态变更全流水入 `RunLog`（内存 500 条环形）+ 落盘 `filesDir/logs/nymphauto.log`（512KB 滚动）；主界面"查看运行日志"页支持实时刷新、分享导出（系统分享面板）、清空 |
| **浮窗控制** | 悬浮球点击展开控制面板：**开始/暂停/停止/收起**四个显式按钮；球体三态指示（灰=就绪/绿=执行中/黄=暂停）；拖动移动（面板跟随）、长按快捷停止；通知栏同步提供暂停/停止 |
| **导入报错可读** | 失败原因细化到具体类型（空内容 / 无法识别的格式 / 版本过高需升级），Toast + 日志双通道，不再只报"无法识别" |
- **版本体系**：zdjl 方言用独立兼容基线 `COMPAT_VERSION_CODE=26000010`（被复刻版本），与原生 `SCHEMA_VERSION` 严格分离，避免误判"版本过高"。

## .zjs 脚本兼容（v2.21+ 行分隔方言）

自动精灵 v2.21 起导出格式为**行分隔 NDJSON 式 `.zjs`**（首行元数据 + 每行一个顶层动作树）。导入器已按真实样本（v2.21 保存、891KB/57 动作）完整适配：

| 方言特性 | 处理方式 |
| --- | --- |
| 首行元数据（`description`=脚本名、`minVerCode`、`lastSaveScreenWidth/Height`） | 作脚本头解析；任一行非合法 JSON 即判非本方言，交回其他导入器 |
| 顶层 `location` 动作 / `点击`+`posData{type:location,x,y}` | 统一走三级坐标回退（`posData` → `location` → 顶层），`%`/`dp`/`px` 三种单位自动识别 |
| `控制执行`+`controlRunType` | `waitDelay` → WAIT（按 `delayUnit` 换算毫秒），`stop` → STOP |
| `scriptCallbacks` 回调字典 | `afterExecFinish`→afterAction、`afterConditionSuc`→onActionOk、`afterExecSuc`→afterScript、`beforeCondition`→beforeConditionCheck、`afterConditionFail`→onConditionFail |
| `conditionSet`+`matchMode`（or/and） | COMBINE 条件（ANY/ALL），子条件递归 |
| `textFount` 嵌套文字 / `colorFound`+`colorData` 对象 | APPEAR_TEXT / APPEAR_COLOR，含坐标与区域 |
| `timeAfter`（`"2026-03-31 04:17:02"` 绝对时间） | AFTER_TIME 时间门条件 → epoch 毫秒，执行器按系统时间比较 |
| `posData.imageData`（点击图片的图位）/ `conditionSet` 子条件图 | convertVisual 回退链读取，23/23 模板零丢失 |
| 单数 `imageFilter`/`filter`（`bw`/`grey`） | readFilterList 兼容对象与数组两种形态 |

**宽容导入**：单动作级 `runCatching` 异常隔离 + 安全类型转换（`asPrimitive`），单个畸形步骤只计数不拖垮整包；未知类型跳过数写入导入 note。实测：891KB 真实脚本导入 103ms，57/57 动作与元数据 `count` 精确吻合，导出→再导入往返一致。

## 精度链路与回放侧闭环

对"点击没反应 / 点歪了 / 界面变了"三类高频失败，本工程不做"更准的点击"，而是做**可确认、可归因、可定点修复**：

| 机制 | 实现 | 位置 |
| --- | --- | --- |
| **能力矩阵四档** | FULL（无障碍+截图）/ DEGRADED（缺截图，走节点通道）/ RESTRICTED（FLAG_SECURE 窗口或敏感页）/ UNAVAILABLE（AAPM 高级防护模式或无无障碍）。运行前浮窗显示档位，UNAVAILABLE 明确拦截，不带着必败的条件开跑 | `core/runner/CapabilityMatrix.kt` |
| **AAPM 检测** | Android 17 高级防护模式（`AdvancedProtectionManager`，API 36 + `QUERY_ADVANCED_PROTECTION_MODE` 权限）会撤销非无障碍工具的权限——检测到即诚实告知，**不绕过** | `app/engine/ScreenSource.kt`（CapabilityProbe） |
| **敏感页检测** | `isAccessibilityDataSensitive()`（Android 16 严格执行）→ 语义吸附/预览/断言在敏感页全部失效，降档 RESTRICTED 并明示 | `app/engine/NodeFinder.kt` |
| **预检** | 导入即推导依赖清单（目标包 / 需截图 / 参考分辨率 / 方向 / 图片步骤数），运行前比对当前环境：方向或宽高比不符直接拦截并说明差异 | `core/runner/Preflight.kt` |
| **后置断言** | 每步可声明"期望发生什么"；断言失败与坐标未命中分开归因——界面逻辑变了要重拾取（ASSERT_FAIL），还是只是这次没点到（COORD_MISS） | `core/model/Script.kt`（postCondition）+ `ScriptRunner.kt` |
| **检查点制闭环** | 点击类动作带参考图的步骤，命中后与上一步锚点位置比对：单次修正 >8px 或累计 >40px 判"布局已变"直接失败，**不静默挪点**；闭环仅在 FULL 档启用 | `ScriptRunner.kt` + `Preflight.kt`（DriftTracker） |
| **五类失败归因** | COORD_MISS / ASSERT_FAIL / WAIT_TIMEOUT / CHANNEL_LOST / ENV_MISMATCH，各带修复建议，浮窗 + Toast + 日志三通道上报并附步骤号 | `Preflight.kt`（FailReason） |
| **时间抖动** | 等待/轮询间隔叠加对数正态抖动（σ=0.06 ≈ ±6%，Box-Muller + 固定种子可复现；σ=0 退化为常量） | `Preflight.kt`（JitterSampler） |
| **形态随机** | 点击注入 1~2 个 ±0.5px 亚像素 MOVE；滑动二次贝塞尔微弯（偏移≈弧长 5%，符号随机）；固定种子可复现。pressure/size 维度需 Shizuku `injectInputEvent` 通道，**未接入**，如实标注为当前通道上限 | `app/engine/GestureEngine.kt` |
| **D1 修复（回归铁证）** | 自动精灵顶层 `repeatCount:0` 是无限循环哨兵，旧导入器 `coerceAtLeast(1)` 吞掉导致脚本跑一轮就停；现已按引擎契约 `0=无限` 导入，黄金样本测试一个字节不改看守此回归 | `ZdjlImporter.kt` + `GoldenScriptImportTest.kt` |

**当前边界（如实说明）**：录制与坐标拾取器不在本工程范围（NymphAuto 是 `.zjs` **回放引擎**，不生产脚本）；Shizuku 通道未接入，pressure/size 形态随机与 binder died 重连暂无；命中预览仅语义路径成立（`findSmallestNodeAt` 最小命中节点），像素路径无预览，结果确认依赖后置断言与实跑。

## 测试策略

- `core` 全部逻辑（导入器/匹配器/模型/闭环）JVM 单测，无需设备。
- 黄金样本：每个方言准备真实导出样例，断言 `导入→导出→再导入` 往返一致（`热爱生活.zjs`，891585 字节 / 57 步，SHA256 `20e901fa…`，一个字节不改，作 CI 铁证）。
- 设备冒烟：Android 8 / 11 / 13 / 14 / 16 五档，各跑"无障碍开启 → 导入 → 运行 → 暂停 → 停止"，并全程开启系统录屏验证共存。

## 合规声明

本工程仅做**功能与脚本格式层面的互操作**，不包含也不使用自动精灵的任何代码、资源与资产。工具定位为辅助个人合法的重复操作，请勿用于抢单、刷量、游戏外挂或任何违规用途。

详细方案（功能矩阵 / 降级链设计 / 里程碑 / 风险）见 `../NymphAuto-复刻方案.md`。

## 开源协议与合规

### 本工程协议

NymphAuto 源码采用 **MIT License**（完整文本见仓库根目录 `LICENSE`）。Copyright (c) 2026 NymphAuto contributors。

### 第三方依赖许可证

| 组件 | 版本 | 许可证 | 用途 |
| --- | --- | --- | --- |
| Kotlin 标准库 | 2.0.21 | Apache License 2.0（JetBrains） | 语言运行时 |
| kotlinx.coroutines | 1.9.0 | Apache License 2.0（JetBrains） | 协程（执行器/服务） |
| kotlinx.serialization-json | 1.7.3 | Apache License 2.0（JetBrains） | 脚本 JSON 编解码 |
| AndroidX core-ktx / appcompat | 1.15.0 / 1.7.0 | Apache License 2.0（AOSP） | Android 兼容层 |
| Google Material Components | 1.12.0 | Apache License 2.0（Google） | 界面组件 |
| JUnit 4 / Hamcrest | 4.13.2 | EPL 1.0 / BSD 3-Clause | **仅测试期**，不进入 APK |
| Android SDK | API 26–36 | Apache License 2.0（AOSP） | 编译与平台 API |

上述依赖均通过 Gradle 声明解析，未修改其源码；发行版 APK 内不含任何 GPL/AGPL 组件。QuickJS 引擎与 OCR 为**注释态可选依赖**（默认不接入，故不影响上述清单；接入时需另行核对 quickjs-ng 的 MIT 与 ML Kit 的 Apache 2.0）。

### 互操作与商标声明

- **无代码复用**：本工程未反编译、未打包、未引用自动精灵的任何代码、资源、素材与图标；`.zjs` 兼容仅通过解析其**公开导出的脚本文件格式**实现（属数据格式互操作）。
- **商标归属**："自动精灵"名称、图标及相关商标归其权利人所有，本工程与之无任何关联、未经其授权，亦不代表其认可本工程。
- **隐私与网络**：APK **不含 INTERNET 权限**（aapt2 实测核验），不收集、不上传任何数据；运行日志仅写入本机 `filesDir/logs/`，分享导出完全由用户手动触发。
- **分发签名**：发行版 APK 使用本地生成的测试密钥签名，仅用于功能验证；再分发者应使用自有密钥重签，并对最终用户的使用行为负责。

### 使用限制

按 MIT 协议授予使用、复制、修改、合并、发布、分发、再授权权利，但**必须保留上述版权声明与许可声明**；使用者需自行确保其用途符合当地法律法规与目标 App 的服务条款。

## 本机构建记录（已实测出包）

| 项 | 值 |
| --- | --- |
| 工具链 | JDK 20 + Gradle 9.3.0 + Kotlin 2.0.21 + Android SDK 36 + build-tools 36.0.0 |
| Release APK | **`NymphAuto-release.apk`，1399323 字节（1.33 MB）**（R8 混淆 + 资源压缩，单 dex，zipalign + APK Signature Scheme v2/v3 签名） |
| Debug APK | `NymphAuto-debug.apk`，6406867 字节（6.1 MB）（保留完整日志，便于排查） |
| 单测 | **55/55 通过**（core 模块 JVM 单测） |
| 包信息 | `dev.nymph.auto` v1.0.0(1)，minSdk 26 / targetSdk 36 |
| 权限核验 | 生效 7 项系统权限 + 1 项 androidx 内部动态广播权限；**无 INTERNET、无 ACCESS_NETWORK_STATE** |
| 组件核验 | MainActivity（LAUNCHER）/ LogActivity / AutoClickService（accessibility-service）/ RunnerService / ImeService 均已就位 |
| 签名 | 测试密钥 `nymphauto.jks`（CN=NymphAuto，证书 SHA-256 `361722d6…`，与 v1.0.0 首版**同钥**，支持原地升级）；**分发前请替换为自己的签名密钥**，私钥不随工程分发 |

**构建期修复的缺陷**（已回写源码）：
1. Manifest 的 tools 命名空间 URI 笔误（`apk/res/tools` → `tools`）导致 AAPT 拒绝 `tools:node="remove"`。
2. `method.xml` 使用了平台 schema 中不存在的 `android:supportsInlineImage` 属性。
3. app 模块 6 处 Kotlin 错误（`dispatch` 返回值语义、`resolvePx` 不存在、Float/Double 密度传参、`textRegex` 误用为 Action 字段、`ensureActive` 需 CoroutineContext 版本、SAF 回调可空串）——core 单测绿不代表 app 层零错，本次全量编译补齐。
4. VIBRATOR_SERVICE 废弃警告 → VibratorManager 分支。
5. `item_script.xml` 误用 `android:minimumWidth`（不存在该属性）→ 统一 `minWidth`；AAPT 链接期报错回写。

**签名说明**：release 包使用本机生成的测试密钥签名（CN=NymphAuto），**分发前请替换为自己的签名密钥**（`keytool -genkeypair` + `apksigner sign`，或配 `signingConfigs`）。私钥不随工程分发。

**已知边界（如实说明）**：本包未集成 QuickJS so（依赖为注释态），"运行 JS 代码/JS 函数"动作与 JS 表达式条件走内存降级引擎 `InMemoryEngine`（仅支持简单字面量）；接入步骤见上一节，补上 `libquickjs.so` 后即可切换完整引擎。OCR（ML Kit）同样为可选接入。Shizuku 通道未接入：pressure/size 维度的形态随机、安全窗口截图暂不可用（检测到即降档明示，不假装成功）。本工程是 `.zjs` **回放引擎**，不含录制与坐标拾取器。手势、找图（NCC）、节点、条件、监听、变量、导入器、能力矩阵、预检、后置断言、检查点闭环均为完整实现。
