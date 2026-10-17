package com.pureclick.app

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

@Serializable
enum class ActionType {
    TAP,
    LONG_PRESS,
    MULTI_TAP,
    SWIPE,
    CURVE,
    PINCH_OUT,
    PINCH_IN,
    REPLAY
}

@Serializable
data class PathPoint(
    val x: Double = 0.0,
    val y: Double = 0.0,
    val tMs: Long = 0
)

@Serializable
data class Action(
    val type: ActionType = ActionType.TAP,
    val xPct: Double = 50.0,
    val yPct: Double = 50.0,
    val x2Pct: Double = 0.0,
    val y2Pct: Double = 0.0,
    val cxPct: Double = 0.0,
    val cyPct: Double = 0.0,
    val durationMs: Long = 40,
    val gapMs: Long = 100,
    val times: Int = 1,
    val delayAfterMs: Long = 500,
    val delayBeforeMs: Long = 0,
    val randomAfterMs: Long = 0,
    val jitterPx: Int = 0,
    val absPx: Boolean = false,
    val path: List<PathPoint> = emptyList(),
    val condImgData: String = "",
    val condLeftPct: Double = 0.0,
    val condTopPct: Double = 0.0,
    val condRightPct: Double = 100.0,
    val condBottomPct: Double = 100.0,
    val condMinSimilar: Int = 80,
    val condFailDelayMs: Long = 100,
    val condRefDpi: Double = 0.0
)

@Serializable
data class Script(
    val name: String = "未命名",
    val schemaVersion: Int = 1,
    val refWidth: Int = 0,
    val refHeight: Int = 0,
    val refRotation: Int = 0,
    val repeatCount: Int = 0,
    val actions: List<Action> = emptyList()
)

object ScriptCodec {
    val json: Json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(script: Script): String = json.encodeToString(Script.serializer(), script)

    fun decode(raw: String): Script? = try {
        json.decodeFromString(Script.serializer(), raw)
    } catch (e: Exception) {
        null
    }
}

object ScriptStore {

    private fun dir(context: Context): File = File(context.filesDir, "scripts").apply { mkdirs() }

    fun safeName(name: String): String {
        val trimmed = name.trim().ifEmpty { "未命名" }
        return trimmed.replace(Regex("[\\\\/:*?\"<>|]"), "_")
    }

    fun save(context: Context, script: Script) {
        val f = File(dir(context), safeName(script.name) + ".json")
        f.writeText(ScriptCodec.encode(script), Charsets.UTF_8)
    }

    fun delete(context: Context, name: String) {
        File(dir(context), safeName(name) + ".json").delete()
    }

    fun list(context: Context): List<Script> {
        val files = dir(context).listFiles { f -> f.isFile && f.extension.equals("json", true) } ?: return emptyList()
        return files
            .sortedBy { it.name.lowercase(Locale.US) }
            .mapNotNull { f -> runCatching { ScriptCodec.decode(f.readText(Charsets.UTF_8)) }.getOrNull() }
    }
}
