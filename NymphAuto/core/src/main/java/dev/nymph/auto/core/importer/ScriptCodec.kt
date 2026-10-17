package dev.nymph.auto.core.importer

import dev.nymph.auto.core.model.Script
import kotlinx.serialization.json.Json

/** 原生 JSON 编解码。宽容配置：忽略未知键 + 不编码默认值以外的差异。 */
object ScriptCodec {
    val json: Json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(script: Script): String = json.encodeToString(Script.serializer(), script)

    fun decode(raw: String): Script? = runCatching {
        json.decodeFromString(Script.serializer(), raw)
    }.getOrNull()
}
