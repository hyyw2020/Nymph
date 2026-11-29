// SPDX-License-Identifier: MIT
package dev.nymph.auto.core.expr

import org.junit.Assert.*
import org.junit.Test

/**
 * v3.2.3 JS 数字往返归一（纯 JVM）。
 *
 * 自我声明：只锁编解码规则，不证明 QuickJS 侧 JSON.stringify 的实现细节。
 */
class JsonNumbersTest {

    @Test
    fun `整数保持Long而不是Double`() {
        assertEquals(5L, JsonNumbers.parse("5"))
        assertEquals(0L, JsonNumbers.parse("0"))
        assertEquals(-3L, JsonNumbers.parse("-3"))
        assertEquals(10_000_000L, JsonNumbers.parse("10000000"))
        assertTrue(JsonNumbers.parse("5") is Long)
    }

    @Test
    fun `小数与科学计数保持Double`() {
        assertEquals(1.5, JsonNumbers.parse("1.5") as Double, 1e-9)
        assertEquals(1.0E21, JsonNumbers.parse("1e+21") as Double, 1e-9)
    }

    @Test
    fun `非数字返回null交由调用方保留原串`() {
        assertNull(JsonNumbers.parse("abc"))
        assertNull(JsonNumbers.parse(""))
        assertNull(JsonNumbers.parse("true"))
    }

    @Test
    fun `展示文本不留点零与科学计数`() {
        assertEquals("5", JsonNumbers.text(5L))
        assertEquals("5", JsonNumbers.text(5.0))
        assertEquals("1.5", JsonNumbers.text(1.5))
        assertEquals("10000000", JsonNumbers.text(1.0E7))
        assertEquals("", JsonNumbers.text(null))
    }
}
