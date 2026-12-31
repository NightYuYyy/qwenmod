package me.rerere.rikkahub.widget

import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.mergeTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpWidgetValidationTest {
    private val server = "123e4567-e89b-12d3-a456-426614174000"
    private fun config() = McpWidgetConfig(
        header = WidgetHeader("NAS"),
        hero = WidgetMetric("CPU", "{{cpu.usage}}", "%"),
        metrics = listOf(WidgetMetric("Disk", "{{disk.percent}}", "%")),
        source = McpWidgetSource(serverId = server, toolName = "server_status"),
    )

    @Test fun `accepts read only schema and rejects approval`() {
        val good = McpWidgetValidator.validate(
            config(),
            McpWidgetToolInfo(server, true, name = "server_status", readOnly = true)
        )
        assertTrue(good.valid)
        val bad = McpWidgetValidator.validate(
            config(),
            McpWidgetToolInfo(server, true, needsApproval = true, name = "server_status", readOnly = true)
        )
        assertFalse(bad.valid)
    }

    @Test fun `rejects unknown schema and unsafe values`() {
        val invalid = config().copy(schema = "other", body = "<script>alert(1)</script>")
        val result = McpWidgetValidator.validate(
            invalid,
            McpWidgetToolInfo(server, true, name = "server_status", readOnly = true)
        )
        assertFalse(result.valid)
        assertTrue(result.errors.any { it.contains("schema") })
        assertTrue(result.errors.any { it.contains("unsafe") })
    }

    @Test fun `requires trusted read only metadata without scanning prose`() {
        assertFalse(
            McpWidgetValidator.validate(config(), McpWidgetToolInfo(server, true, name = "server_status")).valid
        )
        assertTrue(
            McpWidgetValidator.validate(
                config(),
                McpWidgetToolInfo(
                    server,
                    true,
                    name = "server_status",
                    description = "Updates output settings for display",
                    readOnly = true,
                ),
            ).valid
        )
        assertFalse(
            McpWidgetValidator.validate(
                config(),
                McpWidgetToolInfo(server, true, name = "server_status", readOnly = false),
            ).valid,
        )
    }

    @Test fun `resolves dotted paths and array indexes`() {
        val root = Json.parseToJsonElement("""{"cpu":{"usage":42},"items":[{"name":"ok"}]}""")
        assertEquals("42", resolveMcpWidgetJsonPath(root, "cpu.usage").toString())
        assertEquals("ok", resolveMcpWidgetJsonPath(root, "items[0].name")?.toString()?.trim('"'))
    }

    @Test fun `renders JSON and reports missing binding`() {
        val rendered = renderMcpWidget(
            config(),
            McpWidgetResult.Json(Json.parseToJsonElement("""{"cpu":{"usage":42},"disk":{"percent":70}}""").jsonObject),
            now = 100,
        ).getOrThrow()
        assertEquals("42", rendered.heroValue)
        assertEquals("70", rendered.metrics.single().value)
        val missing = renderMcpWidget(config(), McpWidgetResult.Json(Json.parseToJsonElement("{}").jsonObject))
        assertTrue(missing.isFailure)
    }

    @Test fun `honors status and digest presentation variants`() {
        val status = config().copy(template = "status", hero = null, metrics = emptyList(), body = "State: {{state}}")
        val renderedStatus = renderMcpWidget(
            status,
            McpWidgetResult.Json(Json.parseToJsonElement("""{"state":"ok"}""").jsonObject),
            now = 10,
        ).getOrThrow()
        assertEquals("status", renderedStatus.template)
        assertEquals("State: ok", renderedStatus.body)
        assertTrue(renderedStatus.heroValue.isEmpty())

        val digest = config().copy(template = "digest", body = "Summary {{summary}}", theme = "light", size = "2x2")
        val renderedDigest = renderMcpWidget(
            digest,
            McpWidgetResult.Json(
                Json.parseToJsonElement("""{"cpu":{"usage":42},"disk":{"percent":70},"summary":"ready"}""").jsonObject
            ),
            now = 11,
        ).getOrThrow()
        assertEquals("digest", renderedDigest.template)
        assertEquals("light", renderedDigest.theme)
        assertEquals("2x2", renderedDigest.size)
        assertEquals("Summary ready", renderedDigest.body)
    }

    @Test fun `honors explicit presentation and background`() {
        val configured = config().copy(
            presentation = WidgetPresentation(template = "status", theme = "light", size = "2x2"),
            background = "#ffeecc",
            hero = null,
            metrics = emptyList(),
            body = "State: {{state}}",
        )
        val validation = McpWidgetValidator.validate(
            configured,
            McpWidgetToolInfo(server, true, name = "server_status", readOnly = true)
        )
        assertTrue(validation.valid)
        val rendered = renderMcpWidget(
            configured,
            McpWidgetResult.Json(Json.parseToJsonElement("""{"state":"ok"}""").jsonObject),
            now = 12,
        ).getOrThrow()
        assertEquals("status", rendered.template)
        assertEquals("light", rendered.theme)
        assertEquals("2x2", rendered.size)
        assertEquals("#ffeecc", rendered.background)
        assertEquals(rendered, rendered.toSnapshot().toRenderState())
        assertEquals(12L, rendered.updatedAt ?: -1L)
    }

    @Test fun `parses JSON and safely truncates plain text`() {
        val json = parseMcpWidgetResult(listOf(UIMessagePart.Text("""{"ok":true}""")))
        assertTrue(json is McpWidgetResult.Json)
        val plain = parseMcpWidgetResult(listOf(UIMessagePart.Text("plain")))
        assertTrue(plain is McpWidgetResult.PlainText)
    }

    @Test
    fun `only a matching current readOnlyHint grants access even with prior stored metadata`() {
        fun discovered(annotations: JsonObject?): Tool = Json.decodeFromJsonElement(
            buildJsonObject {
                put("name", "read_status")
                put("description", "output settings update")
                put("inputSchema", buildJsonObject { put("type", "object") })
                if (annotations != null) put("annotations", annotations)
            },
        )
        val readOnly = discovered(buildJsonObject { put("readOnlyHint", true) })
        val hinted = mergeTools(emptyList(), listOf(readOnly)).single()
        assertTrue(hinted.readOnly)
        assertEquals(hinted.name, review(tool = hinted).tool.name)
        for (annotation in listOf(null, buildJsonObject { }, buildJsonObject { put("readOnlyHint", false) })) {
            val missing = mergeTools(listOf(hinted), listOf(discovered(annotation))).single()
            assertFalse(missing.readOnly)
            assertTrue(runCatching { review(tool = missing) }.isFailure)
        }
        val trusted = review()
        assertFalse(McpWidgetValidator.validate(trusted.config, trusted.tool.copy(name = "other")).valid)
        assertFalse(McpWidgetValidator.validate(trusted.config, trusted.tool.copy(serverId = "other")).valid)
        assertFalse(McpWidgetValidator.validate(trusted.config, null).valid)
        assertTrue(runCatching { review(tool = hinted.copy(needsApproval = true)) }.isFailure)
        assertTrue(runCatching { review(tool = hinted.copy(enable = false)) }.isFailure)
    }

    @Test
    fun `pasted configs cannot omit the version or assert authorization`() {
        val source = Json.parseToJsonElement(document).jsonObject
        for (bad in listOf(
            JsonObject(source - "schema").toString(),
            document.replace(MCP_WIDGET_SCHEMA, "unknown"),
            JsonObject(source + ("readOnly" to JsonPrimitive(true))).toString(),
            " ".repeat(MAX_WIDGET_DOCUMENT_LENGTH) + document,
            "not JSON",
        )) {
            assertTrue(runCatching { review(bad) }.isFailure)
        }
        val trusted = review()
        for (invalid in listOf(
            trusted.config.copy(refreshMinutes = 14),
            trusted.config.copy(refreshMinutes = 1441),
            trusted.config.copy(background = "url(unsafe)"),
            trusted.config.copy(body = "{{valid}} {{oops"),
        )) {
            assertFalse(McpWidgetValidator.validate(invalid, trusted.tool).valid)
        }
    }

    @Test
    fun `generated digest shows JSON and plain text instead of a static caption`() {
        val config = review().config
        for (text in listOf("""{"value":3}""", "Running")) {
            val result = parseMcpWidgetResult(listOf(UIMessagePart.Text(text)))
            assertEquals(text, renderMcpWidget(config, result, 100).getOrThrow().body)
        }
        val longText = "a".repeat(MCP_WIDGET_MAX_VALUE_LENGTH + 1)
        val truncated = parseMcpWidgetResult(listOf(UIMessagePart.Text(longText))) as McpWidgetResult.PlainText
        assertEquals(MCP_WIDGET_MAX_VALUE_LENGTH, truncated.value.length)
        val oversized = parseMcpWidgetResult(listOf(UIMessagePart.Text("你好")), maxBytes = 5) as McpWidgetResult.Error
        assertEquals(McpWidgetErrorCode.RESPONSE_TOO_LARGE, oversized.code)
    }
}
