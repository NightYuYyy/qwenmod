package me.rerere.rikkahub.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import org.koin.java.KoinJavaComponent.getKoin

class McpWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val app = context.applicationContext
        val store = McpWidgetStore(app)
        ids.forEach { updateWidget(app, manager, it, store.getSnapshot(it)) }
        McpWidgetRefreshScheduler.ensureScheduled(app)
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_PINNED) {
            val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            if (id != AppWidgetManager.INVALID_APPWIDGET_ID) {
                McpWidgetStore(context).takePendingConfig()?.let { McpWidgetStore(context).bindWidget(id, it) }
                McpWidgetRefreshScheduler.ensureScheduled(context)
            }
            return
        }
        if (intent.action != ACTION_REFRESH) {
            super.onReceive(context, intent)
            return
        }
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (id == AppWidgetManager.INVALID_APPWIDGET_ID) return
        val pending = goAsync()
        val app = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                getKoin().get<McpWidgetRefreshCoordinator>().refreshWidget(id)
                updateWidget(app, AppWidgetManager.getInstance(app), id, McpWidgetStore(app).getSnapshot(id))
            } finally {
                pending.finish()
            }
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        val store = McpWidgetStore(context)
        appWidgetIds.forEach(store::removeWidget)
        if (store.widgetIds().isEmpty()) McpWidgetRefreshScheduler.cancel(context)
    }

    override fun onDisabled(context: Context) {
        McpWidgetRefreshScheduler.cancel(context)
    }

    companion object {
        const val ACTION_REFRESH = "me.rerere.rikkahub.widget.REFRESH"
        const val ACTION_PINNED = "me.rerere.rikkahub.widget.PINNED"

        fun updateWidget(context: Context, manager: AppWidgetManager, id: Int, snapshot: McpWidgetSnapshot?) {
            val views = RemoteViews(context.packageName, R.layout.widget_mcp_fixed)
            val refreshIntent = Intent(context, McpWidgetProvider::class.java).setAction(ACTION_REFRESH)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
            views.setOnClickPendingIntent(
                R.id.widget_refresh,
                PendingIntent.getBroadcast(
                    context,
                    id,
                    refreshIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                ),
            )
            val render = snapshot?.render
            views.setTextViewText(R.id.widget_title, render?.title ?: "MCP widget")
            views.setTextViewText(
                R.id.widget_hero,
                render?.let {
                    listOf(
                        it.heroLabel,
                        it.heroValue + it.heroUnit
                    ).filter { text -> text.isNotBlank() }.joinToString("  ")
                }.orEmpty()
            )
            views.setTextViewText(
                R.id.widget_metrics,
                render?.metrics?.joinToString("  ") { "${it.label}: ${it.value}${it.unit}" }.orEmpty()
            )
            val status = when (snapshot?.status) {
                McpWidgetSnapshotStatus.STALE -> "Stale · ${snapshot.errorMessage.orEmpty()}"
                McpWidgetSnapshotStatus.ERROR -> "Waiting for update · ${snapshot.errorMessage.orEmpty()}"
                McpWidgetSnapshotStatus.WAITING, null -> "Waiting for first update"
                McpWidgetSnapshotStatus.SUCCESS -> ""
            }
            views.setTextViewText(
                R.id.widget_body,
                listOf(render?.body.orEmpty(), status).filter { it.isNotBlank() }.joinToString("\n")
            )
            views.setTextViewText(R.id.widget_footer, render?.footer.orEmpty())
            manager.updateAppWidget(id, views)
        }

        fun component(context: Context) = ComponentName(context, McpWidgetProvider::class.java)
    }
}
