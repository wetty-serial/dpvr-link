package dev.dpvr.g5.core

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 操作割当（入力 id → GlassAction）の保存形式。SettingsRepository と単体テストで共有する。 */
internal val actionMapJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

internal fun encodeActionMap(map: Map<String, GlassAction>): String = actionMapJson.encodeToString(map)

internal fun decodeActionMap(raw: String?): Map<String, GlassAction> {
    if (raw.isNullOrEmpty()) return emptyMap()
    return runCatching { actionMapJson.decodeFromString<Map<String, GlassAction>>(raw) }.getOrNull() ?: emptyMap()
}
