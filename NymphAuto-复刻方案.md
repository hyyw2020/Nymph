# NymphAuto 复刻方案 —— 对标自动精灵 v26.5.0

> 目标：复刻自动精灵全部功能（含高级功能），**完全离线**（无论坛/市场/登录/付费），**不与安卓录屏抢权限**，兼容 **Android 8–17（API 26–37）**，**纯 arm64**，轻量化优先。
> 参考样本：`zdjl_v26.5.0_zdjl_arm64.apk`（com.zdanjian.zdanjian，43.7MB，已做包级功能分析）
> 方法论说明：本方案仅做**功能与脚本格式层面的互操作对标**，不复制对方代码、资源与美术资产；对方 APK 经加固，其业务代码不在本方案参考范围内。

---

## 一、参考实现画像（逆向分析结论）

从 APK 静态分析得到的自动精灵技术底牌：

| 维度 | 自动精灵的做法 | 我们的取舍 |
| --- | --- | --- |
| 脚本引擎 | **QuickJS**（`libquickjs-android.so`，1MB）+ 旧版 Rhino 痕迹（`org/mozilla`） | **QuickJS**（同选型，ES2020，arm64 so ~1MB） |
| 截图 | MediaProjection（`AndroidLRecordingApiActivity`）+ 无障碍截图双通道 | **只保留无障碍截图**（见第二章硬性要求） |
| 找字 OCR | ML Kit 中文识别（模型 ~2MB）+ 自研 ncnn+随机森林轻量 OCR（`libedge-infer.so` 66MB + `assets/model/RF/*.dot`） | ML Kit 为主；自研轻量 OCR 列 P2 |
| AI 找目标 | ncnn 目标检测（`infer_cfg.json`：输入 960×960，BGR，PaddleOCR 系导出） | P3 阶段（YOLO-nano/PP-PicoDet 导出 ncnn） |
| ROOT 注入 | `assets/zdtouch`（类 minitouch 的 evdev 守护进程，abstract socket + pty），**64 位版官方自己阉割了 ROOT 模式** | 做成**可选独立组件**，不进主包 |
| 文本输入 | 自研输入法 `IMEService`（BIND_INPUT_METHOD，独立进程） | **复刻**（这是中文输入刚需，见 4.7） |
| 虚拟空间 | `xmcontainer` 容器框架（100+ Container Activity，双开/隔离） | P3，可后续 |
| 核心服务 | `AdbService`（无线调试，免电脑激活） | P3，可选 |
| 商业化 | 广点通/百度广告、QQ/微信/支付宝登录支付、Bugly、云备份、市场、论坛、VIP 积分 | **全部剔除**（用户硬性要求） |
| 权限面 | 28 项权限（含定位、蓝牙、相机、安装包、READ_LOGS、WRITE_SETTINGS） | 压到 **8 项**（见第四章） |
| 加固 | 腾讯 libjiagu 加固 | 不加固（体积与启动速度） |

**体积对标**：自动精灵 43.7MB 中，`libedge-infer.so` 占 66MB（未压缩）、OCR 模型 2MB、广告/支付/统计 SDK 数 MB。剔除后核心其实很轻。NymphAuto 目标 **APK ≤ 10MB**。

---

## 二、硬性要求一：录屏零冲突（架构第一约束）

### 2.1 问题本质

- 自动精灵/多数点击器用 **MediaProjection** 截图。MediaProjection 会创建系统级录屏会话，与用户自己的录屏 App **争抢同一资源**：部分 ROM 上后启动者直接踢掉前者，部分机型上本 App 一开录屏授权就打断用户录屏，且授权弹窗本身也无法接受。
- 结论：**NymphAuto 全版本零 MediaProjection、零 ACTION_MEDIA_PROJECTION 授权弹窗**。这不是"尽量不用"，是架构红线。

### 2.2 截图通道降级链（ScreenSource 抽象）

```
优先级 1   AccessibilityService.takeScreenshot()   API 30+ (Android 11+)
           ── 自动精灵同款能力。不创建录屏会话，与任何录屏 App 完全共存
           ── 需 canTakeScreenshot=true；截图结果 500ms 内复用

优先级 2   无障碍节点树（AccessibilityNodeInfo）    API 26+ (全版本)
           ── 文字/节点/输入框/可点击项识别完全不依赖截图
           ── "点击文字/点击节点"类动作在此通道 100% 可用，且天然分辨率无关

优先级 3   可选增强（默认关闭，用户手动开启才申请）
           ├─ ROOT 通道：screencap / zdtouch 注入（需 root，arm64 独立 so）
           └─ ADB 核心服务：无线调试截图（需一次性配对）
           ── 只在 Android 8–10 且用户主动选择时启用

不可用时   明确降级提示，脚本继续运行（不崩、不卡死、不重试风暴）
```

**关键设计**：找图/找色/找字三类视觉动作统一走 `ScreenSource.grab(): Bitmap?`，底层实现可插拔。API 26–29 无截图源时，找图类动作返回"视觉通道不可用"异常，由脚本的**运行条件/监听动作**机制自行处理（这正是自动精灵脚本体系的用法）。

### 2.3 手势注入与悬浮窗

- 手势注入只用 `dispatchGesture`（API 24+），与录屏零交互。
- 悬浮窗 `TYPE_APPLICATION_OVERLAY`、前台服务 `specialUse`，均不干扰 MediaProjection 会话。录屏时悬浮球会被正常录进画面（符合预期，并提供"隐藏运行浮层"开关）。

---

## 三、硬性要求二：兼容矩阵

| 项目 | 目标 |
| --- | --- |
| 系统版本 | Android 8.0（API 26）→ Android 17（API 37），minSdk 26 |
| 架构 | **纯 arm64-v8a**，不打包 armeabi-v7a / x86 / x86_64 |
| targetSdk | 36（Android 16），预留 37 适配位 |
| 编译 | compileSdk 36，AGP 8.x，Kotlin 2.0，JDK 17 |

### 3.1 版本差异处理清单

| API 级别 | 变更点 | 处理 |
| --- | --- | --- |
| 26 (8.0) | 通知渠道、后台执行限制 | 建渠道；前台服务 + 忽略电池优化引导 |
| 29 (10) | 分区存储 | 脚本走 SAF/`filesDir`，导出用 `ACTION_CREATE_DOCUMENT` |
| 30 (11) | **takeScreenshot 开放**；包可见性 | 截图主通道启用；`<queries>` 声明需要打开/查询的 App |
| 31 (12) | 精确闹钟/Intent 显式化 | 全部 Intent 显式包名 |
| 33 (13) | 通知权限；**受限设置**（侧载 App 的无障碍开关被拦） | POST_NOTIFICATIONS 运行时申请；检测到 `ENABLED_ACCESSIBILITY_SERVICES` 被拦时引导用户去"允许受限设置" |
| 34 (14) | 前台服务必须声明类型；`specialUse` 需属性说明 | `FOREGROUND_SERVICE_TYPE_SPECIAL_USE` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` |
| 35/36 (15/16) | 无障碍截图收紧传闻、16KB 页大小 | 截图失败走降级链；so 页大小对齐 16KB |
| 37 (17) | 预览 | 预留 target 升级位，不调用任何预览 API |

---

## 四、总体架构

### 4.1 模块划分（Gradle 多模块，纯 JVM 可测核心）

```
NymphAuto/
├── core/            ← 纯 Kotlin/JVM，零 Android 依赖，可 100% 单测
│   ├── model/       Script / Action / Condition / Variable / PathPoint
│   ├── codec/       ScriptCodec（kotlinx.serialization）
│   ├── importer/    多方言导入：ZdjlImporter / ScriptBeanImporter / LineImporter
│   ├── vision/      ImageFinder（NCC 模板匹配）/ OcrEngine 接口 / AiDetector 接口
│   └── expr/        ExprEngine 接口（QuickJS 由 app 层实现，core 只定义契约）
├── engine/          ← Android 库：无障碍/手势/截图/节点/IME 桥接
│   ├── AutoClickService / GestureEngine / ScreenSource / NodeFinder / ImeController
└── app/             ← UI 与编排：MainActivity / RunnerService / 悬浮球 / 拾取层 / 脚本列表
```

### 4.2 运行时数据流

```
MainActivity（编辑/导入/运行）
   │ Script(JSON)
   ▼
RunnerService（前台服务，状态机 IDLE/RUNNING/PAUSED）
   │
   ▼
ScriptRunner（协程执行器）── 每个 Action 前 ──► 运行条件（Condition）
   │      │                                  ├─ 出现图片 → ScreenSource → ImageFinder
   │      │                                  ├─ 出现文字 → ScreenSource → OcrEngine / 节点树
   │      ├─ 监听动作（10 个时机钩子）          ├─ 出现节点 → NodeFinder
   │      ├─ 变量求值（ExprEngine = QuickJS）   └─ JS 表达式 → ExprEngine
   │      ▼
GestureEngine（Mutex 串行 dispatchGesture）  /  ImeController（输入文本）
   │
   ▼
AutoClickService（AccessibilityService：截图 + 节点 + 全局动作）
```

### 4.3 权限面（8 项，对比自动精灵 28 项）

| 权限 | 用途 |
| --- | --- |
| SYSTEM_ALERT_WINDOW | 悬浮球/拾取层 |
| FOREGROUND_SERVICE + FOREGROUND_SERVICE_SPECIAL_USE | 运行服务 |
| POST_NOTIFICATIONS | 前台通知（API 33+） |
| VIBRATE | 触觉反馈 |
| REQUEST_IGNORE_BATTERY_OPTIMIZATIONS | 长跑稳定性 |
| BIND_ACCESSIBILITY_SERVICE | 核心（service 级，非申请项） |
| BIND_INPUT_METHOD | 输入法（service 级） |
| RECEIVE_BOOT_COMPLETED | 开机自启脚本（可选开关） |

**零网络权限**：Manifest 不声明 INTERNET，并 `tools:node="remove"` 剔除传递依赖带入的网络权限——与 PureClick 相同的离线姿态，也是"不与录屏抢权限"之外的第二张合规名片。

---

## 五、功能复刻矩阵

### 5.1 动作（Action，共 24 类）

| 分类 | 动作 | 说明 |
| --- | --- | --- |
| 基础 | 点击 / 长按 / 滑动 / 单指手势（连续轨迹）/ 多指手势（≤10 指） | 支持坐标单位 %/dp/px、随机范围、按下时间、偏移 |
| 视觉 | 点击图片 / 点击文字 / 点击颜色 / 点击节点 | 找到才点；支持"返回所有匹配结果"数组、偏移、限制区域、最多匹配数 |
| 按键 | 按键（返回/主页/任务/音量±/截屏/粘贴/电源/删除/回车/TAB/方向键） | IME 未启用时降级支持 7 个全局键 |
| 输入 | 输入内容 / 输入进第 N 个输入框 | 走 IME，支持中文/特殊符号；输入前清空 |
| 应用 | 打开应用 / 关闭应用（重启） | 包名选择、显式 Intent |
| 控制 | 运行多个动作（顺序/同时/乱序、重复、限制个数）/ 运行脚本（子脚本、回退、额外参数）/ 运行 JS 代码 / JS 函数 / 等待 / 跳转到（标识）/ 停止 / 暂停继续 | 子脚本带回退栈，深度上限 8 层 |
| 变量 | 设置变量 / 屏幕识别为变量（找图/找色/找字/找节点/区域）/ 请求链接 | 请求链接默认关闭网络，需用户显式开启（离线版默认禁用，保留能力） |
| 交互 | 系统提示（弹窗/通知栏/简易、Markdown、按钮绑定动作）/ 设置变量弹窗 / 音量键控制 | 弹窗自动确定、记住输入值 |

### 5.2 运行条件（Condition，共 14 类）

出现/未出现 图片·文字·节点·颜色（8 类，各带反相）+ JS 布尔表达式 + 随机概率 + 时间间隔（间隔内只满足一次）+ 动作运行次数限制 + 位置周围条件 + 多个条件（全部/任一/指定个数满足）+ 条件检查策略（重复检查直到成功、检查间隔、上限）。

### 5.3 变量系统（12 类型）

数值 / 字符 / 布尔 / 颜色 / 图片 / 屏幕区域 / 节点 / 文字 / 坐标 / 文件 / 键值对象 / 数组（数值·字符·脚本动作）。全部支持：表达式求值（JS）、界面手动输入弹窗（按钮弹窗、选项选择器、必填、记住值、显示宽度/对齐/描述/Markdown）、子变量。

### 5.4 图像引擎

- **找图**：NCC 归一化互相关 + 积分图 + 多尺度（×0.75/×1/×1.25/按 dpi 比）+ 自适应降采样 + 计算量上限；相似度阈值、限制区域、快速模式。
- **找色**：指定坐标/区域 + 相似度。
- **滤镜链**（按序叠加）：RGB 通道调整、亮度、对比度、灰度、黑白（阈值）、反相、颜色替换（多条规则）、轮廓（阈值）、HOG。滤镜同时服务找图与 AI 识别。
- **OCR**：文字识别（本地 ML Kit 中文/英文）+ 本地快速模式 + 字符白名单 + 识别结果两种格式（拼接文本 / 含坐标原始信息）。验证码识别列 P2。
- **AI 识别**（P3）：ncnn 推理，输入 960×960，文字描述找目标（"点击右上角的设置按钮"）。

### 5.5 监听动作（10 个时机）

每个动作运行前/后/失败后/成功后（×4，支持重复次数语义）、动作列表开头/结尾（×2）、脚本开始前/结束后（×2）、检查运行条件前/失败后/满足后（×2，选做）。失败监听可覆盖默认"失败即暂停"。

### 5.6 运行模式与辅助

| 功能 | 优先级 |
| --- | --- |
| 系统辅助（无障碍）模式 | **M1 必须** |
| 脚本录制（点击/滑动/等待时间/复杂手势采样率） | **M1** |
| 音量键控制（音量+启停、音量-暂停） | **M1** |
| 脚本加密读取（兼容对方加密脚本，只解密运行不导出） | M4 |
| 脚本打包（子脚本内嵌分享） | M4 |
| 远程编辑 | 不做（离线） |
| 云备份/市场/论坛/登录/付费/广告 | **不做（硬性剔除）** |
| ROOT 模式（zdtouch） | M5 可选组件 |
| 虚拟空间（双开容器） | P3 |
| ADB 核心服务（无线调试） | P3 |
| AI 云识别 | 不做（离线） |

---

## 六、脚本引擎设计（QuickJS）

### 6.1 双轨模型

- **可视化轨道**：动作/条件/变量全部存为 JSON（`core/model`），由列表编辑器维护——这是"完美兼容附件脚本"的载体。
- **JS 轨道**：QuickJS 沙箱执行"运行 JS 代码 / JS 函数 / JS 表达式条件 / 各种表达式求值"。

### 6.2 JS API 兼容层（shim）

自动精灵脚本里的 JS 约定（从功能串推断）：`zdjl.check(条件变量名)`、`arguments` 取函数参数、`变量名[0]` 取数组、`变量名.toString(16).padStart(6,'0')` 颜色转十六进制。NymphAuto 提供同名 shim：

```js
zdjl.check(name)            // 检查已命名运行条件
zdjl.findImage/…            // 视觉 API（返回坐标数组）
zdjl.toast/log/sleep        // 交互与工具
zdjl.device.*               // 设备信息（型号/分辨率/电量）
vars                        // 变量表（含子变量/数组/键值对象）
```

沙箱约束：无 `os`/`std` 模块、无网络 API、执行超时（默认 5s，可配）、内存上限——QuickJS 本身无网络能力，天然满足离线。

### 6.3 为什么不是自研解释器

QuickJS 体积小（arm64 so ~1MB）、完整 ES2020（正则/JSON/Proxy）、可限制指令数与内存，且与自动精灵同引擎——**同一套脚本的 JS 部分行为一致性最好**。自研解释器在正则、浮点、字符串语义上必然与自动精灵产生偏差，破坏"完美兼容"目标。

---

## 七、脚本格式兼容策略

### 7.1 导入器 = 多方言适配器（core/importer）

```
import(raw) ──► ① 原生 JSON（NymphAuto schema）── 命中直接返回
                ② ZdjlImporter（自动精灵方言：中文字段名/动作类型/嵌套条件/图片 base64）
                ③ ScriptBeanImporter（另一类点击器格式）
                ④ LineImporter（行分隔 JSON + 截断修复）
                全部失败 ──► 返回 null + 明确原因（"未知动作类型 X"等，对齐对方的报错文案）
```

### 7.2 兼容性原则

1. **宽容解析**：缺省字段按默认值补齐；不识别的字段**跳过并计数**，导入后提示"已跳过 N 个不支持的步骤"（与自动精灵行为一致）。
2. **版本协商**：脚本带 `schemaVersion`/`minVerCode`，版本高于当前时拒绝并提示升级，而不是崩溃。
3. **坐标体系保留**：导入时保留原始坐标单位（%/dp/px）与参考分辨率 `refWidth/refHeight`；**执行期按当前屏幕做映射**（这是 PureClick 的已知缺口 R2，NymphAuto 从第一天就修掉）。
4. **加密脚本**：识别对方加密头，给出"加密脚本不支持解析"的明确错误，不猜测、不破坏。
5. **往返测试**：为每个方言准备黄金样本（对方导出格式真实样例），`导入→导出→再导入` 断言一致。

### 7.3 .zjs 行分隔方言实测（真实样本驱动）

用户提供的真实脚本（自动精灵 v2.21 保存、891KB、57 动作）暴露了文档阶段未覆盖的方言细节，据此完成适配并经真实文件回归：

| 真实样本特征 | 适配前 | 适配后 |
| --- | --- | --- |
| `minVerCode=2021000`（v2.21.0） | 与原生 `SCHEMA_VERSION=1` 混比，误判"版本过高"直接拒绝 | 分离 `COMPAT_VERSION_CODE` 兼容基线，正确放行 |
| 首行元数据 + 每行一个动作树 | 路由触发词不覆盖 `.zjs`，落入未知格式 | 行分隔解析器：逐行 JSON，首行取 `description`/`lastSaveScreen*` |
| `点击`+`posData{type:location,x:"90.8%"}` | 坐标读不到（动作 0 坐标） | 三级回退 `posData→location→顶层`，%/dp/px 自动识别 |
| `scriptCallbacks` 回调字典 | 监听全部丢失 | 5 个键映射到 Listeners 对应时机 |
| `timeAfter`（绝对时间门） | 不支持 → 计入"跳过" | AFTER_TIME 条件，`"2026-03-31 04:17:02"`→epoch 毫秒，执行器按系统时间求值 |
| 模板图在 `posData.imageData` / `conditionSet` 子条件 | 3/23 点击图片丢模板 | convertVisual 回退链补齐，23/23 零丢失 |
| 单数 `imageFilter`（bw/grey） | 滤镜丢失 | readFilterList 兼容对象/数组，5/5 滤镜保真 |
| `colorData` 为对象 | `jsonPrimitive` 强转崩溃（IllegalArgumentException） | 安全转换 `asPrimitive` + 单动作级 `runCatching` 隔离 |

**回归结果**：57/57 动作与元数据 `count` 精确吻合（TAP 25 + WAIT 23 + CLICK_IMAGE 5 + RUN_ACTIONS 3 + STOP 1）、27 个条件动作、21 个监听回调、导出→再导入往返一致、导入耗时 103ms、零跳过。

---

## 八、性能与轻量化预算

| 指标 | 目标 |
| --- | --- |
| APK 体积 | ≤ 10MB（arm64 so：QuickJS ~1MB + ML Kit OCR ~2.5MB 按需下载模型可再降） |
| 冷启动 | ≤ 600ms（无加固、无广告 SDK 初始化） |
| 找图耗时 | 1080p 全屏 ≤ 150ms（NCC + 降采样；小区域 ≤ 30ms） |
| 单次点击注入 | 端到端 ≤ 80ms（手势规划同步化，无额外线程跳转） |
| 长跑内存 | ≤ 180MB（截图即用即回收，模板匹配零中间 Bitmap 泄漏） |
| 连续点击 | 极速模式 ≥ 30 次/秒（对齐"极速点击模式"） |

---

## 九、实施里程碑

| 阶段 | 周期 | 产出 | 验收标准 |
| --- | --- | --- | --- |
| **M0 骨架** | 1 周 | 三模块工程、无障碍+前台服务+悬浮球、权限引导、截图降级链 | 任意 App 上悬浮球可点击注入；开启系统录屏后全部功能正常 |
| **M1 执行核心** | 1 周 | 24 类动作、14 类条件、变量系统、10 监听、录制回放、音量键控制 | 一个"打开 App→循环点击"脚本可录制→编辑→运行→暂停→停止 |
| **M2 视觉** | 2 周 | 找图/找色/找字/找节点 + 8 种滤镜 + OCR | 自动精灵同脚本的视觉动作在新引擎上结果一致 |
| **M3 引擎** | 2 周 | QuickJS 集成、JS API shim、表达式求值、变量弹窗 | 自动精灵含 JS 的脚本可运行 |
| **M4 兼容** | 2 周 | 四方言导入器、黄金样本测试、脚本加密读取、打包分享 | 随机抽取 50 个对方脚本导入成功率 ≥ 95% |
| **M5 打磨** | 1 周 | 日志系统、导出、设置项、可选 Root/ADB 组件 | 8–17 全版本冒烟通过 |

---

## 十、风险与对策

| 风险 | 等级 | 对策 |
| --- | --- | --- |
| Android 15/16 对无障碍截图策略收紧 | 中 | 降级链已设计；同时把"节点树识别"作为不依赖截图的主路径之一 |
| 部分 ROM 对 `dispatchGesture` 注入有延迟上限 | 中 | 手势规划内置超时与重试；提供"极速模式"跳过结束等待的选项（与对方一致） |
| IME 输入法在部分机型被安全策略拦截 | 中 | 输入降级到 `ACTION_SET_TEXT` 节点写入；IME 仅作增强 |
| 自动精灵脚本字段未公开、逆向只能猜 | 高 | 导入器按"宽容+跳过+提示"设计；提供样本回流机制（用户提供脚本→适配器迭代） |
| arm64 单架构导致部分老设备（32 位系统）不可用 | 低 | 需求方指定纯 64 位架构；README 已声明 |
| 复刻品被用于外挂/抢单的合规风险 | 中 | 内置使用声明（同对方的免责提示）；不做任何反检测增强 |

---

## 十一、结论

NymphAuto 的技术路线：**QuickJS 脚本引擎 + 无障碍截图/节点双视觉通道 + dispatchGesture 注入 + 多方言导入器**，在功能覆盖上对齐自动精灵 26.5.0 的 24 类动作、14 类条件、12 类变量与完整滤镜/OCR/监听体系，同时满足三条硬性约束：**零录屏冲突（无 MediaProjection）、Android 8–17 全版本、纯 arm64 ≤10MB**。

对方真正的护城河不是算法（NCC/OCR/AI 都是成熟方案），而是**脚本生态与兼容性**——所以本方案把 40% 的工程量押在导入器与黄金样本测试上。工程骨架见 `/workspace/NymphAuto/`。

---

## 十二、验证记录（本机实测，交付前）

| 验证项 | 方法 | 结果 |
| --- | --- | --- |
| core 模块编译 | Kotlin 2.0.21 CLI（embeddable 编译器 + serialization 插件），纯 JVM 源码树 | **零错误零警告通过** |
| 黄金样本单测 | JUnit 4 运行 `ImporterTest` | **4/4 通过**：zdjl 导入（名称/参考分辨率/动作数/跳过未知/百分比坐标/`minSimilarPercent` 相似度）、版本协商、行分隔截断修复、空输入报错 |
| 录屏冲突静态核查 | 全工程 grep `MediaProjection` | 仅 4 处注释/文档，**零代码引用**；截图链为 `AccessibilityService.takeScreenshot` → 节点树降级 |
| 离线静态核查 | Manifest + 依赖合并 | `INTERNET` 与 `ACCESS_NETWORK_STATE` 均 `tools:node="remove"`；生效权限 7 项（自动精灵为 28 项） |
| 版本体系 | 单测驱动 | 发现并修复设计缺陷：zdjl `minVerCode`（对方 App versionCode）曾与原生 `SCHEMA_VERSION` 混用导致误判；现已分离为独立兼容基线 `COMPAT_VERSION_CODE=26000010` |
| 字段名保真 | 黄金样本比对 | 修复 `minSimilarPercent`（图片相似度真实字段）未读取的问题；`textRegex` 等 Condition 专属字段不落在 Action 上 |

**验证中发现并修复的缺陷**（均已回写工程与测试）：
1. `JsonExt` 缺失导致 `jsonArray`/`jsonPrimitive` 批量未解析 —— 补 `JsonExt.kt` 扩展 + 共享 `LenientJson` 单例（消除每调用重复创建 Json 实例的性能 warning）。
2. `continue` 用于 inline lambda 触发 Kotlin 2.0 实验特性门禁 —— 重构为普通 `if` 判断。
3. 版本协商体系混用（见上表）。
4. `minSimilarPercent` 字段名保真（见上表）。

**结论**：工程骨架（36 文件 / 3150 行 Kotlin）在编译与单元测试层面已验证；接入步骤见 `NymphAuto/README.md`（Android SDK + NDK + QuickJS so 三处外部依赖由构建机提供）。

---

## 十三、APK 出包验证（本机实测）

**已产出可安装成品**（详见 `NymphAuto/README.md` 构建记录）：

| 产物 | 大小 | 说明 |
| --- | --- | --- |
| `/workspace/NymphAuto-release.apk` | **1.35 MB** | R8 混淆 + 资源压缩 + zipalign + apksigner 签名（测试密钥，分发前需替换） |
| `/workspace/NymphAuto-debug.apk` | 6.3 MB | 调试版，完整日志 |

**成品核验**：`dev.nymph.auto` v1.0.0(1)，minSdk 26（Android 8）/ targetSdk 36；权限仅 6 项 + 1 项 androidx 内部权限，无 INTERNET；MainActivity / AutoClickService（无障碍）/ RunnerService / ImeService 组件齐全；单 dex 无 native 库（QuickJS 未接入时走 `InMemoryEngine` 降级，接入 so 后即完整）。

**构建环境**：JDK 17 + Gradle 8.9 + AGP 8.7.2 + Android SDK 36 + build-tools 36.0.0。构建期共修复 8 个缺陷（命名空间 URI 笔误、method.xml 非法属性、app 层 6 处 Kotlin 错误、VibratorManager 废弃 API），全部回写源码；core 单测 4/4 与 release 零警告编译共同构成交付门禁。

---

## 十四、工程化补齐（v1.0.0 发行版，质量反馈驱动）

首轮交付后收到四类反馈（缺开源协议合规描述、无报错日志、每次运行要重新导入、无浮窗控制），逐项落实如下：

| 反馈 | 根因 | 补齐方案 | 验证 |
| --- | --- | --- | --- |
| 无开源协议合规描述 | 仓库仅有 LICENSE 文件，无依赖许可证清单与互操作声明 | README 新增「开源协议与合规」：MIT 本仓 + 7 项第三方依赖许可证表（Apache 2.0 / EPL 1.0 / BSD）+ 互操作与商标声明 + 分发签名提示 | 依赖表与 `build.gradle.kts` 声明逐条核对 |
| 无报错日志 | RunnerService 日志回调是 `{ msg -> /* 日志 */ }` 占位；导入失败只 Toast 一句"无法识别" | core 新增 `RunLog`（内存 500 条环形 + 观察者，纯 JVM 可测）；app 层 `LogStore` 落盘 `filesDir/logs/nymphauto.log`（512KB 滚动）；`LogActivity` 日志页（实时刷新/分享导出/清空）；导入/执行/异常/状态变更全量入日志，失败原因细化到类型 | RunLogTest 4/4（保序/环形上限/监听绑定/导出） |
| 每次运行要重新导入 | 脚本只存内存变量，服务重启即丢 | core 新增 `ScriptStore`（filesDir/scripts/*.json，保存/列表/读取/删除，坏文件跳过，mtime 单调递增）；主界面脚本库列表（名称/步数/保存时间 + 行内运行/删除），导入即自动入库 | ScriptStoreTest 4/4（往返/同名覆盖/坏文件/净化） |
| 无浮窗控制运行和停止 | 悬浮球只有"点击切换/长按停止"隐式手势，无显式按钮 | 新增 `BallPanel` 控制面板：开始/暂停/停止/收起四按钮；点球展开/收起，拖动时面板跟随，三态球体指示；通知栏同步暂停/停止 | 全量 Gradle 构建通过 |

**本机构建记录（v1.0.0）**：Release APK 1.37MB / Debug 7.4MB；aapt2 复核权限（无 INTERNET）；core 单测 **14/14** 通过（ImporterTest 6 + RunLogTest 4 + ScriptStoreTest 4）。Gitee 发行版 `NymphAuto-v1.0.0` 已附双 APK，说明含上述合规章节。
