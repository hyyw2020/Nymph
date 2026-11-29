// SPDX-License-Identifier: MIT
package dev.nymph.auto.quality

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v3.2.4 · 跨服务交互 / 停止响应 / 状态一致性——静态源码门禁。
 *
 * 这些修复的共同点是「顺序」和「失败分支」：单元测试很难覆盖 Android Service
 * 生命周期与 WindowManager 提交失败，但旧写法一旦回潮就是真实 ANR / 误点 / 数据
 * 覆盖。这里用去注释后的源码文本锁死关键结构，与 [dev.nymph.auto.ui.SaveFailureGateTest]
 * 同一风格。
 *
 * 边界：静态门禁只证明「结构存在」，不证明真机行为；真机时序仍属未验证边界。
 */
class V324InteractionGateTest {

    private fun appSrc(): File {
        val module = File(System.getProperty("user.dir"))
        val src = File(module, "src/main/java/dev/nymph/auto")
        assertTrue("工作目录异常：$module", src.isDirectory)
        return src
    }

    /** 去掉行注释与块注释后再扫描——注释里复述旧写法不算实际代码。 */
    private fun codeOnly(path: String, root: File = appSrc()): String =
        File(root, path).readText()
            .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("""(?m)^\s*//.*$"""), "")

    @Test
    fun `录制服务必须先前台化再创建OCR`() {
        val s = codeOnly("service/RecordingService.kt")
        val foreground = s.indexOf("runCatching { refreshForeground() }")
        val enhancer = s.indexOf("enhancer = buildEnhancer()")
        assertTrue("begin() 必须调用 refreshForeground", foreground > 0)
        assertTrue("buildEnhancer 调用点必须存在", enhancer > 0)
        assertTrue(
            "refreshForeground 必须早于 buildEnhancer，否则 OCR 初始化会撞前台服务时限",
            foreground < enhancer,
        )
        // OCR 不得再同步创建在主线程路径上
        assertFalse(
            "OCR 引擎创建必须留在后台协程内，不得在 buildEnhancer 同步 create",
            Regex("""(?m)^\s*val ocr = runCatching \{ dev\.nymph\.auto\.engine\.OcrEngineFactory\.create""")
                .containsMatchIn(s),
        )
    }

    @Test
    fun `停止录制不得在主线程等待排空与编译`() {
        val s = codeOnly("service/RecordingService.kt")
        assertTrue("停止流程必须有防重入标记", s.contains("if (finishing)"))
        assertTrue("编译/落盘必须切到 IO", s.contains("withContext(Dispatchers.IO)"))
        assertTrue("停止流程必须在协程中执行", Regex("""finishing = true[\s\S]{0,600}?scope\.launch \{""").containsMatchIn(s))
        assertFalse(
            "不得回潮为主线程同步 finish",
            Regex("""val compiled = runCatching \{ s\.finish\(""").containsMatchIn(s),
        )
    }

    @Test
    fun `增强队列必须有界且状态判断在锁内`() {
        val s = codeOnly("recorder/RecordingSession.kt")
        assertFalse("不得再使用无限队列", s.contains("Channel.UNLIMITED"))
        assertTrue("必须使用有界容量", s.contains("Channel<RecordEvent>(ENHANCE_QUEUE_CAPACITY)"))
        val guard = s.indexOf("val count = synchronized(lock) {")
        assertTrue("accept 必须在锁内判断 active", guard > 0)
        assertTrue("active 判断必须在同步块内部", s.indexOf("if (!active) return", guard) > guard)
        assertTrue("finish 必须在锁内关闭队列", s.contains("enhanceQueue.close()"))
        val close = s.indexOf("enhanceQueue.close()")
        assertTrue("close 必须在同步块内部", s.lastIndexOf("synchronized(lock) {", close) > 0)
    }

    @Test
    fun `手势派发必须在锁内重取服务且区分超时与取消`() {
        val s = codeOnly("engine/GestureEngine.kt")
        val lock = s.indexOf("mutex.withLock {")
        val live = s.indexOf("val service = AutoClickService.live()", lock)
        assertTrue("dispatch 必须使用 mutex", lock > 0)
        assertTrue("服务实例必须在 mutex 内获取（重连窗口）", live > lock)
        assertTrue("超时必须用 withTimeoutOrNull 返回 null", s.contains("withTimeoutOrNull(planned.timeoutMs)"))
        assertFalse(
            "不得再用 catch TimeoutCancellationException 吞掉取消语义",
            s.contains("catch (e: TimeoutCancellationException)"),
        )
        assertTrue("必须支持停止谓词", s.contains("fun setStopPredicate"))
        assertTrue("派发前必须检查停止", s.contains("if (stopPredicate())"))
    }

    @Test
    fun `浮窗位置必须提交成功才写内部坐标`() {
        val s = codeOnly("service/FloatingEditorService.kt")
        assertTrue(
            "拖动必须以 updateViewLayout 的成败决定是否提交",
            s.contains("val moved = runCatching { wm.updateViewLayout(p, lp) }.isSuccess"),
        )
        assertTrue("失败分支必须回滚 lp", s.contains("if (!moved)"))
        assertTrue("折叠/展开同样要判成败", s.contains("val resized = runCatching { wm.updateViewLayout(p, lp) }.isSuccess"))
    }

    @Test
    fun `设置保存失败不得更新界面状态`() {
        val s = codeOnly("ui/compose/AppViewModel.kt")
        assertTrue(s.contains("if (!VisualSettings.save(ctx, next))"))
        assertTrue(s.contains("if (!SceneGuardSettings.save(ctx, enabled))"))
        assertTrue(s.contains("if (!RecognitionSettings.save(ctx, next))"))
        assertFalse(
            "不得回潮为丢弃结果的 runCatching",
            Regex("""runCatching \{ (Visual|SceneGuard|Recognition)Settings\.save""").containsMatchIn(s),
        )
    }

    @Test
    fun `录制与运行必须双向互斥`() {
        val runner = codeOnly("service/RunnerService.kt")
        val recorder = codeOnly("service/RecordingService.kt")
        assertTrue("RunnerService 必须暴露运行态查询", runner.contains("fun isRunning()"))
        assertTrue("启动脚本前必须检查录制态", runner.contains("RecordingService.liveActive"))
        assertTrue("开始录制前必须检查运行态", recorder.contains("RunnerService.isRunning()"))
    }

    @Test
    fun `真值录制不得再用全局 pkill 与读到EOF即结束`() {
        val s = codeOnly("recorder/InputEventRecordingSession.kt")
        assertFalse("不得用 useLines 读持续写入的文件", s.contains("useLines"))
        assertTrue("必须按文件长度轮询", s.contains("RandomAccessFile"))
        assertTrue("必须优先按 PID 精确终止", s.contains("kill \$target"))
    }
}
