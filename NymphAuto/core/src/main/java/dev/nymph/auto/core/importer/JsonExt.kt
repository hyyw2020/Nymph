package dev.nymph.auto.core.importer

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** 导入器共享的宽容 JSON 实例（isLenient + 忽略未知键），避免每次调用重复创建。 */
internal val LenientJson: Json = Json { ignoreUnknownKeys = true; isLenient = true }

/**
 * JSON 原始值的宽容取值扩展。
 *
 * 自动精灵方言里标量常以字符串形式出现（"80"、 "true"、 "1"），
 * 也可能直接是数字/布尔——统一按 contentOrNull 再转换，避免每个调用点重复写样板。
 */

val JsonPrimitive?.intOrNull: Int?
    get() = this?.contentOrNull?.trim()?.toIntOrNull()

val JsonPrimitive?.longOrNull: Long?
    get() = this?.contentOrNull?.trim()?.toLongOrNull()

val JsonPrimitive?.doubleOrNull: Double?
    get() = this?.contentOrNull?.trim()?.toDoubleOrNull()

val JsonPrimitive?.booleanOrNull: Boolean?
    get() = this?.contentOrNull?.trim()?.lowercase()?.let {
        when (it) {
            "true", "1" -> true
            "false", "0" -> false
            else -> null
        }
    }
