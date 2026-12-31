package me.rerere.rikkahub.widget

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.widgetDestination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class McpWidgetLifecycleTest {
    private val prefs = WidgetPreferences()
    private val store = prefs.open()
    private val host = RecordingHost()
    private val manager = McpWidgetBindingManager(store, host)

    private fun McpWidgetBindingManager.completePin(id: Int, token: String) =
        onPinned(ACTION_PINNED, pinCallbackUri(token), id, token)

    @Test
    fun `generated and pasted documents are reviewed before pinning and survive a process restart`() {
        val generated = review()
        val config = generated.config.copy(
            source = generated.config.source.copy(arguments = buildJsonObject { put("sensor", "cpu") }),
            refreshMinutes = 45,
        )
        val pasted = review(JsonInstant.encodeToString(config))
        assertEquals(config, pasted.config)
        assertTrue(pasted.details.contains("Home"))
        assertTrue(pasted.details.contains("read_status"))
        assertTrue(pasted.details.contains("""{"sensor":"cpu"}"""))
        assertTrue(pasted.details.contains("45 minutes"))
        assertEquals(PinResult.REJECTED, manager.requestPin(pasted, userConfirmed = false))
        assertNull(store.pendingBinding())
        assertTrue(host.requests.isEmpty())

        assertEquals(PinResult.REQUESTED, manager.requestPin(pasted, userConfirmed = true))
        val nonce = host.requests.single()
        assertEquals(PinResult.REJECTED, manager.requestPin(generated, userConfirmed = true))
        assertTrue(store.widgetIds().isEmpty())
        assertTrue(host.refreshes.isEmpty())

        val reopened = McpWidgetBindingManager(prefs.open(), host)
        host.live += 21
        reopened.onUpdate(setOf(21))
        assertNull(store.getConfig(21))
        assertTrue(host.refreshes.isEmpty())
        assertFalse(reopened.onPinned(ACTION_REFRESH, pinCallbackUri(nonce), 21, nonce))
        assertFalse(reopened.onPinned(ACTION_PINNED, null, 21, nonce))
        assertFalse(reopened.onPinned(ACTION_PINNED, pinCallbackUri("other"), 21, nonce))
        assertFalse(reopened.onPinned(ACTION_PINNED, pinCallbackUri(nonce), 21, null))
        assertFalse(reopened.completePin(21, "wrong"))
        assertEquals(nonce, store.pendingBinding()?.nonce)
        assertTrue(reopened.completePin(21, nonce))
        assertNull(store.pendingBinding())
        assertEquals(config, prefs.open().getConfig(21))
        assertEquals(McpWidgetSnapshotStatus.WAITING, store.getSnapshot(21)?.status)
        assertNotEquals(nonce, store.getBindingNonce(21))
        assertEquals(listOf(setOf(21)), host.refreshes)
        assertEquals(listOf(45), host.scheduled)
        host.live += 22
        assertFalse(reopened.completePin(22, nonce))
        assertNull(store.getConfig(22))
        assertEquals(setOf(21), store.widgetIds())
    }

    @Test
    fun `unsupported launcher uses only an explicitly confirmed existing live widget`() {
        host.supportsPin = false
        val reviewed = review()
        assertEquals(PinResult.MANUAL, manager.requestPin(reviewed, userConfirmed = true))
        assertNull(store.pendingBinding())
        assertTrue(host.requests.isEmpty())
        assertTrue(manager.unconfiguredIds().isEmpty())
        assertFalse(manager.confirmAndBind(12, reviewed.config, reviewed.tool, true))
        host.live += 12
        assertEquals(listOf(12), manager.unconfiguredIds())
        assertFalse(manager.confirmAndBind(12, reviewed.config, reviewed.tool, false))
        assertNull(store.getConfig(12))
        assertTrue(manager.confirmAndBind(12, reviewed.config, reviewed.tool, true))
        assertTrue(manager.unconfiguredIds().isEmpty())
        assertFalse(manager.confirmAndBind(12, reviewed.config.copy(refreshMinutes = 99), reviewed.tool, true))
        assertEquals(reviewed.config, prefs.open().getConfig(12))
        assertEquals(listOf(setOf(12)), host.refreshes)
        assertEquals(12, host.rendered.single())
    }

    @Test
    fun `failure cancellation expiry and old nonce cannot complete or consume a new request`() {
        host.pin = { false }
        assertEquals(PinResult.MANUAL, manager.requestPin(review(), true))
        assertEquals(1, host.requests.size)
        assertNull(store.pendingBinding())
        host.pin = { throw IllegalStateException("launcher unavailable") }
        assertEquals(PinResult.MANUAL, manager.requestPin(review(), true))
        assertNull(store.pendingBinding())
        host.pin = { true }
        manager.requestPin(review(), true)
        val cancelled = host.requests.last()
        manager.cancelPending(cancelled)
        assertNull(store.pendingBinding())
        manager.requestPin(review(), true)
        val expired = host.requests.last()
        prefs.time += PENDING_BINDING_TTL_MS - 1
        assertEquals(expired, prefs.open().pendingBinding()?.nonce)
        prefs.time++
        assertNull(prefs.open().pendingBinding())
        prefs.time = 0
        assertNull(prefs.open().pendingBinding())
        manager.requestPin(review(), true)
        val current = host.requests.last()
        host.live += 4
        manager.cancelPending(cancelled)
        assertFalse(manager.completePin(4, cancelled))
        assertFalse(manager.completePin(4, expired))
        assertEquals(current, store.pendingBinding()?.nonce)
        assertFalse(manager.completePin(0, current))
        assertNull(store.pendingBinding())
        assertTrue(store.widgetIds().isEmpty())
        assertTrue(host.refreshes.isEmpty())
    }

    @Test
    fun `pin cannot claim old host views wrong provider IDs or overwrite another binding`() {
        host.live += 1
        manager.requestPin(review(), true)
        assertFalse(manager.completePin(1, host.requests.last()))
        assertNull(store.pendingBinding())
        manager.requestPin(review(), true)
        assertFalse(manager.completePin(9, host.requests.last()))
        assertNull(store.pendingBinding())
        assertTrue(store.widgetIds().isEmpty())
        assertTrue(host.refreshes.isEmpty())
    }

    @Test
    fun `updates target only live bindings and deletion cancels the last shared interval`() {
        val reviewed = review()
        host.live.addAll(listOf(1, 2, 3, 4))
        listOf(15, 90, 15).forEachIndexed { i, minutes ->
            assertTrue(
                manager.confirmAndBind(i + 1, reviewed.config.copy(refreshMinutes = minutes), reviewed.tool, true)
            )
        }
        assertEquals(listOf(15, 90, 15), host.scheduled)

        host.refreshes.clear()
        manager.onUpdate(setOf(1, 3, 4, 9))
        assertTrue(host.refreshes.isEmpty())
        prefs.time += 1_000
        manager.onUpdate(setOf(1, 3, 4, 9))
        assertEquals(listOf(setOf(1, 3)), host.refreshes)

        val oldNonce = requireNotNull(store.getBindingNonce(1))
        manager.delete(1)
        assertTrue(host.cancelled.isEmpty())
        assertNull(prefs.open().getConfig(1))
        assertNull(prefs.open().getSnapshot(1))
        assertNull(prefs.open().getBindingNonce(1))
        assertEquals(1, host.rendered.last())
        host.live.remove(3)
        manager.delete(3)
        assertEquals(listOf(15), host.cancelled)
        assertEquals(setOf(2), store.widgetIds())
        assertTrue(manager.confirmAndBind(1, reviewed.config, reviewed.tool, true))
        assertFalse(store.saveSnapshot(1, oldNonce, McpWidgetSnapshot(McpWidgetSnapshotStatus.ERROR)))
        assertEquals(McpWidgetSnapshotStatus.WAITING, store.getSnapshot(1)?.status)
    }

    @Test
    fun `open only navigates and copy and refresh require a live binding with its own nonce`() {
        val reviewed = review()
        host.live.addAll(listOf(1, 2))
        assertTrue(manager.confirmAndBind(1, reviewed.config, reviewed.tool, true))
        assertTrue(manager.confirmAndBind(2, reviewed.config, reviewed.tool, true))
        val nonce = requireNotNull(store.getBindingNonce(1))
        val render = McpWidgetRenderSnapshot(
            title = "NAS",
            heroLabel = "CPU",
            heroValue = "42",
            heroUnit = "%",
            metrics = listOf(RenderedWidgetMetricSnapshot("Disk", "70", "%")),
            body = "OK",
            footer = "Home",
        )
        assertTrue(store.saveSnapshot(1, nonce, McpWidgetSnapshot(McpWidgetSnapshotStatus.SUCCESS, render)))
        host.refreshes.clear()
        prefs.time += 2_000
        assertEquals(Screen.McpWidget, widgetDestination(ACTION_OPEN_WIDGET))
        assertNull(widgetDestination(ACTION_PINNED))
        assertNull(widgetDestination(ACTION_COPY))
        manager.onAction(ACTION_OPEN_WIDGET, 1, nonce)
        manager.onAction(ACTION_PINNED, 1, nonce)
        manager.onAction("other", 1, nonce)
        for (action in listOf(ACTION_REFRESH, ACTION_COPY)) {
            for (token in listOf(null, "", "wrong", store.getBindingNonce(2))) manager.onAction(action, 1, token)
            manager.onAction(action, -1, nonce)
            host.live.remove(1)
            manager.onAction(action, 1, nonce)
            host.live += 1
        }
        assertTrue(host.copies.isEmpty())
        assertTrue(host.refreshes.isEmpty())
        manager.onAction(ACTION_COPY, 1, nonce)
        assertEquals(listOf("NAS\nCPU  42%\nDisk: 70%\nOK\nHome"), host.copies)
        repeat(2) { manager.onAction(ACTION_REFRESH, 1, nonce) }
        assertEquals(listOf(setOf(1)), host.refreshes)
        manager.delete(1)
        assertTrue(manager.confirmAndBind(1, reviewed.config, reviewed.tool, true))
        val replacement = requireNotNull(store.getBindingNonce(1))
        assertNotEquals(nonce, replacement)
        assertTrue(store.saveSnapshot(1, replacement, McpWidgetSnapshot(McpWidgetSnapshotStatus.SUCCESS, render)))
        host.refreshes.clear()
        prefs.time += 2_000
        manager.onAction(ACTION_REFRESH, 1, nonce)
        manager.onAction(ACTION_COPY, 1, nonce)
        assertTrue(host.refreshes.isEmpty())
        assertEquals(1, host.copies.size)
    }

    @Test
    fun `manifest keeps lifecycle and custom receivers private and only declares the system update filter`() {
        val manifest = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml")
        ).first { it.exists() }
        val xml = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifest)
        val receivers = xml.getElementsByTagName("receiver")
        val widgets = (0 until receivers.length).map { receivers.item(it) as Element }
            .associateBy { it.getAttribute("android:name") }
        for (name in listOf("McpWidgetProvider", "McpWidgetPinReceiver", "McpWidgetActionReceiver")) {
            val receiver = widgets.getValue(".widget.$name")
            assertEquals("false", receiver.getAttribute("android:exported"))
            val actions = receiver.getElementsByTagName("action")
            if (name == "McpWidgetProvider") {
                assertEquals(1, actions.length)
                assertEquals(
                    "android.appwidget.action.APPWIDGET_UPDATE",
                    (actions.item(0) as Element).getAttribute("android:name")
                )
            } else {
                assertEquals(0, actions.length)
            }
        }
    }
}
