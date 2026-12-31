package me.rerere.rikkahub.widget

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import org.koin.java.KoinJavaComponent.getKoin
import java.util.concurrent.TimeUnit

private const val IDS = "widget_ids"
private const val INTERVAL = "refresh_minutes"
private const val EXPIRE_PIN = "expire_pin"

/** Resolve live IDs at execution time. Avoid initializing MCP for empty or cancelled batches. */
internal suspend fun McpWidgetStore.refreshPlacedWidgets(
    host: WidgetHost,
    requested: Set<Int>?,
    minutes: Int,
    coordinator: () -> McpWidgetRefreshCoordinator,
) {
    val ids = host.liveIds().filterTo(mutableSetOf()) { id ->
        val config = getConfig(id) ?: return@filterTo false
        if (requested != null) id in requested else config.refreshMinutes == minutes
    }
    if (ids.isEmpty()) return
    val outcomes = coordinator().refreshAll(widgetIds = ids)
    val live = host.liveIds()
    outcomes.filter { it.widgetId in live }.forEach { host.render(it.widgetId) }
}

class McpWidgetRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext
        val store = getKoin().get<McpWidgetStore>()
        if (inputData.getBoolean(EXPIRE_PIN, false)) {
            store.pendingBinding() // Removes an expired request, never a newer valid one.
            return Result.success()
        }
        val host = AndroidWidgetHost(app)
        val requested = inputData.getIntArray(IDS)?.toSet()
        val minutes = inputData.getInt(INTERVAL, 0)
        return try {
            if (requested == null && minutes == 0) {
                // Replace previous builds' minimum-interval and per-ID jobs on their next wake.
                getKoin().get<McpWidgetBindingManager>().onUpdate(host.liveIds())
                val oldId = inputData.getInt("widget_id", 0)
                val suffix = if (oldId > 0) "-$oldId" else ""
                WorkManager.getInstance(app).cancelUniqueWork("mcp-widget-refresh$suffix")
                return Result.success()
            }
            store.refreshPlacedWidgets(host, requested, minutes) { getKoin().get<McpWidgetRefreshCoordinator>() }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Result.retry()
        }
    }
}

/** One periodic batch per distinct interval so equal widgets always share a refresh pass. */
internal object McpWidgetRefreshScheduler {
    private fun name(minutes: Int) = "mcp-widget-interval-$minutes"

    fun schedule(context: Context, minutes: Int) {
        val interval = minutes.coerceIn(MCP_WIDGET_MIN_REFRESH_MINUTES, MCP_WIDGET_MAX_REFRESH_MINUTES).toLong()
        val request = PeriodicWorkRequestBuilder<McpWidgetRefreshWorker>(interval, TimeUnit.MINUTES)
            .setInitialDelay(interval, TimeUnit.MINUTES)
            .setInputData(workDataOf(INTERVAL to minutes))
            .build()
        WorkManager.getInstance(
            context
        ).enqueueUniquePeriodicWork(name(minutes), ExistingPeriodicWorkPolicy.KEEP, request)
    }

    fun cancel(context: Context, minutes: Int) {
        WorkManager.getInstance(context).cancelUniqueWork(name(minutes))
    }

    fun refreshNow(context: Context, ids: Set<Int>) {
        val request = OneTimeWorkRequestBuilder<McpWidgetRefreshWorker>()
            .setInputData(workDataOf(IDS to ids.toIntArray()))
            .build()
        WorkManager.getInstance(context).enqueue(request)
    }

    fun scheduleExpiry(context: Context) {
        val request = OneTimeWorkRequestBuilder<McpWidgetRefreshWorker>()
            .setInitialDelay(PENDING_BINDING_TTL_MS, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(EXPIRE_PIN to true))
            .build()
        WorkManager.getInstance(context).enqueue(request)
    }
}
