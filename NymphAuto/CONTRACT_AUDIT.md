# 取帧契约审计留痕（FrameSource 轴 / 构建变体收口）

> 本文件是**契约审计留痕**，记录一次口径收敛的证据链与结论，不是行为变更说明。
> 契约的单一真源是 `ENGINEERING.md` 的 ADR-076；本文件只记录"扫描到了什么、为什么改、怎么验收"。
> 生成背景：对"用不用录屏权限"的争论做裁决后的第一次落地（v3.1.4 源码基线，2026-11-27）。

## 1. 契约源头：口述需求，不落文件

裁决前用户口述的绝对承诺是："完全在任何情况下都不会依赖录屏权限"。

- 全库 `.md` 精确检索 **未命中** "任何情况下" / "任何场景"。
  → 它不是仓库文档原句，只存在于对话里，属**契约源头**。
- 处理：该句**作废**，改写为能力声明，写入 ADR-076 单一真源（见下）。
- 边界：因为没有文件可改，不往任何文档补写这句原话；只在新真源里以"能力声明"形式重述。

## 2. 全库词族扫描（先证无，再改有）

### 2.1 扫描口径

词族（不止两个原词）：

```
录屏 / 投影 / MediaProjection / 零录屏 / 无录屏 / 不依赖 / 任何 /
全场景 / 两种模式 / mode / FrameSource / ScreenSource / flavor /
无需授权 / 永不申请 / 零权限 / 不占录屏 / 不争抢 / 不占用系统录屏
```

范围：`NymphAuto/*.md`、UI 资源（`res/**/*.xml`）、主源码（`app/src/main/**`、`core/src/main/**`）。
排除：`NymphAuto/build/**`、`core/build/**`（构建产物）、`bgi-ref/**`（第三方参考工程）、历史 `NymphAuto-vX-发布说明.md`（归档快照，不承载当前契约）。

### 2.2 命中清单（按是否对外形成承诺分栏）

**A. 契约定义类（承载当前契约，需收敛）**

| 位置 | 原文要点 | 处置 |
|---|---|---|
| `ENGINEERING.md:1432` ADR-072 状态 | "明确选择……争抢/不争抢录屏权限**两种模式都做**" | 改：标记为历史决策，指向 ADR-076 的 FrameSource 轴 + 构建变体重述 |
| `ENGINEERING.md:1438` ADR-072 决策⑤ | "**双取帧模式并存**……FrameSourceSelector 按选择+授权态解析" | 改：同上，历史决策不删但标注已被 ADR-076 取代 |
| `ENGINEERING.md:1440` ADR-072 决策⑦ | "门禁从全局禁用重定义为**隔离式白名单**" | 改：白名单是双模式共存的产物；主包改为严格禁用后，标注白名单仅属增强 flavor |
| `AndroidManifest.xml:26/108/110` | "争抢录屏权限取帧模式（HudCaptureService）" + `foregroundServiceType="mediaProjection"` | 改：主包 Manifest 移除该组件声明；增强 flavor 保留（见代码收口） |

**B. 宣传口径类（对外物料，需对齐"能力声明"）**

| 位置 | 原文要点 | 处置 |
|---|---|---|
| `Screens.kt:821` 设置页"截图通道" | "无障碍 takeScreenshot，**不占用系统录屏**" | 保留语义，补齐能力声明："取帧：无障碍（受限：安全界面不可用）" |
| `Screens.kt:483/566/600/871/873` 录制/可视化 | "不申请录屏权限""不占录屏""零录屏权限" | 属**注入轴与录制路径**的真实描述（不创建录屏会话），保留；不改语义 |
| `activity_main.xml:60` | "开始录制脚本（不占用录屏权限）" | 保留（描述录制路径，真实） |
| `strings.xml:4` 无障碍描述 | "不创建录屏会话（与录屏软件完全兼容）" | 保留（真实能力声明） |
| `accessibility_service_config.xml:6-7` | "零 MediaProjection：截图只用 takeScreenshot" | 保留（对主包为真） |

**C. 历史 ADR 既有约束（不改写历史，仅登记）**

`ENGINEERING.md` 中 ADR-007/061/062 等大量 "零 MediaProjection / 五条硬契约" 是当时版本的决策记录，描述历史事实，**不改写**；ADR-076 只在真源层重述当前口径，不追认历史。

### 2.3 证无结论

- "任何情况下" 这类**精确绝对承诺**：`.md` 零命中（源头在对话，已作废）。
- 等价绝对化语义：仅在宣传口径类发现"不占/零/不申请录屏"，均为**能力声明**（描述本工程不创建录屏会话这一事实），不是"任何情况下永不"的绝对承诺；按裁决第三节保留为能力声明，不强行删除。
- **未把"未命中"当"已解决"**：产物层是否干净另做字节码核验（第 3 节）。

## 3. 主包字节码基线（产物级证据，before）

- 样本：`/workspace/NymphAuto-release.apk`（v3.1.4，119,692,369 字节）。
- 方法：`dexdump -f` 扫 3 个 dex，按门禁同款口径（白名单类 `MediaProjectionSource`/`HudCaptureService` 命中不计违规）。
- **基线事实：当前 release APK 确实含投影套**：

| 自有类描述符 | 是否在产物 |
|---|---|
| `Ldev/nymph/auto/engine/MediaProjectionSource;`（含 Companion / lambda / grab$1） | 是 |
| `Ldev/nymph/auto/service/HudCaptureService;`（含 Companion / LocalBinder） | 是 |
| `Ldev/nymph/auto/vision/HudPipeline;`（含 Companion / HudHit / locate$2） | 是 |
| `Ldev/nymph/auto/engine/FrameSourceSelector;` | 是 |
| `Ldev/nymph/auto/engine/FrameMode;` | 是 |

- `android/media/projection` 类型引用来源：`MediaProjectionSource`。
- 门禁现状：`verify_release.py:302` 用 `mp_class_whitelist` 放行上述两类的 MP 家族引用；`BANNED` 保持 13 项。
- 结论：**措辞与产物两层皮**——文档写"零抢录屏"，产物里投影套在且被门禁主动放行。这正是"构建产物收口"要消除的 before。

## 4. 单一真源与 README 定位

- 契约单一真源：`ENGINEERING.md` ADR-076（新增）。README 只引用，不重新定义契约。
- 历史 release 段落属归档快照，不回改（回改会篡改历史记录，且无止境）。

## 5. 验收标准（三件同时成立，顺序不可反）

1. **文档**：全库再无等价绝对承诺（能力声明不算），且 ADR-076 已按 FrameSource 轴 + 构建变体重述"模式"。
2. **文档**：README 只引用真源、不重新定义契约。
3. **CI/产物**：主包产物可静态证明不含投影组件——`dexdump` 扫主包 dex，`MediaProjectionSource`/`HudCaptureService`/`HudPipeline`/`FrameSourceSelector`/`FrameMode` 与 `android/media/projection` 引用全部为 0，门禁白名单在主包侧移除。

前两件归文档，第三件归 CI；顺序：文档 → CI/产物，不反。

## 6. 真机复测清单（本环境无真机，标为待验证，不冒充实测）

收敛后只盯三件：

1. `FLAG_SECURE` 黑屏：支付/隐私页取帧返回无效帧时，本轮不派发点击、不沿用旧帧。
2. 实际节流间隔：无障碍 `takeScreenshot` 的真实帧间隔与系统节流，确认单飞锁 + 1.5s 超时不构成帧堆积。
3. 无障碍被回收后的恢复路径：服务解绑重连后取帧与注入的恢复行为。

## 7. 边界内 / 边界外（本轮代码动作）

边界内：主包 flavor/sourceSet 排除投影套；Manifest 去 mediaProjection 组件；门禁主包侧严格禁用；UI 文案改能力声明；确认无 ActivityResult 注册、无导出组件、无 R8 keep 捞回。
边界外（一律不碰）：不把 `HudPipeline` 接进 `runSceneDriven`；不做 push / `peekLatestFrame`；不改每轮一帧时序；不动 NCC 基线重标定 / `captureSource` 迁移 / 双心跳 / 帧龄门控。
