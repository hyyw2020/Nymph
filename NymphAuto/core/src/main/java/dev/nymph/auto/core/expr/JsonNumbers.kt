// SPDX-License-Identifier: MIT
package dev.nymph.auto.core.expr

/**
 * JSON 数字文本 → Kotlin 值的归一化（纯 JVM，v3.2.3）。
 *
 * 背景：JS 桥回传的 JSON 里，`5` 与 `5.0` 都是合法数字。旧实现统一走
 * `toDoubleOrNull()`，于是脚本里的整数变量回到 Kotlin 变成 Double，
 * `getString()` 输出 "5.0"；`12345678` 还会被写成 "1.2345678E7"，
 * 拼进文件名 / 文本 / 坐标表达式时全部错位。
 *
 * 规则：**整数优先**。文本能无损解析为 Long 就是 Long；否则才是 Double；
 * 两者都不成立返回 null（调用方保留原始字符串）。
 */
object JsonNumbers {

    /** @return Long / Double；非数字返回 null。 */
    fun parse(content: String): Any? =
        content.toLongOrNull() ?: content.toDoubleOrNull()

    /** 面向展示的稳定文本：整数不带 ".0"，小数保持 JS 风格的最小表示。 */
    fun text(value: Any?): String = when (value) {
        is Double -> if (value.isFinite() && value == value.toLong().toDouble()) {
            value.toLong().toString()
        } else {
            value.toString()
        }
        else -> value?.toString().orEmpty()
    }
}
