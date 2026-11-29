// SPDX-License-Identifier: MIT
package dev.nymph.auto.core.model

import kotlinx.serialization.Serializable

/**
 * 特征框匹配引擎（v3.2.2 引入，v3.2.3 迁入 model 供 Condition / SceneRule 共用）。
 *
 * - [NCC]：灰度归一化互相关模板匹配，默认值，与历史脚本逐字一致；
 * - [STRUCT]：ORB 关键点 + BFMatcher(Lowe 比值) + RANSAC 单应，opt-in。
 *
 * 序列化只写枚举名（"NCC"/"STRUCT"），迁移包名不改变已发布脚本的 JSON 契约。
 * 结构引擎不提供落点，只用于「该特征是否仍在场」的辅助判分；决定点击位置的主锚
 * 始终走 NCC（见 ScriptRunner 的锚/子特征区分）。
 */
@Serializable
enum class MatchEngine {
    NCC,
    STRUCT,
}
