package me.rerere.rikkahub.widget

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.ai.mcp.McpAuthorizationRequiredException
import me.rerere.rikkahub.data.ai.mcp.McpOAuthState
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpStatus
import me.rerere.rikkahub.data.ai.mcp.McpTool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class McpWidgetRefreshTest {
    private val prefs = WidgetPreferences()
    private val store = prefs.open()
    private val mcp = FakeMcp()
    private val coordinator = McpWidgetRefreshCoordinator(mcp, store)
    private val config = review().config.copy(template = "status", body = "Value {{value}}")

    private fun bind(id: Int, widget: McpWidgetConfig = config) {
        check(store.bindWidget(id, widget))
    }

    @Test
    fun `pin starts a targeted refresh and periodic work shares a call only for matching live widgets`() = runTest {
        val host = RecordingHost()
        val manager = McpWidgetBindingManager(store, host)
        val review = review()
        assertEquals(PinResult.REQUESTED, manager.requestPin(review, true))
        val token = host.requests.single()
        host.live += 1
        assertTrue(manager.onPinned(ACTION_PINNED, pinCallbackUri(token), 1, token))
        val initial = host.refreshes.single()
        assertEquals(setOf(1), initial)
        host.live.addAll(listOf(2, 3, 4, 5))
        bind(2, review.config)
        bind(3, review.config.copy(refreshMinutes = 90))
        bind(4, review.config)
        host.live.remove(4)
        host.rendered.clear()
        store.refreshPlacedWidgets(host, initial, 0) { coordinator }
        assertEquals(listOf(1), host.rendered)
        assertEquals("""{"value":1}""", prefs.open().getSnapshot(1)?.render?.body)
        assertEquals(1, mcp.calls.size)

        host.rendered.clear()
        mcp.answer = { response(2) }
        store.refreshPlacedWidgets(host, null, host.scheduled.single()) { coordinator }
        assertEquals(setOf(1, 2), host.rendered.toSet())
        assertEquals(2, mcp.calls.size)
        assertEquals("""{"value":2}""", store.getSnapshot(2)?.render?.body)
        assertEquals(McpWidgetSnapshotStatus.WAITING, store.getSnapshot(3)?.status)
        assertEquals(McpWidgetSnapshotStatus.WAITING, store.getSnapshot(4)?.status)
        host.rendered.clear()
        store.refreshPlacedWidgets(host, null, 90) { coordinator }
        assertEquals(listOf(3), host.rendered)
        assertEquals(3, mcp.calls.size)
        store.refreshPlacedWidgets(host, setOf(4, 5, 9), 0) { error("No live bindings") }
        store.refreshPlacedWidgets(host, null, 15) { error("No matching interval") }
    }

    @Test
    fun `one service call per full configuration per pass with independent persisted renders`() = runTest {
        val other = config.copy(source = config.source.copy(arguments = buildJsonObject { put("node", 2) }))
        bind(1)
        bind(2, other)
        bind(3, config.copy(theme = "light", body = "Other {{value}}"))
        bind(4, config.copy())
        mcp.answer = { source -> response(if (source.arguments.isEmpty()) 10 else 20) }
        val outcomes = coordinator.refreshAll(now = 100)
        assertEquals(setOf(1, 2, 3, 4), outcomes.map { it.widgetId }.toSet())
        assertEquals(3, mcp.calls.size)
        val restored = prefs.open()
        assertEquals("Value 10", restored.getSnapshot(1)?.render?.body)
        assertEquals(restored.getSnapshot(1), restored.getSnapshot(4))
        assertEquals("Value 20", restored.getSnapshot(2)?.render?.body)
        assertEquals("Other 10", restored.getSnapshot(3)?.render?.body)
        assertEquals("light", restored.getSnapshot(3)?.render?.theme)
        assertEquals("night", restored.getSnapshot(4)?.render?.theme)
        coordinator.refreshAll(now = 200, widgetIds = setOf(4, 1))
        assertEquals(4, mcp.calls.size)
        assertEquals(200L, restored.getSnapshot(1)?.lastSuccessAt ?: -1L)
        assertEquals(100L, restored.getSnapshot(2)?.lastSuccessAt ?: -1L)
    }

    @Test
    fun `overlapping callers await the same result and deletion during refresh stays deleted`() = runTest {
        bind(1)
        bind(2)
        val gate = CompletableDeferred<Unit>()
        mcp.answer = {
            gate.await()
            response(7)
        }
        val first = async { coordinator.refreshWidget(1, 20) }
        val second = async { coordinator.refreshWidget(2, 21) }
        runCurrent()
        assertEquals(1, mcp.calls.size)
        store.removeWidget(1)
        gate.complete(Unit)
        first.await()
        assertEquals("Value 7", second.await().snapshot.render?.body)
        assertNull(store.getSnapshot(1))
        assertNull(store.getConfig(1))
        assertEquals(1, mcp.calls.size)
    }

    @Test
    fun `timeout preserves only the last successful widget and a fresh batch retries`() = runTest {
        bind(1)
        val success = coordinator.refreshWidget(1, 42).snapshot
        bind(2)
        mcp.answer = {
            delay(MCP_WIDGET_CALL_TIMEOUT_MS + 1)
            response(999)
        }
        coordinator.refreshAll(55)
        assertEquals(MCP_WIDGET_CALL_TIMEOUT_MS, currentTime)
        assertEquals(2, mcp.calls.size)
        val stale = requireNotNull(prefs.open().getSnapshot(1))
        assertEquals(McpWidgetSnapshotStatus.STALE, stale.status)
        assertEquals(McpWidgetErrorCode.TIMEOUT.name, stale.errorCode)
        assertEquals(success.render, stale.render)
        assertEquals(success.lastSuccessAt, stale.lastSuccessAt)
        assertEquals("Updated 42", stale.copy(lastSuccessAt = 1).footerText { it.toString() })
        assertTrue(stale.statusText().startsWith("Stale data"))
        val error = requireNotNull(store.getSnapshot(2))
        assertEquals(McpWidgetSnapshotStatus.ERROR, error.status)
        assertNull(error.render)
        assertTrue(error.statusText().startsWith("Update failed"))
        assertFalse(error.statusText().contains("Waiting"))

        mcp.answer = { response(4) }
        val recovered = coordinator.refreshAll(70)
        assertEquals(3, mcp.calls.size)
        assertTrue(recovered.all {
            it.snapshot.status == McpWidgetSnapshotStatus.SUCCESS &&
                it.snapshot.errorCode == null
        })
        assertEquals("Value 4", store.getSnapshot(2)?.render?.body)
    }

    @Test
    fun `owner cancellation releases a joined waiter and does not poison retries`() = runTest {
        bind(1)
        bind(2)
        mcp.answer = { awaitCancellation() }
        val owner = async(start = CoroutineStart.UNDISPATCHED) { coordinator.refreshWidget(1, 1) }
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { coordinator.refreshWidget(2, 1) }
        assertEquals(1, mcp.calls.size)
        owner.cancelAndJoin()
        runCurrent()
        assertTrue(waiter.isCancelled)
        assertEquals(McpWidgetSnapshotStatus.WAITING, store.getSnapshot(2)?.status)
        mcp.answer = { response(8) }
        assertEquals("Value 8", coordinator.refreshWidget(2, 2).snapshot.render?.body)
        assertEquals(2, mcp.calls.size)
    }

    @Test
    fun `transport errors and protocol errors cannot masquerade as successful tool data`() = runTest {
        bind(1)
        bind(2)
        mcp.answer = { error("private diagnostic") }
        val failed = coordinator.refreshAll(1)
        assertEquals(1, mcp.calls.size)
        assertTrue(failed.all { it.snapshot.errorCode == McpWidgetErrorCode.MCP_ERROR.name })
        assertFalse(failed.first().snapshot.statusText().contains("private diagnostic"))
        mcp.answer = { CallToolResult(content = listOf(TextContent("""{"value":1}""")), isError = true) }
        assertEquals(McpWidgetErrorCode.MCP_ERROR.name, coordinator.refreshWidget(1, 2).snapshot.errorCode)
        mcp.answer = { CallToolResult(content = listOf(TextContent("{}"))) }
        assertEquals(McpWidgetErrorCode.PATH_MISSING.name, coordinator.refreshWidget(1, 3).snapshot.errorCode)
        mcp.answer = { response(5) }
        assertEquals(McpWidgetSnapshotStatus.SUCCESS, coordinator.refreshWidget(1, 4).snapshot.status)
        assertEquals(4, mcp.calls.size)
    }

    @Test
    fun `cold server recovers before tool discovery and distinguishes unavailable from unauthorized`() = runTest {
        bind(1)
        mcp.state = McpStatus.Idle
        mcp.afterRecovery = McpStatus.Idle
        assertEquals(McpWidgetErrorCode.SERVER_DISCONNECTED.name, coordinator.refreshWidget(1, 1).snapshot.errorCode)
        mcp.recoveryFails = true
        assertEquals(McpWidgetErrorCode.SERVER_DISCONNECTED.name, coordinator.refreshWidget(1, 1).snapshot.errorCode)
        mcp.afterRecovery = McpStatus.NeedsAuthorization
        assertEquals(McpWidgetErrorCode.OAUTH_NOT_AUTHORIZED.name, coordinator.refreshWidget(1, 2).snapshot.errorCode)
        mcp.state = McpStatus.Authorizing
        assertEquals(McpWidgetErrorCode.OAUTH_NOT_AUTHORIZED.name, coordinator.refreshWidget(1, 3).snapshot.errorCode)
        assertEquals(3, mcp.recoveries)
        assertEquals(0, mcp.lookups)
        assertTrue(mcp.calls.isEmpty())

        mcp.state = McpStatus.Idle
        mcp.recoveryFails = false
        mcp.afterRecovery = McpStatus.Connected
        assertEquals(McpWidgetSnapshotStatus.SUCCESS, coordinator.refreshWidget(1, 4).snapshot.status)
        assertEquals(4, mcp.recoveries)
        assertEquals(1, mcp.lookups)
        mcp.answer = {
            mcp.state = McpStatus.NeedsAuthorization
            error("transport rejected the request")
        }
        val failed = coordinator.refreshWidget(1, 5).snapshot
        assertEquals(McpWidgetErrorCode.OAUTH_NOT_AUTHORIZED.name, failed.errorCode)
        assertEquals(McpWidgetSnapshotStatus.STALE, failed.status)
    }

    @Test
    fun `authorization lost during a call keeps the last snapshot until the next successful refresh`() = runTest {
        bind(1)
        val success = coordinator.refreshWidget(1, 1).snapshot
        mcp.answer = { throw McpAuthorizationRequiredException() }
        val stale = coordinator.refreshWidget(1, 2).snapshot
        assertEquals(McpWidgetErrorCode.OAUTH_NOT_AUTHORIZED.name, stale.errorCode)
        assertEquals(McpWidgetSnapshotStatus.STALE, stale.status)
        assertEquals(success.render, stale.render)
        assertEquals(success.lastSuccessAt, stale.lastSuccessAt)
        mcp.answer = { response(3) }
        val recovered = coordinator.refreshWidget(1, 3).snapshot
        assertEquals("Value 3", recovered.render?.body)
        assertNull(recovered.errorCode)
    }

    @Test
    fun `missing or expired OAuth and revoked tool privileges prevent background calls`() = runTest {
        bind(1)
        mcp.config = server.copy(commonOptions = server.commonOptions.copy(enable = false))
        assertEquals(McpWidgetErrorCode.SERVER_DISABLED.name, coordinator.refreshWidget(1, 1).snapshot.errorCode)
        val unauthorized = listOf(
            McpOAuthState(enabled = true),
            McpOAuthState(enabled = true, accessToken = "expired", expiresAt = 1),
        )
        for (oauth in unauthorized) {
            mcp.config = server.copy(commonOptions = server.commonOptions.copy(oauth = oauth))
            assertEquals(
                McpWidgetErrorCode.OAUTH_NOT_AUTHORIZED.name,
                coordinator.refreshWidget(1, 2).snapshot.errorCode
            )
        }
        mcp.config = server
        for ((tool, code) in listOf(
            readTool.copy(enable = false) to McpWidgetErrorCode.TOOL_DISABLED,
            readTool.copy(needsApproval = true) to McpWidgetErrorCode.TOOL_REQUIRES_APPROVAL,
            readTool.copy(readOnly = false) to McpWidgetErrorCode.TOOL_NOT_READ_ONLY,
            readTool.copy(name = "different") to McpWidgetErrorCode.UNKNOWN_TOOL,
        )) {
            mcp.tool = tool
            assertEquals(code.name, coordinator.refreshWidget(1, 3).snapshot.errorCode)
        }
        assertTrue(mcp.calls.isEmpty())
    }

    private class FakeMcp : WidgetMcp {
        var config: McpServerConfig = me.rerere.rikkahub.widget.server
        var state: McpStatus = McpStatus.Connected
        var afterRecovery: McpStatus = McpStatus.Connected
        var recoveryFails = false
        var recoveries = 0
        var lookups = 0
        var tool: McpTool = readTool
        val calls = mutableListOf<McpWidgetSource>()
        var answer: suspend (McpWidgetSource) -> CallToolResult = { response(1) }

        override suspend fun server(id: Uuid) = config.takeIf { it.id == id }
        override fun status(id: Uuid) = state

        override suspend fun recover(id: Uuid) {
            recoveries++
            state = afterRecovery
            if (recoveryFails) error("reconnection failed")
        }

        override fun tools(id: Uuid): List<McpTool> {
            lookups++
            return listOf(tool)
        }

        override suspend fun call(id: Uuid, source: McpWidgetSource): CallToolResult {
            calls += source
            return answer(source)
        }
    }
}

private fun response(value: Int) = CallToolResult(content = listOf(TextContent("""{"value":$value}""")))
