package me.rerere.rikkahub.widget

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import org.koin.java.KoinJavaComponent.getKoin
import java.util.concurrent.TimeUnit

class McpWidgetRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext
        val store = McpWidgetStore(app)
        if (store.widgetIds().isEmpty()) return Result.success()
        return runCatching {
            getKoin().get<McpWidgetRefreshCoordinator>().refreshAll()
            val manager = android.appwidget.AppWidgetManager.getInstance(app)
            store.widgetIds().forEach { id ->
                McpWidgetProvider.updateWidget(app, manager, id, store.getSnapshot(id))
            }
        }.fold({ Result.success() }, { Result.retry() })
    }
}

object McpWidgetRefreshScheduler {
    private const val UNIQUE_WORK = "mcp-widget-refresh"
    private const val MINUTES = 15L

    fun ensureScheduled(context: Context) {
        val app = context.applicationContext
        if (McpWidgetStore(app).widgetIds().isEmpty()) return
        val interval = McpWidgetStore(app).bindings().values
            .minOfOrNull { it.refreshMinutes.toLong() }
            ?.coerceIn(MCP_WIDGET_MIN_REFRESH_MINUTES.toLong(), MCP_WIDGET_MAX_REFRESH_MINUTES.toLong())
            ?: MINUTES
        val request = PeriodicWorkRequestBuilder<McpWidgetRefreshWorker>(interval, TimeUnit.MINUTES).build()
        WorkManager.getInstance(app).enqueueUniquePeriodicWork(UNIQUE_WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(UNIQUE_WORK)
    }
}
