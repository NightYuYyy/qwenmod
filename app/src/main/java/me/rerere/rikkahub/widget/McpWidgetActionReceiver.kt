package me.rerere.rikkahub.widget

import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.java.KoinJavaComponent.getKoin

/** Non-exported receiver for all widget-originated custom actions. */
class McpWidgetActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val nonce = intent.getStringExtra(EXTRA_NONCE) ?: return
        val store = McpWidgetStore(app)
        if (id == AppWidgetManager.INVALID_APPWIDGET_ID || nonce.isNullOrBlank() ||
            !isLiveWidget(app, id) || store.getBindingNonce(id) != nonce) return

        when (intent.action) {
            ACTION_REFRESH -> {
                if (!store.tryAcquireRefresh(id)) return
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        getKoin().get<McpWidgetRefreshCoordinator>().refreshWidget(id)
                        McpWidgetProvider.updateWidget(
                            app,
                            AppWidgetManager.getInstance(app),
                            id,
                            store.getSnapshot(id),
                        )
                    } finally {
                        pending.finish()
                    }
                }
            }
            ACTION_COPY -> {
                val snapshot = store.getSnapshot(id)
                val render = snapshot?.render ?: return
                val text = listOf(
                    render.title,
                    render.heroValue + render.heroUnit,
                    render.metrics.joinToString("  ") { "${it.label}: ${it.value}${it.unit}" },
                    render.body,
                    render.footer,
                ).filter(String::isNotBlank).joinToString("\n")
                app.getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(android.content.ClipData.newPlainText(render.title, text.take(MCP_WIDGET_MAX_RESPONSE_BYTES)))
            }
        }
    }

    private fun isLiveWidget(context: Context, id: Int): Boolean =
        AppWidgetManager.getInstance(context)
            .getAppWidgetIds(McpWidgetProvider.component(context)).contains(id)

    companion object {
        const val ACTION_REFRESH = "me.rerere.rikkahub.widget.REFRESH"
        const val ACTION_COPY = "me.rerere.rikkahub.widget.COPY"
        const val EXTRA_NONCE = "me.rerere.rikkahub.widget.NONCE"
    }
}

/** Handles only the immutable, nonce-bound callback created by requestPinAppWidget. */
class McpWidgetPinReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_PINNED) return
        val app = context.applicationContext
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val nonce = intent.getStringExtra(EXTRA_NONCE) ?: return
        val store = McpWidgetStore(app)
        val pending = store.pendingBinding()
        if (pending == null || pending.nonce != nonce || id == AppWidgetManager.INVALID_APPWIDGET_ID || !isLiveWidget(app, id)) {
            store.clearPendingBinding(nonce)
            return
        }
        store.takePendingBinding(nonce)
        val validation = McpWidgetBindingManager(store).confirmAndBind(
            appWidgetId = id,
            config = pending.config,
            tool = pending.tool,
            userConfirmed = true,
            nonce = nonce,
        )
        if (!validation.valid) return
        McpWidgetRefreshScheduler.ensureScheduled(app)
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                getKoin().get<McpWidgetRefreshCoordinator>().refreshWidget(id)
                McpWidgetProvider.updateWidget(
                    app,
                    AppWidgetManager.getInstance(app),
                    id,
                    store.getSnapshot(id),
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun isLiveWidget(context: Context, id: Int): Boolean =
        AppWidgetManager.getInstance(context)
            .getAppWidgetIds(McpWidgetProvider.component(context)).contains(id)

    companion object {
        const val ACTION_PINNED = "me.rerere.rikkahub.widget.PINNED"
        const val EXTRA_NONCE = "me.rerere.rikkahub.widget.NONCE"
    }
}
