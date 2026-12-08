// SPDX-License-Identifier: MIT
package dev.nymph.auto.runner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v3.3.1 场景工作台迁移重构——静态源码门禁（P6 收紧全仓后的版本）。
 *
 * 这是**静态扫描**（不是运行时、不是界面）：断言旧链路已物理删除、新链路结构就位。
 * 断言依据：docs/WORKBENCH_MIGRATION_AUDIT.md（第 0 步审计）与
 * WorkbenchMigrationGateTest（数据层等价性，运行于 JVM）。
 *
 * 与 [RuntimeCanvasZeroReferenceTest]（运行链 canvas 零引用）同风格的文本级门禁。
 */
class WorkbenchRefactorGateTest {

    private fun appSrc(): File {
        val module = File(System.getProperty("user.dir"))
        val src = File(module, "src/main/java/dev/nymph/auto")
        assertTrue("工作目录异常：$module", src.isDirectory)
        return src
    }

    private fun read(rel: String): String = File(appSrc(), rel).readText()

    private fun codeOnly(text: String): String = text
        .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("""(?m)^\s*//.*$"""), "")

    private fun exists(rel: String): Boolean = File(appSrc(), rel).exists()

    private fun manifest(): String = File(appSrc(), "../../../../AndroidManifest.xml").readText()

    // ── P6：旧链路物理删除 ──
    @Test
    fun `旧对话框_相机球_悬浮编辑器_并行模型已物理删除`() {
        assertFalse("SceneCanvasEditorDialog.kt 已删除", exists("ui/compose/SceneCanvasEditorDialog.kt"))
        assertFalse("CameraBall.kt 已删除", exists("ui/CameraBall.kt"))
        assertFalse("FloatingEditorService.kt 已删除", exists("service/FloatingEditorService.kt"))
        assertFalse("FloatingEditorPanel.kt 已删除", exists("ui/FloatingEditorPanel.kt"))
        assertFalse("SceneWorkbenchModels.kt（并行第二实现）已删除", exists("model/SceneWorkbenchModels.kt"))
        assertFalse("ScenePipelineAdapter.kt（并行第二实现）已删除", exists("adapter/ScenePipelineAdapter.kt"))

        val svc = codeOnly(read("service/RunnerService.kt"))
        assertFalse("RunnerService 不得再有相机球 API", svc.contains("fun showCameraBall") || svc.contains("fun hideCameraBall"))
        assertFalse("RunnerService 不得再有建档取景 action", svc.contains("ACTION_ENTER_CAMERA ->"))
        assertFalse("RunnerService 不得再有取景回调中转", svc.contains("pendingCameraCapture"))

        val app = codeOnly(read("ui/compose/App.kt"))
        assertFalse("App.kt 不得再引用 FloatingEditorService", app.contains("FloatingEditorService"))
        assertFalse("App.kt 不得再有 floatEdit 入口", app.contains("fun floatEdit"))

        assertFalse("清单不得再声明 FloatingEditorService", manifest().contains("FloatingEditorService"))
        // SYSTEM_ALERT_WINDOW 保留（RecordingService / VisualizerLayer 仍消费）——审计裁决 5。
        assertTrue("悬浮窗权限保留（录制/可视化层依赖）", manifest().contains("SYSTEM_ALERT_WINDOW"))
        // 无障碍服务声明保留（SceneCaptureManager 取屏依赖）。
        assertTrue("无障碍服务声明保留", manifest().contains("BIND_ACCESSIBILITY_SERVICE"))
    }

    // ── P4/P3：悬浮编辑用户入口全量下线，无隐藏入口 ──
    @Test
    fun `悬浮编辑入口全量下线且无隐藏入口`() {
        val editor = codeOnly(read("ui/compose/EditorScreen.kt"))
        assertFalse("编辑器溢出菜单不得再有「悬浮编辑」", editor.contains("悬浮编辑"))
        assertFalse("编辑器不得再有 onFloatEdit 参数", editor.contains("onFloatEdit"))

        val screens = codeOnly(read("ui/compose/Screens.kt"))
        assertFalse("Screens 不得再有 onFloatEdit / onCloseFloatingEditor", screens.contains("onFloatEdit") || screens.contains("onCloseFloatingEditor"))

        val components = codeOnly(read("ui/compose/Components.kt"))
        assertFalse("ScriptCard 菜单不得再有「悬浮编辑」", components.contains("悬浮编辑（可浮在其他 APP 上）"))

        val app = codeOnly(read("ui/compose/App.kt"))
        assertFalse("App 不得再有 floatEdit 调用", app.contains("::floatEdit"))
    }

    // ── #1：抓帧双通道（页面内按钮 + 悬浮抓帧球），可在 APK 外截图 ──
    @Test
    fun `抓帧双通道_页面内按钮与悬浮抓帧球并存`() {
        val screen = codeOnly(read("ui/sceneworkbench/SceneWorkbenchScreen.kt"))
        assertTrue("顶栏常驻抓帧按钮", screen.contains("抓取当前画面"))
        assertTrue("抓帧经 SceneCaptureManager 单一出口", screen.contains("viewModel.grabFrame()"))
        assertTrue("顶栏提供抓帧球开关", screen.contains("onToggleCaptureBall"))

        val mgr = codeOnly(read("ui/sceneworkbench/SceneCaptureManager.kt"))
        assertTrue("取屏走无障碍链", mgr.contains("AutoClickService.live()") && mgr.contains("screenshotBitmap()"))
        assertTrue("底图 PNG 无损不降采样", mgr.contains("Bitmap.CompressFormat.PNG, 100"))
        assertFalse("不得接 MediaProjection", mgr.contains("MediaProjection"))
        assertFalse("不得接 HudCaptureService", mgr.contains("HudCaptureService"))
        assertTrue("连续抓帧去重", mgr.contains("isDuplicateFrame"))
        assertTrue("失败文案附可执行指引", mgr.contains("请在系统设置"))
        assertTrue("后台抓帧暂存", mgr.contains("consumePending"))

        // 悬浮抓帧球：独立于编辑面板、可浮在目标应用上抓帧。
        assertTrue("抓帧球视图存在", exists("ui/sceneworkbench/CaptureBallView.kt"))
        val host = codeOnly(read("ui/sceneworkbench/CaptureBallHost.kt"))
        assertTrue("抓帧球挂 TYPE_APPLICATION_OVERLAY", host.contains("TYPE_APPLICATION_OVERLAY"))
        assertTrue("缺权限返回原因而非崩溃", host.contains("canOverlay"))
        assertTrue("横竖屏重排回屏内", host.contains("onConfigurationChanged"))

        val activity = codeOnly(read("ui/sceneworkbench/SceneWorkbenchActivity.kt"))
        assertTrue("生命周期绑定抓帧回调（onStart）", activity.contains("bindCaptureCallbacks"))
        assertTrue("前台消费后台抓到的帧", activity.contains("consumePending"))
        assertTrue("页面销毁释放抓帧状态", activity.contains("SceneCaptureManager.release()"))
        assertTrue("销毁时移除抓帧球", activity.contains("captureBall.hide()"))
    }

    // ── #3：空态零 marker；编号仅在拾取坐标后出现，无「旧」字兼容圈 ──
    @Test
    fun `空态零marker_无旧字圈_编号仅在拾取后出现`() {
        val screen = codeOnly(read("ui/sceneworkbench/SceneWorkbenchScreen.kt"))
        assertTrue("无底图时显示动作卡而非 marker", screen.contains("EmptyCanvasCard"))
        assertFalse("不得再渲染「旧」字兼容圈", screen.contains("\"旧\""))
        assertTrue("编号落点在 points 循环内渲染", screen.contains("canvas.points.forEachIndexed"))
        assertTrue("编号用 circledOrdinal", screen.contains("circledOrdinal"))
    }

    // ── #4/#6：clickZone 与方向绑定 UI 删除 ──
    @Test
    fun `clickZone与方向绑定UI已删除_数据由数据层透传归一`() {
        val screen = codeOnly(read("ui/sceneworkbench/SceneWorkbenchScreen.kt"))
        assertFalse("画布不得再渲染/编辑 clickZone（蓝框搜索区）", screen.contains("clickZone"))
        assertFalse("不得再有方向绑定 UI", screen.contains("OrientationBinding"))

        val saver = codeOnly(read("ui/sceneworkbench/WorkbenchSaver.kt"))
        assertTrue("保存层归一方向为 ANY", saver.contains("OrientationBinding.ANY"))
        assertTrue("保存层统一走 mergeInto 唯一真源", saver.contains("SceneCanvas.mergeInto"))
    }

    // ── 三态与合取 UI 接线（新工作台） ──
    @Test
    fun `工作台同屏三态与合取UI接线存在`() {
        val screen = codeOnly(read("ui/sceneworkbench/SceneWorkbenchScreen.kt"))
        assertTrue("坐标拾取态", screen.contains("拾取坐标"))
        assertTrue("坐标点文案", screen.contains("点击坐标"))
        assertTrue("框特征态", screen.contains("框特征"))
        assertTrue("整图校验态", screen.contains("整图校验"))
        assertTrue("整图门方法开关", screen.contains("GlobalVerifyMethod.NCC"))
        val vm = codeOnly(read("ui/sceneworkbench/SceneWorkbenchViewModel.kt"))
        assertTrue("N-of-M minCount 接线", vm.contains("minCount"))
        assertTrue("预览校验 stale 语义", vm.contains("liveStale"))
    }

    // ── 写入口收敛：EditorScreen → Activity（for-result） ──
    @Test
    fun `写入口收敛为工作台Activity且保存统一走WorkbenchSaver`() {
        val editor = codeOnly(read("ui/compose/EditorScreen.kt"))
        assertTrue("经 WorkbenchSession 传入脚本", editor.contains("WorkbenchSession.pendingScript"))
        assertTrue("for-result 启动工作台", editor.contains("SceneWorkbenchActivity"))
        assertTrue("消费回传脚本并入撤销栈", editor.contains("WorkbenchSession.consumeSaved"))
        assertTrue("静默落盘保留", editor.contains("onSilentSave: (Script) -> Unit"))

        val activity = codeOnly(read("ui/sceneworkbench/SceneWorkbenchActivity.kt"))
        assertTrue("保存回传编辑器", activity.contains("publishSaved"))
        assertTrue("返回即保存", activity.contains("persist(auto = true)"))

        val vm = codeOnly(read("ui/sceneworkbench/SceneWorkbenchViewModel.kt"))
        assertTrue("显式保存与瞬间落盘共用 persist", vm.contains("fun persist(auto: Boolean)"))
        assertTrue("抓帧瞬间落盘", vm.contains("persist(auto = true)"))
        assertFalse("工作台不得再并行直写 mergeInto（唯一入口在 WorkbenchSaver）",
            vm.contains("SceneCanvas.mergeInto"))
    }

    // ── 几何自洽与拖拽交互（沿用 v3.1.3/v3.1.4 修复口径） ──
    @Test
    fun `画布按原图宽高比绘制且几何单位自洽`() {
        val screen = codeOnly(read("ui/sceneworkbench/SceneWorkbenchScreen.kt"))
        assertTrue("画布用 aspectRatio 按原图宽高比", screen.contains(".aspectRatio(imgW.toFloat() / imgH)"))
        assertFalse("不得再把像素高度当 dp", screen.contains(".height(shownH.dp"))
        assertTrue("点位热区按密度换算", screen.contains("22.dp.toPx()"))
        assertTrue("拖拽框尺寸 px 转 dp", screen.contains("w.toDp()") && screen.contains("h.toDp()"))
        assertTrue("LocalDensity 参与几何换算", screen.contains("LocalDensity.current"))
    }

    @Test
    fun `点位拖拽携带索引并用累计偏移算绝对坐标`() {
        val screen = codeOnly(read("ui/sceneworkbench/SceneWorkbenchScreen.kt"))
        assertTrue("点位拖拽回调带索引", screen.contains("onPointMove: (Int, Double, Double) -> Unit"))
        assertFalse("不得再有无索引的 onPoint 回调", screen.contains("onPoint: (Double, Double) -> Unit"))
        assertTrue("点位手势起点快照", screen.contains("startX = fresh.x; startY = fresh.y"))
        assertTrue("点位累计水平位移", screen.contains("accDx += dragAmount.x"))
        assertTrue("点位用起点加累计算绝对坐标",
            screen.contains("startX + accDx / boxW * 100.0") && screen.contains("startY + accDy / boxH * 100.0"))
        assertTrue("手势内读最新点位列表", screen.contains("val latestPoints by rememberUpdatedState(canvas.points)"))
        // 特征框缩放实时回填（#4 门禁）：非仅 onDragEnd 提交。
        assertTrue("缩放分支实时回填", screen.contains("onDrag(resized("))
        assertTrue("最小尺寸守卫防塌缩", screen.contains("minSizePx"))
    }

    @Test
    fun `保存门槛有明确缺项提示`() {
        val screen = codeOnly(read("ui/sceneworkbench/SceneWorkbenchScreen.kt"))
        assertTrue("保存门槛提示缺项", screen.contains("还差：") && screen.contains("即可保存"))
    }

    // ── 运行球语义（与相机球无关的存量行为保持） ──
    @Test
    fun `运行球单一语义保持_点击启停长按出面板`() {
        val ball = read("ui/FloatBall.kt")
        assertTrue("点击启停回调", ball.contains("var onToggle"))
        assertTrue("长按展开面板回调", ball.contains("var onShowPanel"))
        assertFalse("不得再有互斥模式枚举", ball.contains("enum class Mode"))
        assertFalse("不得再有相机抓帧回调", ball.contains("onCapture"))

        val svc = read("service/RunnerService.kt")
        assertTrue("球点击回调绑定启停", svc.contains("onToggle = { toggle() }"))
        assertTrue("球长按回调绑定面板", svc.contains("onShowPanel = { showPanel() }"))
        assertTrue("面板超时自动收起", svc.contains("postDelayed(panelAutoHide"))
    }
}
