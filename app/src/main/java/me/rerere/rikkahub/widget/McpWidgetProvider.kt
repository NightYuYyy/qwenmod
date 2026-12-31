package me.rerere.rikkahub.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.widget.RemoteViews
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import org.koin.java.KoinJavaComponent.getKoin
import java.text.DateFormat
import java.util.Date

/** The exported component receives only the platform APPWIDGET_UPDATE callback. */
class McpWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val app = context.applicationContext
        val store = McpWidgetStore(app)
        val liveIds = manager.getAppWidgetIds(component(app)).toSet()
        val authorizedIds = ids.filter { it in liveIds }
        authorizedIds.forEach { id -> updateWidget(app, manager, id, store.getSnapshot(id)) }
        McpWidgetRefreshScheduler.ensureScheduled(app)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (authorizedIds.any { store.getConfig(it) != null }) {
                    getKoin().get<McpWidgetRefreshCoordinator>().refreshAll()
                }
                authorizedIds.forEach { id ->
                    if (store.getConfig(id) != null) {
                        updateWidget(app, AppWidgetManager.getInstance(app), id, store.getSnapshot(id))
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        val store = McpWidgetStore(context)
        appWidgetIds.forEach {
            McpWidgetRefreshScheduler.cancelWidget(context, it)
            store.removeWidget(it)
        }
        if (store.widgetIds().isEmpty()) McpWidgetRefreshScheduler.cancel(context)
    }

    override fun onDisabled(context: Context) {
        McpWidgetRefreshScheduler.cancel(context)
    }

    companion object {
        const val ACTION_OPEN_WIDGET = "me.rerere.rikkahub.widget.OPEN"

        fun updateWidget(context: Context, manager: AppWidgetManager, id: Int, snapshot: McpWidgetSnapshot?) {
            val views = RemoteViews(context.packageName, R.layout.widget_mcp_fixed)
            val nonce = McpWidgetStore(context).getBindingNonce(id)
            val refreshIntent = Intent(context, McpWidgetActionReceiver::class.java)
                .setAction(McpWidgetActionReceiver.ACTION_REFRESH)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                .putExtra(McpWidgetActionReceiver.EXTRA_NONCE, nonce)
            views.setOnClickPendingIntent(
                R.id.widget_refresh,
                PendingIntent.getBroadcast(
                    context,
                    id * 3,
                    refreshIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            val copyIntent = Intent(context, McpWidgetActionReceiver::class.java)
                .setAction(McpWidgetActionReceiver.ACTION_COPY)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                .putExtra(McpWidgetActionReceiver.EXTRA_NONCE, nonce)
            views.setOnClickPendingIntent(
                R.id.widget_copy,
                PendingIntent.getBroadcast(
                    context,
                    id * 3 + 1,
                    copyIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            val openIntent = Intent(context, RouteActivity::class.java)
                .setAction(ACTION_OPEN_WIDGET)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            views.setOnClickPendingIntent(
                R.id.widget_root,
                PendingIntent.getActivity(
                    context,
                    id * 3 + 2,
                    openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            val render = snapshot?.render
            views.setTextViewText(R.id.widget_title, render?.title ?: "MCP widget")
            views.setTextViewText(
                R.id.widget_hero,
                render?.let { listOf(it.heroLabel, it.heroValue + it.heroUnit) }
                    ?.filter(String::isNotBlank)?.joinToString("  ").orEmpty(),
            )
            views.setTextViewText(
                R.id.widget_metrics,
                render?.metrics?.joinToString("  ") { "${it.label}: ${it.value}${it.unit}" }.orEmpty(),
            )
            val status = when (snapshot?.status) {
                McpWidgetSnapshotStatus.STALE -> "Stale data · ${snapshot.errorMessage.orEmpty()}"
                McpWidgetSnapshotStatus.ERROR -> "Update failed · ${snapshot.errorMessage.orEmpty()}"
                McpWidgetSnapshotStatus.WAITING, null -> "Waiting for first update"
                McpWidgetSnapshotStatus.SUCCESS -> snapshot.lastSuccessAt?.let {
                    "Updated ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it))}"
                }.orEmpty()
            }
            views.setTextViewText(
                R.id.widget_body,
                listOf(render?.body.orEmpty(), status).filter(String::isNotBlank).joinToString("\n"),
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
            val heroSize = when (render.size) {
                "2x2" -> 20f
                "4x4" -> 30f
                else -> 26f
            }
            views.setTextViewTextSize(R.id.widget_hero, android.util.TypedValue.COMPLEX_UNIT_SP, heroSize)
            if (render.template == "status") {
                views.setTextViewText(R.id.widget_hero, "")
                views.setTextViewText(R.id.widget_metrics, "")
            }
            val background = render.background?.let { runCatching { Color.parseColor(it) }.getOrNull() }
                ?: if (dark) 0xff202124.toInt() else 0xfff5f5f5.toInt()
            views.setInt(R.id.widget_root, "setBackgroundColor", background)
        }

        fun component(context: Context) = ComponentName(context, McpWidgetProvider::class.java)
    }
}
