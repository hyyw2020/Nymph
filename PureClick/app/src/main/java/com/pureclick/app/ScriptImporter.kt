package com.pureclick.app

import org.json.JSONArray
import org.json.JSONObject

object ScriptImporter {

    class ImportResult(val script: Script, val note: String)

    private class Stats {
        var repaired = false
        var skipped = 0
    }

    fun import(raw: String): ImportResult? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val native = ScriptCodec.decode(trimmed)
        if (native != null && native.actions.isNotEmpty()) return ImportResult(native, "")
        if (trimmed.contains("\"scriptBean\"")) {
            val r = tryImportScriptBean(trimmed)
            if (r != null) return r
        }
        return tryImportLineFormat(trimmed)
    }

    private fun tryImportScriptBean(raw: String): ImportResult? {
        return try {
            val root = JSONObject(raw)
            val sb = root.getJSONObject("scriptBean")
            val name = sb.optString("name").trim().ifEmpty { "导入脚本" }
            val touchDuration = sb.optLong("touchDuration", 10L).coerceAtLeast(1L)
            val defaultDelay = sb.optLong("interval", 1000L).coerceAtLeast(0L)
            val cfg = JSONArray(sb.optString("config", "[]"))
            val actions = mutableListOf<Action>()
            var skipped = 0
            for (i in 0 until cfg.length()) {
                val e = cfg.optJSONObject(i) ?: continue
                when (e.optInt("type", -1)) {
                    0 -> {
                        val a = convertBeanTap(e, touchDuration, defaultDelay)
                        if (a == null) skipped++ else actions.add(a)
                    }
                    10 -> {
                        val list = convertBeanGesture(e)
                        if (list.isEmpty()) skipped++ else actions.addAll(list)
                    }
                    else -> skipped++
                }
            }
            if (actions.isEmpty()) return null
            val note = if (skipped > 0) "（已跳过 $skipped 个不支持的步骤）" else ""
            ImportResult(
                Script(
                    name = name,
                    refWidth = sb.optInt("screenWidth", 0),
                    refHeight = sb.optInt("screenHeight", 0),
                    actions = actions
                ),
                note
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun convertBeanTap(e: JSONObject, touchDuration: Long, defaultDelay: Long): Action? {
        val p = e.optJSONObject("point") ?: return null
        val x = p.optDouble("x", 0.0)
        val y = p.optDouble("y", 0.0)
        if (x <= 0.0 && y <= 0.0) return null
        val count = e.optInt("count", 1).coerceIn(1, 1000)
        val duration = if (e.optLong("duration", 0L) > 0L) e.optLong("duration", 0L) else touchDuration
        val delay = e.optLong("delay", defaultDelay).coerceAtLeast(0L)
        val gap = if (p.optLong("delay", 0L) > 0L) p.optLong("delay", 0L) else 80L
        return Action(
            type = if (count > 1) ActionType.MULTI_TAP else ActionType.TAP,
            xPct = x,
            yPct = y,
            absPx = true,
            durationMs = duration,
            gapMs = gap,
            times = count,
            delayAfterMs = delay,
            randomAfterMs = e.optLong("randomDelay", 0L),
            jitterPx = e.optInt("randomDistance", 0)
        )
    }

    private fun convertBeanGesture(e: JSONObject): List<Action> {
        val evts = e.optJSONArray("gestureActions") ?: return emptyList()
        val first = evts.optJSONObject(0) ?: return emptyList()
        val baseT = first.optLong("eventTime", 0L)
        val count = e.optInt("count", 1).coerceIn(1, 1000)
        val delay = e.optLong("delay", 0L).coerceAtLeast(0L)
        val randomDelay = e.optLong("randomDelay", 0L)
        val jitter = e.optInt("randomDistance", 0)
        val strokes = mutableListOf<MutableList<PathPoint>>()
        for (i in 0 until evts.length()) {
            val ev = evts.optJSONObject(i) ?: continue
            val act = ev.optInt("action", -1)
            val t = (ev.optLong("eventTime", 0L) - baseT).coerceAtLeast(0L)
            val x = ev.optDouble("x", 0.0)
            val y = ev.optDouble("y", 0.0)
            when (act) {
                0 -> strokes.add(mutableListOf(PathPoint(x = x, y = y, tMs = t)))
                1, 2 -> strokes.lastOrNull()?.add(PathPoint(x = x, y = y, tMs = t))
            }
        }
        if (strokes.isEmpty()) return emptyList()
        val declaredDur = e.optLong("duration", 0L)
        val out = mutableListOf<Action>()
        for ((idx, stroke) in strokes.withIndex()) {
            val lastT = stroke.last().tMs
            val dur = maxOf(declaredDur, lastT, 10L)
            out.add(
                Action(
                    type = ActionType.REPLAY,
                    absPx = true,
                    path = stroke,
                    durationMs = dur,
                    times = count,
                    gapMs = 0L,
                    delayAfterMs = if (idx == strokes.size - 1) delay else 0L,
                    randomAfterMs = if (idx == strokes.size - 1) randomDelay else 0L,
                    jitterPx = jitter
                )
            )
        }
        return out
    }

    private fun tryImportLineFormat(raw: String): ImportResult? {
        val lines = raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val stats = Stats()
        var name = ""
        var refW = 0
        var refH = 0
        val actions = mutableListOf<Action>()
        for (line in lines) {
            val obj = parseOrRepair(line, stats)
            if (obj == null) {
                stats.skipped++
                continue
            }
            if (obj.has("type")) {
                convertLineAction(obj, actions, stats, 0)
            } else if (obj.has("description") && name.isEmpty()) {
                name = obj.optString("description").trim()
                refW = obj.optInt("lastSaveScreenWidth", 0)
                refH = obj.optInt("lastSaveScreenHeight", 0)
            } else {
                stats.skipped++
            }
        }
        if (actions.isEmpty()) return null
        val notes = mutableListOf<String>()
        if (stats.repaired) notes.add("文件疑似被截断，仅导入可见部分")
        if (stats.skipped > 0) notes.add("已跳过 " + stats.skipped + " 个无法解析的步骤")
        return ImportResult(
            Script(
                name = name.ifEmpty { "导入脚本" },
                refWidth = refW,
                refHeight = refH,
                actions = actions
            ),
            if (notes.isEmpty()) "" else "（" + notes.joinToString("，") + "）"
        )
    }

    private fun convertLineAction(obj: JSONObject, out: MutableList<Action>, stats: Stats, depth: Int) {
        if (depth > 4) {
            stats.skipped++
            return
        }
        when (obj.optString("type", "")) {
            "运行多个动作" -> {
                val set = obj.optJSONArray("scriptSet")
                if (set == null) {
                    stats.skipped++
                    return
                }
                val repeat = obj.optInt("repeatCount", 1).coerceIn(1, 100)
                val tmp = mutableListOf<Action>()
                for (i in 0 until set.length()) {
                    val child = set.optJSONObject(i) ?: continue
                    convertLineAction(child, tmp, stats, depth + 1)
                }
                for (r in 0 until repeat) out.addAll(tmp)
                val delayAfter = convertDelay(obj.optLong("delay", 0L), obj.optInt("delayUnit", 0))
                if (delayAfter > 0 && out.isNotEmpty()) {
                    val last = out.removeAt(out.size - 1)
                    out.add(last.copy(delayAfterMs = last.delayAfterMs + delayAfter))
                }
            }
            "点击", "长按", "滑动" -> {
                val a = convertLinePointAction(obj)
                if (a == null) stats.skipped++ else out.add(a)
            }
            "控制执行" -> {
                val delay = convertDelay(obj.optLong("delay", 0L), obj.optInt("delayUnit", 0))
                if (delay > 0 && out.isNotEmpty()) {
                    val last = out.removeAt(out.size - 1)
                    out.add(last.copy(delayAfterMs = last.delayAfterMs + delay))
                }
            }
            else -> stats.skipped++
        }
    }

    private fun convertLinePointAction(obj: JSONObject): Action? {
        val pos = obj.optJSONObject("posData") ?: return null
        val type = obj.optString("type", "点击")
        val xPct = parsePercent(pos.opt("x"))
        val yPct = parsePercent(pos.opt("y"))
        if (xPct <= 0.0 && yPct <= 0.0) return null
        val duration = obj.optLong("duration", 50L).coerceAtLeast(1L)
        val delayAfter = convertDelay(obj.optLong("delay", 0L), obj.optInt("delayUnit", 0))
        val repeat = obj.optInt("repeatCount", 1).coerceIn(1, 1000)
        val repeatGap = convertDelay(obj.optLong("repeatDelayValue", 0L), obj.optInt("repeatDelayUnit", 0))

        var x2 = 0.0
        var y2 = 0.0
        if (type == "滑动") {
            val end = obj.optJSONObject("endPosData")
                ?: obj.optJSONObject("posData2")
                ?: obj.optJSONObject("endPos")
            if (end != null) {
                x2 = parsePercent(end.opt("x"))
                y2 = parsePercent(end.opt("y"))
            }
        }

        var condImg = ""
        var condL = 0.0
        var condT = 0.0
        var condR = 100.0
        var condB = 100.0
        var minSim = 80
        var refDpi = 0.0
        var failDelay = 100L
        val cond = obj.optJSONObject("condition")
        if (cond != null && "image" == cond.optString("type", "")) {
            val img = cond.optJSONObject("image")
            if (img != null) {
                val id = img.optJSONObject("imageData")
                if (id != null) {
                    condImg = id.optString("data", "")
                    refDpi = id.optDouble("screenDpi", 0.0)
                }
                minSim = img.optInt("minSimilarPercent", 80)
                val area = parseLimitArea(img.optString("limitArea", ""))
                if (area != null) {
                    condL = area[0]
                    condT = area[1]
                    condR = area[2]
                    condB = area[3]
                }
            }
            val fail = obj.optJSONObject("scriptCallbacks")?.optJSONObject("afterConditionFail")
            if (fail != null && "waitDelay" == fail.optString("controlRunType", "")) {
                failDelay = convertDelay(fail.optLong("delay", 100L), fail.optInt("delayUnit", 0))
            }
        }

        val actionType = when {
            type == "长按" -> ActionType.LONG_PRESS
            type == "滑动" -> ActionType.SWIPE
            repeat > 1 -> ActionType.MULTI_TAP
            else -> ActionType.TAP
        }
        return Action(
            type = actionType,
            xPct = xPct,
            yPct = yPct,
            x2Pct = x2,
            y2Pct = y2,
            durationMs = duration,
            gapMs = repeatGap,
            times = repeat,
            delayAfterMs = delayAfter,
            condImgData = condImg,
            condLeftPct = condL,
            condTopPct = condT,
            condRightPct = condR,
            condBottomPct = condB,
            condMinSimilar = minSim,
            condFailDelayMs = failDelay,
            condRefDpi = refDpi
        )
    }

    private fun parseOrRepair(line: String, stats: Stats): JSONObject? {
        try {
            return JSONObject(line)
        } catch (e: Exception) {
        }
        val repaired = repairTruncated(line) ?: return null
        stats.repaired = true
        return try {
            JSONObject(repaired)
        } catch (e: Exception) {
            null
        }
    }

    private fun repairTruncated(line: String): String? {
        val marker = "\"data\":\""
        val idx = line.lastIndexOf(marker)
        if (idx < 0) return null
        val cut = line.substring(0, idx + marker.length - 1) + "\"\""
        val stack = ArrayDeque<Char>()
        var inString = false
        var i = 0
        while (i < cut.length) {
            val c = cut[i]
            if (inString) {
                if (c == '\\') i++
                else if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '{', '[' -> stack.addLast(c)
                    '}', ']' -> if (stack.isNotEmpty()) stack.removeLast()
                }
            }
            i++
        }
        val sb = StringBuilder(cut)
        while (stack.isNotEmpty()) {
            sb.append(if (stack.removeLast() == '{') '}' else ']')
        }
        return sb.toString()
    }

    private fun parsePercent(v: Any?): Double {
        if (v == null) return 0.0
        val s = v.toString().trim().removeSuffix("%")
        return s.toDoubleOrNull() ?: 0.0
    }

    private fun parseLimitArea(s: String): DoubleArray? {
        val parts = s.split(Regex("[\\s,，]+"))
            .map { it.trim().removeSuffix("%") }
            .filter { it.isNotEmpty() }
        if (parts.size < 4) return null
        val v = DoubleArray(4)
        for (i in 0 until 4) {
            v[i] = parts[i].toDoubleOrNull() ?: return null
        }
        return v
    }

    private fun convertDelay(value: Long, unit: Int): Long = when (unit) {
        1 -> value * 1000L
        2 -> value * 60_000L
        else -> value
    }
}
