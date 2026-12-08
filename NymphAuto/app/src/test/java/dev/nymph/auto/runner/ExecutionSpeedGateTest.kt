// SPDX-License-Identifier: MIT
package dev.nymph.auto.runner

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v3.4.1 执行速度治理静态门禁（P0 确认属性化 / P3 四维打点 / P2 保真度透明）。
 *
 * 这些是文本级断言：锁住本轮三项改动的**结构不回退**。真机耗时验收
 * （7 步 / 21 次翻页 ≤ 10.5s、非高风险 FULL=0、四维误差在打点开销内）
 * 由发布说明披露并要求真机复核——静态门禁只保证「导致变慢的代码路径没回来」。
 */
class ExecutionSpeedGateTest {

    private fun moduleSrc(name: String): File {
        val root = File(System.getProperty("user.dir")) // app 模块根
        val module = if (name == "app") root else root.parentFile.resolve(name)
        val src = File(module, "src/main/java/dev/nymph/auto")
        assertTrue("工作目录异常：$module", src.isDirectory)
        return src
    }

    private fun read(module: String, rel: String): String = File(moduleSrc(module), rel).readText()

    private fun codeOnly(text: String): String = text
        .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("""(?m)^\s*//.*$"""), "")

    // ---------------------------------------------------------------- P0
    @Test
    fun `P0_撤销窗口是动作属性非首见推导`() {
        val policy = codeOnly(read("core", "core/runner/AnnouncePolicy.kt"))
        assertTrue("提供 confirmWindowMs 单一映射", policy.contains("fun confirmWindowMs("))
        assertTrue("高风险用 UNDO_RISK_MS", policy.contains("if (highRisk) UNDO_RISK_MS else 0L"))
        assertTrue("非高风险默认关走 FOLDED", policy.contains("fact.confirmWindowMs <= 0L"))
        assertFalse("不得再按首跑窗口推导 FULL", policy.contains("UNDO_FIRST_MS, shown"))
        assertFalse("不得再按未确认推导 FULL", policy.contains("Level.FULL, UNDO_MS, shown"))

        val runner = codeOnly(read("app", "runner/ScriptRunner.kt"))
        assertTrue("接线 confirmWindowMs", runner.contains("AnnouncePolicy.confirmWindowMs(highRisk)"))
    }

    @Test
    fun `P0_动作意图键排除次数坐标文案`() {
        val runner = codeOnly(read("app", "runner/ScriptRunner.kt"))
        assertTrue("意图键函数存在", runner.contains("private fun actionKey(action: Action): String"))
        // 旧实现：desc 直接入键——必须消失
        assertFalse("不得再用 desc 作键", runner.contains("\"${'$'}{action.type}#${'$'}{action.desc}\""))
        assertTrue("识别类用 nodeId 意图槽", runner.contains("node:${'$'}{action.nodeId"))
        assertTrue("识别类用 text 意图槽", runner.contains("text:${'$'}{action.text}"))
    }

    // ---------------------------------------------------------------- P3
    @Test
    fun `P3_四维打点独立累计且步骤边界emit`() {
        val runner = codeOnly(read("app", "runner/ScriptRunner.kt"))
        assertTrue("wait 独立累加", runner.contains("accWait +="))
        assertTrue("announce 独立累加", runner.contains("accAnnounce +="))
        assertTrue("gesture 独立累加", runner.contains("accGesture +="))
        assertTrue("gap 独立累加（与 wait 分开）", runner.contains("accGap +="))
        assertTrue("步骤边界 emit", runner.contains("emitStep(action.type.name)"))
        assertTrue("frameValid 取取帧状态", runner.contains("frameValid = vision.lastFrameFailure.isBlank()"))

        val timing = codeOnly(read("core", "core/runner/StepTiming.kt"))
        assertTrue("四维字段齐全", listOf("val waitMs", "val announceMs", "val gestureMs", "val gapMs")
            .all { timing.contains(it) })
        assertTrue("frameValid 字段", timing.contains("val frameValid"))
    }

    // ---------------------------------------------------------------- P2
    @Test
    fun `P2_录制报告明示翻页幅度为重建值`() {
        val compiler = codeOnly(read("core", "core/recorder/RecordCompiler.kt"))
        assertTrue("报告声明幅度为重建值", compiler.contains("重建"))
        assertTrue("报告声明与手上幅度无关", compiler.contains("无关"))
    }
}
