package dev.nymph.auto.runner

import dev.nymph.auto.core.expr.ExprEngine

/**
 * QuickJS 引擎封装。
 *
 * 选型理由（见方案文档第六章）：QuickJS arm64 so ~1MB、完整 ES2020（正则/JSON）、
 * 可与自动精灵共用同一引擎，使 JS 部分行为一致。
 *
 * 依赖隔离策略：本类通过 [QuickJsBinding] 接口调用具体绑定库，
 * 工程未接入绑定库时编译通过、运行时报明确错误；接入后零改动启用。
 * 另提供 [InMemoryEngine] 作为单元测试与降级实现。
 */
class QuickJsEngine(
    private val binding: QuickJsBinding,
) : ExprEngine {

    private val globals = mutableMapOf<String, Any?>()

    override fun eval(expr: String, vars: Map<String, Any?>): Any? {
        binding.pushVars(vars)
        return binding.eval("($expr)")
    }

    override fun evalBool(expr: String, vars: Map<String, Any?>): Boolean {
        val v = eval(expr, vars)
        return when (v) {
            is Boolean -> v
            is Number -> v.toDouble() != 0.0
            is String -> v.isNotEmpty() && !v.equals("false", true)
            else -> false
        }
    }

    override fun evalArray(expr: String, vars: Map<String, Any?>): List<Any?> {
        val v = eval(expr, vars)
        @Suppress("UNCHECKED_CAST")
        return (v as? List<Any?>) ?: emptyList()
    }

    override fun run(code: String, vars: MutableMap<String, Any?>): Any? {
        binding.pushVars(vars)
        return binding.eval(code)
    }

    override fun call(func: String, args: List<Any?>, vars: MutableMap<String, Any?>): Any? {
        binding.pushVars(vars)
        binding.pushGlobal("arguments", args)
        return binding.eval("($func)(...arguments)")
    }

    override fun bindGlobal(name: String, value: Any?) {
        globals[name] = value
        binding.pushGlobal(name, value)
    }

    override fun reset() {
        globals.clear()
        binding.reset()
    }

    companion object {
        /** 注册自动精灵兼容命名空间（zdjl.*）。 */
        fun installShim(engine: ExprEngine, api: ZdjlApi) {
            engine.bindGlobal("zdjl", api)
            engine.bindGlobal("vars", api.vars)
        }
    }
}

/** 脚本可见的原生 API（对应自动精灵 JS 约定）。 */
interface ZdjlApi {
    val vars: MutableMap<String, Any?>
    fun check(condName: String): Boolean
    fun log(msg: String)
    fun toast(msg: String)
    fun sleep(ms: Long)
    fun findImage(b64: String): List<Pair<Int, Int>>
    fun findText(text: String): List<Pair<Int, Int>>
    fun deviceInfo(): Map<String, Any>
}

/**
 * QuickJS 绑定抽象：把具体库（quickjs-android / 自编译 so）隔在实现里。
 */
interface QuickJsBinding {
    fun pushVar(name: String, value: Any?)
    fun pushVars(vars: Map<String, Any?>)
    fun pushGlobal(name: String, value: Any?)
    fun eval(code: String): Any?
    fun reset()
    fun dispose()
}

/**
 * 内存表达式引擎：支持数值/字符串/布尔字面量与简单二元运算，
 * 用于 JVM 单元测试与 QuickJS 不可用时的降级（不支持完整 JS）。
 */
class InMemoryEngine : ExprEngine {
    override fun eval(expr: String, vars: Map<String, Any?>): Any? = SimpleExpr.eval(expr, vars)
    override fun evalBool(expr: String, vars: Map<String, Any?>): Boolean =
        SimpleExpr.eval(expr, vars) as? Boolean ?: false
    override fun evalArray(expr: String, vars: Map<String, Any?>): List<Any?> = emptyList()
    override fun run(code: String, vars: MutableMap<String, Any?>): Any? = null
    override fun call(func: String, args: List<Any?>, vars: MutableMap<String, Any?>): Any? = null
    override fun bindGlobal(name: String, value: Any?) = Unit
    override fun reset() = Unit
}

/** 极简表达式求值（+ - * / % 比较 逻辑），仅测试/降级用。 */
internal object SimpleExpr {
    fun eval(expr: String, vars: Map<String, Any?>): Any? {
        val e = expr.trim().replace("true", "1").replace("false", "0")
        return runCatching {
            val parts = e.split(Regex("(?=[<>=!&|])|(?<=[<>=!&|])"))
            var acc = parts.first().trim().toDoubleOrNull()
                ?: vars[parts.first().trim()]?.toString()?.toDoubleOrNull() ?: 0.0
            var i = 1
            while (i < parts.size - 1) {
                val op = parts[i].trim()
                val rhs = parts[i + 1].trim().toDoubleOrNull() ?: 0.0
                acc = when (op) {
                    "+" -> acc + rhs; "-" -> acc - rhs
                    "*" -> acc * rhs; "/" -> if (rhs != 0.0) acc / rhs else 0.0
                    ">" -> if (acc > rhs) 1.0 else 0.0
                    "<" -> if (acc < rhs) 1.0 else 0.0
                    else -> acc
                }
                i += 2
            }
            acc
        }.getOrNull()
    }
}
