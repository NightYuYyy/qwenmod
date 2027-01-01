package me.rerere.rikkahub.data.ai.mcp

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.sse.SSE
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.oauth.OAuthHttpClient
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.tools.selector.ToolRouterLogger
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

/** 断开的服务器在下一轮对话盘点工具时恢复；用真实的注册表和 HTTP 传输，服务器由拦截器应答 */
@OptIn(ExperimentalCoroutinesApi::class)
class McpSessionRecoveryTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val temporary = TemporaryFolder()

    // AppScope 跑在 Main 上，JVM 测试里换成单线程
    private val mainExecutor = PausableExecutor()

    init {
        Dispatchers.setMain(mainExecutor.asCoroutineDispatcher())
    }

    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val appScope = AppScope()
    private val statusStore = McpStatusStore()
    private val servers = ConcurrentHashMap<String, FakeMcpServer>()
    private val okHttp = OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain -> servers.getValue(chain.request().url.host).intercept(chain) })
        .build()
    private val httpClient = HttpClient(OkHttp) {
        engine { preconfigured = okHttp }
        install(SSE)
    }

    @Volatile
    private var nowMs = 1_000_000L

    private var reconnectDelayMs: (attempt: Int) -> Long = { 1_000L }

    // 失败后用来判断是否需要授权的探测，默认服务器没有公布授权信息
    private var authorizationMetadata: (Interceptor.Chain) -> Response = { throw IOException("no metadata") }

    private val expiredOAuth = McpOAuthState(
        enabled = true,
        clientId = "client",
        tokenEndpoint = "http://auth.test/token",
        accessToken = "old",
        refreshToken = "refresh",
        expiresAt = 1L,
    )

    // 设置写盘时执行，写盘跑在修改设置的协程里
    private var onSettingsWritten: () -> Unit = {}
    private lateinit var store: SettingsStore
    private lateinit var catalog: McpToolCatalog
    private lateinit var registry: McpSessionRegistry

    @After
    fun tearDown() = runBlocking {
        // 取消请求后 SDK 还会发一条通知并等它完成，服务器不应答就关不掉
        servers.values.forEach { it.release() }
        appScope.coroutineContext.job.cancelAndJoin()
        storeScope.coroutineContext.job.cancelAndJoin()
        Dispatchers.resetMain()
        mainExecutor.shutdown()
        httpClient.close()
    }

    @Test
    fun `widget does not send a tool call when OAuth refresh leaves an expired token`() = runBlocking {
        val server = start(FakeMcpServer("demo", oauth = expiredOAuth, readOnly = true)).single()
        awaitStatus(server) { it == McpStatus.Connected }
        val result = runCatching {
            registry.callTool(server.id, server.toolName, JsonObject(emptyMap()), requireReadOnly = true)
        }
        assertEquals(0, server.toolCalls.value)
        assertTrue(result.exceptionOrNull() is McpAuthorizationRequiredException)

        authorizationMetadata = ::newToken
        registry.callTool(server.id, server.toolName, JsonObject(emptyMap()), requireReadOnly = true)
        assertEquals(1, server.toolCalls.value)
        assertEquals("new", store.settingsFlow.value.mcpServers.single().commonOptions.oauth?.accessToken)
    }

    @Test
    fun `widget rechecks live permissions and authorization after reconnect`() = runBlocking {
        val server = start(FakeMcpServer("demo", FakeMcpServer.Mode.REFUSE, readOnly = true)).single()
        awaitFailure(server)
        server.mode = FakeMcpServer.Mode.UP
        registry.recoverDisconnected(listOf(server.id))
        assertConnectedTo(server)
        suspend fun call() = registry.callTool(
            server.id,
            server.toolName,
            JsonObject(emptyMap()),
            requireReadOnly = true
        )
        call()
        assertEquals(1, server.toolCalls.value)

        for (status in listOf(McpStatus.Authorizing, McpStatus.NeedsAuthorization)) {
            statusStore.update(server.id, status)
            assertTrue(runCatching { call() }.exceptionOrNull() is McpAuthorizationRequiredException)
        }
        statusStore.update(server.id, McpStatus.Connected)
        val tool = catalog.getTools(server.id).single()
        catalog.updatePreference(server.id, tool.copy(needsApproval = true))
        assertTrue(runCatching { call() }.isFailure)
        catalog.updatePreference(server.id, tool)
        server.readOnly = false
        registry.syncAll()
        assertTrue(runCatching { call() }.isFailure)
        assertEquals(1, server.toolCalls.value)
    }

    @Test
    fun `server unreachable at startup recovers on a later turn`() = runBlocking {
        val server = start(FakeMcpServer("demo", FakeMcpServer.Mode.REFUSE)).single()
        awaitFailure(server)

        server.mode = FakeMcpServer.Mode.UP
        registry.recoverDisconnected(listOf(server.id))

        assertEquals(listOf("search"), toolNames(server))
        assertEquals(McpStatus.Connected, status(server))
    }

    @Test
    fun `connection whose tool sync failed is rebuilt instead of reused`() = runBlocking {
        val server = start(FakeMcpServer("demo")).single()
        awaitStatus(server) { it == McpStatus.Connected }
        server.mode = FakeMcpServer.Mode.REFUSE
        registry.syncAll()
        assertEquals(emptyList<String>(), toolNames(server))

        server.mode = FakeMcpServer.Mode.UP
        registry.recoverDisconnected(listOf(server.id))

        assertEquals(listOf("search"), toolNames(server))
        assertEquals(McpStatus.Connected, status(server))
    }

    @Test
    fun `hanging server costs one bounded wait and does not block the others`() = runBlocking {
        val healthy = FakeMcpServer("healthy", FakeMcpServer.Mode.REFUSE)
        val dead = FakeMcpServer("dead", FakeMcpServer.Mode.REFUSE)
        start(healthy, dead)
        awaitFailure(healthy)
        awaitFailure(dead)

        healthy.mode = FakeMcpServer.Mode.UP
        dead.mode = FakeMcpServer.Mode.HANG
        withTimeout(10_000) { registry.recoverDisconnected(listOf(dead.id, healthy.id)) }

        assertEquals(listOf("search"), toolNames(healthy))
        assertEquals(emptyList<String>(), toolNames(dead))
        // 后台连接还在继续，后面的轮次既不重复发起，也不再为它等待
        val attempts = dead.connectAttempts.value
        val waitedMs = virtualTimeOf { registry.recoverDisconnected(listOf(dead.id, healthy.id)) }
        assertEquals(0L, waitedMs)
        assertEquals(attempts, dead.connectAttempts.value)

        dead.release()
        awaitStatus(dead) { it == McpStatus.Connected }
        assertEquals(listOf("search"), toolNames(dead))
    }

    @Test
    fun `several hanging servers share one bounded wait`() = runBlocking {
        val hanging = start(
            FakeMcpServer("first", FakeMcpServer.Mode.REFUSE),
            FakeMcpServer("second", FakeMcpServer.Mode.REFUSE),
            FakeMcpServer("third", FakeMcpServer.Mode.REFUSE),
        )
        hanging.forEach { awaitFailure(it) }
        hanging.forEach { it.mode = FakeMcpServer.Mode.HANG }

        assertEquals(2_000L, virtualTimeOf { registry.recoverDisconnected(hanging.map { it.id }) })
    }

    @Test
    fun `server that timed out is waited for again only after five minutes`() = runBlocking {
        val server = start(FakeMcpServer("demo", FakeMcpServer.Mode.REFUSE)).single()
        awaitFailure(server)
        server.mode = FakeMcpServer.Mode.HANG
        assertEquals(2_000L, virtualTimeOf { registry.recoverDisconnected(listOf(server.id)) })

        nowMs += 5 * 60_000 - 1
        assertEquals(0L, virtualTimeOf { registry.recoverDisconnected(listOf(server.id)) })
        nowMs += 1
        assertEquals(2_000L, virtualTimeOf { registry.recoverDisconnected(listOf(server.id)) })
        assertEquals(0L, virtualTimeOf { registry.recoverDisconnected(listOf(server.id)) })
    }

    @Test
    fun `connecting makes later turns wait again right away`() = runBlocking {
        val server = start(FakeMcpServer("demo", FakeMcpServer.Mode.REFUSE)).single()
        awaitFailure(server)
        server.mode = FakeMcpServer.Mode.HANG
        assertEquals(2_000L, virtualTimeOf { registry.recoverDisconnected(listOf(server.id)) })
        server.release()
        awaitStatus(server) { it == McpStatus.Connected }

        server.mode = FakeMcpServer.Mode.REFUSE
        registry.syncAll()
        server.mode = FakeMcpServer.Mode.HANG
        nowMs += 10_000

        assertEquals(2_000L, virtualTimeOf { registry.recoverDisconnected(listOf(server.id)) })
    }

    @Test
    fun `server given up by automatic reconnect recovers on the next turn`() = runBlocking {
        reconnectDelayMs = { 1L }
        val server = start(FakeMcpServer("demo")).single()
        awaitStatus(server) { it == McpStatus.Connected }
        disconnectUntilGivenUp(server)
        assertEquals(1 + 5, server.connectAttempts.value)
        assertEquals(emptyList<String>(), toolNames(server))

        server.mode = FakeMcpServer.Mode.UP
        registry.recoverDisconnected(listOf(server.id))

        assertEquals(listOf("search"), toolNames(server))
        assertEquals(McpStatus.Connected, status(server))
    }

    @Test
    fun `disconnect after a cancelled sync is still noticed`() = runBlocking {
        reconnectDelayMs = { 1L }
        val server = start(FakeMcpServer("demo")).single()
        awaitStatus(server) { it == McpStatus.Connected }
        server.mode = FakeMcpServer.Mode.HANG
        val sync = launch(Dispatchers.Default) { registry.syncAll() }
        withTimeout(10_000) { server.listRequests.first { it == 2 } }
        sync.cancel()
        server.release()
        sync.join()
        awaitBackgroundWork()
        assertEquals(McpStatus.Connected, status(server))
        assertEquals(listOf("search"), toolNames(server))
        assertEquals(1, server.connectAttempts.value)

        disconnectUntilGivenUp(server)
        server.mode = FakeMcpServer.Mode.UP
        registry.recoverDisconnected(listOf(server.id))

        assertEquals(listOf("search"), toolNames(server))
        assertEquals(McpStatus.Connected, status(server))
    }

    @Test
    fun `retry queued behind a successful connection does not tear it down`() = runBlocking {
        val server = start(FakeMcpServer("demo")).single()
        awaitStatus(server) { it == McpStatus.Connected }
        server.mode = FakeMcpServer.Mode.REFUSE
        runCatching { registry.callTool(server.id, "search", JsonObject(emptyMap())) }
        awaitStatus(server) { it is McpStatus.Reconnecting }
        server.mode = FakeMcpServer.Mode.HANG
        server.awaitAttempts(2)

        // 让这次重连失败并登记下一次重试，但重试停在主线程队列里不执行
        val inFlight = appScope.coroutineContext.job.children.toList()
        mainExecutor.pause()
        server.mode = FakeMcpServer.Mode.REFUSE
        while (inFlight.any { it.isActive }) mainExecutor.runNext()
        server.mode = FakeMcpServer.Mode.UP
        registry.addClient(server.config)
        assertEquals(McpStatus.Connected, status(server))

        mainExecutor.resume()
        awaitBackgroundWork()
        assertEquals(McpStatus.Connected, status(server))
        assertEquals(listOf("search"), toolNames(server))
        assertEquals(3, server.connectAttempts.value)
    }

    @Test
    fun `turn waits for a connection already in progress without starting another`() = runBlocking {
        val server = start(FakeMcpServer("demo", FakeMcpServer.Mode.HANG)).single()
        server.awaitAttempts(1)

        val turn = async(Dispatchers.Default) { registry.recoverDisconnected(listOf(server.id)) }
        server.release()
        turn.await()

        assertEquals(listOf("search"), toolNames(server))
        assertEquals(1, server.connectAttempts.value)
    }

    @Test
    fun `cancelling the turn stops waiting but keeps the background connection`() = runBlocking {
        val server = start(FakeMcpServer("demo", FakeMcpServer.Mode.REFUSE)).single()
        awaitFailure(server)
        val attempts = server.connectAttempts.value
        server.mode = FakeMcpServer.Mode.HANG

        val turn = launch(Dispatchers.Default) { registry.recoverDisconnected(listOf(server.id)) }
        server.awaitAttempts(attempts + 1)
        withTimeout(1_000) { turn.cancelAndJoin() }
        assertEquals(McpStatus.Connecting, status(server))

        server.release()
        awaitStatus(server) { it == McpStatus.Connected }
        assertEquals(listOf("search"), toolNames(server))
    }

    @Test
    fun `simultaneous turns and the cooldown share one attempt`() = runBlocking {
        val server = start(FakeMcpServer("demo", FakeMcpServer.Mode.REFUSE)).single()
        awaitFailure(server)
        val attempts = server.connectAttempts.value

        List(8) { async(Dispatchers.Default) { registry.recoverDisconnected(listOf(server.id)) } }.awaitAll()
        registry.recoverDisconnected(listOf(server.id))
        assertEquals(attempts + 1, server.connectAttempts.value)

        nowMs += 60_000
        registry.recoverDisconnected(listOf(server.id))
        assertEquals(attempts + 2, server.connectAttempts.value)
    }

    @Test
    fun `server waiting for authorization is left alone`() = runBlocking {
        authorizationMetadata = { jsonResponse(it, 200, """{"authorization_servers":["http://auth.test"]}""") }
        val server = start(FakeMcpServer("demo", FakeMcpServer.Mode.REFUSE)).single()
        awaitFailure(server) { it == McpStatus.NeedsAuthorization }
        val attempts = server.connectAttempts.value

        registry.recoverDisconnected(listOf(server.id))

        assertEquals(attempts, server.connectAttempts.value)
        assertEquals(McpStatus.NeedsAuthorization, status(server))
    }

    @Test
    fun `server in the middle of authorization is left alone`() = runBlocking {
        val server = start(FakeMcpServer("demo", FakeMcpServer.Mode.REFUSE)).single()
        awaitFailure(server)
        statusStore.update(server.id, McpStatus.Authorizing)
        val attempts = server.connectAttempts.value

        registry.recoverDisconnected(listOf(server.id))

        assertEquals(attempts, server.connectAttempts.value)
        assertEquals(McpStatus.Authorizing, status(server))
    }

    @Test
    fun `automatic reconnect in progress is not interrupted`() = runBlocking {
        val server = start(FakeMcpServer("demo")).single()
        awaitStatus(server) { it == McpStatus.Connected }
        server.mode = FakeMcpServer.Mode.REFUSE
        runCatching { registry.callTool(server.id, "search", JsonObject(emptyMap())) }
        awaitStatus(server) { it is McpStatus.Reconnecting }
        val attempts = server.connectAttempts.value

        registry.recoverDisconnected(listOf(server.id))

        assertEquals(attempts, server.connectAttempts.value)
        assertTrue(status(server) is McpStatus.Reconnecting)
        server.mode = FakeMcpServer.Mode.UP
        awaitStatus(server) { it == McpStatus.Connected }
        assertEquals(listOf("search"), toolNames(server))
    }

    @Test
    fun `disabled server is not connected`() = runBlocking {
        val server = FakeMcpServer("demo")
        start(server, enable = false)

        registry.recoverDisconnected(listOf(server.id))

        assertEquals(0, server.connectAttempts.value)
        assertEquals(McpStatus.Idle, status(server))
    }

    @Test
    fun `changing the address abandons the recovery stuck on the old one`() = runBlocking {
        val old = startStuckRecovery()
        val moved = register(FakeMcpServer("moved", id = old.id, toolName = "moved_search"))

        changeServers(old.config.copy(url = moved.config.url))

        awaitStatus(moved) { it == McpStatus.Connected }
        assertEquals(listOf("moved_search"), toolNames(moved))
    }

    @Test
    fun `next turn waits for the changed address`() = runBlocking {
        val old = startStuckRecovery()
        val moved = register(FakeMcpServer("moved", FakeMcpServer.Mode.HANG, id = old.id))

        changeServers(old.config.copy(url = moved.config.url))

        assertEquals(2_000L, virtualTimeOf { registry.recoverDisconnected(listOf(old.id)) })
    }

    @Test
    fun `cooldown of the old address does not hold back the changed one`() = runBlocking {
        val old = startStuckRecovery()
        val moved = register(FakeMcpServer("moved", FakeMcpServer.Mode.REFUSE, id = old.id, toolName = "moved_search"))
        changeServers(old.config.copy(url = moved.config.url))
        awaitFailure(moved)

        moved.mode = FakeMcpServer.Mode.UP
        registry.recoverDisconnected(listOf(old.id))

        assertEquals(listOf("moved_search"), toolNames(moved))
    }

    @Test
    fun `refreshed token is not treated as a changed address`() = runBlocking {
        val server = startStuckRecovery(oauth = McpOAuthState(enabled = true, accessToken = "old"))

        changeServers(
            server.config.clone(
                commonOptions = server.config.commonOptions.copy(
                    oauth = McpOAuthState(enabled = true, accessToken = "new"),
                ),
            )
        )

        assertEquals(0L, virtualTimeOf { registry.recoverDisconnected(listOf(server.id)) })
    }

    @Test
    fun `address changed while the recovery refreshes its token still takes effect`() = runBlocking {
        val old = start(FakeMcpServer("demo", FakeMcpServer.Mode.REFUSE, oauth = expiredOAuth)).single()
        awaitFailure(old)
        val moved = register(FakeMcpServer("moved", id = old.id, toolName = "moved_search"))
        authorizationMetadata = ::newToken
        onSettingsWritten = {
            // 新令牌已经存下、恢复任务还没往下走时，用户改了地址
            onSettingsWritten = {}
            val current = store.settingsFlow.value.mcpServers.single() as McpServerConfig.StreamableHTTPServer
            val changed = current.copy(url = moved.config.url)
            storeScope.launch(start = CoroutineStart.UNDISPATCHED) {
                store.update { it.copy(mcpServers = listOf(changed)) }
            }
            registry.reconcile(listOf(changed))
            runBlocking { withContext(Dispatchers.Main) {} }
        }

        registry.recoverDisconnected(listOf(old.id))

        awaitStatus(moved) { it == McpStatus.Connected }
        assertEquals(listOf("moved_search"), toolNames(moved))
    }

    @Test
    fun `address changed just before the old one connects still takes effect`() = runBlocking {
        val old = start(FakeMcpServer("demo", FakeMcpServer.Mode.HANG)).single()
        old.awaitAttempts(1)
        val moved = register(FakeMcpServer("moved", id = old.id, toolName = "moved_search"))

        changeServers(old.config.copy(url = moved.config.url))
        old.release()
        awaitBackgroundWork()

        assertEquals(listOf("moved_search"), toolNames(moved))
        assertEquals(McpStatus.Connected, status(moved))
    }

    @Test
    fun `disabling a server ends its stuck recovery without leaving a status`() = runBlocking {
        val server = startStuckRecovery()

        changeServers(server.config.disabled())
        awaitBackgroundWork()

        assertEquals(McpStatus.Idle, status(server))
        assertFalse(server.id in catalog.activeTools.value)
    }

    @Test
    fun `deleting a server while its recovery probes authorization leaves no error`() = runBlocking {
        val server = start(FakeMcpServer("demo", FakeMcpServer.Mode.REFUSE)).single()
        awaitFailure(server)
        val probe = StuckAuthorization()
        assertEquals(2_000L, virtualTimeOf { registry.recoverDisconnected(listOf(server.id)) })
        probe.awaitReached()

        changeServers()
        awaitBackgroundWork()

        assertEquals(McpStatus.Idle, status(server))
    }

    @Test
    fun `removing a client ends its stuck recovery`() = runBlocking {
        val server = startStuckRecovery()

        withTimeout(10_000) { registry.removeClient(server.config) }

        assertEquals(McpStatus.Idle, status(server))
    }

    @Test
    fun `recovery that finds its server disabled cleans up after itself`() = runBlocking {
        val server = start(FakeMcpServer("demo", FakeMcpServer.Mode.REFUSE)).single()
        awaitFailure(server)
        // 设置已经停用，注册表还没收到通知
        store.update { it.copy(mcpServers = listOf(server.config.disabled())) }

        registry.recoverDisconnected(listOf(server.id))

        assertEquals(McpStatus.Idle, status(server))
    }

    @Test
    fun `connection finishing after its server was disabled leaves no tools`() = runBlocking {
        val server = start(FakeMcpServer("demo", FakeMcpServer.Mode.HANG)).single()
        server.awaitAttempts(1)

        changeServers(server.config.disabled())
        server.release()
        awaitBackgroundWork()

        assertFalse(server.id in catalog.activeTools.value)
        assertEquals(McpStatus.Idle, status(server))
    }

    @Test
    fun `late failure from before a server was re-enabled does not affect the new connection`() = runBlocking {
        val probe = StuckAuthorization()
        val server = start(FakeMcpServer("demo", FakeMcpServer.Mode.REFUSE)).single()
        probe.awaitReached()

        changeServers(server.config.disabled())
        server.mode = FakeMcpServer.Mode.UP
        changeServers(server.config)
        awaitStatus(server) { it == McpStatus.Connected }
        probe.release()
        awaitBackgroundWork()

        assertEquals(McpStatus.Connected, status(server))
        assertEquals(listOf("search"), toolNames(server))
    }

    @Test
    fun `second refresh rebuilds a connection the server no longer accepts`() = runBlocking {
        val server = start(FakeMcpServer("demo")).single()
        awaitStatus(server) { it == McpStatus.Connected }
        server.restart()
        registry.syncAll()
        assertTrue(status(server) is McpStatus.Error)

        registry.syncAll()

        assertEquals(McpStatus.Connected, status(server))
        assertEquals(listOf("search"), toolNames(server))
    }

    @Test
    fun `server whose tools were withdrawn is not reported as connected`() = runBlocking {
        val server = start(FakeMcpServer("demo")).single()
        awaitStatus(server) { it == McpStatus.Connected }
        assertTrue(registry.isConnected(server.id))
        server.mode = FakeMcpServer.Mode.REFUSE
        runCatching { registry.callTool(server.id, "search", JsonObject(emptyMap())) }
        awaitStatus(server) { it is McpStatus.Reconnecting }

        assertFalse(registry.isConnected(server.id))
        assertEquals(listOf("search"), catalog.getKnownToolNames(server.id))
    }

    @Test
    fun `address changed while the first connection refreshes its token takes effect`() =
        assertAddressChangeSurvivesRefresh(::newToken)

    @Test
    fun `address changed while the first connection fails to refresh its token takes effect`() =
        assertAddressChangeSurvivesRefresh { throw IOException("token endpoint down") }

    private fun assertAddressChangeSurvivesRefresh(tokenAnswer: (Interceptor.Chain) -> Response) = runBlocking {
        val refresh = StuckAuthorization(tokenAnswer)
        val old = start(FakeMcpServer("demo", oauth = expiredOAuth)).single()
        refresh.awaitReached()
        val moved = register(FakeMcpServer("moved", id = old.id, toolName = "moved_search"))

        changeServers(old.config.copy(url = moved.config.url))
        refresh.release()
        awaitBackgroundWork()

        assertConnectedTo(moved)
        assertEquals(0, old.connectAttempts.value)
    }

    @Test
    fun `address changed again while the previous change refreshes the token takes effect`() = runBlocking {
        val old = startStuckRecovery(oauth = expiredOAuth)
        val refresh = StuckAuthorization { throw IOException("token endpoint down") }
        val skipped = register(FakeMcpServer("skipped", FakeMcpServer.Mode.REFUSE, id = old.id))
        val moved = register(FakeMcpServer("moved", id = old.id, toolName = "moved_search"))

        changeServers(old.config.copy(url = skipped.config.url))
        refresh.awaitReached()
        changeServers(old.config.copy(url = moved.config.url))
        refresh.release()
        awaitBackgroundWork()

        assertConnectedTo(moved)
        assertEquals(0, skipped.connectAttempts.value)
    }

    @Test
    fun `disconnect is noticed after a server was re-enabled during its token refresh`() = runBlocking {
        reconnectDelayMs = { 1L }
        val refresh = StuckAuthorization { throw IOException("token endpoint down") }
        val server = start(FakeMcpServer("demo", oauth = expiredOAuth)).single()
        refresh.awaitReached()

        changeServers(server.config.disabled())
        changeServers(server.config)
        awaitStatus(server) { it == McpStatus.Connected }
        refresh.release()
        awaitBackgroundWork()
        assertConnectedTo(server)

        disconnectUntilGivenUp(server)
        server.mode = FakeMcpServer.Mode.UP
        registry.recoverDisconnected(listOf(server.id))
        assertConnectedTo(server)
    }

    @Test
    fun `token changed elsewhere does not discard a connection in progress`() = runBlocking {
        val oauth = McpOAuthState(enabled = true, accessToken = "old")
        val server = start(FakeMcpServer("demo", FakeMcpServer.Mode.HANG_LIST, oauth = oauth)).single()
        withTimeout(10_000) { server.listRequests.first { it == 1 } }

        // 注册表还没收到通知
        store.update {
            val common = server.config.commonOptions.copy(oauth = oauth.copy(accessToken = "new"))
            it.copy(mcpServers = listOf(server.config.clone(commonOptions = common)))
        }
        server.release()
        awaitBackgroundWork()

        assertConnectedTo(server)
    }

    @Test
    fun `only the last of several address changes is connected`() = runBlocking {
        val old = start(FakeMcpServer("demo", FakeMcpServer.Mode.HANG)).single()
        old.awaitAttempts(1)
        val skipped = register(FakeMcpServer("skipped", FakeMcpServer.Mode.REFUSE, id = old.id))
        val moved = register(FakeMcpServer("moved", FakeMcpServer.Mode.REFUSE, id = old.id))

        changeServers(old.config.copy(url = skipped.config.url))
        changeServers(old.config.copy(url = moved.config.url))
        old.release()
        awaitFailure(moved)

        assertEquals(0, skipped.connectAttempts.value)
        assertEquals(1, moved.connectAttempts.value)
    }

    @Test
    fun `late tool list from before a server was re-enabled does not replace the new tools`() = runBlocking {
        val old = start(FakeMcpServer("demo", FakeMcpServer.Mode.HANG_LIST)).single()
        withTimeout(10_000) { old.listRequests.first { it == 1 } }
        val moved = reEnableElsewhere(old)
        catalog.updatePreference(moved.id, McpTool(name = "moved_search", needsApproval = true))

        old.release()
        awaitBackgroundWork()

        assertConnectedTo(moved)
        val saved = catalog.snapshot().preferences.getValue(moved.id.toString())
        assertTrue(saved.getValue("moved_search").needsApproval)
    }

    @Test
    fun `late connection from before a server was re-enabled does not hide the new failure`() = runBlocking {
        val old = start(FakeMcpServer("demo", FakeMcpServer.Mode.HANG_LIST)).single()
        withTimeout(10_000) { old.listRequests.first { it == 1 } }
        val moved = reEnableElsewhere(old, FakeMcpServer.Mode.REFUSE)

        old.release()
        awaitBackgroundWork()

        assertTrue(status(moved) is McpStatus.Error)
        assertFalse(registry.isConnected(moved.id))
    }

    @Test
    fun `removal finishing after a server was re-enabled keeps the new status`() = runBlocking {
        val old = start(FakeMcpServer("demo", FakeMcpServer.Mode.HANG_LIST)).single()
        withTimeout(10_000) { old.listRequests.first { it == 1 } }
        // 返回时会话已移除，关闭还在等旧连接结束
        val removal = launch(start = CoroutineStart.UNDISPATCHED) { registry.removeClient(old.config) }
        val moved = reEnableElsewhere(old)

        old.release()
        removal.join()

        assertConnectedTo(moved)
    }

    @Test
    fun `changing the address abandons the automatic reconnect stuck on the old one`() = runBlocking {
        val old = startStuckReconnect()
        val moved = register(FakeMcpServer("moved", id = old.id, toolName = "moved_search"))

        changeServers(old.config.copy(url = moved.config.url))

        awaitStatus(moved) { it == McpStatus.Connected }
        assertConnectedTo(moved)
    }

    @Test
    fun `disabling a server ends its stuck automatic reconnect`() = runBlocking {
        val server = startStuckReconnect()

        changeServers(server.config.disabled())
        awaitBackgroundWork()

        assertEquals(McpStatus.Idle, status(server))
        assertFalse(server.id in catalog.activeTools.value)
    }

    @Test
    fun `removing a client ends its stuck automatic reconnect`() = runBlocking {
        val server = startStuckReconnect()

        withTimeout(10_000) { registry.removeClient(server.config) }

        assertEquals(McpStatus.Idle, status(server))
    }

    @Test
    fun `refresh finishing after a server was re-enabled changes nothing`() = runBlocking {
        val (old, sync) = startStuckSync()
        val moved = reEnableElsewhere(old, FakeMcpServer.Mode.REFUSE)

        old.release()
        sync.join()

        assertTrue(status(moved) is McpStatus.Error)
        assertFalse(moved.id in catalog.activeTools.value)
    }

    @Test
    fun `refresh cancelled after a server was re-enabled changes nothing`() = runBlocking {
        val (old, sync) = startStuckSync()
        val moved = reEnableElsewhere(old, FakeMcpServer.Mode.REFUSE)

        sync.cancelAndJoin()

        assertTrue(status(moved) is McpStatus.Error)
    }

    @Test
    fun `refresh failing after a server was re-enabled changes nothing`() = runBlocking {
        val (old, sync) = startStuckSync()
        val moved = reEnableElsewhere(old)

        old.mode = FakeMcpServer.Mode.REFUSE
        sync.join()

        assertConnectedTo(moved)
    }

    @Test
    fun `failed refresh probing authorization while a server is re-enabled changes nothing`() = runBlocking {
        val probe = StuckAuthorization()
        val (old, sync) = startStuckSync()
        old.mode = FakeMcpServer.Mode.REFUSE
        probe.awaitReached()
        val moved = reEnableElsewhere(old)

        probe.release()
        sync.join()

        assertConnectedTo(moved)
    }

    @Test
    fun `refresh queued before a server was re-enabled changes nothing`() = runBlocking {
        val (old, sync) = startStuckSync()
        val queued = launch(start = CoroutineStart.UNDISPATCHED) { registry.syncAll() }
        val moved = reEnableElsewhere(old)

        old.release()
        sync.join()
        queued.join()

        assertConnectedTo(moved)
    }

    @Test
    fun `address changed back during a refresh does not leave the server connecting`() = runBlocking {
        val (server, sync) = startStuckSync()
        // 两次修改触发的连接都停在主线程队列里，改回来之后才执行
        mainExecutor.pause()
        suspend fun change(config: McpServerConfig) {
            store.update { it.copy(mcpServers = listOf(config)) }
            registry.reconcile(listOf(config))
        }
        change(server.config.copy(url = "http://other.test/mcp"))
        server.release()
        sync.join()
        change(server.config)
        mainExecutor.resume()
        awaitBackgroundWork()

        assertConnectedTo(server)
        assertEquals(1, server.connectAttempts.value)
    }

    @Test
    fun `cancelling caller while sync renews token keeps operation owned by session`() = runBlocking {
        val server = start(FakeMcpServer("demo", FakeMcpServer.Mode.REFUSE, oauth = expiredOAuth)).single()
        awaitFailure(server)
        val renewal = StuckAuthorization()
        val sync = launch(Dispatchers.Default) { registry.syncAll() }
        renewal.awaitReached()

        sync.cancelAndJoin()

        // 调用方取消只停止等待，令牌刷新仍归会话所有，状态保持为连接中直到操作结束
        assertTrue(status(server) is McpStatus.Connecting)
    }

    @Test
    fun `failed tool call does not ask a re-enabled server for authorization`() = runBlocking {
        val probe = StuckAuthorization { jsonResponse(it, 200, """{"authorization_servers":["http://auth.test"]}""") }
        val old = start(FakeMcpServer("demo")).single()
        awaitStatus(old) { it == McpStatus.Connected }
        old.mode = FakeMcpServer.Mode.REFUSE
        val call = launch(Dispatchers.Default) {
            runCatching { registry.callTool(old.id, "search", JsonObject(emptyMap())) }
        }
        probe.awaitReached()
        val moved = reEnableElsewhere(old)

        probe.release()
        call.join()

        assertConnectedTo(moved)
    }

    private fun virtualTimeOf(block: suspend TestScope.() -> Unit): Long {
        var elapsed = -1L
        runTest {
            block()
            elapsed = currentTime
        }
        return elapsed
    }

    private suspend fun start(vararg fakes: FakeMcpServer, enable: Boolean = true): List<FakeMcpServer> {
        fakes.forEach { register(it) }
        val configs = fakes.map { fake ->
            fake.config.clone(commonOptions = fake.config.commonOptions.copy(enable = enable))
        }
        store = SettingsStore(RecoveryInMemoryPreferences { onSettingsWritten() }, storeScope)
        store.awaitLoaded()
        store.update { it.copy(mcpServers = configs) }
        catalog = McpToolCatalog(temporary.newFolder())
        val oauthHttp = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> authorizationMetadata(chain) })
            .build()
        registry = McpSessionRegistry(
            settingsStore = store,
            appScope = appScope,
            transportFactory = HttpMcpTransportFactory(httpClient),
            oauthCoordinator = McpOAuthCoordinator(
                settingsStore = store,
                appScope = appScope,
                oauthClient = OAuthHttpClient(oauthHttp),
                discoveryClient = McpOAuthDiscoveryClient(oauthHttp),
                openCallbackSession = { _, _ -> error("not used") },
                authorizationLauncher = { _, _ -> error("not used") },
                statusStore = statusStore,
                onAuthorized = { registry.connectAfterAuthorization(it) },
            ),
            statusStore = statusStore,
            toolCatalog = catalog,
            routerLogger = ToolRouterLogger(
                FilesContext(temporary.newFolder()),
                recordUserText = { false },
            ),
            elapsedRealtimeMs = { nowMs },
            reconnectDelayMs = { reconnectDelayMs(it) },
        )
        registry.reconcile(configs)
        return fakes.toList()
    }

    private fun register(server: FakeMcpServer) = server.also { servers[it.host] = it }

    /** 和应用里一样，设置先生效，再到主线程通知注册表；返回时由此发起的连接已经开始排队 */
    private suspend fun changeServers(vararg configs: McpServerConfig) {
        store.update { it.copy(mcpServers = configs.toList()) }
        withContext(Dispatchers.Main) { registry.reconcile(configs.toList()) }
        withContext(Dispatchers.Main) {}
    }

    private fun McpServerConfig.disabled() = clone(commonOptions = commonOptions.copy(enable = false))

    /** 首次连接失败后，发消息触发的恢复又卡在握手上，这一轮已经等到超时 */
    private suspend fun startStuckRecovery(oauth: McpOAuthState? = null): FakeMcpServer {
        val server = start(FakeMcpServer("demo", FakeMcpServer.Mode.REFUSE, oauth = oauth)).single()
        awaitFailure(server)
        server.mode = FakeMcpServer.Mode.HANG_INITIALIZE
        assertEquals(2_000L, virtualTimeOf { registry.recoverDisconnected(listOf(server.id)) })
        withTimeout(10_000) { server.initializeRequests.first { it == 2 } }
        return server
    }

    /** 发往授权服务器的第一个请求一直没有结果，直到被取消或 [release]；之后的请求直接由 [answer] 应答 */
    private inner class StuckAuthorization(
        answer: (Interceptor.Chain) -> Response = { throw IOException("no metadata") },
    ) {
        private val reached = CompletableDeferred<Unit>()

        @Volatile
        private var released = false

        init {
            authorizationMetadata = { chain ->
                if (reached.complete(Unit)) {
                    while (!released && !chain.call().isCanceled()) TimeUnit.MILLISECONDS.sleep(5)
                }
                answer(chain)
            }
        }

        suspend fun awaitReached() = withTimeout(10_000) { reached.await() }

        fun release() {
            released = true
        }
    }

    private fun newToken(chain: Interceptor.Chain) =
        jsonResponse(chain, 200, """{"access_token":"new","expires_in":3600}""")

    /** 断线后的自动重连卡在握手上 */
    private suspend fun startStuckReconnect(): FakeMcpServer {
        val server = start(FakeMcpServer("demo")).single()
        awaitStatus(server) { it == McpStatus.Connected }
        server.mode = FakeMcpServer.Mode.REFUSE
        runCatching { registry.callTool(server.id, "search", JsonObject(emptyMap())) }
        awaitStatus(server) { it is McpStatus.Reconnecting }
        server.mode = FakeMcpServer.Mode.HANG_INITIALIZE
        withTimeout(10_000) { server.initializeRequests.first { it == 2 } }
        return server
    }

    /** 已连上的服务器，手动刷新卡在拉取工具列表上 */
    private suspend fun CoroutineScope.startStuckSync(): Pair<FakeMcpServer, Job> {
        val server = start(FakeMcpServer("demo")).single()
        awaitStatus(server) { it == McpStatus.Connected }
        server.mode = FakeMcpServer.Mode.HANG_LIST
        val sync = launch(Dispatchers.Default) { registry.syncAll() }
        withTimeout(10_000) { server.listRequests.first { it == 2 } }
        return server to sync
    }

    /** 停用后换个地址重新启用，等新连接有结果；旧连接这时还没结束 */
    private suspend fun reEnableElsewhere(
        old: FakeMcpServer,
        mode: FakeMcpServer.Mode = FakeMcpServer.Mode.UP,
    ): FakeMcpServer {
        val moved = register(FakeMcpServer("moved", mode, id = old.id, toolName = "moved_search"))
        changeServers(old.config.disabled())
        changeServers(old.config.copy(url = moved.config.url))
        awaitStatus(moved) { if (mode == FakeMcpServer.Mode.UP) it == McpStatus.Connected else it is McpStatus.Error }
        return moved
    }

    private suspend fun assertConnectedTo(server: FakeMcpServer) {
        assertEquals(McpStatus.Connected, status(server))
        assertEquals(server.toolName, toolNames(server).single())
    }

    private fun toolNames(server: FakeMcpServer) = catalog.getEnabledTools(server.id).map { it.name }

    private suspend fun status(server: FakeMcpServer) = statusStore.get(server.id).first()

    /** 等首次连接失败并完全结束；失败状态写下时连接任务还没退出 */
    private suspend fun awaitFailure(
        server: FakeMcpServer,
        predicate: (McpStatus) -> Boolean = { it is McpStatus.Error },
    ) {
        awaitStatus(server, predicate)
        awaitBackgroundWork()
    }

    private suspend fun awaitBackgroundWork() = withTimeout(10_000) {
        appScope.coroutineContext.job.children.forEach { it.join() }
    }

    /** 断开连接并让自动重连全部失败，直到注册表放弃 */
    private suspend fun disconnectUntilGivenUp(server: FakeMcpServer) {
        server.mode = FakeMcpServer.Mode.REFUSE
        runCatching { registry.callTool(server.id, "search", JsonObject(emptyMap())) }
        awaitFailure(server) { it == McpStatus.Error.from("连接断开，已达最大重连次数") }
    }

    private suspend fun awaitStatus(server: FakeMcpServer, predicate: (McpStatus) -> Boolean) {
        withTimeout(10_000) { statusStore.get(server.id).first(predicate) }
    }
}

/** 模拟连接、列出工具和工具调用；[mode] 对之后收到的请求生效 */
private class FakeMcpServer(
    name: String,
    @Volatile var mode: Mode = Mode.UP,
    val id: Uuid = Uuid.random(),
    oauth: McpOAuthState? = null,
    val toolName: String = "search",
    @Volatile var readOnly: Boolean = false,
) {
    enum class Mode { UP, REFUSE, HANG, HANG_INITIALIZE, HANG_LIST }

    val host = "$name.test"
    val config = McpServerConfig.StreamableHTTPServer(
        id = id,
        commonOptions = McpCommonOptions(name = name, oauth = oauth),
        url = "http://$host/mcp",
    )

    @Volatile
    private var sessionId = 1

    /** 收到的建连次数，失败的也算 */
    val connectAttempts = MutableStateFlow(0)

    /** 收到的握手和拉取工具列表请求数，未应答的也算 */
    val initializeRequests = MutableStateFlow(0)
    val listRequests = MutableStateFlow(0)
    val toolCalls = MutableStateFlow(0)

    /** 让挂起中和之后的请求正常应答 */
    fun release() {
        mode = Mode.UP
    }

    /** 模拟服务器重启，之前建立的会话不再有效 */
    fun restart() {
        sessionId++
    }

    suspend fun awaitAttempts(count: Int) {
        withTimeout(10_000) { connectAttempts.first { it >= count } }
    }

    fun intercept(chain: Interceptor.Chain): Response {
        val body = Buffer().also { chain.request().body?.writeTo(it) }.readUtf8()
        val message = body.takeIf { it.isNotEmpty() }?.let { JsonInstant.parseToJsonElement(it).jsonObject }
        val method = message?.get("method")?.jsonPrimitive?.contentOrNull
        // 每次建连都先探测新版协议，不支持时再退回 initialize
        if (method == "server/discover") connectAttempts.update { it + 1 }
        if (method == "initialize") initializeRequests.update { it + 1 }
        if (method == "tools/list") listRequests.update { it + 1 }
        if (method == "tools/call") toolCalls.update { it + 1 }
        while (
            mode == Mode.HANG ||
            (mode == Mode.HANG_INITIALIZE && method == "initialize") ||
            (mode == Mode.HANG_LIST && method == "tools/list")
        ) {
            if (chain.call().isCanceled()) throw IOException("Canceled")
            TimeUnit.MILLISECONDS.sleep(5)
        }
        if (mode == Mode.REFUSE) throw IOException("connection refused")
        return answer(chain, method, message?.get("id"))
    }

    private fun answer(chain: Interceptor.Chain, method: String?, id: JsonElement?): Response {
        if (method == null) return jsonResponse(chain, 405)
        if (id == null) return jsonResponse(chain, 202)
        val session = chain.request().header("Mcp-Session-Id")
        if (session != null && session != sessionId.toString()) return jsonResponse(chain, 404)
        val result = when (method) {
            "initialize" ->
                """"result":{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},""" +
                    """"serverInfo":{"name":"fake","version":"1"}}"""

            "tools/list" -> {
                val hint = if (readOnly) """"annotations":{"readOnlyHint":true},""" else ""
                """"result":{"tools":[{"name":"$toolName",$hint"inputSchema":{"type":"object","properties":{}}}]}"""
            }

            "tools/call" -> """"result":{"content":[]}"""

            else -> """"error":{"code":-32601,"message":"Method not found"}"""
        }
        return jsonResponse(chain, 200, """{"jsonrpc":"2.0","id":$id,$result}""")
            .newBuilder()
            .header("Mcp-Session-Id", sessionId.toString())
            .build()
    }
}

/** 可以暂停的单线程执行器，暂停期间提交的任务由 [runNext] 逐个执行 */
private class PausableExecutor : Executor {
    private val thread = Executors.newSingleThreadExecutor()
    private val held = LinkedBlockingQueue<Runnable>()
    private var paused = false

    @Synchronized
    override fun execute(command: Runnable) {
        if (paused) held += command else thread.execute(command)
    }

    @Synchronized
    fun pause() {
        paused = true
    }

    @Synchronized
    fun resume() {
        paused = false
        generateSequence { held.poll() }.forEach { thread.execute(it) }
    }

    fun runNext() {
        val next = checkNotNull(held.poll(10, TimeUnit.SECONDS)) { "nothing queued" }
        thread.submit(next).get()
    }

    fun shutdown() {
        thread.shutdownNow()
    }
}

private fun jsonResponse(chain: Interceptor.Chain, code: Int, body: String = ""): Response = Response.Builder()
    .request(chain.request())
    .protocol(Protocol.HTTP_1_1)
    .code(code)
    .message("")
    .header("Content-Type", "application/json")
    .body(body.toResponseBody("application/json".toMediaType()))
    .build()

private class FilesContext(private val directory: File) : ContextWrapper(null) {
    override fun getFilesDir(): File = directory
    override fun getApplicationContext(): Context = this
}

private class RecoveryInMemoryPreferences(private val onWrite: () -> Unit) : DataStore<Preferences> {
    private val state = MutableStateFlow(emptyPreferences())
    override val data: Flow<Preferences> = state

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
        transform(state.value).also {
            state.value = it
            onWrite()
        }
}
