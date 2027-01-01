package me.rerere.rikkahub.data.ai.mcp

import android.os.SystemClock
import android.util.Log
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import me.rerere.common.android.RedactedLog
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.tools.selector.ToolRouterLogger
import me.rerere.rikkahub.data.datastore.SettingsStore
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private const val TAG = "McpSessionRegistry"
private const val MAX_RECONNECT_ATTEMPTS = 5
private const val BASE_RECONNECT_DELAY_MS = 1000L
private const val MAX_RECONNECT_DELAY_MS = 30000L

// 对话触发的重连，同一服务器两次之间至少间隔这么久，避免连续几轮对话反复去连已经挂掉的服务器
private const val RECOVERY_COOLDOWN_MS = 10_000L

// 够正常网络下完成建连、握手和拉取工具列表，又不超过模型通常的首字延迟
private val RECOVERY_WAIT = 2.seconds

// 等超时之后这么久内不再为同一服务器等待，一直连不上的服务器不会拖慢每条消息，换了网络后又能及时用上工具
private const val RECOVERY_WAIT_RETRY_MS = 5 * 60_000L

/**
 * 一次建连的总时限，只用来兜 SDK 不设时限的步骤：SSE 等 endpoint 事件、发送 initialized 通知。
 * 取值要留够自己有时限的各步（令牌刷新、探测新版协议、initialize、tools/list），并给前面两步剩出几分钟，照顾冷启动慢的服务器
 */
private val MCP_CONNECT_TIMEOUT = 5.minutes
private val MCP_AUTH_PROBE_TIMEOUT = 15.seconds

/** 单个 MCP Server 的全部运行时状态。 */
private class McpSession(initialConfig: McpServerConfig) {
    /** 最近一次从设置得到的配置，用来判断设置有没有变；建连和同步以 latestConfig 为准，不写这里 */
    @Volatile
    var config: McpServerConfig = initialConfig

    @Volatile
    var client: Client? = null

    @Volatile
    var connectedConfig: McpServerConfig? = null

    val lifecycleMutex = Mutex()
    var reconnectJob: Job? = null
    var reconnectAttempt: Int = 0

    /** 每次配置参数变化递增，排队中的旧配置连接发现版本不符就放弃，避免重复连同一地址 */
    @Volatile
    var configRevision: Long = 1L

    @Volatile
    var degraded: Boolean = false

    @Volatile
    var degradedAt: Long = 0L

    @Volatile
    var degradedReason: String? = null

    /** 对话触发的重连，持有 [lifecycleMutex] 时发起 */
    @Volatile
    var recoveryJob: Job? = null

    @Volatile
    var recoveryStartedAtMs: Long? = null

    /** 上次有对话等到超时仍没连上的时间，连上后清空；[RECOVERY_WAIT_RETRY_MS] 内后面的对话不再等待 */
    @Volatile
    var recoveryWaitTimedOutAtMs: Long? = null

    /** 降级后客户端可能还留着，但工具已经摘除，不能当作可用的连接 */
    val isConnected: Boolean get() = client != null && !degraded

    private val operations = ConcurrentHashMap.newKeySet<Job>()
    private val configSensitiveOperations = ConcurrentHashMap.newKeySet<Job>()

    fun trackOperation(job: Job, cancelOnConfigChange: Boolean = false) {
        operations += job
        if (cancelOnConfigChange) configSensitiveOperations += job
        job.invokeOnCompletion {
            operations -= job
            configSensitiveOperations -= job
        }
    }

    /** 连接参数变了：只放弃自动恢复/重连和同步这类旧参数上的等待，不打断调用方正在发起的建连 */
    fun abandonConnecting(currentJob: Job? = null) {
        listOf(recoveryJob, reconnectJob).forEach { if (it !== currentJob) it?.cancel() }
        configSensitiveOperations.toList().forEach { if (it !== currentJob) it.cancel() }
        recoveryStartedAtMs = null
        recoveryWaitTimedOutAtMs = null
    }

    /** 会话被移除或停用：连调用方正在进行的建连也一起取消，避免一直占着会话锁 */
    fun cancelOperations(currentJob: Job? = null) {
        operations.toList().forEach { if (it !== currentJob) it.cancel() }
    }
}

private sealed interface ConnectResult {
    data object Success : ConnectResult

    /** 会话已被移除 */
    data object Removed : ConnectResult

    /** 连上了，但连接参数在建连期间变了 */
    data object Outdated : ConnectResult
    data object NeedsAuthorization : ConnectResult
    data object Failed : ConnectResult
}

internal class McpClientUnavailableException(message: String) : IllegalStateException(message)
internal class McpAuthorizationRequiredException : IllegalStateException("MCP authorization required")

private class OutdatedConnectionException : Exception()

/** 建连和授权探测的时限，以及断线重连的等待时间 */
internal data class McpConnectionPolicy(
    val connectTimeout: Duration = MCP_CONNECT_TIMEOUT,
    val authProbeTimeout: Duration = MCP_AUTH_PROBE_TIMEOUT,
    val reconnectDelay: (attempt: Int) -> Duration = ::reconnectBackoff,
)

/**
 * MCP 连接运行时注册表。
 *
 * 每个 serverId 对应一个 [McpSession]。连接与同步归会话所有：整段操作在 appScope 里持会话锁执行，
 * 调用方只等待结果，调用方取消只停止等待，操作照常结束并写下真实状态。
 * 连接是否可用只看 connectedConfig 是否为空。
 */
internal class McpSessionRegistry(
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    private val transportFactory: McpTransportFactory,
    private val oauthCoordinator: McpOAuthCoordinator,
    private val statusStore: McpStatusStore,
    private val toolCatalog: McpToolCatalog? = null,
    private val routerLogger: ToolRouterLogger? = null,
    private val policy: McpConnectionPolicy = McpConnectionPolicy(),
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
    private val reconnectDelayMs: ((attempt: Int) -> Long)? = null,
) {
    private val sessions = ConcurrentHashMap<Uuid, McpSession>()

    fun getClient(configId: Uuid): Client? = sessions[configId]?.client

    fun isConnected(configId: Uuid): Boolean = sessions[configId]?.isConnected == true

    fun getStatus(configId: Uuid): Flow<McpStatus> = statusStore.get(configId)

    fun reconcile(configs: List<McpServerConfig>) {
        val activeConfigs = configs
            .filter { it.commonOptions.enable && it.commonOptions.name.isNotBlank() }
            .associateBy { it.id }

        (sessions.keys - activeConfigs.keys).forEach { configId ->
            detach(configId)?.let { appScope.launch { closeSession(it) } }
        }

        activeConfigs.values.forEach { newConfig ->
            val existing = sessions[newConfig.id]
            if (existing == null) {
                val session = McpSession(newConfig)
                if (sessions.putIfAbsent(newConfig.id, session) == null) {
                    val revision = session.configRevision
                    appScope.launch { addClientInternal(newConfig, expectedRevision = revision) }
                }
                return@forEach
            }

            val previousConfig = existing.config
            val mustReconnect = !hasSameConnectionParameters(previousConfig, newConfig)
            existing.config = newConfig
            if (mustReconnect) existing.configRevision += 1
            // 后台任务自己刷新令牌也会走到这里，只换了令牌时不能取消它
            if (!hasSameConnectionParameters(previousConfig.withoutOAuth(), newConfig.withoutOAuth())) {
                existing.abandonConnecting()
            }
            if (mustReconnect) {
                val revision = existing.configRevision
                appScope.launch { addClientInternal(newConfig, expectedRevision = revision) }
            }
        }
    }

    suspend fun callTool(
        serverId: Uuid,
        toolName: String,
        args: JsonObject,
        requireReadOnly: Boolean = false,
    ): CallToolResult {
        val session = sessions[serverId]
            ?: throw McpClientUnavailableException("No MCP session for server $serverId")
        // 刷新会让旧的 refresh token 失效，不能因调用方取消而丢掉刚换来的令牌
        val freshConfig = runDetached { oauthCoordinator.ensureFreshToken(session.config) }
        if (!hasSameConnectionParameters(session.connectedConfig, freshConfig)) {
            addClient(freshConfig)
        }

        val config = session.connectedConfig
            ?: throw McpClientUnavailableException("MCP client $serverId is not connected")
        val sdkClient = session.client
            ?: throw McpClientUnavailableException("MCP client $serverId is not connected")
        // Refreshing a token may have reconnected and replaced the tool list since widget admission.
        if (requireReadOnly) {
            val latest = settingsStore.settingsFlow.value.mcpServers.singleOrNull { it.id == serverId }
            val tool = toolCatalog?.getTools(serverId)?.singleOrNull { it.name == toolName }
            // A failed token refresh returns the old configuration. A live session alone is not authorization.
            val status = statusStore.status.value[serverId]
            if (status == McpStatus.NeedsAuthorization || status == McpStatus.Authorizing ||
                latest?.commonOptions?.oauth?.needsAuthorization(System.currentTimeMillis()) == true
            ) {
                throw McpAuthorizationRequiredException()
            }
            check(
                tool != null && tool.enable && !tool.needsApproval && tool.readOnly &&
                    latest?.commonOptions?.enable == true && hasSameConnectionParameters(latest, config) &&
                    status == McpStatus.Connected && session.isConnected && session.client === sdkClient &&
                    isRegistered(session)
            ) { "Read-only MCP tool is no longer available" }
        }
        Log.i(TAG, "Calling tool $toolName on $serverId (${config.commonOptions.name})")
        return try {
            sdkClient.callTool(
                request = CallToolRequest(
                    params = CallToolRequestParams(name = toolName, arguments = args),
                ),
                options = RequestOptions(timeout = 120.seconds),
            )
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            // 调用方仍在运行时的取消来自 SDK 内部断开，转成普通错误交给模型，生成不能就此静默结束
            if (e is CancellationException) {
                throw IOException("MCP connection closed while calling $toolName", e)
            }
            if (probeAuthorization(config, e)) {
                // 探测期间可能已经重连成功，旧客户端的失败不能盖掉新连接的状态
                statusStore.updateIf(serverId, McpStatus.NeedsAuthorization) {
                    it != McpStatus.Authorizing && isRegistered(session) && session.client === sdkClient
                }
            }
            throw e
        }
    }

    suspend fun addClient(configInput: McpServerConfig) {
        addClientInternal(configInput, expectedRevision = null, auto = false)
    }

    private suspend fun addClientInternal(
        configInput: McpServerConfig,
        expectedRevision: Long?,
        auto: Boolean = false,
    ) {
        // SettingsStore 是配置真源。旧任务排队后可能晚于新配置执行，不能再写回旧快照。
        val desiredConfig = settingsStore.settingsFlow.value.mcpServers.find { it.id == configInput.id }
        if (desiredConfig == null) {
            removeClient(configInput)
            return
        }
        if (!desiredConfig.commonOptions.enable || desiredConfig.commonOptions.name.isBlank()) {
            removeClient(desiredConfig)
            return
        }

        val session = sessions.computeIfAbsent(desiredConfig.id) { McpSession(desiredConfig) }
        if (expectedRevision != null && session.configRevision != expectedRevision) return
        session.config = desiredConfig
        connect(session, expectedRevision = expectedRevision, auto = auto)
    }

    /**
     * 授权成功后重新建连。令牌可能与原来相同，此时参数没变，不会由配置变化触发，状态也没有别处来收尾；
     * 配置变化触发的连接若已先完成，则沿用它
     */
    suspend fun connectAfterAuthorization(config: McpServerConfig) {
        // 授权到此结束，之后的状态由建连写
        statusStore.updateIf(config.id, McpStatus.Connecting) { it == McpStatus.Authorizing }
        val session = sessions[config.id] ?: return addClient(config)
        runDetached(session) {
            session.lifecycleMutex.withLock {
                if (!statusStore.isConnected(config.id)) session.connectedConfig = null
                connectLocked(session)
            }
        }
    }

    suspend fun removeClient(config: McpServerConfig) {
        // 恢复任务发现服务器已停用时也会走到这里，取消自己会让后面的关闭和清理中断
        val session = detach(config.id, currentJob = currentCoroutineContext().job)
        // 关闭要等进行中的操作结束，同样不随调用方取消
        session?.let { runDetached { closeSession(it) } }
    }

    suspend fun syncAll() {
        coroutineScope {
            sessions.values.toList().forEach { session ->
                launch {
                    runDetached(session, cancelOnConfigChange = true) {
                        session.lifecycleMutex.withLock { syncLocked(session) }
                    }
                }
            }
        }
    }

    /** 忽略配置是否变化，关闭当前连接并按已保存配置重新建连、重新拉取工具列表 */
    suspend fun forceRefresh(serverId: Uuid) {
        val session = sessions[serverId] ?: return
        runDetached(session, cancelOnConfigChange = true) {
            session.lifecycleMutex.withLock {
                if (!isRegistered(session)) return@withLock
                stopReconnect(session)
                session.recoveryJob?.cancel()
                session.recoveryJob = null
                dropClient(session)
                connectLocked(session)
            }
        }
    }

    /**
     * 每轮对话盘点工具前调用：断开的服务器各在后台重连一次，最多等 [RECOVERY_WAIT] 让这一轮就能用上。
     * 自动重连还在退避的服务器除外：不提前重连也不等，留给自动重连按计划继续
     *
     * 连接归 appScope 所有，等待超时或调用方取消都不会打断它，连上后工具从下一轮起可用
     */
    suspend fun recoverDisconnected(serverIds: Collection<Uuid>) = coroutineScope {
        serverIds.mapNotNull { sessions[it] }.filterNot { it.isConnected }.forEach { session ->
            startRecovery(session)
            launch { awaitRecovery(session) }
        }
    }

    private fun startRecovery(session: McpSession) {
        // 锁被占用说明正在连接或同步，不重复发起
        if (!session.lifecycleMutex.tryLock()) return
        try {
            if (session.isConnected || session.reconnectJob?.isActive == true) return
            val status = statusStore.status.value[session.config.id]
            if (status == McpStatus.NeedsAuthorization || status == McpStatus.Authorizing) return
            val now = elapsedRealtimeMs()
            val startedAt = session.recoveryStartedAtMs
            if (startedAt != null && now - startedAt < RECOVERY_COOLDOWN_MS) return

            session.recoveryStartedAtMs = now
            session.recoveryJob = appScope.launch {
                addClientInternal(session.config, expectedRevision = null, auto = true)
            }
        } finally {
            session.lifecycleMutex.unlock()
        }
    }

    private suspend fun awaitRecovery(session: McpSession) {
        val timedOutAt = session.recoveryWaitTimedOutAtMs
        if (timedOutAt != null && elapsedRealtimeMs() - timedOutAt < RECOVERY_WAIT_RETRY_MS) return
        val finished = withTimeoutOrNull(RECOVERY_WAIT) {
            session.recoveryJob?.join()
            // 首次连接等别处发起的连接在进行时一直持有会话锁，拿到锁就说明它结束了；退避期间没人持锁，不会等
            session.lifecycleMutex.withLock { }
        }
        if (finished == null && !session.isConnected) session.recoveryWaitTimedOutAtMs = elapsedRealtimeMs()
    }

    /**
     * 会话已被移除，或设置里的连接参数已经不同：用 [config] 的连接不能再写状态、配置和工具目录，由新会话或新配置的连接来写。
     * 令牌会在连接途中刷新，只换了令牌不算
     */
    private fun isStale(session: McpSession, config: McpServerConfig): Boolean {
        val latest = settingsStore.settingsFlow.value.mcpServers.find { it.id == config.id }
        return sessions[config.id] !== session ||
            !hasSameConnectionParameters(latest?.withoutOAuth(), config.withoutOAuth())
    }

    /**
     * 先移出注册表并清掉状态，再由调用方排队 closeSession。进行中的操作持有会话锁，写状态都要求会话仍在表里，
     * 结束时发现已被移除就关闭刚建的客户端；closeSession 随后拿到锁，关闭会话里留下的旧客户端
     */
    private fun detach(configId: Uuid, currentJob: Job? = null): McpSession? {
        val session = sessions.remove(configId)
        session?.abandonConnecting(currentJob)
        session?.cancelOperations(currentJob)
        toolCatalog?.removeServer(configId)
        oauthCoordinator.forget(configId)
        statusStore.remove(configId)
        return session
    }

    private suspend fun <T> runDetached(
        session: McpSession? = null,
        cancelOnConfigChange: Boolean = false,
        block: suspend () -> T,
    ): T {
        val job = appScope.async(Dispatchers.IO) { block() }
        session?.trackOperation(job, cancelOnConfigChange = cancelOnConfigChange)
        return job.await()
    }

    private suspend fun connect(
        session: McpSession,
        expectedRevision: Long? = null,
        auto: Boolean = false,
    ): ConnectResult {
        while (true) {
            try {
                return runDetached(session, cancelOnConfigChange = auto) {
                    session.lifecycleMutex.withLock {
                        if (expectedRevision != null && session.configRevision != expectedRevision) {
                            ConnectResult.Outdated
                        } else {
                            connectLocked(session, expectedRevision)
                        }
                    }
                }
            } catch (e: CancellationException) {
                // 调用方取消要原样抛出；后台自动任务或配置变化丢弃旧连接后停止，不再重复连旧配置
                currentCoroutineContext().ensureActive()
                if (auto) return ConnectResult.Outdated
                if (expectedRevision != null) return ConnectResult.Outdated
                if (!isRegistered(session)) return ConnectResult.Removed
            }
        }
    }

    private suspend fun connectLocked(
        session: McpSession,
        expectedRevision: Long? = null,
    ): ConnectResult {
        if (!isRegistered(session)) return ConnectResult.Removed
        if (expectedRevision != null && session.configRevision != expectedRevision) return ConnectResult.Outdated
        if (!session.degraded &&
            hasSameConnectionParameters(session.connectedConfig, latestConfig(session))
        ) {
            // 刷新途中改了地址又改回来时，过期的刷新不写状态，由这里补上
            writeProgress(session, McpStatus.Connected)
            return ConnectResult.Success
        }

        writeProgress(session, McpStatus.Connecting)
        // 先关旧连接再建新的，有的 SSE 服务器只允许一条连接
        dropClient(session)
        // 每次重来都对应一次外部的参数变化：attemptConnect 用的是刷新令牌之后的配置，自己刷新不算变化
        while (true) {
            val result = attemptConnect(session, expectedRevision)
            when (result) {
                ConnectResult.Outdated -> {
                    if (expectedRevision != null && session.configRevision != expectedRevision) {
                        return ConnectResult.Outdated
                    }
                }
                else -> return result
            }
        }
    }

    private suspend fun attemptConnect(
        session: McpSession,
        expectedRevision: Long? = null,
    ): ConnectResult {
        var transport: AbstractTransport? = null
        val closed = AtomicBoolean(false)
        return try {
            val (sdkClient, config) = withTimeoutOrNull(policy.connectTimeout) {
                val requestedConfig = latestConfig(session)
                val config = oauthCoordinator.ensureFreshToken(requestedConfig)
                // 令牌刷新期间地址/配置已变或会话已移除：不要再用旧地址建连
                if (isStale(session, config)) throw OutdatedConnectionException()
                if (expectedRevision != null && session.configRevision != expectedRevision) {
                    throw OutdatedConnectionException()
                }
                val sdkClient = createSdkClient(config)
                val newTransport = transportFactory.create(config).also { transport = it }
                installTransportCallbacks(config, sdkClient, newTransport, closed)
                sdkClient.connect(newTransport)
                syncTools(session, sdkClient, config)
                sdkClient to config
            } ?: throw IOException("连接超时：服务器在 ${policy.connectTimeout.inWholeSeconds} 秒内没有完成连接")

            val latestConfig = latestConfig(session)
            if (!isRegistered(session) ||
                (expectedRevision != null && session.configRevision != expectedRevision) ||
                !hasSameConnectionParameters(config, latestConfig)
            ) {
                closeClient(sdkClient, config.commonOptions.name)
                return if (isRegistered(session)) ConnectResult.Outdated else ConnectResult.Removed
            }
            // callTool 不持锁，先读 connectedConfig 再读 client，这里按相反顺序写
            session.client = sdkClient
            // 采用之后的断线由回调安排重连，采用之前的要在这里发现；先写 client 再检查，与回调的顺序相反，不会两边都漏
            if (closed.get()) throw IOException("连接在建立完成前已断开")
            session.connectedConfig = latestConfig
            stopReconnect(session)
            session.recoveryWaitTimedOutAtMs = null
            recoverSession(session, latestConfig, toolCatalog?.getTools(latestConfig.id)?.size ?: 0)
            writeStatus(session, McpStatus.Connected)
            Log.i(TAG, "Connected MCP server ${config.id} (${config.commonOptions.name})")
            ConnectResult.Success
        } catch (e: OutdatedConnectionException) {
            return if (isRegistered(session)) ConnectResult.Outdated else ConnectResult.Removed
        } catch (e: Exception) {
            // 操作不随调用方取消，这里的任何异常（含 SDK 内部的取消和超时）都是连接失败
            session.client = null
            // 传输 start 完成前客户端还没持有它，关闭客户端关不到，所以直接关传输
            transport?.let { closeTransport(it, session.config.commonOptions.name) }
            currentCoroutineContext().ensureActive()
            RedactedLog.e(TAG, "Failed to connect MCP server ${session.config.id}", e)
            // 传输都没建出来（如请求头不合法）说明没联系过服务器，与授权无关
            val errorConfig = latestConfig(session)
            val needsAuthorization = transport != null && probeAuthorization(errorConfig, e)
            if (isRegistered(session)) {
                degradeSession(
                    session,
                    errorConfig,
                    if (needsAuthorization) "needs_authorization" else "connect_failed",
                )
            }
            if (needsAuthorization) {
                // 重试解决不了授权，留着计时会打断用户随后的授权
                stopReconnect(session)
                settleConnecting(session, McpStatus.NeedsAuthorization)
                ConnectResult.NeedsAuthorization
            } else {
                settleConnecting(session, McpStatus.Error.from(e))
                ConnectResult.Failed
            }
        }
    }

    /** 重新拉取工具列表；连接不可用，或同步后发现连接参数变了时改为重新建连。时限由 SDK 的请求超时保证 */
    private suspend fun syncLocked(session: McpSession) {
        if (!isRegistered(session)) return
        val sdkClient = session.client
        val connectedConfig = session.connectedConfig
        // 同步失败降级后的连接不能复用，下一次同步直接重建
        if (!session.isConnected || sdkClient == null || connectedConfig == null) {
            connectLocked(session)
            return
        }

        writeProgress(session, McpStatus.Connecting)
        try {
            val synced = syncTools(session, sdkClient, connectedConfig)
            if (!isRegistered(session)) return
            if (!synced) {
                // 同步期间连接参数变了：旧结果不写，按最新配置重连；会话被移除则到此为止
                val latestConfig = latestConfig(session)
                if (!hasSameConnectionParameters(connectedConfig, latestConfig)) connectLocked(session)
                return
            }
            val latestConfig = latestConfig(session)
            if (hasSameConnectionParameters(connectedConfig, latestConfig)) {
                session.connectedConfig = latestConfig
                recoverSession(session, latestConfig, toolCatalog?.getTools(latestConfig.id)?.size ?: 0)
                settleConnecting(session, McpStatus.Connected)
            } else {
                connectLocked(session)
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            RedactedLog.e(TAG, "Failed to sync MCP server ${session.config.id}", e)
            if (isRegistered(session)) degradeSession(session, session.config, "tool_sync_failed")
            val needsAuthorization = probeAuthorization(connectedConfig, e)
            settleConnecting(
                session,
                if (needsAuthorization) McpStatus.NeedsAuthorization else McpStatus.Error.from(e),
            )
        }
    }

    private suspend fun probeAuthorization(config: McpServerConfig, error: Throwable): Boolean =
        withTimeoutOrNull(policy.authProbeTimeout) { oauthCoordinator.needsAuthorization(config, error) } == true

    private fun isRegistered(session: McpSession): Boolean = sessions[session.config.id] === session

    /** 设置里当前的配置，是建连和同步的依据；已从设置删除时退回会话最后见到的，会话随后会被移除 */
    private fun latestConfig(session: McpSession): McpServerConfig =
        settingsStore.settingsFlow.value.mcpServers.find { it.id == session.config.id } ?: session.config

    private fun writeStatus(session: McpSession, status: McpStatus) {
        statusStore.updateIf(session.config.id, status) { isRegistered(session) }
    }

    /** 写连上之前的状态。授权进行中不改写：Authorizing 只由授权流程结束，或因连接成功而结束 */
    private fun writeProgress(session: McpSession, status: McpStatus) {
        statusStore.updateIf(session.config.id, status) { current ->
            current != McpStatus.Authorizing && isRegistered(session)
        }
    }

    /** 结束本次写下的 Connecting；期间授权流程写入的状态（如取消授权）保持不动 */
    private fun settleConnecting(session: McpSession, status: McpStatus) {
        statusStore.updateIf(session.config.id, status) { current ->
            current == McpStatus.Connecting && isRegistered(session)
        }
    }

    /** R38.2 #5：tools/list 发现结果只写入独立声明层，不回写 Settings.mcpServers。结果已过期时不写，返回 false */
    private suspend fun syncTools(
        session: McpSession,
        sdkClient: Client,
        connectionConfig: McpServerConfig,
    ): Boolean {
        val serverTools = sdkClient.listTools().tools
        if (isStale(session, connectionConfig)) return false
        Log.i(TAG, "Synced ${serverTools.size} tools from ${connectionConfig.id}")
        val discovered = mergeTools(emptyList(), serverTools)
        toolCatalog?.replaceServerTools(connectionConfig.id, discovered)
        return true
    }

    private fun installTransportCallbacks(
        config: McpServerConfig,
        sdkClient: Client,
        transport: AbstractTransport,
        closed: AtomicBoolean,
    ) {
        transport.onClose {
            closed.set(true)
            Log.i(TAG, "Transport closed for ${config.id} (${config.commonOptions.name})")
            requestReconnect(config.id, sdkClient, reason = "transport_closed")
        }
        transport.onError { error ->
            RedactedLog.e(TAG, "Transport error for ${config.id}: ${error.message}")
            if (isConnectionLoss(error)) {
                requestReconnect(config.id, sdkClient, reason = "transport_error")
            }
        }
    }

    /** 单 server 降级：整族摘除并写一条 mcp_degraded；同一轮故障只记一次。 */
    private fun degradeSession(session: McpSession, config: McpServerConfig, reason: String) {
        val removed = toolCatalog?.removeServer(config.id).orEmpty()
        if (!session.degraded) {
            val now = System.currentTimeMillis()
            session.degraded = true
            session.degradedAt = now
            session.degradedReason = reason
            routerLogger?.logMcpDegraded(
                serverId = config.id,
                serverName = config.commonOptions.name,
                reason = reason,
                removedTools = removed,
            )
        }
    }

    /** 降级恢复下半联：仅对已降级过的 server 写 mcp_recovered，并带恢复耗时。 */
    private fun recoverSession(session: McpSession, config: McpServerConfig, registeredCount: Int) {
        if (!session.degraded) return
        val durationMs = (System.currentTimeMillis() - session.degradedAt).coerceAtLeast(0L)
        val reason = session.degradedReason ?: "unknown"
        session.degraded = false
        session.degradedAt = 0L
        session.degradedReason = null
        routerLogger?.logMcpRecovered(
            serverId = config.id,
            serverName = config.commonOptions.name,
            degradedReason = reason,
            recoveredAfterMs = durationMs,
            registeredCount = registeredCount,
        )
    }

    /**
     * 断线时把连接标为不可用并安排重连。只管已被会话采用的客户端，且在回调发生时就判断：
     * 建连期间的错误（如服务器拒绝新版协议探测）由建连操作自己决定成败，等拿到锁再看就会误当成连上之后的断线。
     * 重复的 onError/onClose 通知只处理第一次；
     * 客户端留到下次建连开始时再关，在那之前进行中的调用仍可能收到结果
     */
    private fun requestReconnect(configId: Uuid, sourceClient: Client, reason: String = "transport_closed") {
        if (sessions[configId]?.client !== sourceClient) return
        appScope.launch {
            val session = sessions[configId] ?: return@launch
            session.lifecycleMutex.withLock {
                if (sessions[configId] !== session || session.client !== sourceClient) return@withLock
                if (session.connectedConfig == null) return@withLock
                // 同步/建连进行中状态是 Connecting，失败由操作自己写状态；授权期间断线仍允许自动重连
                val status = statusStore.status.value[configId]
                if (status == McpStatus.Connecting || status is McpStatus.Error ||
                    status == McpStatus.NeedsAuthorization
                ) {
                    return@withLock
                }
                session.connectedConfig = null
                degradeSession(session, session.config, reason)
                scheduleReconnect(session)
            }
        }
    }

    // 持会话锁调用。重连任务只负责计时：到点后发起连接操作并等待结果，取消任务只会取消等待
    private suspend fun scheduleReconnect(session: McpSession) {
        val attempt = session.reconnectAttempt + 1
        if (attempt > MAX_RECONNECT_ATTEMPTS) {
            dropClient(session)
            stopReconnect(session)
            writeProgress(session, McpStatus.Error.from("连接断开，已达最大重连次数"))
            return
        }

        session.reconnectAttempt = attempt
        writeProgress(session, McpStatus.Reconnecting(attempt, MAX_RECONNECT_ATTEMPTS))
        session.reconnectJob?.cancel()
        session.reconnectJob = appScope.launch {
            delay(reconnectDelay(attempt))
            if (connect(session, auto = true) != ConnectResult.Failed) return@launch
            val timer = currentCoroutineContext().job
            session.lifecycleMutex.withLock {
                if (session.reconnectJob === timer && session.connectedConfig == null) scheduleReconnect(session)
            }
        }
    }

    // 持会话锁调用
    private fun stopReconnect(session: McpSession) {
        session.reconnectJob?.cancel()
        session.reconnectJob = null
        session.reconnectAttempt = 0
    }

    private fun reconnectDelay(attempt: Int): Duration =
        reconnectDelayMs?.invoke(attempt)?.milliseconds ?: policy.reconnectDelay(attempt)

    private suspend fun closeSession(session: McpSession) = withContext(Dispatchers.IO) {
        session.lifecycleMutex.withLock {
            stopReconnect(session)
            dropClient(session)
            // 等进行中的连接结束后再清状态和工具，它可能刚好在移除时写入；已重新启用的归新会话管
            val configId = session.config.id
            if (sessions[configId] == null) {
                toolCatalog?.removeServer(configId)
                statusStore.remove(configId)
            }
        }
    }

    // 持会话锁调用
    private suspend fun dropClient(session: McpSession) {
        val sdkClient = session.client
        session.connectedConfig = null
        session.client = null
        sdkClient?.let { closeClient(it, session.config.commonOptions.name) }
    }

    // 关闭常在失败或移除路径上执行，不能被取消打断
    private suspend fun closeClient(client: Client, serverName: String) = withContext(NonCancellable) {
        runCatching { client.close() }
            .onFailure { RedactedLog.w(TAG, "Failed to close MCP client $serverName", it) }
    }

    private suspend fun closeTransport(transport: AbstractTransport, serverName: String) =
        withContext(NonCancellable) {
            runCatching { transport.close() }
                .onFailure { RedactedLog.w(TAG, "Failed to close MCP transport $serverName", it) }
        }

    private fun createSdkClient(config: McpServerConfig): Client = Client(
        clientInfo = Implementation(name = config.commonOptions.name, version = "1.0")
    )

    // 解不出的消息（IllegalArgumentException，含它的子类 SerializationException）只影响它自己，连接仍在；
    // 独立的 GET 事件流放弃重试时，请求仍可走 POST
    private fun isConnectionLoss(error: Throwable): Boolean =
        error !is IllegalArgumentException && !isSseStreamGiveUpError(error)

    private fun isSseStreamGiveUpError(error: Throwable): Boolean {
        val message = generateSequence(error) { it.cause }
            .mapNotNull { it.message }
            .joinToString(" ")
        return message.contains("Maximum reconnection attempts exceeded", ignoreCase = true)
    }
}

private fun reconnectBackoff(attempt: Int): Duration {
    val exponentialDelay = BASE_RECONNECT_DELAY_MS * (1L shl (attempt - 1).coerceAtMost(10))
    return exponentialDelay.coerceAtMost(MAX_RECONNECT_DELAY_MS).milliseconds
}

private fun McpServerConfig.withoutOAuth() = clone(commonOptions = commonOptions.copy(oauth = null))
