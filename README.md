# NymphAuto v2.9.32 正式发布说明

**版本**：v2.9.32（versionCode 50）· 正式 release（`prerelease=false` / `draft=false`）· Gitee + GitHub 双平台
**主题**：方向无关执行 —— 帧归一化 / 落点反变换 / 旋转不中止；拾取后场景判据参数可配置
**前序**：v2.9.31（versionCode 49），同钥签名，可直接覆盖升级，历史脚本零迁移

---

## 一句话结论

v2.9.31 真机日志确证：竖屏拾取、横屏运行（或运行期旋转）时，脚本被三道方向硬闸判成致命错误并中止，落点也会错位。本版把「当前帧旋回拾取几何匹配、落点旋回当前屏幕注入」做成 core 纯 JVM 单一真源，方向变化不再中止执行；同时把拾取后本可调、却一直没有写回入口的六项场景判据参数接入悬浮面板，留空沿用装配值、填值显式覆盖。全程零新增权限、零 `MediaProjection`、零新增第三方依赖。

---

## 一、诊断依据（可复核，非推测）

诊断对象：`nymphauto-debug-1794760894596.zip`。关键日志时间轴（11-16）：

| 时刻 | 级别 / 模块 | 事实 |
|---|---|---|
| 00:39:12.973 | E / Runner | 预检拦截：屏幕方向与脚本相反（脚本 800×1768，当前 1768×800） |
| 00:39:36.872 | I / Runner | 开始执行「未命名脚本」（屏幕 800x1768，档位 FULL） |
| 00:40:37.174 | E / Script | 手势执行失败，已中止 |
| 00:40:53.126 | I / Runner | 停止运行并关闭悬浮球 |

三条证据分别对应三道独立的方向硬闸：

1. **预检**（`core/runner/Preflight.kt`）：把「截图脚本 + 方向相反」写入 `problems`，直接判定预检不通过并拦截。
2. **执行主循环**（`app/runner/ScriptRunner.kt`）：见到 `frame.rotation != refRotation` 即中止顺序链 / 场景链。
3. **帧几何闭环**（`app/engine/ScreenSource.kt`）：宽高比互为倒数时判 `geometryOk=false`，不跑 NCC。

三者叠加的结果是：方向一旦与拾取时不同，脚本要么根本起不来，要么起来后中途被中止，且即使勉强匹配也会因落点几何未换算而偏移。

---

## 二、方向无关执行（核心需求 1 / 2）

### 2.1 core 单一真源：`OrientationTransform`

新建 `core/runner/OrientationTransform.kt`，零 Android 依赖，纯函数：

| 能力 | 函数 | 用途 |
|---|---|---|
| 归一化 | `norm(rotation)` | 任意 rotation 收敛到 0..3，兼容负数 / 超界 |
| 角度差 | `turns(refRotation, curRotation)` | 当前帧相对拾取参考系的顺时针四分之一转数 |
| 尺寸兜底 | `fromDimensions(...)` | 老脚本未记录方向时，按宽高是否互换推断 |
| 几何兼容 | `geometryCompatible(...)` | 同向或恰好互转 90° 即兼容，异形裁剪仍 fail-closed |
| 帧旋转 | `rotateImage(img, turns)` | 当前帧旋回拾取几何，供 NCC / 取色 / ROI / 掩码复用 |
| 落点反变换 | `pointToCurrent(xPct, yPct, turns)` | 匹配中心旋回当前屏幕，作为注入落点 |
| 区域 / 掩码 | `regionToCurrent` / `maskToCurrent` | 同上，用于 ROI 与掩码块的参考系换算 |
| 偏差度量 | `driftPct(...)` | 方向切换瞬间的去重与可信度护栏 |

角度约定采用 `Surface.ROTATION_*` 的四分之一转数值（0/1/2/3，顺时针递增）。**帧归一化**把当前帧逆时针转回拾取几何；**落点注入**把拾取参考系百分比顺时针转回当前屏幕。两者严格互逆，已由单测在 0/90/180/270 四种角度下穷举验证。

### 2.2 方向元数据落盘

- `SceneRule.pickRotation: Int = 0`：拾取时方向，随规则落盘；缺省 0 表示老脚本未记录，运行期按 `templateSrcW/H` 推断。
- `TemplateSpec.pickRotation`：把落盘方向带进每轮匹配。
- `TemplateMatch.orientationTurns`：把「本轮相对拾取参考系转了几格」带回上层，供落点反变换使用。

### 2.3 帧归一化接线（`ScreenSource.findTemplates`）

```text
当前帧 → 按 turns 旋回拾取几何（按格数缓存，正常脚本只转一次）
       → 几何兼容校验（同向 / 互转 90° 通过，异形裁剪 fail-closed）
       → NCC / 取色 / 收敛 ROI / 掩码全部复用既有逻辑
       → TemplateMatch.orientationTurns = turns
```

`turns = 0` 时零拷贝、零额外开销；不同拾取方向的规则各自缓存，互不污染。

### 2.4 运行期不再中止（`ScriptRunner`）

- 每轮先刷新 `frame`，以当前显示几何为准（启动时取一次的帧在旋转后会过期）。
- 检测到方向变化：清空 `suspectStreak`、`suspectedAlerted`、`lastValid` 等**跨帧瞬态证据**，记录专业化日志后继续执行，不中止。
- 落点注入前按 `orientationTurns` 调用 `pointToCurrent`，把拾取参考系百分比换算到当前屏幕。
- 旧的方向硬中止判断已从代码中移除，并纳入静态门禁防止复活。

### 2.5 预检降级为非阻断告警

`Preflight` 不再把方向差异写入 `problems`；改为 `warnings`，文案明确说明「运行期按当前方向重标定：帧旋回拾取几何匹配、落点旋回当前屏幕，方向差异不阻断」。宽高比告警中过时的「图片匹配大概率失败」结论同步替换为「运行期按当前方向重标定模板尺度」。

---

## 三、拾取后判据参数配置（核心需求 3）

### 3.1 此前的真实缺口

- `FloatingEditorPanel.collect()` 只收集动作层字段，`SceneRule` 的连续判据参数没有任何写回入口；
- 装配期一律以 `ScenePreset.DEFAULT` 展开，用户无法在拾取后微调；
- `save()` 中 `pendingSceneRoi` 每次保存后即置空，**仅调整参数再保存**时 `sceneRoi == null`，`sceneRule` 完全不更新，改动被静默丢弃。

### 3.2 `SceneTuning`：core 纯 JVM 单一真源

新建 `core/editor/SceneTuning.kt`，六个连续判据字段，全部映射到 `SceneRule` **既有字段**：

| 面板字段 | 范围 / 步进 | 运行期消费点 | 调参后果 |
|---|---|---|---|
| 相似度阈值 | 55–99% / 2 | `TemplateSpec.minSimilar` | 过高漏检，过低误点 |
| 颜色容差 | 1–120 / 5 | `SceneEvidence.Evidence.colorTolerance` | 收紧降误触发，放宽提升召回 |
| 连续稳定帧数 | 1–10 帧 / 1 | `SceneEvidence.Evidence.streak` | 增大抑制闪烁，代价是响应延后 |
| 触发后冷却 | 0–60000ms / 100 | `SceneTrigger` 状态机 | 抑制「自己制造消失」后的连点 |
| 失败重试等待 | 0–60000ms / 100 | `SceneTrigger` 重试补偿 | 0 = 关闭重试 |
| 落点偏差阈值 | 1–50% / 1 | `SceneTrigger.resolveSceneClick` | 收紧降误点，放宽提升效率 |

**语义是「留空沿用、填值覆盖」**：

- 空串表示沿用装配期自校准值（v2.9.31「装配-运行同源」的成果），绝不把面板默认值覆盖掉实测值；
- 只有用户显式填写的字段才钳制后写入；
- 边界外的装配值（如 `colorTolerance = 0` 表示未启用颜色判据）回显为空串，避免 `from → applyTo` 把「未启用」改写成下界 1；
- `Config()` 全空，应用到任何 `SceneRule` 都是恒等变换，老脚本与未展开高级区的路径零回归。

### 3.3 面板与服务接线

- `FloatingEditorLayout.Form.tuning: SceneTuning.Config = SceneTuning.Config()`：带默认值，历史调用点零回归；`formOf` 从既有 `sceneRule` 回显全部当前值。
- `FloatingEditorPanel`：高级区新增「场景判据参数（留空沿用装配值）」区，六个数值输入框 + 加减步进器 + 装配基线摘要；留空时步进以「当前装配值」为基准，而非固定默认值。
- `FloatingEditorService.save()`：**在所有分支之后、写盘之前**统一应用显式覆盖，并同步 `condition.imageSimilarity` 与规则阈值一致；仅在参数实际变化时写回，避免冗余对象重建与日志噪音。

这一位置选择直接覆盖「拾取后仅调整参数再保存」路径——该路径下 `pendingSceneRoi` 已置空，旧实现完全不更新规则。

---

## 四、零回归与硬契约

- `schemaVersion=1` 不变；**不新增任何落盘字段**，六项参数全部映射到既有 `SceneRule` 字段，历史脚本零迁移。
- 老脚本 `pickRotation=0` 时按源尺寸推断方向；`turns=0` 时帧归一化零拷贝，逐字回到 v2.9.31 路径。
- 空 `SceneTuning.Config()` 恒等；未展开高级区、仅改场景名再保存的路径逐字不变。
- 预检不再因方向差异拦截，但其余 fail-closed 判据（几何异常、模板缺失、截图失败、落点偏差上界）全部保留。
- 零 `INTERNET`、零新增权限（8 项）、零 `MediaProjection` / `VirtualDisplay` / `MediaCodec` / `RECORD_AUDIO`，不创建录屏会话、不与系统录屏权限竞争。
- 场景触发意图层（`ScenePreset` 的时机 / 防抖 / 重复）与判据层（`SceneTuning` 的连续数值）写入字段不重叠，不互相覆盖。

---

## 五、实测数据

| 项 | 实测 |
|---|---|
| Release APK | 74,062,631 字节（70.63 MB） |
| APK SHA-256 | `9997e6cfec316a6c00359f48e16d252a3a0efcc3c756b07bcf9df111db57a22b` |
| 权限 | 8 项，与上一版完全一致（零新增） |
| ABI | `arm64-v8a` |
| 签名 | verify=True，v2=True，v3=True，证书 `361722d6…6271`（与全部历史版本同钥） |
| 本工程可读类 | 1170（v2.9.31 为 1151） |
| 纯 JVM 单测 | **792 项 / 失败 0 / 跳过 0 / 80 个 suite**（v2.9.31 为 755 / 78，本版 +37：`OrientationTransformTest` 16 + `SceneTuningTest` 15 + `FloatingEditorLayoutTest` 新增 3） |
| 静态接线门禁 | **59 项全部 True**（新增 `orientation_agnostic_wired`、`scene_tuning_wired`） |
| 新增契约符号进 release dex | **196 项全部 True**（v2.9.31 为 176，本版 +20） |
| 禁用 API 引用 | `MediaProjection` / `VirtualDisplay` / `createVirtualDisplay` / `MediaCodec` / `FLAG_SECURE` / `RECORD_AUDIO` / `WATCH_OUTSIDE_TOUCH` **全部 0** |
| 表述规范化门禁 | 68 条禁用模式，命中 **0** 处，PASS |
| lint | `:app:lintDebug` BUILD SUCCESSFUL，无 error |
| 16KB 页对齐 | 自编译 so 全部对齐；ZIP 条目 `zipalign -P 16` 通过；6 个 so 中 5 个对齐（`libtask_vision_jni.so` 为第三方预编译，本工程 CMake 不可控，如实列出） |
| 源码包 | 284 文件 / 866,700 字节 |
| 源码包 SHA-256 | `d1a17bf01815e2e221c8a758ac0f3462030dfa6f4869a222bf399443388e58cd` |

> 签名说明：本版 `v1` 为 false、`v2`/`v3` 为 true。`minSdk 26` 下 v2 已覆盖全部目标设备，v1 非必需；此处如实记录实测结果，不写成「v1/v2/v3 三签」。

> 门禁数字口径：上表全部由 `python3 tools/verify_release.py` 从真实产物读取，不手工填写。

---

## 六、真机待回归（明确不冒充实测）

本环境无真机。以下需真机矩阵实测，**不得宣称已验证**：

- 竖屏拾取 → 横屏运行 → 切回竖屏的完整链路中，命中率、落点误差与脚本连续性。
- 各 OEM / ROM 的 `takeScreenshot()` 返回位图方向与 `Surface.rotation` 元数据是否始终一致（本版依赖该一致性做帧归一化）。
- 折叠屏展开 / 折叠、分屏、画中画下 `rotation` 与显示几何的实际取值。
- 旋转瞬间的帧尺寸切换（含 `templateSrcW/H` 为 0 的极老脚本）对几何兼容判定的影响。
- 六项判据参数在不同机型、不同动画帧率下的手感与推荐值。
- 面板新增区的可输入性、步进器按键在窄屏 / 大字体下的布局表现。

---

## 七、升级与回退

- 已安装 v2.9.31 的设备可直接覆盖升级（同钥 v2/v3 签名）；历史脚本无需重新录制。
- 存量脚本在运行期按当前方向自动重标定；重新拾取可记录 `pickRotation`，获得精确的方向元数据。
- 回退到 v2.9.31 无数据迁移风险：`pickRotation` 带默认值，旧版按缺省值解释；六项判据参数本就写入既有字段，落盘结构逐字兼容。

---

## 附件清单（四件）

1. `NymphAuto-release.apk` —— 正式 release 安装包
2. `NymphAuto-source-v2.9.32.zip` —— 干净源码包
3. `NymphAuto-v2.9.32-发布说明.md` —— 本文件
4. `NymphAuto-v2.9.32-改动方案与运行说明.md` —— 逐文件改动、行为说明、门禁验证与回退步骤
