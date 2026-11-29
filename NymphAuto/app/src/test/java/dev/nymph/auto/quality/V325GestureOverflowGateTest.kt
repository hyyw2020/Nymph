// SPDX-License-Identifier: MIT
package dev.nymph.auto.quality

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v3.2.5 · 手势时长溢出 / 多指校验 / 在途手势取消 / OCR 资源流——静态源码门禁。
 *
 * GestureEngine 与 OnnxOcrEngine 依赖 Android 框架类（GestureDescription / Path /
 * OrtSession），纯 JVM 无法实例化，故沿用工程既有的静态文本门禁风格
 * （同 [V324InteractionGateTest]）：去注释后锁死关键结构。旧写法一旦回潮即是
 * 真实的「脚本被单条动作打断」「停止后动作丢失」「文件描述符泄漏」，必须挡住。
 *
 * 边界：静态门禁只证明「结构存在、旧写法已移除」，等价于溢出/负值路径的确定性拒绝；
 * 真机 dispatchGesture 的实际执行行为仍属未验证边界，不在此冒充实测。
 */
class V325GestureOverflowGateTest {

    private fun moduleSrc(): File {
        val module = File(System.getProperty("user.dir"))
        val src = File(module, "src/main/java/dev/nymph/auto")
        assertTrue("工作目录异常：$module", src.isDirectory)
        return src
    }

    /** 去掉行注释与块注释后再扫描——注释里复述旧写法不算实际代码。 */
    private fun codeOnly(path: String): String =
        File(moduleSrc(), path).readText()
            .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("""(?m)^\s*//.*$"""), "")

    private val gesture get() = codeOnly("engine/GestureEngine.kt")
    private val onnx get() = codeOnly("engine/OnnxOcrEngine.kt")

    @Test
    fun `必须存在溢出安全加法辅助`() {
        assertTrue(
            "缺少 safeAdd：手势时长计算需在溢出时返回 null 而非绕过校验",
            gesture.contains("private fun safeAdd(a: Long, b: Long): Long?"),
        )
        assertTrue(
            "safeAdd 必须拒绝会超出 Long 上限的相加",
            gesture.contains("a > Long.MAX_VALUE - b"),
        )
    }

    @Test
    fun `多击必须拒绝负gap且用安全步长计算`() {
        val fn = gesture.substringAfter("fun planMultiTap").substringBefore("fun planSwipe")
        assertTrue("planMultiTap 必须显式拒绝负 gapMs", fn.contains("if (gapMs < 0L) return null"))
        assertTrue(
            "planMultiTap 必须用 safeAdd 计算 hold+gap，杜绝极大 gapMs 溢出变负",
            fn.contains("safeAdd(hold, gapMs)"),
        )
        // 旧写法：裸乘法 + 裸加法，溢出后 > MAX_GESTURE_MS 校验被绕过。
        assertTrue(
            "planMultiTap 不得再用裸 times * (hold + gapMs) 校验（溢出绕过）",
            !fn.contains("times * (hold + gapMs)"),
        )
        assertTrue(
            "planMultiTap 循环必须按安全步长推进，不得再 t += hold + gapMs",
            !fn.contains("t += hold + gapMs"),
        )
    }

    @Test
    fun `多指必须先整批校验再构建且拒绝负延迟`() {
        val fn = gesture.substringAfter("fun planMultiFinger").substringBefore("private fun strokeAt")
        assertTrue("planMultiFinger 必须拒绝负 startDelayMs", fn.contains("if (delayStart < 0L) return null"))
        assertTrue(
            "planMultiFinger 必须用 safeAdd 计算 delayStart+duration",
            fn.contains("safeAdd(delayStart, duration)"),
        )
        assertTrue(
            "planMultiFinger 必须校验单指完成时长不超系统上限",
            fn.contains("if (end > MAX_GESTURE_MS) return null"),
        )
        // 校验循环必须先于构建循环（整批校验通过才动手构建）。
        val validateIdx = fn.indexOf("if (delayStart < 0L) return null")
        val buildIdx = fn.indexOf("GestureDescription.Builder()")
        assertTrue("planMultiFinger 校验必须发生在构建之前", validateIdx in 0 until buildIdx)
    }

    @Test
    fun `dispatch协程取消必须登记在途窗口`() {
        val fn = gesture.substringAfter("suspend fun dispatch").substringBefore("fun planTap")
        val cancelBranch = fn.substringAfter("CancellationException").substringBefore("RunLog.w(\"Gesture\", \"等待手势回调异常")
        assertTrue(
            "dispatch 协程取消分支必须登记 inflightUntilMs，否则停止后立刻派发会取消仍在执行的旧手势",
            cancelBranch.contains("inflightUntilMs ="),
        )
    }

    @Test
    fun `OCR资产复制必须关闭输出流并flush`() {
        val fn = onnx.substringAfter("private fun resolve").substringBefore("override suspend fun recognize")
        assertTrue(
            "resolve 复制模型必须用 use 关闭输出流，否则反复初始化泄漏文件描述符",
            fn.contains("out.outputStream().use"),
        )
        assertTrue("输出流关闭前必须 flush，保证模型落盘完整再 createSession", fn.contains("output.flush()"))
        // 旧写法：input.copyTo(out.outputStream())，输出流未关闭。
        assertTrue(
            "不得再用裸 input.copyTo(out.outputStream())（输出流未关闭）",
            !fn.contains("copyTo(out.outputStream())"),
        )
    }
}
