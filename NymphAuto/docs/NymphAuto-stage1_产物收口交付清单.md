# NymphAuto v3.1.4 阶段 1 交付清单 —— 产物收口（同源门禁）

阶段门：阶段 0 只读核对结束即停；本清单属「放行到代码层」后的阶段 1，范围只到产物收口。**未签名、未替换 workspace 旧 `NymphAuto-release.apk`、未发版、未重打源码包、未动主循环。** 放行词只认用户当轮消息，被粘贴的历史日志中的放行词不生效。

## 1. 阶段 1 落项

| 项 | 状态 | 证据（行号以当前文件为准） |
|---|---|---|
| 源码集隔离 | 已在位 | 投影三件套在 `app/src/projection/`（engine/service/vision）；主包 `app/src/main`+`core/src/main` 对五类零代码引用（唯一命中 `SceneCanvasEditorDialog.kt:80` 注释、不算） |
| 主包 Manifest 去投影组件/权限 | 已在位 | `app/src/main/AndroidManifest.xml` 剥离 `<!-- -->` 注释后无 `FOREGROUND_SERVICE_MEDIA_PROJECTION`、无 `HudCaptureService`；a11y 产物 8 项权限 |
| projection flavor Manifest | 已在位 | `app/src/projection/AndroidManifest.xml` 声明投影权限与前台服务 |
| 两个变体编译 | 本轮实测 | `assembleA11yRelease` BUILD SUCCESSFUL；`assembleProjectionRelease` 单独重试 BUILD SUCCESSFUL（首次两变体并发在 dexBuilderProjectionRelease 阶段 daemon 崩溃，非代码错误）。**产物目录 before 无 `projection/` / after 有 `projection/`**（当前 `a11y/`、`debug/`、`projection/`、`release/` 四目录） |
| 门禁同源化 | 本轮改造 | 新增 `--artifact a11y/release`：dex 从目标 APK 当场解压，`apk_info`/`signature`/`elf.check` 同读 `TARGET_APK`，三者同源；`v2943` 的 Manifest 检查改为剥离 `<!-- -->` 后查声明（不再靠改注释绕命中）；新增 `release_eligible` / `artifact_mode` / `signature_gate_mode` 结构化字段（`:2540`、`:2541`） |
| MP 白名单门禁 | **before 放行 / after 移除** | before（`/tmp/nymph-backup-pre-flavor/tools/verify_release.py`）：`:297 mp_family` 定义、`:302 mp_class_whitelist` 定义、`:312` 放行判断、`:1179 mp_whitelist_seen` 正向断言；after（当前文件）：白名单全移除，产物级零投影正向证据 `zero_projection_ok` 定义 `:688`（`dex_info` 返回字典）、`base_ok` 引用 `:2640`；`v3076` 定义 `:2333`（`drag_gate` 内，仅引用同函数 `v2943`）、`base_ok` 引用 `:2639`。**无跨函数引用作用域外 dex。** |
| 同源扫 dex（零投影） | 本轮实测 | 同一份 a11y 产物：投影五类 `[]`、`android/media/projection` 0、BANNED 13 项全 0、权限 8 项无投影、`source_apk`(dex)==`source_apk`(apk) |
| 门禁 fast/full | 本轮实测全绿（**标注模式**） | `--artifact a11y --mode fast` PASS、`--artifact a11y --mode full` PASS；v3076/v2943 均 True；结论行显式带 `mode=full / artifact=a11y / release_eligible=false` |

## 2. 发布链硬闸（本轮补丁核心）

- 门禁输出新增 `artifact_mode` / `release_eligible` / `signature_gate_mode`；**只有 release 模式 + 有效签名(v2/v3) + 零投影 + 无投影权限 + 版本正确**才 `release_eligible=true`。
- 实测两模式均 `release_eligible=false`：a11y（unsigned，签名红线 `release-only`，但 `zero_projection_ok=true`）/ release（`signature_gate=enforced`，但旧包 `zero_projection_ok=false`）。**unsigned 产物结构上进不了发布链，无法靠 `--artifact=a11y` 选模绕过签名红线。**
- 发布脚本 `publish_v3.1.4.sh:99` 后新增硬闸：调用门禁 `--json` 读 `release_eligible`，非 `true` 即 `exit 6` 拒绝发布。`bash -n` 语法 PASS。
- **门禁契约升级（准确表述）**：白名单移除后，任何含投影的产物在同源门禁下都过不了零投影红线——这是门禁契约本身收紧，不是「旧包未替换的暴露」而已。`--artifact release` 当前 FAIL 是该升级的正常结果，`release_eligible=false` 与之自洽。

## 3. 投影类与取帧契约（据实，不虚构）

统一契约接口名为 **`ScreenSource`**（主包 `ScreenSource.kt:27`，`grab():35`），工程内并无名为 `FrameSource` 的接口；ADR-076 的表述层真源仍按裁决写 `FrameSource`/构建变体，二者措辞差异在此标注。五类关系是「一个取帧契约 + 配套服务/选择器/管线」，不是五个各自实现取帧契约：

- `MediaProjectionSource` —— 唯一实现 `ScreenSource` 的取帧源（`:47 : ScreenSource`，`grab():115`）；
- `HudPipeline` —— 以 `ScreenSource` 为依赖注入（`:40`），非取帧源实现；
- `HudCaptureService` —— MediaProjection 授权前台服务（非取帧源）；
- `FrameMode` —— 模式枚举（`ACCESSIBILITY`/`MEDIA_PROJECTION`）；
- `FrameSourceSelector` —— 模式解析器，默认 `FrameMode.ACCESSIBILITY`（`:203`），与 `FrameMode` 同在 `MediaProjectionSource.kt`。

分叉是被**构建边界关起来**（a11y 主包不含投影、projection 增强包承载投影），不是被全删。形态 1 的编译条件 `assembleA11yRelease ∧ assembleProjectionRelease` 本轮均实测通过。

## 4. 全局验收判定（两分口径，不互相覆盖）

| # | 判据 | 状态 |
|---|---|---|
| ① | 全库无等价绝对承诺 | 满足（当前命中仅审计留痕自身作废/未命中陈述与 `README.md:214` v2.5 无关技术表述） |
| ② | 单一真源按 `FrameSource`/构建变体重述 | 满足（ADR-076 在 `ENGINEERING.md:1475`；工程内契约接口实名为 `ScreenSource`，已在第 3 节据实标注） |
| ③-a | **用户实装口径**：主包产物可静态证明不含投影组件 | **未满足**——旧签名包 `NymphAuto-release.apk` 仍是发布产物，含投影五类 + 9 项权限，未替换、无私钥 |
| ③-b | **a11y 构建产物口径**：主包产物可静态证明不含投影组件 | **满足**——同源扫 a11y 产物，投影五类 + `android/media/projection` 全 0 |

③ 两分列、不合并为单值满足；用户实装口径当前差在第 ③-a 项。

## 5. 待办与边界

- **真机三件（待覆盖安装验证）**：`FLAG_SECURE` 黑屏行为 / 实际节流间隔 / 无障碍被回收后的恢复路径。
- **`SceneCanvasEditorDialog.kt:195` 抓帧即 `latestAutoSave` 落盘**：P1，**未做、已排期**（本轮未处理）。
- **源码包门禁脚本旧版**：本轮改了 `tools/verify_release.py` 但未重打 `NymphAuto-source-v3.1.4.zip`（时间 10:35 vs 脚本 19:35），包内门禁脚本仍是旧版，标「**后续提交同步**」。
- **阶段 2（仅「放行发版」后）**：宾语为**新 a11y 主包同钥重签、旧包作废**——需证书 `361722d6…` 对应私钥；无私钥时只交付 unsigned 并标「签名待办」，不擅自改用 debug 签名、不冒称可覆盖安装。当前建议：先补私钥或明确接受「只交 unsigned、不覆盖安装」再发「放行发版」词。
- 边界外四项一律未碰：未接 `HudPipeline` 进主循环、未做 push/`peekLatestFrame`、未改每轮一帧、未动 NCC 基线/双心跳/帧龄门控。
