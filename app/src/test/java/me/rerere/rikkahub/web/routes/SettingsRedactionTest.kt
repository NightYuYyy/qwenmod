package me.rerere.rikkahub.web.routes

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsRedactionTest {
    @Test
    fun `redacts nested secrets and headers while keeping non-sensitive fields`() {
        val input = buildJsonObject {
            put("webServerAccessPassword", "web-password")
            put("providers", buildJsonArray {
                add(buildJsonObject {
                    put("name", "OpenAI")
                    put("apiKey", "sk-secret")
                    put("customHeaders", buildJsonArray {
                        add(buildJsonObject {
                            put("name", "Authorization")
                            put("value", "Bearer secret")
                        })
                    })
                    put("credential", buildJsonObject {
                        put("accessToken", "access-secret")
                        put("refreshToken", "refresh-secret")
                        put("email", "user@example.com")
                    })
                    put("quotaQuery", buildJsonObject {
                        put("headers", buildJsonArray {
                            add(buildJsonObject {
                                put("name", "x-api-key")
                                put("value", "secret")
                            })
                        })
                    })
                })
            })
            put("mcpServers", buildJsonArray {
                add(buildJsonObject {
                    put("name", "mcp")
                    put("headers", buildJsonArray {
                        add(JsonArray(listOf(JsonPrimitive("Authorization"), JsonPrimitive("Bearer secret"))))
                    })
                    put("oauth", buildJsonObject {
                        put("clientSecret", "client-secret")
                        put("accessToken", "access-secret")
                        put("refreshToken", JsonNull)
                    })
                })
            })
            put("s3Config", buildJsonObject {
                put("accessKeyId", "AKIA-SECRET-ID")
                put("secretAccessKey", "s3-secret")
                put("endpoint", "https://s3.example.com")
            })
            put("webDavConfig", buildJsonObject {
                put("username", "alice")
                put("password", "dav-password")
                put("url", "https://dav.example.com")
            })
        }

        val redacted = input.redactSensitiveSettings() as JsonObject

        assertEquals("", redacted["webServerAccessPassword"]!!.jsonPrimitive.content)

        val provider = redacted["providers"]!!.jsonArray.single().jsonObject
        assertEquals("OpenAI", provider["name"]!!.jsonPrimitive.content)
        assertEquals("", provider["apiKey"]!!.jsonPrimitive.content)
        assertTrue(provider["customHeaders"]!!.jsonArray.isEmpty())
        val credential = provider["credential"]!!.jsonObject
        assertEquals("", credential["accessToken"]!!.jsonPrimitive.content)
        assertEquals("", credential["refreshToken"]!!.jsonPrimitive.content)
        assertEquals("user@example.com", credential["email"]!!.jsonPrimitive.content)
        assertTrue(provider["quotaQuery"]!!.jsonObject["headers"]!!.jsonArray.isEmpty())

        val mcp = redacted["mcpServers"]!!.jsonArray.single().jsonObject
        assertTrue(mcp["headers"]!!.jsonArray.isEmpty())
        val oauth = mcp["oauth"]!!.jsonObject
        assertEquals("", oauth["clientSecret"]!!.jsonPrimitive.content)
        assertEquals("", oauth["accessToken"]!!.jsonPrimitive.content)
        assertTrue(oauth["refreshToken"] is JsonNull)

        val s3 = redacted["s3Config"]!!.jsonObject
        assertEquals("", s3["accessKeyId"]!!.jsonPrimitive.content)
        assertEquals("", s3["secretAccessKey"]!!.jsonPrimitive.content)
        assertEquals("https://s3.example.com", s3["endpoint"]!!.jsonPrimitive.content)

        val dav = redacted["webDavConfig"]!!.jsonObject
        assertEquals("alice", dav["username"]!!.jsonPrimitive.content)
        assertEquals("", dav["password"]!!.jsonPrimitive.content)

        val serialized = redacted.toString()
        assertFalse(serialized.contains("web-password"))
        assertFalse(serialized.contains("sk-secret"))
        assertFalse(serialized.contains("access-secret"))
        assertFalse(serialized.contains("refresh-secret"))
        assertFalse(serialized.contains("client-secret"))
        assertFalse(serialized.contains("dav-password"))
        assertFalse(serialized.contains("s3-secret"))
        assertFalse(serialized.contains("AKIA"))
    }

    @Test
    fun `redacts web password in a full settings snapshot`() {
        val settings = Settings(webServerAccessPassword = "web-secret-value")
        val redacted = JsonInstant.encodeToJsonElement(settings)
            .redactSensitiveSettings() as JsonObject

        assertEquals("", redacted["webServerAccessPassword"]!!.jsonPrimitive.content)
        assertFalse(redacted.toString().contains("web-secret-value"))
    }
}
