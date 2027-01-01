package me.rerere.rikkahub.data.ai.mcp

import android.content.Context
import androidx.core.net.toUri
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.serialization.kotlinx.json.json
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.oauth.CustomTabsOAuthAuthorizationLauncher
import me.rerere.oauth.OAuthHttpClient
import me.rerere.oauth.OAuthLoopbackCallbackServer
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.assistant.TOOL_OUTPUT_FAILED
import me.rerere.rikkahub.data.ai.tools.selector.McpToolRouting
import me.rerere.rikkahub.data.ai.tools.selector.ToolRouterLogger
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

/**
 * MCP 子系统的公共入口。
 *
 * 这里仅协调配置、OAuth、连接注册表与 UI 内容转换；单个服务器的连接状态机由
 * [McpSessionRegistry] 管理，OAuth 协议细节由 [McpOAuthCoordinator] 管理。
 */
class McpManager(
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    private val filesManager: FilesManager,
    private val toolCatalog: McpToolCatalog,
    private val routerLogger: ToolRouterLogger,
) {
    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(120, TimeUnit.SECONDS)
        .followSslRedirects(true)
        .followRedirects(true)
        .build()

    private val httpClient = HttpClient(OkHttp) {
        engine {
            preconfigured = okHttpClient
        }
        install(ContentNegotiation) {
            json(Json {
                prettyPrint = true
                isLenient = true
            })
        }
        install(SSE)
    }

    private val statusStore = McpStatusStore()
    private val oauthCallbackServer = OAuthLoopbackCallbackServer(
        port = MCP_OAUTH_CALLBACK_PORT,
        callbackPath = MCP_OAUTH_CALLBACK_PATH,
    )
    private val oauthCoordinator = McpOAuthCoordinator(
        settingsStore = settingsStore,
        appScope = appScope,
        oauthClient = OAuthHttpClient(okHttpClient),
        discoveryClient = McpOAuthDiscoveryClient(okHttpClient),
        openCallbackSession = oauthCallbackServer::openSession,
        authorizationLauncher = CustomTabsOAuthAuthorizationLauncher,
        statusStore = statusStore,
        onAuthorized = { sessionRegistry.connectAfterAuthorization(it) },
    )
    private val sessionRegistry: McpSessionRegistry = McpSessionRegistry(
        settingsStore = settingsStore,
        appScope = appScope,
        transportFactory = HttpMcpTransportFactory(httpClient),
        oauthCoordinator = oauthCoordinator,
        statusStore = statusStore,
        toolCatalog = toolCatalog,
        routerLogger = routerLogger,
    )

    init {
        appScope.launch {
            // R38.2 #5：先把旧配置里的 tools 声明迁出主配置，再建立会话与运行时发现。
            val initial = settingsStore.awaitLoaded()
            val migrated = McpLegacyConfigMigration.migrate(initial.mcpServers, toolCatalog)
            if (migrated != initial.mcpServers) {
                settingsStore.update { it.copy(mcpServers = migrated) }
            }
            settingsStore.settingsFlow
                .map { settings -> settings.mcpServers }
                .distinctUntilChanged()
                .collect(sessionRegistry::reconcile)
        }
    }

    val syncingStatus: StateFlow<Map<Uuid, McpStatus>>
        get() = statusStore.status

    /** 当前已连接 MCP server 的运行时工具声明（独立于主配置，断连整族摘除）。 */
    val activeTools: StateFlow<Map<Uuid, List<McpTool>>>
        get() = toolCatalog.activeTools

    fun getTools(serverId: Uuid): List<McpTool> = toolCatalog.getTools(serverId)

    fun updateToolPreference(serverId: Uuid, tool: McpTool) {
        toolCatalog.updatePreference(serverId, tool)
    }

    /** R38：只有连接且首次工具同步成功后才对外可见，用于可用性过滤和 unavailable_tool 分类。 */
    fun isServerConnected(serverId: Uuid): Boolean = sessionRegistry.isConnected(serverId)

    /** Gives background consumers the same bounded recovery path used before chat tool calls. */
    internal suspend fun ensureServerConnected(serverId: Uuid) {
        // On cold start the asynchronous settings collector may not have registered this session yet.
        if (syncingStatus.value[serverId] == null) {
            withTimeoutOrNull(2_000L) { sessionRegistry.getStatus(serverId).first { it != McpStatus.Idle } }
        }
        sessionRegistry.recoverDisconnected(listOf(serverId))
    }

    /** Keep protocol errors distinct from normal chat text and avoid storing widget images. */
    internal suspend fun callReadOnlyTool(serverId: Uuid, toolName: String, args: JsonObject): CallToolResult =
        sessionRegistry.callTool(serverId, toolName, args, requireReadOnly = true)

    fun getStatus(config: McpServerConfig): Flow<McpStatus> = sessionRegistry.getStatus(config.id)

    /** 每轮对话盘点工具前调用，让助手启用但已断开的服务器重连，见 [McpSessionRegistry.recoverDisconnected] */
    suspend fun recoverDisconnectedServers(assistant: Assistant) {
        val serverIds = settingsStore.settingsFlow.value.mcpServers
            .filter { it.commonOptions.enable && it.id in assistant.mcpServers }
            .map { it.id }
        sessionRegistry.recoverDisconnected(serverIds)
    }

    fun getAllAvailableTools(assistant: Assistant): List<Triple<Uuid, String, McpTool>> {
        val settings = settingsStore.settingsFlow.value
        return settings.mcpServers
            .filter { it.commonOptions.enable && it.id in assistant.mcpServers && isServerConnected(it.id) }
            .flatMap { server ->
                toolCatalog.getEnabledTools(server.id)
                    .map { tool -> Triple(server.id, server.commonOptions.name, tool) }
            }
    }

    /**
     * 未连接 server 的已知工具名，用于 unavailable_tool 分类；
     * 这些工具不会进入候选池（已随断连整族摘除）。
     */
    fun getUnavailableToolNames(assistant: Assistant): Set<String> {
        val settings = settingsStore.settingsFlow.value
        return settings.mcpServers
            .filter { it.commonOptions.enable && it.id in assistant.mcpServers && !isServerConnected(it.id) }
            .flatMap { server ->
                toolCatalog.getKnownToolNames(server.id).map { toolName ->
                    McpToolRouting.fullToolName(server.commonOptions.name, toolName)
                }
            }
            .toSet()
    }

    suspend fun callTool(serverId: Uuid, toolName: String, args: JsonObject): List<UIMessagePart> {
        val result = try {
            sessionRegistry.callTool(serverId, toolName, args)
        } catch (e: CancellationException) {
            throw e
        } catch (e: McpClientUnavailableException) {
            return listOf(UIMessagePart.Text("Failed to execute MCP tool: ${e.message ?: e.javaClass.name}"))
        }
        return result.toToolOutput(::convertImageContentToFilePart)
    }

    suspend fun addClient(config: McpServerConfig) = sessionRegistry.addClient(config)

    suspend fun removeClient(config: McpServerConfig) = sessionRegistry.removeClient(config)

    suspend fun syncAll() = sessionRegistry.syncAll()

    /** 强制重新连接并刷新该服务器的工具列表，不依赖修改配置参数 */
    suspend fun forceRefresh(serverId: Uuid) = sessionRegistry.forceRefresh(serverId)

    fun startAuthorization(config: McpServerConfig, context: Context) {
        oauthCoordinator.startAuthorization(config, context)
    }

    fun cancelAuthorization(config: McpServerConfig) {
        oauthCoordinator.cancelAuthorization(config.id)
    }

    suspend fun clearAuthorization(config: McpServerConfig) {
        val freshConfig = oauthCoordinator.clearAuthorization(config)
        sessionRegistry.addClient(freshConfig)
    }

    private suspend fun convertImageContentToFilePart(image: ImageContent): UIMessagePart.Image {
        val bytes = Base64.decode(image.data)
        val extension = android.webkit.MimeTypeMap.getSingleton()
            .getExtensionFromMimeType(image.mimeType) ?: "bin"
        val entity = filesManager.saveUploadFromBytes(
            bytes = bytes,
            displayName = "mcp_image.$extension",
            mimeType = image.mimeType,
        )
        return UIMessagePart.Image(url = filesManager.getFile(entity).toUri().toString())
    }
}

internal suspend fun CallToolResult.toToolOutput(
    imagePart: suspend (ImageContent) -> UIMessagePart.Image,
): List<UIMessagePart> {
    // Protocol failure is independent of the payload. A false/null flag still allows payload classification.
    val failure = if (isError == true) buildJsonObject { put(TOOL_OUTPUT_FAILED, true) } else null
    val parts = content.map { block ->
        when (block) {
            is TextContent -> UIMessagePart.Text(block.text, failure)
            is ImageContent -> imagePart(block)
            else -> UIMessagePart.Text(JsonInstant.encodeToString(block), failure)
        }
    }
    return if (failure != null && parts.none { it is UIMessagePart.Text }) {
        parts + UIMessagePart.Text("MCP tool failed", failure)
    } else {
        parts
    }
}
