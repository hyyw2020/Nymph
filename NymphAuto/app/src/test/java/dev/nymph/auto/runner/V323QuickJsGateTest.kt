// SPDX-License-Identifier: MIT
package dev.nymph.auto.runner

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * v3.2.3 QuickJS 桥行为契约门禁（静态文本，自我声明：不替代真机 JNI 测试）。
 *
 * 锁三条已被静态审计确认的缺陷不再回归：
 *  ① runtime 创建线程 ≠ eval 线程 → eval 入口必须 `JS_UpdateStackTop`；
 *  ② eval 入口不得无条件清零中断标志（会吞掉恰好落在开头的停止请求）；
 *  ③ Promise 微任务的负返回值（异常）必须取出上报，且有执行预算。
 */
class V323QuickJsGateTest {

    private fun appRoot(): File {
        val module = File(System.getProperty("user.dir"))
        assertTrue("工作目录异常：$module", module.isDirectory)
        return module
    }

    private fun read(rel: String): String {
        val f = File(appRoot(), rel)
        assertTrue("缺少文件：${f.absolutePath}", f.isFile)
        return f.readText()
    }

    private fun codeOnly(text: String): String = text
        .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("""(?m)^\s*//.*$"""), "")

    /** 截取某个 JNI 导出函数体：从符号名到下一个 JNIEXPORT。 */
    private fun jniBody(src: String, symbol: String): String {
        val start = src.indexOf(symbol)
        assertTrue("找不到 JNI 符号 $symbol", start >= 0)
        val next = src.indexOf("JNIEXPORT", start + symbol.length)
        return src.substring(start, if (next < 0) src.length else next)
    }

    @Test
    fun `eval入口按当前线程重算栈顶`() {
        val c = codeOnly(read("src/main/cpp/quickjs_jni.c"))
        val eval = jniBody(c, "Java_dev_nymph_auto_runner_QuickJsNative_eval")
        assertTrue(
            "跨线程 eval 必须 JS_UpdateStackTop，否则误报 stack overflow",
            eval.contains("JS_UpdateStackTop(nc->rt)"),
        )
    }

    @Test
    fun `eval不得无条件清零中断标志`() {
        val c = codeOnly(read("src/main/cpp/quickjs_jni.c"))
        val eval = jniBody(c, "Java_dev_nymph_auto_runner_QuickJsNative_eval")
        assertFalse(
            "停止请求会被 eval 入口吞掉",
            eval.contains("__atomic_store_n(&nc->interrupt, 0"),
        )
        assertTrue("必须提供独立 clearInterrupt", c.contains("QuickJsNative_clearInterrupt"))
    }

    @Test
    fun `Promise微任务异常必须上报且有预算`() {
        val c = codeOnly(read("src/main/cpp/quickjs_jni.c"))
        val eval = jniBody(c, "Java_dev_nymph_auto_runner_QuickJsNative_eval")
        assertTrue("必须处理 JS_ExecutePendingJob 负返回值", eval.contains("if (r < 0)"))
        assertTrue("异常必须经 exc_to_text 取出", eval.contains("exc_to_text(pctx"))
        assertTrue("必须有微任务预算常量", c.contains("MAX_PENDING_JOBS"))
        assertTrue("预算超限必须产生错误", eval.contains("MAX_PENDING_JOBS"))
    }

    @Test
    fun `停止请求与清零在Kotlin侧同一互斥区`() {
        val kt = codeOnly(read("src/main/java/dev/nymph/auto/runner/QuickJsAndroidBinding.kt"))
        assertTrue("必须有 stopLock", kt.contains("private val stopLock = Any()"))
        assertTrue("requestStop 必须持锁置位", kt.contains("synchronized(stopLock)"))
        assertTrue("eval 前必须检查已停止", kt.contains("if (stopRequested) throw"))
        assertTrue("eval 前必须清除遗留中断", kt.contains("QuickJsNative.clearInterrupt(p)"))
    }

    @Test
    fun `QuickJsNative声明clearInterrupt且绑定线程模型注释正确`() {
        val native = read("src/main/java/dev/nymph/auto/runner/QuickJsNative.kt")
        assertTrue(native.contains("external fun clearInterrupt(ptr: Long)"))
        val kt = read("src/main/java/dev/nymph/auto/runner/QuickJsAndroidBinding.kt")
        assertFalse(
            "KDoc 不得再声称脚本跑在 Main.immediate",
            kt.contains("RunnerService 用 Main.immediate 调度"),
        )
        assertTrue("必须写明 nymph-script", kt.contains("nymph-script"))
    }
}
