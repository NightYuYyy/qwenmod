package me.rerere.rikkahub.widget

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import me.rerere.rikkahub.utils.JsonInstant
import java.util.UUID

internal data class WidgetBinding(val config: McpWidgetConfig, val nonce: String)

/** Synchronize read/modify/write across receivers, settings and workers sharing these preferences. */
class McpWidgetStore(
    private val preferences: SharedPreferences,
    private val now: () -> Long = System::currentTimeMillis,
    private val newNonce: () -> String = { UUID.randomUUID().toString() },
) {
    constructor(context: Context) : this(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))

    internal val changes = callbackFlow<Unit> {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(Unit) }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        trySend(Unit)
        awaitClose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun getBindingNonce(appWidgetId: Int): String? = preferences.getString(nonceKey(appWidgetId), null)

    fun getConfig(appWidgetId: Int): McpWidgetConfig? = read(configKey(appWidgetId))

    fun getSnapshot(appWidgetId: Int): McpWidgetSnapshot? = read(snapshotKey(appWidgetId))

    private inline fun <reified T> read(key: String): T? = preferences.getString(key, null)?.let {
        runCatching { JsonInstant.decodeFromString<T>(it) }.getOrNull()
    }

    internal fun binding(id: Int): WidgetBinding? = synchronized(preferences) {
        val config = getConfig(id) ?: return null
        val nonce = getBindingNonce(id)?.takeIf { it.isNotBlank() } ?: return null
        WidgetBinding(config, nonce)
    }

    /** A late worker must never overwrite a deleted or reconfigured instance. */
    internal fun saveSnapshot(
        id: Int,
        nonce: String,
        snapshot: McpWidgetSnapshot
    ): Boolean = synchronized(preferences) {
        if (getBindingNonce(id) != nonce) return false
        preferences.edit { putString(snapshotKey(id), JsonInstant.encodeToString(snapshot)) }
        true
    }

    internal fun removeWidget(id: Int) = synchronized(preferences) {
        preferences.edit {
            remove(configKey(id))
            remove(nonceKey(id))
            remove(snapshotKey(id))
            remove(refreshKey(id))
        }
    }

    internal fun tryAcquireRefresh(id: Int): Boolean = synchronized(preferences) {
        val time = now()
        val key = refreshKey(id)
        if (preferences.contains(key) && time - preferences.getLong(key, 0L) in 0L until 1_000L) return false
        preferences.edit { putLong(key, time) }
        true
    }

    fun widgetIds(): Set<Int> = preferences.all.keys.mapNotNull { key ->
        if (key.startsWith(CONFIG_PREFIX)) key.removePrefix(CONFIG_PREFIX).toIntOrNull() else null
    }.toSet()

    internal fun startPin(
        config: McpWidgetConfig,
        tool: McpWidgetToolInfo,
        existingIds: Set<Int>,
    ): McpWidgetPendingBinding? = synchronized(preferences) {
        if (pendingBinding() != null) return null
        val pending = McpWidgetPendingBinding(config, tool, newNonce(), now(), existingIds)
        preferences.edit { putString(PENDING_KEY, JsonInstant.encodeToString(pending)) }
        pending
    }

    internal fun pendingBinding(): McpWidgetPendingBinding? = synchronized(preferences) {
        if (!preferences.contains(PENDING_KEY)) return null
        val pending = read<McpWidgetPendingBinding>(PENDING_KEY)
        if (pending == null || !pending.isCurrent(now())) {
            preferences.edit { remove(PENDING_KEY) }
            return null
        }
        pending
    }

    internal fun cancelPin(nonce: String): Unit = synchronized(preferences) {
        if (pendingBinding()?.nonce == nonce) preferences.edit { remove(PENDING_KEY) }
    }

    /** Consume the pin and create the binding in one edit. Manual placement has no pending token. */
    internal fun bindWidget(id: Int, config: McpWidgetConfig, pinNonce: String? = null): Boolean =
        synchronized(preferences) {
            val pending = pendingBinding()
            if (pending?.nonce != pinNonce || id <= 0 || preferences.contains(configKey(id))) return false
            if (pending != null && (id in pending.existingIds || pending.config != config)) return false
            preferences.edit {
                remove(PENDING_KEY)
                putString(configKey(id), JsonInstant.encodeToString(config))
                putString(nonceKey(id), newNonce())
                putString(snapshotKey(id), JsonInstant.encodeToString(McpWidgetSnapshot()))
            }
            true
        }

    private fun configKey(id: Int) = "$CONFIG_PREFIX$id"
    private fun snapshotKey(id: Int) = "snapshot_$id"
    private fun nonceKey(id: Int) = "nonce_$id"
    private fun refreshKey(id: Int) = "refresh_$id"

    companion object {
        const val PREFS_NAME = "mcp_widgets"
        private const val CONFIG_PREFIX = "config_"
        private const val PENDING_KEY = "pending_config"
    }
}
