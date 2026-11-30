# 场景工作台能力迁移审计（第 0 步产物 / v3.3.1）

> 审计基准：main@5fe846a（v3.3.0）。所有符号均已逐一在源码中核实，与任务书建议结构的偏差在末节「偏差与裁决」登记。

## 一、新旧能力对照表

| 能力 | 旧对话框 `SceneCanvasEditorDialog`（真实调用链，已核实） | 新工作台 v3.3.0 现状 | 结论 |
|---|---|---|---|
| 截图 | `AutoClickService.live()` → `screenshotBitmap()`（无障碍 takeScreenshot，`engine/AutoClickService.kt:153`）→ PNG→Base64 → `assets[canvas:<16hex>]` | `ScenePipelineAdapter.captureFullResArtwork()` 返回 null（TODO） | **需迁移**：抽为 `SceneCaptureManager`，迁入工作台 |
| 权限申请 | 无独立权限申请；依赖无障碍服务连接与 `SYSTEM_ALERT_WINDOW`（相机球显示） | 同上 | **需迁移 + 裁决**（见偏差 5） |
| 结果回调 | 抓帧成功回调主线程更新 `canvas/assets` 并触发 `onAutoSave` 落盘 | 无 | **需迁移** |
| 点位编辑 | `CanvasPoint`（ordinal/gesture/waitMs/touchRadiusPx/startAfter/useAbsolute），拖拽热区 44dp，`onPointMove` 双写百分比+像素 | `ScenePointer/SceneDocument` 并行模型，未接持久化 | **需迁移**到 `SceneCanvas` 上重写 UI |
| 特征框编辑 | `CanvasFeature`（region 百分比 `Region`、similarity、templateKey、matchEngine），四角缩放 `resized()` 最小 8px | 并行模型 `FeatureBox`，仅右下角单点缩放，下限 8px 且可塌缩为线 | **需迁移**，缩放守卫沿用旧实现 |
| 模板裁剪 | `captureFeatureTemplate()`：底图百分比矩形 → PNG→Base64 → `FEAT_PREFIX`，拖拽结束自动裁 | 无（TODO） | **需迁移** |
| 实时校验 | `LaunchedEffect` 2s 周期截图 → `ImageFinder.bestScore`（NCC）逐特征 ROI 评分 | `ScenePipelineAdapter.evaluateLive` 为占位 structuralScore，非 NCC | **需迁移**（并补 stale 标记 + 「预览校验」标注） |
| 整图门 | `GlobalVerifyMethod` + `globalVerifySimilarity`（Script 级字段，保存写回） | 无 | **需迁移** |
| 保存 | `SceneCanvas.mergeInto(script, canvas, assets)`（core 唯一入口，`SceneCanvas.kt:404`）→ `buildScript()` → `onSilentSave` | `onSave` TODO，不落盘 | **需迁移** |
| 相机球 | `RunnerService.enterCameraCapture` → `showCameraBall` → `CameraBall` 悬浮窗（横屏丢失根因） | 无 | **删除**（#1/#5） |
| 悬浮编辑 | `App.floatEdit` → `FloatingEditorService.show`；设置页关闭项；ScriptCard 菜单项 | 无 | **删除**（#5） |

## 二、逐文件修改清单

**新增**
- `ui/sceneworkbench/WorkbenchSaver.kt`：纯 JVM 保存函数（mergeInto + 整图门写回 + 方向归一），供 Activity 与单测共用。
- `ui/sceneworkbench/WorkbenchSession.kt`：进程内脚本交接缓冲（Intent extras 会因 Base64 assets 超 1MB Binder 限制）。
- `ui/sceneworkbench/SceneCaptureManager.kt`：截图业务模块（状态机/去重/回调/单飞）。
- `quality/WorkbenchMigrationGateTest.kt`、`quality/SceneCaptureDedupTest.kt`、`quality/WorkbenchStatusColorsTest.kt`。
- `tools/check_workbench_colors.py` + `tools/workbench_colors_baseline.txt`：硬编码状态色静态门禁。

**重写**
- `ui/sceneworkbench/SceneWorkbenchActivity.kt` / `SceneWorkbenchScreen.kt` / `SceneWorkbenchViewModel.kt`：从 `SceneDocument` 并行模型改挂 `SceneCanvas` 真源，补齐全部 TODO。

**修改**
- `ui/compose/Theme.kt`：新增 `SceneStatusColors` 语义色 CompositionLocal（#2）。
- `ui/compose/EditorScreen.kt`：旧对话框宿主改为拉起 `SceneWorkbenchActivity`（for-result），删除「悬浮编辑」菜单项（#5）。
- `ui/compose/Screens.kt`、`Components.kt`：删除 `onFloatEdit` / `onCloseFloatingEditor` 链路与悬浮编辑菜单/设置项。
- `ui/compose/App.kt`：删除 `floatEdit()`、顶栏裸工作台入口（收敛写入口）、`FloatingEditorService` 引用。
- `service/RunnerService.kt`：删除 `enterCameraCapture/exitCameraCapture/showCameraBall/hideCameraBall/attachCameraBallTouch/cameraBall/cameraParams/pendingCameraCapture/ACTION_ENTER_CAMERA`（#1/#5）。
- `AndroidManifest.xml`：删除 `FloatingEditorService` 声明；**保留** `SYSTEM_ALERT_WINDOW`（见偏差 5）。

**删除**
- `ui/compose/SceneCanvasEditorDialog.kt`（内容迁出后删除，#5/P6）
- `ui/CameraBall.kt`、`service/FloatingEditorService.kt`、`ui/FloatingEditorPanel.kt`
- `model/SceneWorkbenchModels.kt`、`adapter/ScenePipelineAdapter.kt`（v3.3.0 并行第二实现，见偏差 1）

## 三、数据字段映射表

真源模型：core `SceneCanvas`（`Script.schemaVersion=1`，宽容序列化 + 默认值；mergeInto 是唯一写入口）。

| 字段 | 序列化名 | 默认值 | 读写位置 | 本轮策略 |
|---|---|---|---|---|
| 底图 | `canvas.backgroundKey` + `assets[canvas:<hex>]` | "" | 旧 grabFrame / 新 SceneCaptureManager 回调 | 迁移，抓帧即 `WorkbenchSaver.applySceneEdit` 静默落盘 |
| 点位 | `canvas.points[].{x,y,xPx,yPx,ordinal,gesture,waitMs,touchRadiusPx,startAfter,useAbsolute}` | x/y=50, ordinal=0 | 旧 UI / 新工作台 | 迁移，双存储口径不变 |
| 兼容单点 | `canvas.pointX/pointY` | 50.0 | 旧兼容分支 | **#3**：points 为空且未抓帧 → 零渲染；旧脚本有底图无 points → 显示「旧」编号兼容点（可拖，走 idx=-1 分支） |
| 特征框 | `canvas.features[].{region,similarity,templateKey,matchEngine}` | similarity=85 | 旧 UI / 新工作台 | 迁移；阈值语义保持百分制 NCC |
| 落点限制区 | `canvas.clickZone` | `Region()`=全屏 | **运行链消费**：`SceneBoard.clampClick`（SceneBoard.kt:334） | **#4**：UI/编辑入口删除，字段保留、反序列化不丢弃、保存原样透传；编辑器不解释。新抓帧清空为全屏（新场景语义，与旧版一致） |
| 方向绑定 | `canvas.bind` | ANY | **运行链零消费**（compileToActions 不写 bind；仅 SceneBoard.evaluate 读，且该 evaluate 无运行链调用点） | **#6**：UI 删除；`WorkbenchSaver` 归一为 ANY；编译产物不含 bind，行为恒 ANY |
| 组合 | `canvas.combine/minCount`、`canvas.logicTree` | ALL/1/null | 旧 UI / 新工作台 | 迁移 |
| 整图门 | `script.globalMethod/globalVerifySimilarity/globalFingerprint` | OFF / 70 | mergeInto + EditorScreen | 迁移；活动页保存沿用 `mergeInto().copy(globalMethod=…, globalVerifySimilarity=…)` |
| schemaVersion | `script.schemaVersion`（SCHEMA_VERSION=1） | 1 | ScriptMigrations | 不动：本轮未改序列化形状，无迁移链需求 |

旧脚本兼容性断言由 `WorkbenchMigrationGateTest` 锁死：clickZone 不被默认值覆盖、bind→ANY、无 points 脚本编译为单 TAP、带 points 脚本按序编译 N 条 `画布·` Action。

## 四、权限与清单审计

| 项 | 声明 | 消费方（核实） | 裁决 |
|---|---|---|---|
| `SYSTEM_ALERT_WINDOW` | manifest:22 | `RecordingService`(录制悬浮控件,443)、`VisualizerLayer`(动作可视化,136)、`RunnerService` 相机球(1410) | **保留权限**；相机球代码删除后权限仍被另两特性消费，不可删 |
| `BIND_ACCESSIBILITY_SERVICE` + AutoClickService | manifest:94 | 取屏/手势注入；`screenshotBitmap()` 是 `SceneCaptureManager` 唯一取屏出口 | **保留**（#1 依赖）；删悬浮编辑后复验取屏链路 |
| `FloatingEditorService` service 声明 | manifest:141-149 | 仅 `App.floatEdit`（本封禁链路） | **删除声明 + 类文件** |
| projection 相关 | flavor 清单 | 主包无 | 不涉 |

## 五、偏差与裁决

1. **SceneDocument（建议结构）→ 采用既有 core `SceneCanvas`**。仓库已有等价可持久化实现且是 mergeInto 唯一真源；v3.3.0 包内 `SceneWorkbenchModels.kt`/`ScenePipelineAdapter.kt` 是未接线的第二套并行实现（规则 3 禁止并行实现），判定为废弃删除。`points/features/templates/validationConfig/sceneRule` 各字段均能在 `SceneCanvas`/`Script` 找到等价物（见映射表）。
2. **「旧对话框改跳转/只读」降级为直接物理删除**：迁移在同一次改动内完成并通过等价性单测（`WorkbenchMigrationGateTest`：新旧路径共用 `mergeInto`，同输入同输出），无独立交付窗口承载「只读中间态」，按 P6 直接删除并在报告登记。
3. **门禁不采用「禁止裸 Text」**（任务书已裁决），落成 `tools/check_workbench_colors.py`：sceneworkbench 模块禁止 `Color(0x…)` 字面量与 `android.graphics.Color.*` 字面量，允许清单进 baseline。
4. **悬浮编辑「构建开关回切」**：P4 计划用 BuildConfig 开关保留旧链路；因本轮单批次交付且等价性测试先行（偏差 2），开关随 P6 删除一并移除，未进入最终产物。回滚手段改为 git revert 标签提交。
5. **权限删除范围收窄**：任务书预判可删悬浮窗权限，审计发现 `RecordingService`/`VisualizerLayer` 仍依赖 `SYSTEM_ALERT_WINDOW`，仅删 `FloatingEditorService` 清单项，权限保留。
6. **`screenshotBitmap()` 已标 `@Deprecated`**（AutoClickService.kt:150，注明「新代码请走真值录制/SimpleTap」）：运行期场景判定走 `ScreenSource.frame()`，但**编辑态整帧原画质抓取**（无损 PNG 底图）当前唯一已证通链路就是它，FloatingEditorService/FeatureCaptureDialog/CoordinatePicker 同链。迁移沿用该链并登记；替换为非废弃通道属引擎侧改造，超出本次 UI 迁移边界。
7. **整图门实时 NCC 为本轮新增预览能力**：旧版整图门无编辑期实测分；新工作台在实时校验开启时对底图与当前帧做整帧 NCC（`ImageFinder.bestScore` 全域），明确标注「预览校验」，与运行期 `globalFingerprint` 门同源不同时点，不冒充运行通过。
