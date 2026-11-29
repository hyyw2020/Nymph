// SPDX-License-Identifier: MIT
package dev.nymph.auto.engine

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * v3.2.3 AccessibilityNodeInfo 借用语义门禁（静态文本）。
 *
 * 真机长跑才会暴露 native peer 累积，JVM 无法测；这里锁的是「不允许再出现裸遍历」：
 *  - `getChild(` 只允许出现在唯一的 forEachChild 封装里；
 *  - 根节点必须经 withRoot 持有并在 finally 回收；
 *  - 每个遍历封装内部必须有 recycle。
 *
 * 自我声明：静态结构约束，不等价于真机 RSS 曲线。
 */
class NodeFinderRecycleGateTest {

    private fun source(): String {
        val module = File(System.getProperty("user.dir"))
        val f = File(module, "src/main/java/dev/nymph/auto/engine/NodeFinder.kt")
        assertTrue("缺少 NodeFinder：${f.absolutePath}", f.isFile)
        return f.readText()
            .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("""(?m)^\s*//.*$"""), "")
    }

    @Test
    fun `getChild只允许出现在统一封装内`() {
        val text = source()
        val count = Regex("""getChild\(""").findAll(text).count()
        assertEquals("裸 getChild 会漏回收；只允许 forEachChild 内一处", 1, count)
    }

    @Test
    fun `根节点借出后必须归还`() {
        val text = source()
        assertTrue("必须提供 withRoot", text.contains("private inline fun <T> withRoot"))
        assertTrue("withRoot 必须 finally recycle", text.contains("recycle(root)"))
        assertTrue("必须覆盖 rootInActiveWindow 的单一入口", text.contains("rootInActiveWindow()"))
    }

    @Test
    fun `子节点遍历必须在finally回收`() {
        val text = source()
        assertTrue("必须提供 forEachChild", text.contains("private inline fun forEachChild"))
        // forEachChild 体内：block 调用的 finally 必须 recycle(child)
        val start = text.indexOf("private inline fun forEachChild")
        val body = text.substring(start, text.indexOf("\n    }", start))
        assertTrue("子节点必须 finally 回收", body.contains("finally") && body.contains("recycle(child)"))
    }

    @Test
    fun `对外只返回纯数据NodeHit`() {
        val text = source()
        // 公开函数签名不得暴露 AccessibilityNodeInfo
        val publicFns = Regex("""\n    fun \w+\([^)]*\)[^{]*""").findAll(text).map { it.value }
        assertTrue(
            "公开 API 不得把节点带出（只能 NodeHit/Boolean/Int）",
            publicFns.none { it.contains("AccessibilityNodeInfo") },
        )
    }
}
