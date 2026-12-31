package me.rerere.rikkahub.widget

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.UUID

/** A deliberately small, declaration-only validator for widget configurations. */
object McpWidgetValidator {
    private val templates = setOf("metric", "status", "digest")
    private val sizes = setOf("2x2", "4x2", "4x4")
    private val path = Regex("^[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*|\\[\\d+])*$")
    private val toolName = Regex("^[A-Za-z0-9_.:-]{1,128}$")
    private val placeholder = Regex("\\{\\{([^{}]+)}}")
    private val unsafeText =
        Regex("(?i)(<\\s*script|javascript:|data:text/html|<\\s*(iframe|object|embed)|eval\\s*\\(|function\\s*\\()")
    private val unsafeToolName =
        Regex("(?i)(write|create|update|delete|remove|set|execute|run|publish|send|post|put|patch)")

    fun validate(config: McpWidgetConfig, tool: McpWidgetToolInfo? = null): McpWidgetValidation {
        val errors = mutableListOf<String>()
        if (config.schema != MCP_WIDGET_SCHEMA) errors += "unknown schema"
        if (config.template !in templates) errors += "unknown template"
        if (config.theme !in setOf("night", "light", "system")) errors += "unsupported theme"
        if (config.size !in sizes) errors += "unsupported size"
        if (config.refreshMinutes !in MCP_WIDGET_MIN_REFRESH_MINUTES..MCP_WIDGET_MAX_REFRESH_MINUTES) {
            errors +=
                "refreshMinutes must be between $MCP_WIDGET_MIN_REFRESH_MINUTES and $MCP_WIDGET_MAX_REFRESH_MINUTES"
        }
        if (config.header.title.isBlank() || config.header.title.length > MCP_WIDGET_MAX_VALUE_LENGTH) {
            errors += "header.title is missing or too long"
        }
        validateText(config.header.title, "header.title", errors)
        if (config.metrics.size > 4) errors += "at most four metrics are allowed"
        if (config.template == "metric" && config.hero == null) errors += "metric template requires hero"
        if (config.template == "status" && config.body.isNullOrBlank()) errors += "status template requires body"
        if (config.template == "digest" && config.body.isNullOrBlank()) errors += "digest template requires body"
        config.hero?.let { validateMetric(it, "hero", errors) }
        config.metrics.forEachIndexed { index, metric -> validateMetric(metric, "metrics[$index]", errors) }
        config.body?.let { validateBindingText(it, "body", errors) }
        config.footer?.source?.let { validateBindingText(it, "footer.source", errors) }

        val source = config.source
        if (source.type != "mcp") errors += "source.type must be mcp"
        if (runCatching { UUID.fromString(source.serverId) }.isFailure) errors += "invalid MCP serverId"
        if (!toolName.matches(source.toolName)) errors += "invalid MCP toolName"
        if (source.arguments.toString().length > 16_384) errors += "arguments are too large"
        validateJson(source.arguments, "source.arguments", errors)
        if (tool == null) {
            errors += "trusted MCP tool metadata is required"
        } else {
            if (tool.serverId != source.serverId) errors += "MCP tool belongs to a different server"
            if (!tool.enabled || !tool.serverEnabled) errors += "MCP server is disabled"
            if (!tool.toolEnabled) errors += "MCP tool is disabled"
            if (tool.needsApproval) errors += "MCP tool requires approval"
            // readOnly comes from MCP ToolAnnotations.readOnlyHint. Names and descriptions
            // provide defense in depth and can never grant access by themselves.
            if (!tool.readOnly ||
                unsafeToolName.containsMatchIn(tool.name.ifBlank { source.toolName }) ||
                unsafeToolName.containsMatchIn(tool.description.orEmpty())) {
                errors += "MCP tool is not read-only"
            }
        }
        return if (errors.isEmpty()) McpWidgetValidation.ok else McpWidgetValidation(false, errors.distinct())
    }

    private fun validateMetric(metric: WidgetMetric, prefix: String, errors: MutableList<String>) {
        if (metric.label.isBlank() ||
            metric.label.length > MCP_WIDGET_MAX_VALUE_LENGTH) {
            errors += "$prefix.label is missing or too long"
        }
        if (metric.value.isBlank() ||
            metric.value.length > MCP_WIDGET_MAX_VALUE_LENGTH) {
            errors += "$prefix.value is missing or too long"
        }
        validateText(metric.label, "$prefix.label", errors)
        metric.unit?.let { validateText(it, "$prefix.unit", errors) }
        validateBindingText(metric.value, "$prefix.value", errors)
    }

    private fun validateBindingText(value: String, prefix: String, errors: MutableList<String>) {
        if (value.length > MCP_WIDGET_MAX_VALUE_LENGTH) errors += "$prefix is too long"
        validateText(value, prefix, errors)
        placeholder.findAll(value).forEach { match ->
            val binding = match.groupValues[1].trim()
            if (!path.matches(binding)) errors += "$prefix has an invalid JSON path"
        }
        if (value.contains("{{") && placeholder.findAll(value).none()) errors += "$prefix has an invalid placeholder"
    }

    private fun validateText(value: String, prefix: String, errors: MutableList<String>) {
        if (unsafeText.containsMatchIn(value)) errors += "$prefix contains unsafe content"
    }

    private fun validateJson(element: JsonElement, prefix: String, errors: MutableList<String>) {
        when (element) {
            is JsonObject -> element.forEach { (key, value) ->
                if (key.length > 128 || unsafeText.containsMatchIn(key)) errors += "$prefix has an invalid key"
                validateJson(value, "$prefix.$key", errors)
            }
            is JsonArray -> element.forEachIndexed { index, value -> validateJson(value, "$prefix[$index]", errors) }
            is JsonPrimitive -> if (element.isString &&
                element.content.length > MCP_WIDGET_MAX_VALUE_LENGTH) {
                errors += "$prefix contains an oversized value"
            }
        }
    }
}
