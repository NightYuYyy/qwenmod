package me.rerere.rikkahub.widget

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.utils.JsonInstantPretty
import kotlin.uuid.Uuid

internal const val MAX_WIDGET_DOCUMENT_LENGTH = 64 * 1024

internal fun generateWidgetConfig(server: McpServerConfig, tool: McpTool): String =
    JsonInstantPretty.encodeToString(
        McpWidgetConfig(
            template = "digest",
            header = WidgetHeader(server.commonOptions.name.ifBlank { tool.name }),
            body = WIDGET_RESPONSE,
            source = McpWidgetSource(serverId = server.id.toString(), toolName = tool.name),
        ),
    )

internal fun McpServerConfig.widgetTool(tool: McpTool) = McpWidgetToolInfo(
    serverId = id.toString(),
    enabled = commonOptions.enable,
    toolEnabled = tool.enable,
    needsApproval = tool.needsApproval,
    name = tool.name,
    readOnly = tool.readOnly,
)

internal data class WidgetReview(
    val config: McpWidgetConfig,
    val serverName: String,
    val tool: McpWidgetToolInfo,
) {
    val details: String
        get() = """
            Server: $serverName (${tool.serverId})
            Tool: ${tool.name}
            Parameters: ${config.source.arguments}
            Refresh: ${config.refreshMinutes} minutes
        """.trimIndent()
}

/** The document can select a tool but cannot supply its authorization metadata. */
internal fun reviewWidget(
    document: String,
    servers: List<McpServerConfig>,
    tools: Map<Uuid, List<McpTool>>,
): WidgetReview {
    require(document.length <= MAX_WIDGET_DOCUMENT_LENGTH) { "Widget configuration is too large" }
    val config = try {
        val root = Json.parseToJsonElement(document).jsonObject
        require(root["schema"] == JsonPrimitive(MCP_WIDGET_SCHEMA))
        Json.decodeFromJsonElement<McpWidgetConfig>(root)
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("Enter valid $MCP_WIDGET_SCHEMA JSON")
    }
    val server = requireNotNull(servers.singleOrNull { it.id.toString() == config.source.serverId }) {
        "Choose a configured MCP server"
    }
    val tool = requireNotNull(tools[server.id]?.singleOrNull { it.name == config.source.toolName }) {
        "Connect the MCP server and check its tool list"
    }
    val info = server.widgetTool(tool)
    val validation = McpWidgetValidator.validate(config, info)
    require(validation.valid) { validation.errors.joinToString("\n") }
    return WidgetReview(config, server.commonOptions.name, info)
}

internal interface WidgetHost {
    val supportsPin: Boolean
    fun liveIds(): Set<Int>
    fun requestPin(nonce: String): Boolean
    fun render(id: Int)
    fun schedule(minutes: Int)
    fun cancel(minutes: Int)
    fun refresh(ids: Set<Int>)
    fun copy(text: String)
}

internal enum class PinResult { REQUESTED, MANUAL, REJECTED }

/** Android supplies the placed IDs. Settings supplies a reviewed configuration, never an allocated host ID. */
internal class McpWidgetBindingManager(
    private val store: McpWidgetStore,
    private val host: WidgetHost,
) {
    fun unconfiguredIds() = host.liveIds().filter { it > 0 && store.getConfig(it) == null }.sorted()

    fun requestPin(review: WidgetReview, userConfirmed: Boolean): PinResult {
        if (!userConfirmed || !McpWidgetValidator.validate(review.config, review.tool).valid) return PinResult.REJECTED
        if (!host.supportsPin) return PinResult.MANUAL
        val pending = store.startPin(review.config, review.tool, host.liveIds()) ?: return PinResult.REJECTED
        val requested = try {
            host.requestPin(pending.nonce)
        } catch (_: RuntimeException) {
            false
        }
        if (requested) return PinResult.REQUESTED
        store.cancelPin(pending.nonce)
        return PinResult.MANUAL
    }

    fun cancelPending(nonce: String) = store.cancelPin(nonce)

    fun onPinned(action: String?, data: String?, id: Int, nonce: String?): Boolean {
        if (action != ACTION_PINNED || nonce.isNullOrBlank() || data != pinCallbackUri(nonce)) return false
        val pending = store.pendingBinding()?.takeIf { it.nonce == nonce } ?: return false
        val bound = confirmAndBind(id, pending.config, pending.tool, userConfirmed = true, pinNonce = nonce)
        if (!bound) store.cancelPin(nonce)
        return bound
    }

    fun confirmAndBind(
        id: Int,
        config: McpWidgetConfig,
        tool: McpWidgetToolInfo,
        userConfirmed: Boolean,
        pinNonce: String? = null,
    ): Boolean {
        if (!userConfirmed || !McpWidgetValidator.validate(config, tool).valid || id !in host.liveIds()) return false
        if (!store.bindWidget(id, config, pinNonce)) return false
        onUpdate(setOf(id))
        return true
    }

    fun onUpdate(ids: Set<Int>) {
        val live = ids.intersect(host.liveIds())
        live.forEach(host::render)
        val bound = live.mapNotNull { id -> store.binding(id)?.let { id to it.config.refreshMinutes } }.toMap()
        bound.values.distinct().forEach(host::schedule)
        val refresh = bound.keys.filterTo(mutableSetOf(), store::tryAcquireRefresh)
        if (refresh.isNotEmpty()) host.refresh(refresh)
    }

    fun delete(id: Int) {
        val interval = store.getConfig(id)?.refreshMinutes
        store.removeWidget(id)
        if (interval != null && store.widgetIds().none { store.getConfig(it)?.refreshMinutes == interval }) {
            host.cancel(interval)
        }
        // Only the launcher can remove its host view. Clear any displayed data immediately.
        if (id in host.liveIds()) host.render(id)
    }

    fun onAction(action: String?, id: Int, nonce: String?) {
        if (nonce.isNullOrBlank() || id <= 0 || store.binding(id)?.nonce != nonce || id !in host.liveIds()) return
        when (action) {
            ACTION_REFRESH -> if (store.tryAcquireRefresh(id)) host.refresh(setOf(id))
            ACTION_COPY -> store.getSnapshot(id)?.render?.let { host.copy(it.copyText()) }
        }
    }
}

internal fun pinCallbackUri(nonce: String) = "rikka-widget://pin/$nonce"

internal const val ACTION_REFRESH = "me.rerere.rikkahub.widget.REFRESH"
internal const val ACTION_COPY = "me.rerere.rikkahub.widget.COPY"
internal const val ACTION_PINNED = "me.rerere.rikkahub.widget.PINNED"
internal const val ACTION_OPEN_WIDGET = "me.rerere.rikkahub.widget.OPEN"
internal const val EXTRA_NONCE = "me.rerere.rikkahub.widget.NONCE"
