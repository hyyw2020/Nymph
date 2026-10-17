package dev.nymph.auto.core.importer

import dev.nymph.auto.core.model.Action
import dev.nymph.auto.core.model.ActionType
import dev.nymph.auto.core.model.Combine
import dev.nymph.auto.core.model.Condition
import dev.nymph.auto.core.model.ConditionKind
import dev.nymph.auto.core.model.CoordUnit
import dev.nymph.auto.core.model.Finger
import dev.nymph.auto.core.model.ImageFilter
import dev.nymph.auto.core.model.FilterKind
import dev.nymph.auto.core.model.ListOrder
import dev.nymph.auto.core.model.Listeners
import dev.nymph.auto.core.model.PathPoint
import dev.nymph.auto.core.model.Region
import dev.nymph.auto.core.model.Script
import dev.nymph.auto.core.model.VarType
import dev.nymph.auto.core.model.VariableDef
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 自动精灵（zdjl）脚本方言导入器。
 *
 * 目标：把自动精灵导出的 JSON 脚本转换为 NymphAuto 模型，尽量保留：
 *  - 动作语义（含运行条件、监听动作、重复次数、随机等待）
 *  - 视觉参数（图片 base64 / 文字 / 颜色 / 区域 / 滤镜）
 *  - 节点参数（id/class/text/depth）
 *  - 坐标单位与参考分辨率（执行期做分辨率映射）
 *
 * 对齐自动精灵导入器的容错行为：未知动作跳过并计数，绝不整体失败。
 */
object ZdjlImporter {

    /**
     * 兼容基线：本复刻版对齐的自动精灵版本（v26.5.0 内部版本号 26000010）。
     * 脚本声明的 minVerCode 高于此值 → 来自更新版本，拒绝导入并提示升级。
     * 注意：这与 [dev.nymph.auto.core.model.Script.SCHEMA_VERSION] 是两套版本体系，
     * 前者是对方 App 的 versionCode，后者是 NymphAuto 原生脚本结构的 schema 版本，
     * 严禁互相比较（否则会把所有 zdjl 脚本误判为"版本过高"）。
     */
    const val COMPAT_VERSION_CODE: Int = 26000010
    const val COMPAT_VERSION_NAME: String = "26.5.0"

    /** 自动精灵动作类型（中文）→ NymphAuto ActionType。 */
    private val ACTION_MAP: Map<String, ActionType> = mapOf(
        "点击" to ActionType.TAP,
        "长按" to ActionType.LONG_PRESS,
        "滑动" to ActionType.SWIPE,
        "单指手势" to ActionType.REPLAY,
        "多指手势" to ActionType.MULTI_FINGER,
        "连续手势" to ActionType.REPLAY,
        "点击图片" to ActionType.CLICK_IMAGE,
        "点击文字" to ActionType.CLICK_TEXT,
        "点击颜色" to ActionType.CLICK_COLOR,
        "点击节点" to ActionType.CLICK_NODE,
        "按键" to ActionType.KEY,
        "输入内容" to ActionType.INPUT,
        "打开应用" to ActionType.OPEN_APP,
        "关闭应用" to ActionType.CLOSE_APP,
        "打开链接" to ActionType.OPEN_APP,
        "运行多个动作" to ActionType.RUN_ACTIONS,
        "运行脚本" to ActionType.RUN_SCRIPT,
        "运行JS代码" to ActionType.RUN_JS,
        "运行 JS 代码" to ActionType.RUN_JS,
        "JS函数" to ActionType.RUN_JS,
        "等待" to ActionType.WAIT,
        "跳转到" to ActionType.GOTO,
        "停止" to ActionType.STOP,
        "暂停" to ActionType.STOP,
        "继续" to ActionType.WAIT,
        "设置变量" to ActionType.SET_VAR,
        "屏幕识别" to ActionType.CAPTURE_TO_VAR,
        "获取变量" to ActionType.SET_VAR,
        "系统提示" to ActionType.TOAST,
        "提示" to ActionType.TOAST,
        "控制执行" to ActionType.WAIT,
    )

    private class Stats(var skipped: Int = 0, var repaired: Boolean = false)

    /**
     * @return 导入结果；版本过高或内容为空返回 null（调用方据此报错）。
     */
    fun import(raw: String, curVerCode: Int): Importer.Result? {
        val root = runCatching { LenientJson.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
        // zdjl 脚本可能带外层壳：{"script": {...}} 或直接是动作列表壳
        val s = root["script"]?.jsonObject ?: root["scriptBean"]?.jsonObject ?: root
        val minVer = s["minVerCode"]?.jsonPrimitive?.intOrNull ?: 0
        if (minVer > curVerCode) return null // 版本协商：由调用方转换为 Fail.VersionTooOld

        val stats = Stats()
        val actions = mutableListOf<Action>()
        val rawActions = s["actions"]?.jsonArray ?: s["actionList"]?.jsonArray ?: s["config"]?.jsonArray
        rawActions?.forEach { el ->
            el.jsonObject.takeIf { it.isNotEmpty() }?.let { obj ->
                convertAction(obj, actions, stats, 0)
            }
        }
        if (actions.isEmpty()) return null

        val name = s["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifEmpty { "导入脚本" }
        val desc = s["description"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        return Importer.Result(
            script = Script(
                name = name,
                schemaVersion = 1,
                minVerCode = minVer,
                description = desc,
                refWidth = s["screenWidth"]?.jsonPrimitive?.intOrNull ?: s["lastSaveScreenWidth"]?.jsonPrimitive?.intOrNull ?: 0,
                refHeight = s["screenHeight"]?.jsonPrimitive?.intOrNull ?: s["lastSaveScreenHeight"]?.jsonPrimitive?.intOrNull ?: 0,
                repeatCount = (s["repeatCount"]?.jsonPrimitive?.intOrNull ?: 1).coerceAtLeast(1),
                variables = convertVariables(s["variables"] as? JsonArray),
                actions = actions,
            ),
            note = buildNote(stats),
        )
    }

    // ---------------------------------------------------------------- 动作转换

    private fun convertAction(obj: JsonObject, out: MutableList<Action>, stats: Stats, depth: Int) {
        if (depth > 8) { stats.skipped++; return }   // 防递归过深（对标对方的运行路径深度上限）
        val typeName = obj["type"]?.jsonPrimitive?.contentOrNull ?: run { stats.skipped++; return }
        val type = ACTION_MAP[typeName] ?: run { stats.skipped++; return }
        val base = readCommon(obj)
        val action = when (type) {
            ActionType.TAP, ActionType.LONG_PRESS, ActionType.SWIPE -> convertPoint(obj, type, base)
            ActionType.REPLAY -> convertReplay(obj, base)
            ActionType.MULTI_FINGER -> convertMultiFinger(obj, base)
            ActionType.CLICK_IMAGE, ActionType.CLICK_TEXT, ActionType.CLICK_COLOR -> convertVisual(obj, type, base)
            ActionType.CLICK_NODE -> convertNode(obj, base)
            ActionType.KEY -> base.copy(type = type, keyName = obj["key"]?.jsonPrimitive?.contentOrNull ?: obj["keyName"]?.jsonPrimitive?.contentOrNull ?: "")
            ActionType.INPUT -> base.copy(
                type = type,
                text = obj["text"]?.jsonPrimitive?.contentOrNull ?: obj["content"]?.jsonPrimitive?.contentOrNull ?: "",
                nodeId = obj["inputIndex"]?.jsonPrimitive?.contentOrNull ?: "",
            )
            ActionType.OPEN_APP, ActionType.CLOSE_APP -> base.copy(
                type = type,
                packageName = obj["packageName"]?.jsonPrimitive?.contentOrNull ?: obj["packName"]?.jsonPrimitive?.contentOrNull ?: "",
                restart = obj["restart"]?.jsonPrimitive?.booleanOrNull ?: false,
            )
            ActionType.RUN_ACTIONS -> {
                val children = mutableListOf<Action>()
                obj["scriptSet"]?.jsonArray?.forEach { c ->
                    convertAction(c.jsonObject, children, stats, depth + 1)
                }
                val repeat = (obj["repeatCount"]?.jsonPrimitive?.intOrNull ?: 1).coerceIn(1, 1000)
                repeat(repeat.coerceAtMost(1000)) { out.addAll(children) }
                base.copy(
                    type = type,
                    times = repeat,
                    order = when (obj["runMode"]?.jsonPrimitive?.contentOrNull) {
                        "同时运行" -> ListOrder.PARALLEL
                        "乱序运行", "随机运行" -> ListOrder.RANDOM
                        else -> ListOrder.SEQUENTIAL
                    },
                    limitCount = obj["limitCount"]?.jsonPrimitive?.intOrNull ?: 0,
                    listeners = readListeners(obj),
                ).also { return }
            }
            ActionType.RUN_SCRIPT -> base.copy(
                type = type,
                scriptFile = obj["scriptFile"]?.jsonPrimitive?.contentOrNull
                    ?: obj["fileName"]?.jsonPrimitive?.contentOrNull ?: "",
                returnToCaller = obj["returnToCaller"]?.jsonPrimitive?.booleanOrNull ?: true,
                runArgs = obj["runArgs"]?.jsonPrimitive?.contentOrNull ?: "",
            )
            ActionType.RUN_JS -> base.copy(
                type = type,
                jsCode = obj["jsCode"]?.jsonPrimitive?.contentOrNull ?: obj["code"]?.jsonPrimitive?.contentOrNull ?: "",
                jsFunc = obj["jsFunc"]?.jsonPrimitive?.contentOrNull ?: "",
            )
            ActionType.WAIT -> base.copy(type = type, waitMs = obj["delay"]?.jsonPrimitive?.longOrNull
                ?.let { convertDelay(it, obj["delayUnit"]?.jsonPrimitive?.intOrNull ?: 0) } ?: base.waitMs)
            ActionType.GOTO -> base.copy(type = type, label = obj["label"]?.jsonPrimitive?.contentOrNull
                ?: obj["jumpToPosition"]?.jsonPrimitive?.contentOrNull ?: "")
            ActionType.SET_VAR, ActionType.CAPTURE_TO_VAR -> convertVar(obj, type, base)
            ActionType.TOAST -> base.copy(
                type = type,
                text = obj["text"]?.jsonPrimitive?.contentOrNull ?: obj["content"]?.jsonPrimitive?.contentOrNull ?: "",
            )
            else -> base.copy(type = type)
        }
        out.add(action.copy(condition = readCondition(obj["condition"], stats), listeners = readListeners(obj)))
    }

    /** 读取公共字段：等待/重复/随机/抖动/描述/禁用。 */
    private fun readCommon(obj: JsonObject): Action = Action(
        desc = obj["desc"]?.jsonPrimitive?.contentOrNull ?: obj["description"]?.jsonPrimitive?.contentOrNull ?: "",
        disabled = obj["disabled"]?.jsonPrimitive?.booleanOrNull ?: obj["enabled"]?.jsonPrimitive?.booleanOrNull?.not() ?: false,
        waitMs = obj["delay"]?.jsonPrimitive?.longOrNull?.let { convertDelay(it, obj["delayUnit"]?.jsonPrimitive?.intOrNull ?: 0) } ?: 500L,
        randomWaitMs = obj["randomDelay"]?.jsonPrimitive?.longOrNull ?: 0L,
        times = obj["repeatCount"]?.jsonPrimitive?.intOrNull ?: 1,
        gapMs = obj["repeatDelayValue"]?.jsonPrimitive?.longOrNull?.let { convertDelay(it, obj["repeatDelayUnit"]?.jsonPrimitive?.intOrNull ?: 0) } ?: 80L,
        jitterPx = obj["randomDistance"]?.jsonPrimitive?.intOrNull ?: 0,
        durationMs = obj["duration"]?.jsonPrimitive?.longOrNull ?: 50L,
        holdMs = obj["touchDuration"]?.jsonPrimitive?.longOrNull ?: obj["pressDuration"]?.jsonPrimitive?.longOrNull ?: 100L,
    )

    private fun convertPoint(obj: JsonObject, type: ActionType, base: Action): Action {
        val pos = obj["posData"]?.jsonObject
        val (ux, uy, unit) = readPoint(pos)
        val end = obj["endPosData"]?.jsonObject ?: obj["posData2"]?.jsonObject
        val (ux2, uy2, _) = readPoint(end)
        return base.copy(
            type = type,
            x = ux, y = uy, x2 = ux2, y2 = uy2, unit = unit,
            times = (obj["repeatCount"]?.jsonPrimitive?.intOrNull ?: 1).coerceAtLeast(1),
        )
    }

    /** posData 支持 "90.8%" / "120dp" / "360" 三种写法。 */
    private fun readPoint(pos: JsonObject?): Triple<Double, Double, CoordUnit> {
        if (pos == null) return Triple(0.0, 0.0, CoordUnit.PCT)
        val x = readCoordValue(pos["x"]?.jsonPrimitive?.contentOrNull)
        val y = readCoordValue(pos["y"]?.jsonPrimitive?.contentOrNull)
        val unit = when (pos["type"]?.jsonPrimitive?.contentOrNull) {
            "dp", "逻辑像素" -> CoordUnit.DP
            "px", "像素" -> CoordUnit.PX
            else -> CoordUnit.PCT
        }
        return Triple(x.first, y.first, unit.takeIf { x.second || y.second } ?: CoordUnit.PCT)
    }

    private fun readCoordValue(raw: String?): Pair<Double, Boolean> {
        val s = raw?.trim().orEmpty()
        return when {
            s.endsWith("%") -> (s.removeSuffix("%").toDoubleOrNull() ?: 0.0) to true
            s.endsWith("dp", ignoreCase = true) -> (s.drop(2).toDoubleOrNull() ?: 0.0) to true
            else -> (s.toDoubleOrNull() ?: 0.0) to false
        }
    }

    private fun convertReplay(obj: JsonObject, base: Action): Action {
        val events = obj["gestureActions"]?.jsonArray ?: obj["path"]?.jsonArray
        val pts = mutableListOf<PathPoint>()
        events?.forEach { el ->
            val e = el.jsonObject
            val t = (e["eventTime"]?.jsonPrimitive?.longOrNull ?: e["tMs"]?.jsonPrimitive?.longOrNull ?: 0L)
            pts += PathPoint(
                x = readCoordValue(e["x"]?.jsonPrimitive?.contentOrNull).first,
                y = readCoordValue(e["y"]?.jsonPrimitive?.contentOrNull).first,
                tMs = t,
            )
        }
        return base.copy(type = ActionType.REPLAY, path = pts, durationMs = obj["duration"]?.jsonPrimitive?.longOrNull ?: base.durationMs)
    }

    private fun convertMultiFinger(obj: JsonObject, base: Action): Action {
        val fingers = obj["gestures"]?.jsonArray?.map { g ->
            val pts = g.jsonObject["points"]?.jsonArray?.map { p ->
                PathPoint(
                    x = readCoordValue(p.jsonObject["x"]?.jsonPrimitive?.contentOrNull).first,
                    y = readCoordValue(p.jsonObject["y"]?.jsonPrimitive?.contentOrNull).first,
                    tMs = p.jsonObject["tMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                )
            }.orEmpty()
            Finger(points = pts, startDelayMs = g.jsonObject["startDelay"]?.jsonPrimitive?.longOrNull ?: 0L)
        }.orEmpty()
        return base.copy(type = ActionType.MULTI_FINGER, fingers = fingers.take(10))
    }

    private fun convertVisual(obj: JsonObject, type: ActionType, base: Action): Action {
        val image = obj["imageData"]?.jsonObject ?: obj["image"]?.jsonObject
        val filters = readFilters(obj["filters"] as? JsonArray)
        return base.copy(
            type = type,
            imageData = image?.get("data")?.jsonPrimitive?.contentOrNull ?: "",
            text = obj["text"]?.jsonPrimitive?.contentOrNull ?: "",
            color = parseColor(obj["color"]?.jsonPrimitive?.contentOrNull),
            colorSimilarity = obj["minSimilarPercent"]?.jsonPrimitive?.intOrNull
                ?: obj["colorSimilarity"]?.jsonPrimitive?.intOrNull ?: 90,
            imageSimilarity = obj["minSimilarPercent"]?.jsonPrimitive?.intOrNull
                ?: obj["imageSimilarity"]?.jsonPrimitive?.intOrNull ?: 80,
            region = readRegion(obj["limitArea"]?.jsonPrimitive?.contentOrNull),
            filters = filters,
            maxResults = obj["maxResults"]?.jsonPrimitive?.intOrNull ?: 1,
            offsetX = obj["offsetX"]?.jsonPrimitive?.intOrNull ?: 0,
            offsetY = obj["offsetY"]?.jsonPrimitive?.intOrNull ?: 0,
        )
    }

    private fun convertNode(obj: JsonObject, base: Action): Action = base.copy(
        type = ActionType.CLICK_NODE,
        nodeId = obj["nodeId"]?.jsonPrimitive?.contentOrNull ?: obj["id"]?.jsonPrimitive?.contentOrNull ?: "",
        nodeClass = obj["nodeClass"]?.jsonPrimitive?.contentOrNull ?: obj["className"]?.jsonPrimitive?.contentOrNull ?: "",
        nodeText = obj["nodeText"]?.jsonPrimitive?.contentOrNull ?: obj["text"]?.jsonPrimitive?.contentOrNull ?: "",
        nodeDepthMin = obj["depthMin"]?.jsonPrimitive?.intOrNull ?: 0,
        nodeDepthMax = obj["depthMax"]?.jsonPrimitive?.intOrNull ?: 0,
        nodeDirectClick = obj["directClick"]?.jsonPrimitive?.booleanOrNull ?: false,
    )

    private fun convertVar(obj: JsonObject, type: ActionType, base: Action): Action = base.copy(
        type = type,
        varName = obj["varName"]?.jsonPrimitive?.contentOrNull ?: obj["name"]?.jsonPrimitive?.contentOrNull ?: "",
        varValue = obj["value"]?.jsonPrimitive?.contentOrNull ?: obj["expression"]?.jsonPrimitive?.contentOrNull ?: "",
        varType = when (obj["varType"]?.jsonPrimitive?.contentOrNull) {
            "数值" -> VarType.NUMBER; "字符" -> VarType.STRING; "布尔" -> VarType.BOOL
            "颜色" -> VarType.COLOR; "图片" -> VarType.IMAGE; "屏幕区域" -> VarType.REGION
            "节点" -> VarType.NODE; "文字" -> VarType.TEXT; "坐标" -> VarType.COORD
            "文件" -> VarType.FILE; "键值对象" -> VarType.DICT
            "数组(数值)" -> VarType.ARRAY_NUM; "数组(字符)" -> VarType.ARRAY_STR
            "数组(脚本动作)" -> VarType.ARRAY_ACTION
            else -> VarType.STRING
        },
    )

    // ---------------------------------------------------------------- 条件 / 监听 / 滤镜 / 变量

    /** 单动作转换（监听动作用）：转换失败返回 null 并计数。 */
    private fun convertOne(obj: JsonObject, stats: Stats): Action? {
        val out = mutableListOf<Action>()
        convertAction(obj, out, stats, 0)
        return out.firstOrNull()
    }

    private fun readCondition(raw: Any?, stats: Stats): Condition? {
        val obj = raw as? JsonObject ?: return null
        val t = obj["type"]?.jsonPrimitive?.contentOrNull ?: return null
        val image = obj["image"]?.jsonObject
        val imageData = image?.get("imageData")?.jsonObject
        return when (t) {
            "image", "图片" -> Condition(
                kind = ConditionKind.APPEAR_IMAGE,
                invert = obj["invert"]?.jsonPrimitive?.booleanOrNull ?: false,
                imageData = imageData?.get("data")?.jsonPrimitive?.contentOrNull ?: "",
                imageSimilarity = image?.get("minSimilarPercent")?.jsonPrimitive?.intOrNull ?: 80,
                region = readRegion(image?.get("limitArea")?.jsonPrimitive?.contentOrNull),
                filters = readFilters(obj["filters"] as? JsonArray),
                jsExpr = obj["jsExpr"]?.jsonPrimitive?.contentOrNull ?: "",
            )
            "text", "文字" -> Condition(
                kind = ConditionKind.APPEAR_TEXT,
                invert = obj["invert"]?.jsonPrimitive?.booleanOrNull ?: false,
                text = obj["text"]?.jsonPrimitive?.contentOrNull ?: "",
                textRegex = obj["textRegex"]?.jsonPrimitive?.booleanOrNull ?: false,
                region = readRegion(obj["limitArea"]?.jsonPrimitive?.contentOrNull),
            )
            "node", "节点" -> Condition(
                kind = ConditionKind.APPEAR_NODE,
                invert = obj["invert"]?.jsonPrimitive?.booleanOrNull ?: false,
                nodeId = obj["nodeId"]?.jsonPrimitive?.contentOrNull ?: "",
                nodeClass = obj["nodeClass"]?.jsonPrimitive?.contentOrNull ?: "",
                nodeText = obj["nodeText"]?.jsonPrimitive?.contentOrNull ?: "",
            )
            "color", "颜色" -> Condition(
                kind = ConditionKind.APPEAR_COLOR,
                invert = obj["invert"]?.jsonPrimitive?.booleanOrNull ?: false,
                color = parseColor(obj["color"]?.jsonPrimitive?.contentOrNull),
                colorSimilarity = obj["colorSimilarity"]?.jsonPrimitive?.intOrNull ?: 90,
                coordX = obj["coordX"]?.jsonPrimitive?.doubleOrNull ?: -1.0,
                coordY = obj["coordY"]?.jsonPrimitive?.doubleOrNull ?: -1.0,
            )
            "js", "JS表达式" -> Condition(
                kind = ConditionKind.JS_EXPR,
                invert = obj["invert"]?.jsonPrimitive?.booleanOrNull ?: false,
                jsExpr = obj["jsExpr"]?.jsonPrimitive?.contentOrNull ?: obj["expression"]?.jsonPrimitive?.contentOrNull ?: "",
            )
            "random", "随机" -> Condition(
                kind = ConditionKind.RANDOM,
                randomPercent = obj["randomPercent"]?.jsonPrimitive?.intOrNull ?: 50,
            )
            "multi", "多个条件" -> Condition(
                kind = ConditionKind.COMBINE,
                invert = obj["invert"]?.jsonPrimitive?.booleanOrNull ?: false,
                combine = when (obj["satisfyMode"]?.jsonPrimitive?.contentOrNull) {
                    "满足一个", "一个满足" -> Combine.ANY
                    "满足指定个数" -> Combine.N
                    else -> Combine.ALL
                },
                runCountLimit = obj["satisfyCount"]?.jsonPrimitive?.intOrNull ?: 1,
                children = (obj["conditions"] as? JsonArray)?.mapNotNull { readCondition(it, stats) }.orEmpty(),
            )
            else -> { stats.skipped++; null }
        }
    }

    private fun readListeners(obj: JsonObject): Listeners {
        fun list(key: String) = (obj[key] as? JsonArray)?.mapNotNull { el ->
            convertOne(el.jsonObject, Stats())
        }.orEmpty()
        return Listeners(
            beforeAction = list("listenerBefore"),
            afterAction = list("listenerAfter"),
            onActionFail = list("listenerFail"),
            onActionOk = list("listenerOk"),
            beforeList = list("listenerListBefore"),
            afterList = list("listenerListAfter"),
            beforeScript = list("listenerScriptBefore"),
            afterScript = list("listenerScriptAfter"),
        )
    }

    private fun readFilters(raw: JsonArray?): List<ImageFilter> = raw?.mapNotNull { el ->
        val o = el.jsonObject
        val kind = when (o["type"]?.jsonPrimitive?.contentOrNull) {
            "RGB滤镜" -> FilterKind.RGB; "亮度滤镜" -> FilterKind.BRIGHTNESS
            "对比度滤镜" -> FilterKind.CONTRAST; "灰度滤镜" -> FilterKind.GRAY
            "黑白滤镜" -> FilterKind.BLACK_WHITE; "反相滤镜" -> FilterKind.INVERT
            "颜色替换" -> FilterKind.COLOR_REPLACE; "轮廓滤镜" -> FilterKind.CONTOUR
            else -> return@mapNotNull null
        }
        ImageFilter(
            kind = kind,
            r = o["r"]?.jsonPrimitive?.intOrNull ?: 0,
            g = o["g"]?.jsonPrimitive?.intOrNull ?: 0,
            b = o["b"]?.jsonPrimitive?.intOrNull ?: 0,
            brightness = o["brightness"]?.jsonPrimitive?.intOrNull ?: 0,
            contrast = o["contrast"]?.jsonPrimitive?.intOrNull ?: 0,
            threshold = o["threshold"]?.jsonPrimitive?.intOrNull ?: 127,
            fromColor = parseColor(o["fromColor"]?.jsonPrimitive?.contentOrNull),
            toColor = parseColor(o["toColor"]?.jsonPrimitive?.contentOrNull),
        )
    }.orEmpty()

    private fun readRegion(raw: String?): Region {
        val parts = raw?.split(Regex("[\\s,，]+"))?.map { it.trim().removeSuffix("%") }?.filter { it.isNotEmpty() }
        if (parts == null || parts.size < 4) return Region()
        val v = parts.take(4).map { it.toDoubleOrNull() ?: return Region() }
        return Region(v[0], v[1], v[2], v[3])
    }

    private fun convertVariables(raw: JsonArray?): List<VariableDef> = raw?.mapNotNull { el ->
        val o = el.jsonObject
        val name = o["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (name.isEmpty()) null else VariableDef(
            name = name,
            display = o["display"]?.jsonPrimitive?.contentOrNull ?: "",
            value = o["value"]?.jsonPrimitive?.contentOrNull ?: "",
            expression = o["expression"]?.jsonPrimitive?.contentOrNull ?: "",
            requireInput = o["requireInput"]?.jsonPrimitive?.booleanOrNull ?: false,
            description = o["description"]?.jsonPrimitive?.contentOrNull ?: "",
        )
    }.orEmpty()

    private fun parseColor(raw: String?): Long {
        val s = raw?.trim()?.removePrefix("#")?.removePrefix("0x")?.lowercase().orEmpty()
        if (s.isEmpty()) return 0L
        return s.toLongOrNull(16) ?: 0L
    }

    private fun convertDelay(value: Long, unit: Int): Long = when (unit) {
        1 -> value * 1000L
        2 -> value * 60_000L
        else -> value
    }

    private fun buildNote(stats: Stats): String {
        val notes = mutableListOf<String>()
        if (stats.repaired) notes += "文件疑似被截断，仅导入可见部分"
        if (stats.skipped > 0) notes += "已跳过 ${stats.skipped} 个不支持的步骤"
        return notes.joinToString("；", prefix = "（", postfix = "）").takeIf { notes.isNotEmpty() } ?: ""
    }
}

// kotlinx Json 的便捷扩展（避免到处 try/catch）
private fun JsonPrimitive.intOrNull(): Int? = contentOrNull?.toIntOrNull()
private fun JsonPrimitive.longOrNull(): Long? = contentOrNull?.toLongOrNull()
private fun JsonPrimitive.doubleOrNull(): Double? = contentOrNull?.toDoubleOrNull()
private fun JsonPrimitive.booleanOrNull(): Boolean? = content.toBooleanStrictOrNull()
