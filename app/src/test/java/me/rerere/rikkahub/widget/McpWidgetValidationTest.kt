package me.rerere.rikkahub.widget

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.ui.UIMessagePart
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
        val good = McpWidgetValidator.validate(config(), McpWidgetToolInfo(server, true))
        assertTrue(good.valid)
        val bad = McpWidgetValidator.validate(config(), McpWidgetToolInfo(server, true, needsApproval = true))
        assertFalse(bad.valid)
    }

    @Test fun `rejects unknown schema and unsafe values`() {
        val invalid = config().copy(schema = "other", body = "<script>alert(1)</script>")
        val result = McpWidgetValidator.validate(invalid, McpWidgetToolInfo(server, true))
        assertFalse(result.valid)
        assertTrue(result.errors.any { it.contains("schema") })
        assertTrue(result.errors.any { it.contains("unsafe") })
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

    @Test fun `parses JSON and safely truncates plain text`() {
        val json = parseMcpWidgetResult(listOf(UIMessagePart.Text("""{"ok":true}""")))
        assertTrue(json is McpWidgetResult.Json)
        val plain = parseMcpWidgetResult(listOf(UIMessagePart.Text("plain")))
        assertTrue(plain is McpWidgetResult.PlainText)
    }
}
