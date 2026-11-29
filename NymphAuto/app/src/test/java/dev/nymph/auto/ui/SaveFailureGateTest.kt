// SPDX-License-Identifier: MIT
package dev.nymph.auto.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v3.2.1 · 启动链静默落盘 P1 修复——静态源码门禁。
 *
 * 背景：startRun 曾以 `runCatching { store.save(script) }` 丢弃落盘结果，
 * 磁盘满 / 目录不可写时脚本实际未落盘，却照常 startByName，最终表现为
 * 启动失败并丢失直接错误归因。本门禁断言 save 失败必须 fail-closed 显式暴露。
 *
 * 静态文本级门禁（与 WorkbenchRefactorGateTest 同风格），不证明运行时行为；
 * 真机写入失败路径由边界声明覆盖。
 */
class SaveFailureGateTest {

    private fun appSrc(): File {
        val module = File(System.getProperty("user.dir"))
        val src = File(module, "src/main/java/dev/nymph/auto")
        assertTrue("工作目录异常：$module", src.isDirectory)
        return src
    }

    /** 去掉行注释与块注释后再扫描——注释里复述旧写法不算实际代码。 */
    private fun codeOnly(text: String): String = text
        .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("""(?m)^\s*//.*$"""), "")

    @Test
    fun `startRun 中 save 失败必须 fail-closed 显式暴露`() {
        val text = codeOnly(File(appSrc(), "ui/compose/AppViewModel.kt").readText())
        // 必须保留 save 结果并判定失败
        assertTrue("save 结果必须被捕获并判定", text.contains("val saved = runCatching { store.save(script) }"))
        assertTrue("必须显式判定 saved.isFailure", text.contains("saved.isFailure"))
        // 失败必须返回 Failed 且有日志，不能继续 startByName
        assertTrue("失败必须返回 RunAttempt.Failed", text.contains("return RunAttempt.Failed(\"脚本保存失败"))
        assertTrue("失败必须写错误日志", text.contains("RunLog.e(\"Main\", \"脚本落盘失败"))
    }

    @Test
    fun `startRun 不得再出现丢弃 save 结果的裸 runCatching`() {
        val text = codeOnly(File(appSrc(), "ui/compose/AppViewModel.kt").readText())
        // 旧写法：单独一行 runCatching { store.save(script) } 后不接任何结果处理
        assertFalse(
            "不得再有丢弃结果的裸 runCatching（必须赋值给 saved 并判定）",
            Regex("""(?m)^\s*runCatching \{ store\.save\(script\) \}\s*$""").containsMatchIn(text)
        )
    }
}
