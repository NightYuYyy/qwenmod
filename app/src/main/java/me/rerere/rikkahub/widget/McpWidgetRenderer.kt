package me.rerere.rikkahub.widget

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.UIMessagePart

internal const val WIDGET_RESPONSE = "{{.}}"

private val widgetJson = Json { ignoreUnknownKeys = true; isLenient = true }

/** Extracts the textual MCP response and accepts JSON objects only for bindings. */
fun parseMcpWidgetResult(parts: List<UIMessagePart>, maxBytes: Int = MCP_WIDGET_MAX_RESPONSE_BYTES): McpWidgetResult {
    val text = parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }.trim()
    if (text.toByteArray(Charsets.UTF_8).size > maxBytes) {
        return McpWidgetResult.Error(McpWidgetErrorCode.RESPONSE_TOO_LARGE, "MCP response is too large")
    }
    if (text.isBlank()) return McpWidgetResult.Error(McpWidgetErrorCode.INVALID_RESULT, "MCP response is empty")
    return runCatching { widgetJson.parseToJsonElement(text) }.fold(
        onSuccess = { parsed ->
            when (parsed) {
                is JsonObject -> McpWidgetResult.Json(parsed)
                else -> McpWidgetResult.PlainText(text.take(MCP_WIDGET_MAX_VALUE_LENGTH))
            }
        },
        onFailure = { McpWidgetResult.PlainText(text.take(MCP_WIDGET_MAX_VALUE_LENGTH)) },
    )
}

/** Resolves a conservative dotted path, with optional array indexes. */
fun resolveMcpWidgetJsonPath(root: JsonElement, path: String): JsonElement? {
    if (path.isBlank()) return null
    var current: JsonElement = root
    val tokens = Regex("(?:^|\\.)([A-Za-z][A-Za-z0-9_]*)|\\[(\\d+)]").findAll(path)
    var consumed = 0
    tokens.forEach { match ->
        if (match.range.first > consumed && !(consumed == 0 && match.range.first == 0)) return@forEach
        val key = match.groups[1]?.value
        val index = match.groups[2]?.value?.toIntOrNull()
        current = when {
            key != null -> (current as? JsonObject)?.get(key) ?: return null
            index != null -> (current as? JsonArray)?.getOrNull(index) ?: return null
            else -> return null
        }
        consumed = match.range.last + 1
    }
    return if (consumed == path.length) current else null
}

fun renderMcpWidget(config: McpWidgetConfig, result: McpWidgetResult, now: Long = System.currentTimeMillis()): Result<McpWidgetRenderState> {
    val presentation = config.presentation
    val template = presentation?.template ?: config.template
    val theme = presentation?.theme ?: config.theme
    val size = presentation?.size ?: config.size
    if (template !in setOf("metric", "status", "digest") ||
        theme !in setOf("night", "light", "system") ||
        size !in setOf("2x2", "4x2", "4x4") ||
        (config.background != null && !Regex("^#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?$").matches(config.background))) {
        return Result.failure(IllegalArgumentException("Unsupported widget presentation"))
    }
    val root = when (result) {
        is McpWidgetResult.Json -> result.value
        is McpWidgetResult.PlainText -> null
        is McpWidgetResult.Error -> return Result.failure(IllegalArgumentException(result.message))
    }
    fun bind(value: String, label: String): String {
        if (root == null) return if (value.contains("{{")) throw MissingWidgetPath(label) else value
        return interpolateWidgetValue(value, root, label)
    }
    return runCatching {
        val plain = (result as? McpWidgetResult.PlainText)?.value.orEmpty()
        val body = when (val value = config.body) {
            WIDGET_RESPONSE -> (root?.toString() ?: plain).take(MCP_WIDGET_MAX_VALUE_LENGTH)
            null -> plain
            else -> bind(value, "body").ifBlank { plain }
        }
        val hero = config.hero
        val renderedHero = if (template == "metric") hero else null
        val renderedMetrics = when (template) {
            "status" -> emptyList()
            else -> config.metrics.mapIndexed { index, metric ->
                RenderedWidgetMetric(metric.label, bind(metric.value, "metrics[$index].value"), metric.unit.orEmpty())
            }
        }
        McpWidgetRenderState(
            title = config.header.title,
            heroLabel = renderedHero?.label.orEmpty(),
            heroValue = renderedHero?.let { bind(it.value, "hero.value") }.orEmpty(),
            heroUnit = renderedHero?.unit.orEmpty(),
            metrics = renderedMetrics,
            body = body,
            footer = config.footer?.source?.let { bind(it, "footer.source") }.orEmpty(),
            updatedAt = now,
            template = template,
            theme = theme,
            size = size,
            background = config.background,
        )
    }
}

fun interpolateWidgetValue(template: String, root: JsonElement, field: String = "value"): String {
    val matches = Regex("\\{\\{([^{}]+)}}").findAll(template).toList()
    if (matches.isEmpty()) return template.take(MCP_WIDGET_MAX_VALUE_LENGTH)
    val output = buildString {
        var cursor = 0
        for (match in matches) {
            append(template.substring(cursor, match.range.first))
            val path = match.groupValues[1].trim()
            val value = resolveMcpWidgetJsonPath(root, path) ?: throw MissingWidgetPath("$field ($path)")
            append(jsonElementDisplayValue(value))
            cursor = match.range.last + 1
        }
        append(template.substring(cursor))
    }
    if (output.length > MCP_WIDGET_MAX_VALUE_LENGTH) throw IllegalArgumentException("$field is too long")
    return output
}

private fun jsonElementDisplayValue(value: JsonElement): String = when (value) {
    is JsonPrimitive -> value.contentOrNull.orEmpty()
    else -> value.toString()
}

class MissingWidgetPath(path: String) : IllegalArgumentException("JSON path is missing: $path")

internal fun McpWidgetRenderSnapshot.heroText() = listOf(heroLabel, heroValue + heroUnit)
    .filter(String::isNotBlank).joinToString("  ")

internal fun McpWidgetRenderSnapshot.metricsText() =
    metrics.joinToString("  ") { "${it.label}: ${it.value}${it.unit}" }

/** Clipboard data is derived only from the visible snapshot, never intent extras or tool arguments. */
internal fun McpWidgetRenderSnapshot.copyText() = listOf(title, heroText(), metricsText(), body, footer)
    .filter(String::isNotBlank).joinToString("\n")

internal fun McpWidgetSnapshot.statusText(): String = when (status) {
    McpWidgetSnapshotStatus.STALE -> "Stale data · ${errorMessage ?: "Update failed"}"
    McpWidgetSnapshotStatus.ERROR -> "Update failed · ${errorMessage ?: "Check MCP settings"}"
    McpWidgetSnapshotStatus.WAITING -> "Waiting for first update"
    McpWidgetSnapshotStatus.SUCCESS -> ""
}

internal fun McpWidgetSnapshot.footerText(formatTime: (Long) -> String): String {
    val updated = (render?.updatedAt ?: lastSuccessAt)?.let { "Updated ${formatTime(it)}" }.orEmpty()
    return listOf(updated, render?.footer.orEmpty()).filter(String::isNotBlank).joinToString(" · ")
}
