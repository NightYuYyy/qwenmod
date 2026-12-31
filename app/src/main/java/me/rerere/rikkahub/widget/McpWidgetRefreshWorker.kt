package me.rerere.rikkahub.widget

import android.content.Context
import android.appwidget.AppWidgetManager
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import org.koin.java.KoinJavaComponent.getKoin
import java.util.concurrent.TimeUnit
import androidx.work.workDataOf

private const val MCP_WIDGET_WORK_ID_KEY = "widget_id"

class McpWidgetRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext
        val store = McpWidgetStore(app)
        if (store.widgetIds().isEmpty()) return Result.success()
        return runCatching {
            val id = inputData.getInt(MCP_WIDGET_WORK_ID_KEY, AppWidgetManager.INVALID_APPWIDGET_ID)
            if (id == AppWidgetManager.INVALID_APPWIDGET_ID) {
                getKoin().get<McpWidgetRefreshCoordinator>().refreshAll()
            } else {
                if (store.getConfig(id) == null) return@runCatching
                getKoin().get<McpWidgetRefreshCoordinator>().refreshWidget(id)
            }
            val manager = android.appwidget.AppWidgetManager.getInstance(app)
            val ids = if (id == AppWidgetManager.INVALID_APPWIDGET_ID) store.widgetIds() else setOf(id)
            ids.forEach { widgetId ->
                McpWidgetProvider.updateWidget(app, manager, widgetId, store.getSnapshot(widgetId))
            }
        }.fold({ Result.success() }, { Result.retry() })
    }
}

object McpWidgetRefreshScheduler {
    private const val UNIQUE_WORK_PREFIX = "mcp-widget-refresh-"
    private const val LEGACY_UNIQUE_WORK = "mcp-widget-refresh"

    fun ensureScheduled(context: Context) {
        val app = context.applicationContext
        if (McpWidgetStore(app).widgetIds().isEmpty()) return
        WorkManager.getInstance(app).cancelUniqueWork(LEGACY_UNIQUE_WORK)
        val store = McpWidgetStore(app)
        store.bindings().forEach { (widgetId, config) ->
            val interval = config.refreshMinutes.toLong()
                .coerceIn(MCP_WIDGET_MIN_REFRESH_MINUTES.toLong(), MCP_WIDGET_MAX_REFRESH_MINUTES.toLong())
            val request = PeriodicWorkRequestBuilder<McpWidgetRefreshWorker>(interval, TimeUnit.MINUTES)
                .setInputData(workDataOf(MCP_WIDGET_WORK_ID_KEY to widgetId))
                .build()
            WorkManager.getInstance(app).enqueueUniquePeriodicWork(
                "$UNIQUE_WORK_PREFIX$widgetId",
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }
    }

    fun cancel(context: Context) {
        val app = context.applicationContext
        McpWidgetStore(app).widgetIds().forEach { id ->
            cancelWidget(app, id)
        }
    }

    fun cancelWidget(context: Context, widgetId: Int) {
        WorkManager.getInstance(context.applicationContext)
            .cancelUniqueWork("$UNIQUE_WORK_PREFIX$widgetId")
    }

}
