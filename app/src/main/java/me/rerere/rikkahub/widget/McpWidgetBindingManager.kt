package me.rerere.rikkahub.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.os.Bundle

/** Entry point used by the UI after the user has reviewed the MCP binding. */
class McpWidgetBindingManager(
    private val store: McpWidgetStore,
) {
    fun confirmAndBind(
        appWidgetId: Int,
        config: McpWidgetConfig,
        tool: McpWidgetToolInfo,
        userConfirmed: Boolean,
        nonce: String? = null,
    ): McpWidgetValidation {
        if (!userConfirmed) return McpWidgetValidation.failure("user confirmation is required")
        val validation = McpWidgetValidator.validate(config, tool)
        if (!validation.valid) return validation
        if (appWidgetId < 0) return McpWidgetValidation.failure("invalid appWidgetId")
        store.bindWidget(appWidgetId, config, nonce ?: McpWidgetStore.newNonce())
        return McpWidgetValidation.ok
    }

    /** Requests launcher confirmation. The pending binding carries trusted metadata and a nonce. */
    fun requestPin(
        context: Context,
        config: McpWidgetConfig,
        tool: McpWidgetToolInfo,
        userConfirmed: Boolean,
    ): Boolean {
        if (!userConfirmed) return false
        val validation = McpWidgetValidator.validate(config, tool)
        if (!validation.valid) return false
        val app = context.applicationContext
        val manager = AppWidgetManager.getInstance(app)
        val provider = McpWidgetProvider.component(app)
        if (!manager.isRequestPinAppWidgetSupported) return false
        val nonce = McpWidgetStore.newNonce()
        store.savePendingBinding(McpWidgetPendingBinding(config, tool, nonce))
        val callbackIntent = Intent(app, McpWidgetProvider::class.java)
            .setAction(McpWidgetProvider.ACTION_PINNED)
            .putExtra(McpWidgetProvider.EXTRA_NONCE, nonce)
        val callback = PendingIntent.getBroadcast(
            app,
            nonce.hashCode(),
            callbackIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return manager.requestPinAppWidget(provider, Bundle.EMPTY, callback)
    }

    /** Deliberately rejects untrusted callers that do not provide server tool metadata. */
    fun requestPin(context: Context, config: McpWidgetConfig, userConfirmed: Boolean): Boolean = false
}
