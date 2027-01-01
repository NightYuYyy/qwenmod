package me.rerere.rikkahub.widget

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

const val MCP_WIDGET_SCHEMA = "rikka.widget/v1"
const val MCP_WIDGET_MAX_VALUE_LENGTH = 512
const val MCP_WIDGET_MAX_RESPONSE_BYTES = 256 * 1024
const val MCP_WIDGET_MIN_REFRESH_MINUTES = 15
const val MCP_WIDGET_MAX_REFRESH_MINUTES = 24 * 60

@Serializable
data class McpWidgetConfig(
    val schema: String = MCP_WIDGET_SCHEMA,
    val template: String = "metric",
    val theme: String = "night",
    val size: String = "4x2",
    val header: WidgetHeader = WidgetHeader(),
    val hero: WidgetMetric? = null,
    val metrics: List<WidgetMetric> = emptyList(),
    val body: String? = null,
    val footer: WidgetFooter? = null,
    val source: McpWidgetSource = McpWidgetSource(),
    val refreshMinutes: Int = 30,
    /** Optional v1 presentation object. Legacy top-level fields remain supported. */
    val presentation: WidgetPresentation? = null,
    /** A safe solid background color in #RRGGBB or #AARRGGBB form. */
    val background: String? = null,
)

@Serializable
data class WidgetPresentation(
    val template: String? = null,
    val theme: String? = null,
    val size: String? = null,
)

@Serializable
data class WidgetHeader(val title: String = "")

@Serializable
data class WidgetMetric(
    val label: String = "",
    val value: String = "",
    val unit: String? = null,
)

@Serializable
data class WidgetFooter(val source: String? = null)

@Serializable
data class McpWidgetSource(
    val type: String = "mcp",
    val serverId: String = "",
    val toolName: String = "",
    val arguments: JsonObject = JsonObject(emptyMap()),
)

enum class McpWidgetTemplate { METRIC, STATUS, DIGEST }

enum class McpWidgetErrorCode {
    INVALID_SCHEMA,
    INVALID_BINDING,
    UNKNOWN_SERVER,
    SERVER_DISABLED,
    SERVER_DISCONNECTED,
    OAUTH_NOT_AUTHORIZED,
    UNKNOWN_TOOL,
    TOOL_DISABLED,
    TOOL_REQUIRES_APPROVAL,
    TOOL_NOT_READ_ONLY,
    INVALID_RESULT,
    PATH_MISSING,
    RESPONSE_TOO_LARGE,
    TIMEOUT,
    MCP_ERROR,
}

data class McpWidgetValidation(
    val valid: Boolean,
    val errors: List<String> = emptyList(),
) {
    companion object {
        val ok = McpWidgetValidation(true)
        fun failure(vararg errors: String) = McpWidgetValidation(false, errors.toList())
    }
}

sealed interface McpWidgetResult {
    data class Json(val value: kotlinx.serialization.json.JsonObject) : McpWidgetResult
    data class PlainText(val value: String) : McpWidgetResult
    data class Error(val code: McpWidgetErrorCode, val message: String) : McpWidgetResult
}

data class McpWidgetRenderState(
    val title: String,
    val heroLabel: String = "",
    val heroValue: String = "",
    val heroUnit: String = "",
    val metrics: List<RenderedWidgetMetric> = emptyList(),
    val body: String = "",
    val footer: String = "",
    val updatedAt: Long? = null,
    val template: String = "metric",
    val theme: String = "night",
    val size: String = "4x2",
    val background: String? = null,
)

data class RenderedWidgetMetric(val label: String, val value: String, val unit: String)

@Serializable
enum class McpWidgetSnapshotStatus { WAITING, SUCCESS, STALE, ERROR }

@Serializable
data class McpWidgetSnapshot(
    val status: McpWidgetSnapshotStatus = McpWidgetSnapshotStatus.WAITING,
    val render: McpWidgetRenderSnapshot? = null,
    val lastSuccessAt: Long? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
)

@Serializable
data class McpWidgetRenderSnapshot(
    val title: String,
    val heroLabel: String = "",
    val heroValue: String = "",
    val heroUnit: String = "",
    val metrics: List<RenderedWidgetMetricSnapshot> = emptyList(),
    val body: String = "",
    val footer: String = "",
    val updatedAt: Long? = null,
    val template: String = "metric",
    val theme: String = "night",
    val size: String = "4x2",
    val background: String? = null,
)

@Serializable
data class RenderedWidgetMetricSnapshot(val label: String, val value: String, val unit: String)

/** Metadata obtained from the connected MCP server. readOnly must come from the server's readOnlyHint. */
@Serializable
data class McpWidgetToolInfo(
    val serverId: String,
    val enabled: Boolean,
    val serverEnabled: Boolean = true,
    val toolEnabled: Boolean = true,
    val needsApproval: Boolean = false,
    val name: String = "",
    val description: String? = null,
    val readOnly: Boolean = false,
)

@Serializable
data class McpWidgetPendingBinding(
    val config: McpWidgetConfig,
    val tool: McpWidgetToolInfo,
    val nonce: String,
    val createdAt: Long,
    val existingIds: Set<Int>,
) {
    fun isCurrent(now: Long): Boolean = now >= createdAt && now - createdAt < PENDING_BINDING_TTL_MS
}

const val PENDING_BINDING_TTL_MS = 10 * 60 * 1000L

fun McpWidgetRenderState.toSnapshot() = McpWidgetRenderSnapshot(
    title = title,
    heroLabel = heroLabel,
    heroValue = heroValue,
    heroUnit = heroUnit,
    metrics = metrics.map { RenderedWidgetMetricSnapshot(it.label, it.value, it.unit) },
    body = body,
    footer = footer,
    updatedAt = updatedAt,
    template = template,
    theme = theme,
    size = size,
    background = background,
)

fun McpWidgetRenderSnapshot.toRenderState() = McpWidgetRenderState(
    title = title,
    heroLabel = heroLabel,
    heroValue = heroValue,
    heroUnit = heroUnit,
    metrics = metrics.map { RenderedWidgetMetric(it.label, it.value, it.unit) },
    body = body,
    footer = footer,
    updatedAt = updatedAt,
    template = template,
    theme = theme,
    size = size,
    background = background,
)
