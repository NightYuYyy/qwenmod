package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.buildPhoneUseTool
import me.rerere.rikkahub.data.ai.tools.local.phoneUseActionOf
import me.rerere.rikkahub.data.ai.tools.local.describe
import me.rerere.rikkahub.phoneuse.PhoneApp
import me.rerere.rikkahub.phoneuse.PhoneBounds
import me.rerere.rikkahub.phoneuse.PhoneCollectionInfo
import me.rerere.rikkahub.phoneuse.PhoneCollectionItemInfo
import me.rerere.rikkahub.phoneuse.PhoneController
import me.rerere.rikkahub.phoneuse.PhoneElement
import me.rerere.rikkahub.phoneuse.PhoneGestureSegment
import me.rerere.rikkahub.phoneuse.PhoneKey
import me.rerere.rikkahub.phoneuse.PhoneNodeAction
import me.rerere.rikkahub.phoneuse.PhonePoint
import me.rerere.rikkahub.phoneuse.PhoneRangeInfo
import me.rerere.rikkahub.phoneuse.PhoneLayerPolicy
import me.rerere.rikkahub.phoneuse.PhoneScreen
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import me.rerere.rikkahub.phoneuse.PhoneWindowSnapshot
import me.rerere.rikkahub.ui.components.message.forPreview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PhoneUseToolTest {
    private val manager = PhoneUseManager()
    private val controller = FakeController(manager)
    private val savedScreenshots = mutableListOf<ByteArray>()
    private var floatingWindowOn = true
    private var checkedInSystem = false
    private val tool: Tool = buildPhoneUseTool(
        manager = manager,
        saveScreenshot = {
            savedScreenshots += it
            "file:///screenshot.jpg"
        },
        isFloatingWindowOn = { floatingWindowOn },
        isCheckedInSystem = { checkedInSystem },
    )

    private suspend fun call(build: JsonObjectBuilder.() -> Unit): String =
        tool.execute(buildJsonObject(build)).filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }

    @Test
    fun `fails with guidance when the accessibility service is off`() = runTest {
        val error = runCatching { call { put("action", "observe") } }.exceptionOrNull()
        assertTrue(error!!.message!!.contains("not enabled"))
    }

    @Test
    fun `read only actions skip approval while ordinary actions require it`() {
        assertFalse(tool.needsApproval(buildJsonObject { put("action", "observe") }))
        assertFalse(tool.needsApproval(buildJsonObject { put("action", "screenshot") }))
        assertTrue(tool.needsApproval(buildJsonObject { put("action", "tap") }))
        assertFalse(tool.needsApproval(buildJsonObject { put("action", "unknown") }))
    }

    @Test
    fun `sensitive screenshot is handed back before image capture`() = runTest {
        manager.attach(controller)
        controller.extraElements = listOf(
            PhoneElement(
                index = 3, className = "EditText", label = "Verification code", resourceId = "otp_code",
                left = 0, top = 0, right = 100, bottom = 100, clickable = false, editable = true,
                scrollable = false, checked = null, focused = true,
            ),
        )

        val output = call { put("action", "screenshot") }

        assertTrue(output.contains("stopped for your safety"))
        assertEquals(0, controller.screenshotCalls)
        assertTrue(savedScreenshots.isEmpty())
    }

    @Test
    fun `ordinary screenshot is captured`() = runTest {
        manager.attach(controller)

        val output = call { put("action", "screenshot") }

        assertTrue(output.contains("Screenshot of Demo"))
        assertEquals(1, controller.captureCalls)
        assertEquals(1, controller.screenshotCalls)
        assertEquals(1, savedScreenshots.size)
    }

    @Test
    fun `approved tap is hard handed back on a password screen`() = runTest {
        manager.attach(controller)
        controller.extraElements = listOf(
            PhoneElement(
                index = 3, className = "EditText", label = "Password", resourceId = "password",
                left = 0, top = 0, right = 100, bottom = 100, clickable = false, editable = true,
                scrollable = false, checked = null, focused = true, password = true, inputType = "password",
            ),
        )
        call { put("action", "observe") }
        val output = call {
            put("action", "tap")
            put("element", 0)
        }
        assertTrue(output.contains("stopped for your safety"))
        assertTrue(controller.gestures.isEmpty())
    }

    @Test
    fun `explains a service stopped by the system while still checked in settings`() = runTest {
        checkedInSystem = true
        val error = runCatching { call { put("action", "observe") } }.exceptionOrNull()
        assertTrue(error!!.message!!.contains("turn it off and on again"))
    }

    @Test
    fun `waits for a service that is still connecting`() = runTest {
        checkedInSystem = true
        launch {
            delay(500)
            manager.attach(controller)
        }
        assertTrue(call { put("action", "observe") }.isNotEmpty())
    }

    @Test
    fun `refuses to run while the floating window is off`() = runTest {
        manager.attach(controller)
        floatingWindowOn = false
        val error = runCatching {
            call {
                put("action", "press")
                put("key", "home")
            }
        }.exceptionOrNull()
        assertTrue(error!!.message!!.contains("floating window"))
        assertTrue(controller.keys.isEmpty())
    }

    @Test
    fun `observe lists elements on the grid`() = runTest {
        manager.attach(controller)
        val output = call { put("action", "observe") }
        assertTrue(output.contains("App: Demo (com.demo)"))
        // 中心 (540,1200) 在 1080x2400 的屏幕上是网格的 (500,500)
        assertTrue(output.contains("[0] Button \"Send\" clickable @(500,500)"))
        assertTrue(output.contains("[1] EditText \"Message\" editable focused @(250,900)"))
        // 没有文字的元素用资源 ID 说明用途，有文字的不带
        assertTrue(output.contains("[2] ImageView #btn_more clickable @(879,62)"))
        assertFalse(output.contains("ignored_when_labeled"))
    }

    @Test
    fun `tap on element hits its center in pixels while overlays yield`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        val output = call {
            put("action", "tap")
            put("element", 0)
        }
        assertEquals(listOf(540f, 1200f, 540f, 1200f), controller.gestures.single())
        assertEquals(listOf(true), controller.actingDuringGesture)
        assertFalse(manager.acting.value)
        // 结果直接带回操作后的界面
        assertTrue(output.startsWith("tap done."))
        assertTrue(output.contains("Elements"))
    }

    @Test
    fun `approved action uses the observed snapshot without a pre-action recapture`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        controller.captureCalls = 0
        call {
            put("action", "tap")
            put("element", 0)
        }
        assertEquals(1, controller.captureCalls) // only the post-action result description
        assertEquals(listOf(540f, 1200f, 540f, 1200f), controller.gestures.single())
    }

    @Test
    fun `changed live screen hands approved action back before touching`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        controller.snapshotCurrent = false
        val output = call {
            put("action", "tap")
            put("element", 0)
        }
        assertTrue(output.contains("observed screen or target changed"))
        assertTrue(controller.gestures.isEmpty())
    }

    @Test
    fun `same index replacement and changed coordinate screen cannot receive approval`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        val click = buildJsonObject {
            put("action", "click")
            put("element", 0)
        }
        assertTrue(tool.needsApproval(click))
        controller.firstLabel = "Delete"
        assertTrue(tool.execute(click).filterIsInstance<UIMessagePart.Text>().single().text.contains("target changed"))
        assertTrue(controller.nodeActions.isEmpty())
        assertEquals(1, controller.captureCalls)

        call { put("action", "observe") }
        val tap = buildJsonObject {
            put("action", "tap")
            put("x", 500)
            put("y", 500)
        }
        assertTrue(tool.needsApproval(tap))
        controller.visible = listOf("com.other")
        assertTrue(tool.execute(tap).filterIsInstance<UIMessagePart.Text>().single().text.contains("target changed"))
        assertTrue(controller.gestures.isEmpty())
        assertEquals(2, controller.captureCalls)
    }

    @Test
    fun `new observe cannot rebind a pending approval to another element`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        val tap = buildJsonObject {
            put("action", "tap")
            put("element", 0)
        }
        assertTrue(tool.needsApproval(tap))
        controller.firstLabel = "Delete"
        call { put("action", "observe") }
        assertTrue(tool.execute(tap).filterIsInstance<UIMessagePart.Text>().single().text.contains("target changed"))
        assertTrue(controller.gestures.isEmpty())
        assertTrue(tool.needsApproval(tap))
        tool.execute(tap)
        assertEquals(1, controller.gestures.size)
    }

    @Test
    fun `failed node action cannot fall back to a different target`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        controller.nodeActionSucceeds = false
        controller.afterNodeAction = { controller.firstLabel = "Delete" }
        val result = call {
            put("action", "click")
            put("element", 0)
        }
        assertTrue(result.contains("target changed"))
        assertEquals(1, controller.nodeActions.size)
        assertTrue(controller.gestures.isEmpty())
    }

    @Test
    fun `new password field or incomplete screen never reaches screenshot storage`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        controller.extraElements = listOf(coveredText.copy(covered = false, password = true, label = "Password"))
        assertTrue(call { put("action", "screenshot") }.contains("stopped"))
        controller.extraElements = emptyList()
        controller.truncated = true
        call { put("action", "observe") }
        assertTrue(call { put("action", "screenshot") }.contains("stopped for your safety"))
        assertEquals(0, controller.screenshotCalls)
        assertTrue(savedScreenshots.isEmpty())
    }

    @Test
    fun `phone use preview excludes plain text JSON OCR and screenshots without changing model output`() {
        val tool = UIMessagePart.Tool(
            toolCallId = "preview",
            toolName = "phone_use",
            input = """{"action":"screenshot"}""",
            output = listOf(
                UIMessagePart.Text("private screen text"),
                UIMessagePart.Text("""{"ocr":"secret"}"""),
                UIMessagePart.Image(url = "file:///private.jpg"),
            ),
        )
        assertTrue(tool.forPreview().output.isEmpty())
        val typed = tool.copy(input = """{"action":"type","element":1,"text":"私密内容","submit":true}""")
        assertFalse(typed.forPreview().input.contains("私密内容"))
        assertTrue(typed.forPreview().input.contains("submit=true"))
        assertEquals(3, tool.output.size)
        assertEquals(tool.output, tool.copy(toolName = "other").forPreview().output)
    }

    @Test
    fun `list apps and wait do not capture the screen`() = runTest {
        manager.attach(controller)
        call { put("action", "list_apps") }
        call { put("action", "wait") }
        assertEquals(0, controller.captureCalls)
    }

    @Test
    fun `tap by grid coordinates converts to pixels`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        // 模型有时把数字写成字符串
        call {
            put("action", "tap")
            put("x", "250")
            put("y", 750)
        }
        assertEquals(listOf(270f, 1800f, 270f, 1800f), controller.gestures.single())
    }

    @Test
    fun `scroll down moves the finger up`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        call {
            put("action", "scroll")
            put("direction", "down")
        }
        val (fromX, fromY, toX, toY) = controller.gestures.single()
        assertEquals(fromX, toX)
        assertTrue(fromY > toY)
    }

    @Test
    fun `stale element index is rejected`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        val error = runCatching {
            call {
                put("action", "tap")
                put("element", 9)
            }
        }.exceptionOrNull()
        assertTrue(error!!.message!!.contains("Observe the screen again"))
        assertTrue(controller.gestures.isEmpty())
    }

    private val coveredText = PhoneElement(
        index = 3, className = "TextView", label = "标题", resourceId = null,
        left = 40, top = 220, right = 900, bottom = 290,
        clickable = false, editable = false, scrollable = false, checked = null, focused = false, covered = true,
    )

    /** 工具声明给模型的全部动作 */
    private val declaredActions = (tool.parameters() as InputSchema.Obj)
        .properties.getValue("action").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content }

    // 不收 'element' 的动作。新增动作不在这里就必须拒绝被盖住的元素，漏了判断时下面的用例会失败
    private val actionsWithoutElement =
        setOf("observe", "screenshot", "press", "open_app", "list_apps", "wait", "gesture")

    /** 带齐各动作的其他必填参数，免得还没用到落点就因为缺参数报错 */
    private suspend fun act(action: String, target: JsonObjectBuilder.() -> Unit) = runCatching {
        call {
            put("action", action)
            put("text", "hi")
            put("key", "home")
            put("app", "Demo App")
            put("to_x", 500)
            put("to_y", 900)
            put("segments", """[{"strokes":[[[500,800],[500,400]]]}]""")
            target()
        }
    }

    @Test
    fun `every action that takes an element refuses a covered one`() = runTest {
        manager.attach(controller)
        controller.extraElements = listOf(coveredText)
        assertTrue(call { put("action", "observe") }.contains("[3] TextView \"标题\" covered @(435,106)"))

        for (action in declaredActions - actionsWithoutElement) {
            val error = act(action) { put("element", 3) }.exceptionOrNull()
            assertTrue("$action: $error", error?.message.orEmpty().contains("Element 3 is covered"))
        }
        assertTrue(controller.gestures.isEmpty())
        assertTrue(controller.strokeGestures.isEmpty())
        assertTrue(controller.nodeActions.isEmpty())
        assertTrue(controller.texts.isEmpty())

        for (action in actionsWithoutElement) {
            act(action) { put("element", 3) }.getOrThrow()
        }
    }

    @Test
    fun `the refusal offers coordinates only for actions that use them`() = runTest {
        manager.attach(controller)
        controller.extraElements = listOf(coveredText)
        call { put("action", "observe") }
        val advice = act("click") { put("element", 3) }.exceptionOrNull()?.message.orEmpty()
        assertTrue(advice, advice.contains("omit 'element' and pass x=435, y=106"))
        val named = advice.split(Regex("[^a-z_]+")).toSet()

        for (action in declaredActions - actionsWithoutElement) {
            controller.gestures.clear()
            controller.strokeGestures.clear()
            act(action) {
                put("x", 435)
                put("y", 106)
            }
            // 双指手势取起点的中心
            val starts = controller.gestures.map { (x, y) -> PhonePoint(x, y) } +
                controller.strokeGestures.flatMap { it.first().strokes }.map { it.points.first() }
            val landed = starts.isNotEmpty() &&
                abs(starts.map { it.x }.average() - 470) < 2 && abs(starts.map { it.y }.average() - 255) < 2
            assertEquals(action, landed, action in named)
        }
    }

    @Test
    fun `all installed apps can be listed and opened`() = runTest {
        manager.attach(controller)
        assertTrue(call { put("action", "list_apps") }.contains("Alipay"))
        call {
            put("action", "open_app")
            put("app", "Alipay")
        }
        assertEquals(listOf("com.eg.android.AlipayGphone"), controller.opened)
    }

    @Test
    fun `apps that were previously blocked can be observed and operated`() = runTest {
        manager.attach(controller)
        controller.visible = listOf("com.eg.android.AlipayGphone")
        val output = call { put("action", "observe") }
        assertTrue(output.contains("Elements"))
        call {
            put("action", "tap")
            put("element", 0)
        }
        assertEquals(1, controller.gestures.size)
    }

    @Test
    fun `type with submit sets text then presses enter`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        call {
            put("action", "type")
            put("element", 1)
            put("text", "hi")
            put("submit", true)
        }
        assertEquals(listOf(1 to "hi"), controller.texts)
        assertEquals(listOf(PhoneKey.ENTER), controller.keys)
    }

    @Test
    fun `click uses the node action when supported`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        val output = call {
            put("action", "click")
            put("element", 0)
        }
        assertEquals(listOf(0 to PhoneNodeAction.CLICK), controller.nodeActions)
        assertTrue(controller.gestures.isEmpty())
        assertTrue(output.startsWith("click done."))
        assertTrue(controller.idleWaits.isNotEmpty())
    }

    @Test
    fun `click falls back to a touch when the node rejects the action`() = runTest {
        manager.attach(controller)
        controller.nodeActionSucceeds = false
        call { put("action", "observe") }
        val output = call {
            put("action", "click")
            put("element", 0)
        }
        assertEquals(listOf(540f, 1200f, 540f, 1200f), controller.gestures.single())
        assertTrue(output.startsWith("click (touch fallback) done."))
    }

    @Test
    fun `expand reports failure with the current screen when unsupported`() = runTest {
        manager.attach(controller)
        controller.nodeActionSucceeds = false
        call { put("action", "observe") }
        val output = call {
            put("action", "expand")
            put("element", 0)
        }
        assertEquals(listOf(0 to PhoneNodeAction.EXPAND), controller.nodeActions)
        assertTrue(controller.gestures.isEmpty())
        assertTrue(output.startsWith("expand failed:"))
        assertTrue(output.contains("App: Demo (com.demo)"))
    }

    @Test
    fun `drag holds then moves in two connected segments`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        call {
            put("action", "drag")
            put("x", 250)
            put("y", 250)
            put("to_x", 750)
            put("to_y", 750)
        }
        val segments = controller.strokeGestures.single()
        assertEquals(2, segments.size)
        val hold = segments[0].strokes.single()
        assertEquals(1, hold.points.size)
        assertNear(270f, hold.points.first().x)
        assertNear(600f, hold.points.first().y)
        assertEquals(600L, hold.durationMs)
        val move = segments[1].strokes.single()
        assertEquals(1, move.points.size)
        assertNear(810f, move.points.single().x)
        assertNear(1800f, move.points.single().y)
    }

    @Test
    fun `zoom in moves two fingers apart around the screen center`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        call { put("action", "zoom_in") }
        val strokes = controller.strokeGestures.single().single().strokes
        assertEquals(2, strokes.size)
        val left = strokes[0].points
        val right = strokes[1].points
        assertTrue(left.first().x > left.last().x)
        assertTrue(right.first().x < right.last().x)
        assertNear(1200f, left.first().y)
    }

    @Test
    fun `gesture parses nested multi-finger segments from a json string`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        call {
            put("action", "gesture")
            put(
                "segments",
                """[{"duration_ms":300,"strokes":[[[500,800],[500,400]],[[500,850],[500,450]]]}]"""
            )
        }
        val segment = controller.strokeGestures.single().single()
        assertEquals(2, segment.strokes.size)
        assertEquals(300L, segment.strokes.first().durationMs)
        assertNear(540f, segment.strokes[0].points.first().x)
        assertNear(1920f, segment.strokes[0].points.first().y)
        assertNear(960f, segment.strokes[0].points.last().y)
    }

    @Test
    fun `observe shows extended node attributes`() = runTest {
        manager.attach(controller)
        controller.extraElements = listOf(
            PhoneElement(
                index = 3,
                className = "EditText",
                label = "Volume",
                resourceId = null,
                left = 100, top = 300, right = 500, bottom = 360,
                clickable = false, editable = true, scrollable = false, checked = null, focused = false,
                enabled = false, selected = true, password = true, inputType = "number", maxLength = 8,
                stateDescription = "Half", error = "Too short",
                range = PhoneRangeInfo("percent", 0f, 1f, 0.5f),
                collection = PhoneCollectionInfo(3, 4, false),
                collectionItem = PhoneCollectionItemInfo(1, 1, 2, 2, true),
                actions = listOf("expand", "click"),
            )
        )
        val output = call { put("action", "observe") }
        assertTrue(
            output.contains(
                "[3] EditText \"Volume\" editable password input=number maxlen=8 selected disabled " +
                    "state=\"Half\" error=\"Too short\" range=0.5/0-1 items=3 cols=4 row=1 col=2 span=1x2 heading actions=expand"
            )
        )
    }

    @Test
    fun `describe labels window layer and overlay state for multiple windows`() {
        val top = PhoneWindowSnapshot(
            id = 2, type = PhoneLayerPolicy.TYPE_APPLICATION, layer = 20,
            packageName = "tv.danmaku.bili", title = "Search", focused = true, active = true,
            bounds = PhoneBounds(0, 0, 1080, 2400), touchOutside = true,
        )
        val lower = PhoneWindowSnapshot(
            id = 1, type = PhoneLayerPolicy.TYPE_APPLICATION, layer = 10,
            packageName = "tv.danmaku.bili", title = "Main", focused = false, active = true,
            bounds = PhoneBounds(0, 0, 1080, 2400),
        )
        val layers = PhoneLayerPolicy.computeLayers(listOf(lower, top))
        val screen = PhoneScreen(
            packageName = "tv.danmaku.bili",
            appLabel = "Bilibili",
            packages = setOf("tv.danmaku.bili"),
            width = 1080,
            height = 2400,
            keyboardVisible = false,
            elements = listOf(
                PhoneElement(
                    index = 0, className = "TextView", label = "搜索建议", resourceId = null,
                    left = 100, top = 200, right = 700, bottom = 280,
                    clickable = true, editable = false, scrollable = false, checked = null, focused = false,
                    window = 0, layer = 20, paintOrder = 42,
                )
            ),
            truncated = false,
            windows = layers,
            overlay = true,
            overlayReason = "touch_outside",
        )
        val out = describe(screen)
        assertTrue(out.contains("Windows (top to bottom): [0] tv.danmaku.bili application layer=20 focused active touch_outside"))
        assertTrue(out.contains("[1] tv.danmaku.bili application layer=10 active COVERED(by 0)"))
        assertTrue(
            out.contains(
                "Overlay(touch_outside): covered elements are omitted, except plain text covered inside its own window, " +
                    "which is marked covered; z= is paint order inside the window."
            )
        )
        assertTrue(out.contains("[0] w=0 z=42 TextView \"搜索建议\" clickable"))
    }

    @Test
    fun `elements omitted as covered are counted with a way to tap them`() {
        val screen = PhoneScreen(
            packageName = "com.example",
            appLabel = null,
            packages = setOf("com.example"),
            width = 1080,
            height = 2400,
            keyboardVisible = false,
            elements = emptyList(),
            truncated = false,
            overlay = true,
            overlayReason = "view_overlap",
            omittedCoveredCount = 3,
        )
        val out = describe(screen)
        assertTrue(out, "3 element(s) were omitted because they look covered" in out)
        assertTrue(out, "action=tap with 'x','y'" in out)

        assertFalse("omitted because" in describe(screen.copy(omittedCoveredCount = 0)))
    }

    @Test
    fun `action name is read from complete input only`() {
        assertEquals("tap", phoneUseActionOf("""{"action":"tap","element":3}"""))
        assertNull(phoneUseActionOf("""{"action":"ta"""))
        assertNull(phoneUseActionOf(""))
    }

    private fun assertNear(expected: Float, actual: Float) {
        assertEquals(expected.toDouble(), actual.toDouble(), 0.01)
    }

    private class FakeController(private val manager: PhoneUseManager) : PhoneController {
        val gestures = mutableListOf<List<Float>>()
        val actingDuringGesture = mutableListOf<Boolean>()
        val keys = mutableListOf<PhoneKey>()
        val texts = mutableListOf<Pair<Int?, String>>()
        val opened = mutableListOf<String>()
        val nodeActions = mutableListOf<Pair<Int, PhoneNodeAction>>()
        val strokeGestures = mutableListOf<List<PhoneGestureSegment>>()
        val idleWaits = mutableListOf<Pair<Long, Long>>()
        var screenshotCalls = 0
        var captureCalls = 0
        var snapshotCurrent = true
        var nodeActionSucceeds = true
        var afterGesture: () -> Unit = {}
        var extraElements: List<PhoneElement> = emptyList()

        // 最上层的在前
        var visible = listOf("com.demo")

        override fun visiblePackages() = visible.toSet()

        var firstLabel = "Send"
        var truncated = false
        var afterNodeAction: () -> Unit = {}

        override suspend fun captureScreen(): PhoneScreen {
            captureCalls++
            return liveScreen()
        }

        private fun liveScreen() = PhoneScreen(
            packageName = visible.first(),
            packages = visible.toSet(),
            appLabel = "Demo",
            width = 1080,
            height = 2400,
            keyboardVisible = false,
            elements = listOf(
                element(0, "Button", firstLabel, 440, 1100, 640, 1300, clickable = true),
                element(1, "EditText", "Message", 0, 2100, 540, 2220, editable = true, focused = true),
                element(2, "ImageView", "", 900, 100, 1000, 200, clickable = true, resourceId = "btn_more"),
            ) + extraElements,
            truncated = truncated,
        )

        override suspend fun isSnapshotCurrent(snapshot: PhoneScreen): Boolean =
            snapshotCurrent && liveScreen() == snapshot

        override suspend fun screenshot(maxSide: Int): ByteArray {
            screenshotCalls++
            return ByteArray(0)
        }

        override suspend fun gesture(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long): Boolean {
            gestures += listOf(fromX, fromY, toX, toY)
            afterGesture()
            actingDuringGesture += manager.acting.value
            return true
        }

        override suspend fun strokeGesture(segments: List<PhoneGestureSegment>): Boolean {
            strokeGestures += segments
            actingDuringGesture += manager.acting.value
            return true
        }

        override suspend fun nodeAction(snapshot: PhoneScreen, elementIndex: Int, action: PhoneNodeAction): Boolean {
            nodeActions += elementIndex to action
            afterNodeAction()
            return nodeActionSucceeds
        }

        override suspend fun awaitUiIdle(quietMs: Long, timeoutMs: Long): Boolean {
            idleWaits += quietMs to timeoutMs
            return true
        }

        override suspend fun setText(snapshot: PhoneScreen, elementIndex: Int, text: String): Boolean {
            texts += elementIndex to text
            return true
        }

        override suspend fun pressKey(key: PhoneKey): Boolean {
            keys += key
            return true
        }

        override fun listApps() = listOf(
            PhoneApp("com.demo", "Demo App"),
            PhoneApp("com.eg.android.AlipayGphone", "Alipay"),
        )

        override fun openApp(packageName: String): Boolean {
            opened += packageName
            return true
        }

        private fun element(
            index: Int,
            className: String,
            label: String,
            left: Int,
            top: Int,
            right: Int,
            bottom: Int,
            clickable: Boolean = false,
            editable: Boolean = false,
            focused: Boolean = false,
            resourceId: String? = "ignored_when_labeled",
        ) = PhoneElement(
            index, className, label, resourceId, left, top, right, bottom, clickable, editable, false, null, focused,
        )
    }
}
