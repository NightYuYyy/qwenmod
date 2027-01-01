package me.rerere.rikkahub.widget

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpAuthorizationRequiredException
import me.rerere.rikkahub.data.ai.mcp.McpClientUnavailableException
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpStatus
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.datastore.SettingsStore
import kotlin.uuid.Uuid

data class McpWidgetRefreshOutcome(val widgetId: Int, val snapshot: McpWidgetSnapshot)

internal interface WidgetMcp {
    suspend fun server(id: Uuid): McpServerConfig?
    fun status(id: Uuid): McpStatus
    suspend fun recover(id: Uuid)
    fun tools(id: Uuid): List<McpTool>
    suspend fun call(id: Uuid, source: McpWidgetSource): CallToolResult
}

private class LiveWidgetMcp(private val manager: McpManager, private val settings: SettingsStore) : WidgetMcp {
    override suspend fun server(id: Uuid) = settings.awaitLoaded().mcpServers.singleOrNull { it.id == id }

    override fun status(id: Uuid): McpStatus {
        val status = manager.syncingStatus.value[id] ?: McpStatus.Idle
        return if (status == McpStatus.Connected && !manager.isServerConnected(id)) McpStatus.Idle else status
    }

    override suspend fun recover(id: Uuid) = manager.ensureServerConnected(id)

    override fun tools(id: Uuid) = manager.getTools(id)

    override suspend fun call(id: Uuid, source: McpWidgetSource) =
        manager.callReadOnlyTool(id, source.toolName, source.arguments)
}

internal const val MCP_WIDGET_CALL_TIMEOUT_MS = 30_000L

/** The full config includes presentation. JSON object equality also ignores argument key order. */
class McpWidgetRefreshCoordinator internal constructor(
    private val mcp: WidgetMcp,
    private val store: McpWidgetStore,
) {
    constructor(manager: McpManager, settings: SettingsStore, store: McpWidgetStore) :
        this(LiveWidgetMcp(manager, settings), store)

    private val inFlight = mutableMapOf<McpWidgetConfig, CompletableDeferred<McpWidgetSnapshot>>()

    suspend fun refreshWidget(widgetId: Int, now: Long = System.currentTimeMillis()): McpWidgetRefreshOutcome =
        refreshAll(now, setOf(widgetId)).singleOrNull()
            ?: McpWidgetRefreshOutcome(widgetId, errorSnapshot(McpWidgetErrorCode.INVALID_BINDING, "Widget binding is missing"))

    suspend fun refreshAll(
        now: Long = System.currentTimeMillis(),
        widgetIds: Set<Int> = store.widgetIds(),
    ): List<McpWidgetRefreshOutcome> {
        val bindings = widgetIds.mapNotNull { id -> store.binding(id)?.let { id to it } }
        return bindings.groupBy { it.second.config }.flatMap { (config, group) ->
            val current = group.filter { (id, binding) -> store.getBindingNonce(id) == binding.nonce }
            if (current.isEmpty()) return@flatMap emptyList()
            val refreshed = refreshBinding(config, now)
            current.mapNotNull { (id, binding) ->
                val previous = store.getSnapshot(id)
                val snapshot = if (refreshed.status == McpWidgetSnapshotStatus.ERROR && previous?.render != null) {
                    refreshed.copy(
                        status = McpWidgetSnapshotStatus.STALE,
                        render = previous.render,
                        lastSuccessAt = previous.lastSuccessAt,
                    )
                } else {
                    refreshed
                }
                if (store.saveSnapshot(id, binding.nonce, snapshot)) McpWidgetRefreshOutcome(id, snapshot) else null
            }
        }
    }

    private suspend fun refreshBinding(config: McpWidgetConfig, now: Long): McpWidgetSnapshot {
        val mine = CompletableDeferred<McpWidgetSnapshot>()
        val shared = synchronized(inFlight) { inFlight.getOrPut(config) { mine } }
        if (shared !== mine) return shared.await()
        try {
            val snapshot = try {
                withTimeoutOrNull(MCP_WIDGET_CALL_TIMEOUT_MS) { fetch(config, now) }
                    ?: errorSnapshot(McpWidgetErrorCode.TIMEOUT, "MCP call timed out")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Never put raw transport exceptions, credentials or server diagnostics on the home screen.
                errorSnapshot(McpWidgetErrorCode.MCP_ERROR, "MCP call failed")
            }
            mine.complete(snapshot)
            return snapshot
        } catch (failure: Throwable) {
            mine.completeExceptionally(failure)
            throw failure
        } finally {
            synchronized(inFlight) { inFlight.remove(config) }
        }
    }

    private suspend fun fetch(config: McpWidgetConfig, now: Long): McpWidgetSnapshot {
        val source = config.source
        val id = Uuid.parseOrNull(source.serverId)
            ?: return errorSnapshot(McpWidgetErrorCode.INVALID_BINDING, "Invalid MCP serverId")
        val server = mcp.server(id) ?: return errorSnapshot(McpWidgetErrorCode.UNKNOWN_SERVER, "MCP server was removed")
        if (!server.commonOptions.enable) return errorSnapshot(McpWidgetErrorCode.SERVER_DISABLED, "MCP server is disabled")
        val oauth = server.commonOptions.oauth
        if (oauth?.needsAuthorization(now) == true && oauth.refreshToken.isNullOrBlank()) return authorizationError()

        // The active catalog is empty while disconnected. Recover before attempting a lookup.
        if (needsAuthorization(id)) return authorizationError()
        if (mcp.status(id) != McpStatus.Connected) {
            try {
                mcp.recover(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return if (needsAuthorization(id)) authorizationError() else disconnected()
            }
            if (needsAuthorization(id)) return authorizationError()
            if (mcp.status(id) != McpStatus.Connected) return disconnected()
        }
        val tool = mcp.tools(id).singleOrNull { it.name == source.toolName }
            ?: return errorSnapshot(McpWidgetErrorCode.UNKNOWN_TOOL, "MCP tool was not found")
        val validation = McpWidgetValidator.validate(config, server.widgetTool(tool))
        if (!validation.valid) {
            val code = when {
                !tool.enable -> McpWidgetErrorCode.TOOL_DISABLED
                tool.needsApproval -> McpWidgetErrorCode.TOOL_REQUIRES_APPROVAL
                !tool.readOnly -> McpWidgetErrorCode.TOOL_NOT_READ_ONLY
                else -> McpWidgetErrorCode.INVALID_BINDING
            }
            return errorSnapshot(code, validation.errors.first())
        }

        val response = try {
            mcp.call(id, source)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is McpAuthorizationRequiredException || needsAuthorization(id)) return authorizationError()
            if (e is McpClientUnavailableException || mcp.status(id) != McpStatus.Connected) return disconnected()
            throw e
        }
        if (response.isError == true) return errorSnapshot(McpWidgetErrorCode.MCP_ERROR, "MCP tool failed")
        val result = parseMcpWidgetResult(response.content.filterIsInstance<TextContent>().map { UIMessagePart.Text(it.text) })
        if (result is McpWidgetResult.Error) return errorSnapshot(result.code, result.message)
        val render = renderMcpWidget(config, result, now).getOrElse {
            val code = if (it is MissingWidgetPath) McpWidgetErrorCode.PATH_MISSING else McpWidgetErrorCode.INVALID_RESULT
            return errorSnapshot(code, it.message ?: "Could not render widget")
        }
        return McpWidgetSnapshot(McpWidgetSnapshotStatus.SUCCESS, render.toSnapshot(), lastSuccessAt = now)
    }

    private fun needsAuthorization(id: Uuid) = when (mcp.status(id)) {
        McpStatus.NeedsAuthorization, McpStatus.Authorizing -> true
        else -> false
    }

    private fun authorizationError() =
        errorSnapshot(McpWidgetErrorCode.OAUTH_NOT_AUTHORIZED, "Authorize the server in MCP settings")

    private fun disconnected() = errorSnapshot(McpWidgetErrorCode.SERVER_DISCONNECTED, "MCP server is disconnected")

    private fun errorSnapshot(code: McpWidgetErrorCode, message: String) = McpWidgetSnapshot(
        status = McpWidgetSnapshotStatus.ERROR,
        errorCode = code.name,
        errorMessage = message.take(MCP_WIDGET_MAX_VALUE_LENGTH),
    )
}
