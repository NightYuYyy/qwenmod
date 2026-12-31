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
        val action = intent.action
        if (action == ACTION_PINNED) {
            val app = context.applicationContext
            val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            val nonce = intent.getStringExtra(EXTRA_NONCE)
            if (!isAuthorizedIntent(app, intent, id, nonce) || !isLiveWidget(app, id)) return
            val pending = nonce?.let { McpWidgetStore(app).takePendingBinding(it) } ?: return
            val validation = McpWidgetBindingManager(McpWidgetStore(app)).confirmAndBind(
                appWidgetId = id,
                config = pending.config,
                tool = pending.tool,
                userConfirmed = true,
                nonce = nonce,
            )
            if (!validation.valid) return
            McpWidgetRefreshScheduler.ensureScheduled(app)
            return
        }
        if (action != ACTION_REFRESH) {
            super.onReceive(context, intent)
            return
        }
        val app = context.applicationContext
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val nonce = intent.getStringExtra(EXTRA_NONCE)
        if (!isAuthorizedIntent(app, intent, id, nonce) || !isLiveWidget(app, id) ||
            nonce != McpWidgetStore(app).getBindingNonce(id)) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                getKoin().get<McpWidgetRefreshCoordinator>().refreshWidget(id)
                updateWidget(app, AppWidgetManager.getInstance(app), id, McpWidgetStore(app).getSnapshot(id))
            } finally {
                pending.finish()
            }
        }
    }

    private fun isAuthorizedIntent(context: Context, intent: Intent, id: Int, nonce: String?): Boolean {
        val component = intent.component ?: return false
        return component == component(context) && id != AppWidgetManager.INVALID_APPWIDGET_ID &&
            !nonce.isNullOrBlank()
    }

    private fun isLiveWidget(context: Context, id: Int): Boolean =
        AppWidgetManager.getInstance(context).getAppWidgetIds(component(context)).contains(id)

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
        const val EXTRA_NONCE = "me.rerere.rikkahub.widget.NONCE"

        fun updateWidget(context: Context, manager: AppWidgetManager, id: Int, snapshot: McpWidgetSnapshot?) {
            val views = RemoteViews(context.packageName, R.layout.widget_mcp_fixed)
            val nonce = McpWidgetStore(context).getBindingNonce(id)
            val refreshIntent = Intent(context, McpWidgetProvider::class.java).setAction(ACTION_REFRESH)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                .putExtra(EXTRA_NONCE, nonce)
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
            render?.let { applyPresentation(context, views, it) }
            manager.updateAppWidget(id, views)
        }

        private fun applyPresentation(context: Context, views: RemoteViews, render: McpWidgetRenderSnapshot) {
            val dark = when (render.theme) {
                "night" -> true
                "light" -> false
                else -> (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                    android.content.res.Configuration.UI_MODE_NIGHT_YES
            }
            val primary = if (dark) 0xfff5f5f5.toInt() else 0xff202124.toInt()
            val secondary = if (dark) 0xffbdbdbd.toInt() else 0xff4f4f4f.toInt()
            views.setTextColor(R.id.widget_title, primary)
            views.setTextColor(R.id.widget_hero, primary)
            views.setTextColor(R.id.widget_metrics, secondary)
            views.setTextColor(R.id.widget_body, secondary)
            views.setTextColor(R.id.widget_footer, secondary)
            val heroSize = when (render.size) { "2x2" -> 20f; "4x4" -> 30f; else -> 26f }
            views.setTextViewTextSize(R.id.widget_hero, android.util.TypedValue.COMPLEX_UNIT_SP, heroSize)
            if (render.template == "status") {
                views.setTextViewText(R.id.widget_hero, "")
                views.setTextViewText(R.id.widget_metrics, "")
            }
        }

        fun component(context: Context) = ComponentName(context, McpWidgetProvider::class.java)
    }
}
