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
│   ├── model/Script.kt           领域模型：24 类动作 / 14 类条件 / 12 类变量 / 8 种滤镜
│   ├── codec/ScriptCodec.kt      原生 JSON 编解码
│   ├── importer/                 多方言导入器（"完美兼容附件脚本"的载体）
│   │   ├── Importer.kt           路由 + 版本协商 + 明确报错
│   │   ├── ZdjlImporter.kt       自动精灵方言（中文动作名/嵌套条件/图片 base64）
│   │   ├── ScriptBeanImporter.kt scriptBean 方言
│   │   └── LineImporter.kt       行分隔方言 + 截断 JSON 修复
│   ├── vision/ImageFinder.kt     NCC 模板匹配（积分图 + 多尺度 + 自适应降采样）
│   └── expr/ExprEngine.kt        表达式引擎契约（QuickJS 在 app 层实现）
└── app/
    ├── engine/
    │   ├── ScreenSource.kt       截图源抽象 + 降级链（录屏兼容核心）
    │   ├── AutoClickService.kt   无障碍桥接：截图 + 节点树 + 全局动作
    │   ├── GestureEngine.kt      手势规划与串行派发
    │   ├── NodeFinder.kt         不依赖截图的节点/文字查找
    │   └── ImeService.kt         脚本输入法（全按键 + 中文输入）
    ├── runner/
    │   ├── ScriptRunner.kt       执行器：动作/条件/监听/变量/跳转/子脚本
    │   ├── JsEngine.kt           QuickJS 封装 + zdjl.* 兼容 shim + 降级引擎
    │   └── VariableStore.kt      12 类型变量表
    ├── service/RunnerService.kt  前台服务 + 悬浮球 + 状态机
    └── ui/                       MainActivity / FloatBall 骨架
```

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
- **单测**：`ImporterTest` 6/6 通过 —— zdjl 方言导入（名称/参考分辨率/3 动作/跳过未知/百分比坐标/`minSimilarPercent`）、版本协商拒绝未来版本脚本、行分隔截断修复、空输入报错、.zjs 行分隔方言完整导入（location/posData/scriptCallbacks/conditionSet/timeAfter/imageFilter）、.zjs 版本协商。
- **静态核查**：`MediaProjection` 全工程仅出现在注释（零代码引用）；`INTERNET` / `ACCESS_NETWORK_STATE` 均以 `tools:node="remove"` 显式移除；生效权限 7 项（对比自动精灵 28 项）。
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

## 测试策略

- `core` 全部逻辑（导入器/匹配器/模型）JVM 单测，无需设备。
- 黄金样本：每个方言准备真实导出样例，断言 `导入→导出→再导入` 往返一致。
- 设备冒烟：Android 8 / 11 / 13 / 14 / 16 五档，各跑"无障碍开启 → 导入 → 运行 → 暂停 → 停止"，并全程开启系统录屏验证共存。

## 合规声明

本工程仅做**功能与脚本格式层面的互操作**，不包含也不使用自动精灵的任何代码、资源与资产。工具定位为辅助个人合法的重复操作，请勿用于抢单、刷量、游戏外挂或任何违规用途。

详细方案（功能矩阵 / 降级链设计 / 里程碑 / 风险）见 `../NymphAuto-复刻方案.md`。

## 本机构建记录（已实测出包）

| 项 | 值 |
| --- | --- |
| 工具链 | JDK 17（Zulu 20 不满足 AGP 工具链要求）+ Gradle 8.9 + AGP 8.7.2 + SDK 36 + build-tools 36.0.0 |
| Release APK | **`/workspace/NymphAuto-release.apk`，1.35 MB**（R8 混淆 + 资源压缩，单 dex，已 zipalign + apksigner 签名） |
| Debug APK | `/workspace/NymphAuto-debug.apk`，6.3 MB（保留完整日志，便于排查） |
| 包信息 | `dev.nymph.auto` v1.0.0(1)，minSdk 26 / targetSdk 36 |
| 权限核验 | 生效权限 6 项 + 1 项 androidx 内部动态广播权限；**无 INTERNET、无 ACCESS_NETWORK_STATE** |
| 组件核验 | MainActivity（LAUNCHER）/ AutoClickService（accessibility-service）/ RunnerService / ImeService 均已就位 |

**构建期修复的缺陷**（已回写源码）：
1. Manifest 的 tools 命名空间 URI 笔误（`apk/res/tools` → `tools`）导致 AAPT 拒绝 `tools:node="remove"`。
2. `method.xml` 使用了平台 schema 中不存在的 `android:supportsInlineImage` 属性。
3. app 模块 6 处 Kotlin 错误（`dispatch` 返回值语义、`resolvePx` 不存在、Float/Double 密度传参、`textRegex` 误用为 Action 字段、`ensureActive` 需 CoroutineContext 版本、SAF 回调可空串）——core 单测绿不代表 app 层零错，本次全量编译补齐。
4. VIBRATOR_SERVICE 废弃警告 → VibratorManager 分支。

**签名说明**：release 包使用本机生成的测试密钥签名（CN=NymphAuto），**分发前请替换为自己的签名密钥**（`keytool -genkeypair` + `apksigner sign`，或配 `signingConfigs`）。私钥不随工程分发。

**已知边界（如实说明）**：本包未集成 QuickJS so（依赖为注释态），"运行 JS 代码/JS 函数"动作与 JS 表达式条件走内存降级引擎 `InMemoryEngine`（仅支持简单字面量）；接入步骤见上一节，补上 `libquickjs.so` 后即可切换完整引擎。OCR（ML Kit）同样为可选接入。手势、找图（NCC）、节点、条件、监听、变量、导入器均为完整实现。
