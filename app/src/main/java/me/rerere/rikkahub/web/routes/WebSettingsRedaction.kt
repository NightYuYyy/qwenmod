package me.rerere.rikkahub.web.routes

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Settings 中可能包含密钥/凭据的字段名。
 *
 * SSE `/api/events` 之前直接下发完整 Settings，导致任何已认证 Web 客户端都能拿到
 * 模型 API Key、OAuth Token、MCP/WebDAV/S3 凭据和 Web 访问口令。这里按字段名递归脱敏，
 * 保留非敏感字段供 Web UI 使用。
 */
private val SENSITIVE_SETTINGS_KEYS = setOf(
    "apiKey",
    "password",
    "clientSecret",
    "accessToken",
    "refreshToken",
    "secretKey",
    "secretAccessKey",
    "accessKeyId",
    "sessionToken",
    "webServerAccessPassword",
    "proxyPassword",
    "headers",
    "customHeaders",
)

internal fun JsonElement.redactSensitiveSettings(): JsonElement = when (this) {
    is JsonObject -> JsonObject(
        entries.associate { (key, value) ->
            if (key in SENSITIVE_SETTINGS_KEYS) {
                key to when (value) {
                    is JsonNull -> JsonNull
                    is JsonArray -> JsonArray(emptyList())
                    is JsonObject -> JsonObject(emptyMap())
                    else -> JsonPrimitive("")
                }
            } else {
                key to value.redactSensitiveSettings()
            }
        }
    )
    is JsonArray -> JsonArray(map { it.redactSensitiveSettings() })
    else -> this
}
