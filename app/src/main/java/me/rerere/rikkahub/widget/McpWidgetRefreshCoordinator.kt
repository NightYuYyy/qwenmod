package me.rerere.rikkahub.widget

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.data.ai.mcp.McpStatus
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

data class McpWidgetRefreshOutcome(val widgetId: Int, val snapshot: McpWidgetSnapshot)

internal fun groupMcpWidgetBindings(bindings: Map<Int, McpWidgetConfig>): List<List<Pair<Int, McpWidgetConfig>>> =
    bindings.entries.groupBy { JsonInstant.encodeToString(it.value) }.values.map { entries ->
        entries.map { it.key to it.value }
    }

private const val MCP_WIDGET_CALL_TIMEOUT_MS = 30_000L

/** Performs read-only MCP calls and deduplicates equivalent bindings in one process. */
class McpWidgetRefreshCoordinator(
    private val mcpManager: McpManager,
    private val settingsStore: SettingsStore,
    private val store: McpWidgetStore,
) {
    private val lock = Any()
    private val inFlight = mutableMapOf<String, CompletableDeferred<McpWidgetSnapshot>>()

    suspend fun refreshWidget(widgetId: Int, now: Long = System.currentTimeMillis()): McpWidgetRefreshOutcome {
        val config = store.getConfig(widgetId)
            ?: return McpWidgetRefreshOutcome(widgetId, McpWidgetSnapshot(McpWidgetSnapshotStatus.ERROR, errorCode = McpWidgetErrorCode.INVALID_BINDING.name, errorMessage = "Widget binding is missing"))
        val refreshed = refreshBinding(config, now)
        val previous = store.getSnapshot(widgetId)
        val snapshot = if (refreshed.status == McpWidgetSnapshotStatus.ERROR && previous?.render != null) {
            refreshed.copy(status = McpWidgetSnapshotStatus.STALE, render = previous.render, lastSuccessAt = previous.lastSuccessAt)
        } else refreshed
        store.saveSnapshot(widgetId, snapshot)
        return McpWidgetRefreshOutcome(widgetId, snapshot)
    }

    suspend fun refreshAll(now: Long = System.currentTimeMillis()): List<McpWidgetRefreshOutcome> {
        val bindings = store.bindings()
        return groupMcpWidgetBindings(bindings).flatMap { entries ->
            val config = entries.first().second
            val refreshed = refreshBinding(config, now)
            entries.map { (widgetId, _) ->
                val previous = store.getSnapshot(widgetId)
                val snapshot = if (refreshed.status == McpWidgetSnapshotStatus.ERROR && previous?.render != null) {
                    refreshed.copy(
                        status = McpWidgetSnapshotStatus.STALE,
                        render = previous.render,
                        lastSuccessAt = previous.lastSuccessAt,
                    )
                } else {
                    refreshed
                }
                store.saveSnapshot(widgetId, snapshot)
                McpWidgetRefreshOutcome(widgetId, snapshot)
            }
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun refreshBinding(config: McpWidgetConfig, now: Long): McpWidgetSnapshot {
        val source = config.source
        val serverId = runCatching { Uuid.parse(source.serverId) }.getOrNull()
            ?: return errorSnapshot(McpWidgetErrorCode.INVALID_BINDING, "Invalid MCP serverId")
        val settings = settingsStore.awaitLoaded()
        val server = settings.mcpServers.firstOrNull { it.id == serverId }
            ?: return errorSnapshot(McpWidgetErrorCode.UNKNOWN_SERVER, "MCP server was removed")
        if (!server.commonOptions.enable) return errorSnapshot(McpWidgetErrorCode.SERVER_DISABLED, "MCP server is disabled")
        val tool = mcpManager.getTools(serverId).firstOrNull { it.name == source.toolName }
            ?: return errorSnapshot(McpWidgetErrorCode.UNKNOWN_TOOL, "MCP tool was not found")
        val info = McpWidgetToolInfo(
            serverId = source.serverId,
            enabled = server.commonOptions.enable,
            serverEnabled = server.commonOptions.enable,
            toolEnabled = tool.enable,
            needsApproval = tool.needsApproval,
            name = tool.name,
            description = tool.description,
            readOnly = tool.readOnly,
        )
        val validation = McpWidgetValidator.validate(config, info)
        if (!validation.valid) {
            val code = when {
                validation.errors.any { it.contains("approval", ignoreCase = true) } -> McpWidgetErrorCode.TOOL_REQUIRES_APPROVAL
                validation.errors.any { it.contains("disabled", ignoreCase = true) } -> McpWidgetErrorCode.TOOL_DISABLED
                validation.errors.any { it.contains("read-only", ignoreCase = true) } -> McpWidgetErrorCode.TOOL_NOT_READ_ONLY
                else -> McpWidgetErrorCode.INVALID_BINDING
            }
            return errorSnapshot(code, validation.errors.joinToString("; "))
        }
        if (server.commonOptions.oauth?.enabled == true && !server.commonOptions.oauth.isAuthorized) {
            return errorSnapshot(McpWidgetErrorCode.OAUTH_NOT_AUTHORIZED, "MCP server requires OAuth authorization")
        }
        if (!mcpManager.isServerConnected(serverId)) {
            val recovered = mcpManager.ensureServerConnected(serverId)
            if (recovered is McpStatus.NeedsAuthorization ||
                (server.commonOptions.oauth?.enabled == true && !server.commonOptions.oauth.isAuthorized)) {
                return errorSnapshot(McpWidgetErrorCode.OAUTH_NOT_AUTHORIZED, "MCP server requires OAuth authorization")
            }
            if (!mcpManager.isServerConnected(serverId)) {
                return errorSnapshot(McpWidgetErrorCode.SERVER_DISCONNECTED, "MCP server is not connected")
            }
        }

        // Presentation and binding fields are part of the key. Two widgets may query
        // the same tool with different templates, paths, themes, or sizes.
        val key = JsonInstant.encodeToString(config)
        val deferred: CompletableDeferred<McpWidgetSnapshot>
        val owner: Boolean
        synchronized(lock) {
            val existing = inFlight[key]
            if (existing != null) {
                deferred = existing
                owner = false
            } else {
                deferred = CompletableDeferred()
                inFlight[key] = deferred
                owner = true
            }
        }
        if (!owner) return deferred.await()
        try {
            val call = withTimeoutOrNull(MCP_WIDGET_CALL_TIMEOUT_MS) {
                withContext(Dispatchers.IO) { mcpManager.callTool(serverId, source.toolName, source.arguments) }
            }
            val snapshot = if (call == null) {
                errorSnapshot(McpWidgetErrorCode.TIMEOUT, "MCP call timed out")
            } else {
                snapshotFromParts(config, call, now)
            }
            deferred.complete(snapshot)
            return snapshot
        } catch (error: CancellationException) {
            deferred.completeExceptionally(error)
            throw error
        } catch (error: Throwable) {
            val snapshot = errorSnapshot(McpWidgetErrorCode.MCP_ERROR, error.message ?: "MCP call failed")
            deferred.complete(snapshot)
            return snapshot
        } finally {
            synchronized(lock) { if (inFlight[key] === deferred) inFlight.remove(key) }
        }
    }

    private fun snapshotFromParts(config: McpWidgetConfig, parts: List<UIMessagePart>, now: Long): McpWidgetSnapshot {
        val result = parseMcpWidgetResult(parts)
        if (result is McpWidgetResult.Error) return errorSnapshot(result.code, result.message)
        val render = renderMcpWidget(config, result, now).getOrElse {
            val code = if (it is MissingWidgetPath) McpWidgetErrorCode.PATH_MISSING else McpWidgetErrorCode.INVALID_RESULT
            return errorSnapshot(code, it.message ?: "Could not render widget")
        }
        return McpWidgetSnapshot(
            status = McpWidgetSnapshotStatus.SUCCESS,
            render = render.toSnapshot(),
            lastSuccessAt = now,
        )
    }

    private fun errorSnapshot(code: McpWidgetErrorCode, message: String) = McpWidgetSnapshot(
        status = McpWidgetSnapshotStatus.ERROR,
        errorCode = code.name,
        errorMessage = message.take(MCP_WIDGET_MAX_VALUE_LENGTH),
    )
}
