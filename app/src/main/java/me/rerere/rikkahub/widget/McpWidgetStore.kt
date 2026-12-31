package me.rerere.rikkahub.widget

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import me.rerere.rikkahub.utils.JsonInstant

/** Small, synchronous store. Widget callbacks are short and SharedPreferences gives atomic updates. */
class McpWidgetStore(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))

    fun bindWidget(appWidgetId: Int, config: McpWidgetConfig, nonce: String = newNonce()) {
        require(appWidgetId >= 0)
        require(nonce.isNotBlank())
        preferences.edit {
            putString(configKey(appWidgetId), JsonInstant.encodeToString(config))
            putString(nonceKey(appWidgetId), nonce)
            if (!preferences.contains(snapshotKey(appWidgetId))) {
                putString(snapshotKey(appWidgetId), JsonInstant.encodeToString(McpWidgetSnapshot()))
            }
        }
    }

    fun getBindingNonce(appWidgetId: Int): String? = preferences.getString(nonceKey(appWidgetId), null)

    fun getConfig(appWidgetId: Int): McpWidgetConfig? = preferences.getString(configKey(appWidgetId), null)?.let {
        runCatching { JsonInstant.decodeFromString<McpWidgetConfig>(it) }.getOrNull()
    }

    fun getSnapshot(appWidgetId: Int): McpWidgetSnapshot? = preferences.getString(snapshotKey(appWidgetId), null)?.let {
        runCatching { JsonInstant.decodeFromString<McpWidgetSnapshot>(it) }.getOrNull()
    }

    fun saveSnapshot(appWidgetId: Int, snapshot: McpWidgetSnapshot) {
        if (getConfig(appWidgetId) == null) return
        preferences.edit { putString(snapshotKey(appWidgetId), JsonInstant.encodeToString(snapshot)) }
    }

    fun removeWidget(appWidgetId: Int) {
        preferences.edit {
            remove(configKey(appWidgetId))
            remove(nonceKey(appWidgetId))
            remove(snapshotKey(appWidgetId))
        }
    }

    fun widgetIds(): Set<Int> = preferences.all.keys.mapNotNull { key ->
        when {
            key.startsWith(CONFIG_PREFIX) -> key.removePrefix(CONFIG_PREFIX).toIntOrNull()
            else -> null
        }
    }.toSet()

    fun bindings(): Map<Int, McpWidgetConfig> = widgetIds().mapNotNull { id -> getConfig(id)?.let { id to it } }.toMap()

    fun clear() = preferences.edit { clear() }

    fun savePendingBinding(binding: McpWidgetPendingBinding) {
        preferences.edit { putString(PENDING_KEY, JsonInstant.encodeToString(binding)) }
    }

    fun takePendingBinding(nonce: String): McpWidgetPendingBinding? {
        val binding = preferences.getString(PENDING_KEY, null)?.let {
            runCatching { JsonInstant.decodeFromString<McpWidgetPendingBinding>(it) }.getOrNull()
        }
        if (binding?.nonce != nonce) return null
        preferences.edit { remove(PENDING_KEY) }
        return binding
    }

    /** Compatibility helper. New system callbacks must use takePendingBinding(nonce). */
    fun savePendingConfig(config: McpWidgetConfig) {
        savePendingBinding(
            McpWidgetPendingBinding(config, McpWidgetToolInfo(config.source.serverId, false), newNonce())
        )
    }

    fun takePendingConfig(): McpWidgetConfig? {
        val value = preferences.getString(PENDING_KEY, null)?.let {
            runCatching { JsonInstant.decodeFromString<McpWidgetPendingBinding>(it).config }.getOrNull()
        }
        preferences.edit { remove(PENDING_KEY) }
        return value
    }

    private fun configKey(id: Int) = "$CONFIG_PREFIX$id"
    private fun snapshotKey(id: Int) = "$SNAPSHOT_PREFIX$id"
    private fun nonceKey(id: Int) = "$NONCE_PREFIX$id"

    companion object {
        const val PREFS_NAME = "mcp_widgets"
        private const val CONFIG_PREFIX = "config_"
        private const val SNAPSHOT_PREFIX = "snapshot_"
        private const val NONCE_PREFIX = "nonce_"
        private const val PENDING_KEY = "pending_config"

        fun newNonce(): String = java.util.UUID.randomUUID().toString()
    }
}
