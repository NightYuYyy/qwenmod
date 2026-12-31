package me.rerere.rikkahub.widget

import android.content.SharedPreferences
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import java.lang.reflect.Proxy
import kotlin.uuid.Uuid

internal val server = McpServerConfig.StreamableHTTPServer(
    id = Uuid.parse("123e4567-e89b-12d3-a456-426614174000"),
    commonOptions = McpCommonOptions(name = "Home"),
)
internal val readTool = McpTool(name = "read_status", readOnly = true)
internal val document = generateWidgetConfig(server, readTool)

internal fun review(json: String = document, tool: McpTool = readTool) =
    reviewWidget(json, listOf(server), mapOf(server.id to listOf(tool)))

/** Just the SharedPreferences operations used by the real store. Persist only encoded values. */
internal class WidgetPreferences {
    private val values = mutableMapOf<String, Any>()
    private var sequence = 0
    var time = 0L

    private val preferences = Proxy.newProxyInstance(
        javaClass.classLoader,
        arrayOf(SharedPreferences::class.java),
    ) { _, method, args ->
        when (method.name) {
            "getAll" -> values.toMap()
            "getString", "getLong" -> values[args[0] as String] ?: args[1]
            "contains" -> values.containsKey(args[0] as String)
            "edit" -> editor()
            else -> error("Unexpected preference operation ${method.name}")
        }
    } as SharedPreferences

    fun open() = McpWidgetStore(preferences, now = { time }, newNonce = { "token-${++sequence}" })

    private fun editor(): SharedPreferences.Editor {
        val changes = mutableMapOf<String, Any?>()
        return Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "putString", "putLong", "remove" -> {
                    changes[args[0] as String] = args.getOrNull(1)
                    proxy
                }
                "apply" -> changes.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
                else -> error("Unexpected edit ${method.name}")
            }
        } as SharedPreferences.Editor
    }
}

internal class RecordingHost : WidgetHost {
    override var supportsPin = true
    var pin: () -> Boolean = { true }
    val live = mutableSetOf<Int>()
    val requests = mutableListOf<String>()
    val rendered = mutableListOf<Int>()
    val scheduled = mutableListOf<Int>()
    val cancelled = mutableListOf<Int>()
    val refreshes = mutableListOf<Set<Int>>()
    val copies = mutableListOf<String>()

    override fun liveIds() = live.toSet()

    override fun requestPin(nonce: String): Boolean {
        requests += nonce
        return pin()
    }

    override fun render(id: Int) {
        rendered += id
    }
    override fun schedule(minutes: Int) {
        scheduled += minutes
    }
    override fun cancel(minutes: Int) {
        cancelled += minutes
    }
    override fun refresh(ids: Set<Int>) {
        refreshes += ids
    }
    override fun copy(text: String) {
        copies += text
    }
}
