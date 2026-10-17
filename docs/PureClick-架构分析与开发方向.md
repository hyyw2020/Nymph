# PureClick v1.1.0 源码架构分析与开发方向

> 分析对象：`PureClick-source-v1.1.0.zip`（Gitee: nlxxai/Nymph）
> 包名 `com.pureclick.app` / versionCode 2 / versionName 1.1.0
> 代码规模：31 个文件、约 3260 行（其中 Kotlin 源码约 2000 行）

---

## 一、项目定位与技术栈

**一句话定位**：一个**完全离线、无网络权限**的 Android 无障碍手势注入工具，把用户在本机录制的坐标序列按脚本反复重放。

| 维度 | 现状 |
| --- | --- |
| 语言 / 构建 | 纯 Kotlin，Gradle KTS，单模块 `:app` |
| SDK | minSdk 24 / targetSdk 35 / compileSdk 36，JDK 17 |
| UI | 传统 `Activity` + `findViewById` + XML 布局（无 Compose、无 ViewModel、无架构组件） |
| 核心依赖 | 仅 2 个运行时库：`kotlinx-coroutines-android 1.9.0`、`kotlinx-serialization-json 1.7.3` |
| 权限面 | 悬浮窗、前台服务、通知、振动、忽略电池优化；**并用 `tools:node="remove"` 显式剔除 INTERNET / ACCESS_NETWORK_STATE** |
| 合规姿态 | `allowBackup=false`，无障碍声明中写明"不读取屏幕内容、不上传数据、完全离线" |
| 测试 | 仅 `ScriptImporterTest`（JUnit4 + Jackson + networknt JSON Schema），4 条断言 + 2 条导入用例 |

**这是本项目最鲜明的架构性格：极简、零网络、依赖克制。** 整个发布包只有 38KB 源码，运行时依赖只有协程和序列化两个库——作为一个需要长期在前台跑的工具，这是刻意而正确的选择。

---

## 二、分层架构

```
┌─────────────────────────────────────────────────────────────┐
│  UI 层                                                       │
│  MainActivity（配置/脚本列表/导入导出）                        │
│  BallView（悬浮球）· PickView（全屏坐标拾取层）                │
├─────────────────────────────────────────────────────────────┤
│  编排层  RunnerService（前台服务）                            │
│  状态机 IDLE / RUNNING / PAUSED，通知栏 + 悬浮球双通道控制      │
├─────────────────────────────────────────────────────────────┤
│  执行层  ScriptRunner（suspend 协程循环）                     │
│  百分比→像素、抖动、随机延时、暂停续跑、图像条件判定            │
├──────────────────────┬──────────────────────────────────────┤
│  手势层 GestureEngine │  视觉层 ImageFinder                  │
│  规划 → GestureDesc   │  灰度 + 积分图 + NCC 模板匹配         │
├──────────────────────┴──────────────────────────────────────┤
│  系统桥接层  AutoClickService（AccessibilityService）         │
│  dispatchGesture 注入 · takeScreenshot 截图                  │
│  FrameProvider（真实屏幕尺寸 + 旋转）                          │
├─────────────────────────────────────────────────────────────┤
│  数据层  Script / Action / PathPoint（@Serializable）         │
│  ScriptStore（filesDir/scripts/*.json）· ScriptCodec          │
│  ScriptImporter（原生 / scriptBean / 行格式 三种导入）          │
└─────────────────────────────────────────────────────────────┘
```

### 模块职责

| 文件 | 行数 | 职责 |
| --- | --- | --- |
| `RunnerService.kt` | 470 | 前台服务、状态机、悬浮球/拾取层的 WindowManager 生命周期、通知栏动作 |
| `MainActivity.kt` | 409 | 参数配置、脚本列表、SAF 导入导出、权限引导 |
| `ScriptImporter.kt` | 360 | 三种脚本格式转换，含**截断 JSON 修复** |
| `ScriptRunner.kt` | 161 | 脚本执行主循环、条件判定、坐标换算与抖动 |
| `GestureEngine.kt` | 150 | 8 种手势的 `GestureDescription` 规划与串行派发 |
| `ImageFinder.kt` | 155 | NCC 归一化互相关模板匹配（多尺度 + 自适应降采样） |
| `AutoClickService.kt` | 109 | 无障碍服务桥接、截图、开关状态检测 |
| `Script.kt` | 107 | 领域模型 + 序列化 + 文件存储 |
| `PickView.kt` / `BallView.kt` | 98 / 64 | 自绘 View（准星拾取 / 状态指示球） |
| `FrameProvider.kt` | 47 | 屏幕真实尺寸与旋转，`pct → px` 换算 |

---

## 三、关键设计决策点评（做得好的地方）

1. **手势串行化**：`GestureEngine.dispatch` 用 `Mutex` + `CompletableDeferred` + `withTimeout(timeout+5s)`，把异步的 `GestureResultCallback` 转成同步挂起，既保证手势不重叠，又避免回调丢失导致永久挂起。
2. **多击合并提交**：`planMultiTap` 把 N 次点击压进一个 `GestureDescription`（≤10 笔、总时长 ≤60s），超限自动回落到逐次派发——对 `dispatchGesture` 的隐式限制做了显式兜底。
3. **图像匹配算法选型正确**：`ImageFinder` 用积分图求窗口均值/方差（O(1)）+ NCC 归一化互相关，并按 `refDpi/curDensity` 推 4 档缩放、按面积自适应降采样（`ds` 从 1/2/4 起翻倍），最后用 `cost ≤ 1e8` 兜住最坏耗时，且放在 `Dispatchers.Default`。
4. **导入兼容层是真正的工程价值所在**：`ScriptImporter` 支持三种格式，其中 `repairTruncated()` 能对**被截断的 JSON 行**做括号栈补全并回填空 base64，把"半截文件"抢救成可用脚本——这是实测痛点驱动的设计，且有单测覆盖。
5. **坐标体系**：原生脚本用百分比（`toPx` 映射到 `0..size-1`），导入的第三方脚本用 `absPx=true` 走绝对像素，双轨并存且用同一个字段区分。
6. **合规细节到位**：Android 14 `specialUse` 前台服务 + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` 声明已填；Android 13"受限设置"拦截无障碍开关的引导写进了提示文案；暂停/停止的生效边界（已提交手势不可撤销）如实告知用户。
7. **抗风控的"拟人化"已在数据模型中预留**：`jitterPx`（坐标抖动）、`randomAfterMs`（随机延时）是 `Action` 的一等公民字段。

---

## 四、风险与架构缺口

按严重度排序：

| # | 问题 | 位置 | 影响 |
| --- | --- | --- | --- |
| **R1** | **引擎能力远大于 UI 能力**：`ActionType` 定义了 TAP / LONG_PRESS / MULTI_TAP / SWIPE / CURVE / PINCH_OUT / PINCH_IN / REPLAY 共 8 种，但 `MainActivity.buildScript()` 只能产出前 3 种；`REPLAY` 路径、`condImgData` 图像条件**只能靠导入第三方脚本获得** | `MainActivity:238-261` | 自研编辑器与引擎严重脱节，8 成能力"有引擎没入口" |
| **R2** | **导入脚本不做分辨率自适应**：`absPx=true` 时 `resolvePx()` 只做 `coerceIn(0, size-1)` 截断，`Script.refWidth/refHeight` 虽已保存却在**执行期完全未被读取** | `ScriptRunner:153-155` | 换设备/换分辨率的脚本坐标直接错位 |
| **R3** | **`stopForeground(STOP_FOREGROUND_REMOVE)` 是 API 33+ 的三参重载**，常量编译期内联为 1，但 `stopForeground(I)V` 在 Android 7–12 上不存在；而 `lint.abortOnError=false` + `checkReleaseBuilds=false` 正好把 NewApi 警告压掉了 | `RunnerService:439`、`build.gradle.kts:34-37` | minSdk 24 覆盖的旧设备上，点"停止"可能 `NoSuchMethodError` |
| **R4** | **无障碍服务实例被静态持有**：`AutoClickService.instance` 是 `@Volatile` 静态变量，`ScriptRunner` 在构造时捕获 `svc` 引用；若服务中途解绑重连，`runner` 手里是**已经失效的旧实例**，`dispatchGesture` 静默失败 | `AutoClickService:86-93`、`ScriptRunner:16-20` | 长时间运行脚本的隐性中断 |
| **R5** | **双份状态源**：`RunnerService.state` 枚举 与 `ScriptRunner.paused` StateFlow 各自记录了"运行中/暂停"，靠手工同步 | `RunnerService:71,120-157` | 状态不一致的温床，无法单测 |
| **R6** | **Service 承担 View 层职责**：`RunnerService` 内直接 `new BallView()`、`new Button()`、`LinearLayout` 拼装拾取层，UI 构造与业务编排耦合在一个 470 行的类里 | `RunnerService:336-401` | 无法预览、无法测试、改 UI 要动服务 |
| **R7** | **跨组件通信靠 SharedPreferences 传参**：拾取结果序列化进 `pending_pick`，必须等 `MainActivity.onResume` 才消费 | `RunnerService:413`、`MainActivity:192` | 用户不回前台则结果滞留；本质是临时 hack |
| **R8** | **脚本以 `name` 为主键**：`ScriptStore` 用 `safeName(name)+".json"` 存文件，改名会残留旧文件；`Script.schemaVersion` 已定义但**从未被读取**，没有迁移路径 | `Script.kt:83-107` | 数据模型演进会卡死 |
| **R9** | **控制流被摊平**："运行多个动作"的嵌套结构在导入时展开为 `repeat × 子动作` 的线性列表，`jumpToPosition`、条件失败策略（目前只识别 `waitDelay`）被丢弃 | `ScriptImporter:184-195` | 无法实现 if/跳转/循环嵌套，复杂脚本表达力受限 |
| **R10** | **图像匹配只返回 Boolean**：`match()` 命中即返回 true，坐标被丢弃，因此只能做"条件成立则点击固定点"，做不了"找到图并点它的中心" | `ImageFinder:20-33` | 这是从"点击器"升级到"自动化工具"的最大天花板 |
| **R11** | `matchCore` 中 `scaleBitmap` 每次创建降采样 Bitmap 且未 `recycle()`；相关系数分子仍是逐窗口暴力累加 | `ImageFinder:68-69,121-128` | 高频条件判断下有 GC 压力与耗时波动 |
| **R12** | `ScriptCodec.decode` 吞异常返回 `null` | `Script.kt:76-80` | 导入失败无法定位原因 |

---

## 五、开发方向建议

### P0：先把地基补平（1–2 个迭代）

1. **修 API 33 兼容**：`stopForeground` 改 `if (SDK_INT >= 33) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress stopForeground(true)`；同时把 `lint.checkReleaseBuilds` 恢复为 true，别让 lint 继续当摆设。
2. **执行期引入参考分辨率映射**：`ScriptRunner` 读取 `script.refWidth/refHeight`，在 `absPx` 分支加 `px * (curSize / refSize)` + 宽高比补偿，R2 即刻解决。
3. **解耦无障碍实例**：抽象 `GestureDispatcher` 接口，`ScriptRunner` 每次派发前通过 `AutoClickService.engine` 现取，派发失败即回调 `onAbnormal` 中止，而不是静默继续。
4. **脚本 ID 化**：`ScriptStore` 改 UUID 主键 + `schemaVersion` 迁移钩子（字段已经留好了，直接用）。

### P1：把引擎已有能力"接上线"（这是投入产出比最高的方向）

5. **可视化脚本编辑器**：补上 SWIPE / CURVE / PINCH / REPLAY 的编辑入口（R1 是最大的欠账），支持拖动控制点、时间轴调序。
6. **录制成路径**：现在 `REPLAY` 只能来自导入。加一个"录制模式"，复用 `PickView` 的触摸采集，把真实手势采样成 `PathPoint` 列表落库——录制 + 编辑闭环一打通，产品就从"坐标点击器"变成"手势录制器"。
7. **图像条件编辑器**：支持在本机截图上框选区域生成 `condImgData` 模板，并设置 `limitArea` / `minSimilar`，让图像条件不必依赖第三方脚本导入。
8. **匹配返回值升级**：`ImageFinder.match` 返回 `(score, centerX, centerY)`，在此基础上长出 `findAndTap`（找到就点它的中心）、多目标、找色——**这一条决定产品天花板**。

### P2：工程化与长期形态

9. **多模块拆分**：`:core`（Script/Runner/Importer/ImageFinder，纯 JVM 可测）→ `:engine`（Android 手势桥接）→ `:ui`（Compose）。当前 2000 行挤在 `:app`，且 `ScriptImporter` 这类纯逻辑本该 100% 可单测却因依赖 Android 框架而无法测。
10. **可测性抽象**：把 `Bitmap` 抽成 `ImageSource` 接口、`SystemClock` 抽成 `Clock`、`Random` 注入，让 `ScriptRunner` 的时间线可以被确定性回放测试。
11. **控制流解释器**：把摊平列表换成指令数组 + 程序计数器（PC），支持 `goto` / 条件跳转 / 变量 / 子程序调用，导入层也顺势保留 `jumpToPosition` 语义（解决 R9）。
12. **状态集中**：`RunnerService` 的状态用单一 `StateFlow<RunState>` 取代双份状态源，配合 `SavedStateHandle` 做进程被杀后的断点续跑。
13. **性能**：图像匹配改金字塔粗→精两级搜索，复用降采样缓存；条件判断的结果做 ROI 缓存。
14. **生态**：脚本打包格式（`.pcs` zip，含脚本 JSON + 模板图资源），支持一键分享/备份；导出时附带 `refWidth/refHeight`，从源头消灭 R2。

---

## 六、结论

PureClick 目前是一个**"引擎先行、UI 滞后"的极简工具**：底层的手势规划、模板匹配、脚本导入（尤其截断修复）写得相当扎实且克制，但上层的编辑器只暴露了引擎能力的三分之一，数据层还停留在"文件名即主键"的原型阶段。

**最该做的三件事**：① 修 API 33 兼容与分辨率映射这两个正确性缺陷；② 把 8 种手势 + 图像条件 + 录制能力接进 UI（引擎已经在那儿了，缺的只是入口）；③ 让图像匹配返回坐标，这是从"自动点击器"跃迁到"自动化工具"的分水岭。

工程层面，`ScriptImporter` 的方向是对的——它证明这个项目理解"兼容别的点击器的脚本生态"才是真实竞争力；下一步该做的是让自己的原生格式也成为别人愿意兼容的格式。
