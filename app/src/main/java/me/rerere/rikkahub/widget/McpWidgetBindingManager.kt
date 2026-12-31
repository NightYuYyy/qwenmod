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
    ): McpWidgetValidation {
        if (!userConfirmed) return McpWidgetValidation.failure("user confirmation is required")
        val validation = McpWidgetValidator.validate(config, tool)
        if (!validation.valid) return validation
        if (appWidgetId < 0) return McpWidgetValidation.failure("invalid appWidgetId")
        store.bindWidget(appWidgetId, config)
        return McpWidgetValidation.ok
    }

    /** Requests a launcher confirmation. No binding is persisted until the launcher returns an id. */
    fun requestPin(context: Context, config: McpWidgetConfig, userConfirmed: Boolean): Boolean {
        if (!userConfirmed || !McpWidgetValidator.validate(config).valid) return false
        val app = context.applicationContext
        val manager = AppWidgetManager.getInstance(app)
        val provider = McpWidgetProvider.component(app)
        if (!manager.isRequestPinAppWidgetSupported) return false
        store.savePendingConfig(config)
        val callbackIntent = Intent(app, McpWidgetProvider::class.java).setAction(McpWidgetProvider.ACTION_PINNED)
        val callback = PendingIntent.getBroadcast(
            app,
            config.hashCode(),
            callbackIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return manager.requestPinAppWidget(provider, Bundle.EMPTY, callback)
    }
}
