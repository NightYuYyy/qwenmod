package me.rerere.rikkahub.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.os.Bundle

data class McpWidgetPinRequest(
    val nonce: String,
    val config: McpWidgetConfig,
    val tool: McpWidgetToolInfo,
)

/** Trusted entry point used by the UI or an in-app assistant after review. */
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

    /** Creates an expiring pending request. No durable widget binding is written here. */
    fun preparePin(
        context: Context,
        config: McpWidgetConfig,
        tool: McpWidgetToolInfo,
        userConfirmed: Boolean,
    ): McpWidgetPinRequest? {
        if (!userConfirmed) return null
        val validation = McpWidgetValidator.validate(config, tool)
        if (!validation.valid) return null
        val nonce = McpWidgetStore.newNonce()
        store.savePendingBinding(McpWidgetPendingBinding(config, tool, nonce))
        return McpWidgetPinRequest(nonce, config, tool)
    }

    /** Requests launcher pin confirmation and clears pending state if the request is rejected. */
    fun requestPin(
        context: Context,
        config: McpWidgetConfig,
        tool: McpWidgetToolInfo,
        userConfirmed: Boolean,
    ): Boolean {
        val request = preparePin(context, config, tool, userConfirmed) ?: return false
        return requestPreparedPin(context, request).also { accepted ->
            if (!accepted) store.clearPendingBinding(request.nonce)
        }
    }

    fun requestPreparedPin(context: Context, request: McpWidgetPinRequest): Boolean {
        val app = context.applicationContext
        val manager = AppWidgetManager.getInstance(app)
        if (!manager.isRequestPinAppWidgetSupported) return false
        val callbackIntent = Intent(app, McpWidgetPinReceiver::class.java)
            .setAction(McpWidgetPinReceiver.ACTION_PINNED)
            .putExtra(McpWidgetPinReceiver.EXTRA_NONCE, request.nonce)
        val callback = PendingIntent.getBroadcast(
            app,
            request.nonce.hashCode(),
            callbackIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val accepted = runCatching {
            manager.requestPinAppWidget(component(app), Bundle.EMPTY, callback)
        }.getOrDefault(false)
        return accepted
    }

    /** Builds the system widget-picker fallback for launchers without requestPinAppWidget. */
    fun launcherFallbackIntent(context: Context, request: McpWidgetPinRequest): Intent {
        val app = context.applicationContext
        val id = AppWidgetHost(app, FALLBACK_HOST_ID).allocateAppWidgetId()
        val pending = store.pendingBinding() ?: error("widget pin request expired")
        store.savePendingBinding(pending.copy(fallbackAppWidgetId = id))
        return Intent(AppWidgetManager.ACTION_APPWIDGET_PICK)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, McpWidgetProvider.component(app))
    }

    /** Consumes a successful system-picker result and persists only after provider confirmation. */
    fun confirmFallback(
        context: Context,
        appWidgetId: Int,
        nonce: String,
        userConfirmed: Boolean = true,
    ): McpWidgetValidation {
        val app = context.applicationContext
        val manager = AppWidgetManager.getInstance(app)
        val pending = store.takePendingBinding(nonce)
            ?: return McpWidgetValidation.failure("widget pin request expired or was cancelled")
        if (pending.fallbackAppWidgetId != null && pending.fallbackAppWidgetId != appWidgetId) {
            return McpWidgetValidation.failure("widget pin result did not match the request")
        }
        if (manager.getAppWidgetInfo(appWidgetId)?.provider != McpWidgetProvider.component(app)) {
            return McpWidgetValidation.failure("widget provider was not confirmed by the launcher")
        }
        return confirmAndBind(appWidgetId, pending.config, pending.tool, userConfirmed, nonce)
    }

    fun cancelPending(nonce: String?) = store.clearPendingBinding(nonce)

    /** Deliberately rejects untrusted callers that do not provide server tool metadata. */
    fun requestPin(context: Context, config: McpWidgetConfig, userConfirmed: Boolean): Boolean = false

    companion object {
        private const val FALLBACK_HOST_ID = 0x52494B4B
    }
}
