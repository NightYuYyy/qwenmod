package me.rerere.rikkahub.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import org.koin.java.KoinJavaComponent.getKoin

internal class AndroidWidgetHost(context: Context) : WidgetHost {
    private val app = context.applicationContext
    private val manager = AppWidgetManager.getInstance(app)
    private val provider = McpWidgetProvider.component(app)

    override val supportsPin: Boolean get() = manager.isRequestPinAppWidgetSupported
    override fun liveIds(): Set<Int> = manager.getAppWidgetIds(provider).toSet()

    override fun requestPin(nonce: String): Boolean {
        // The launcher fills in EXTRA_APPWIDGET_ID on success. Keep the target, action and
        // unique data fixed, and grant this one-shot callback only to the system pin request.
        val intent = Intent(app, McpWidgetPinReceiver::class.java)
            .setAction(ACTION_PINNED)
            .setData(Uri.parse(pinCallbackUri(nonce)))
            .putExtra(EXTRA_NONCE, nonce)
        val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val callback = PendingIntent.getBroadcast(app, 0, intent, PendingIntent.FLAG_ONE_SHOT or mutable)
        var accepted = false
        try {
            // Android sends no callback for a dismissed launcher dialog.
            McpWidgetRefreshScheduler.scheduleExpiry(app)
            accepted = manager.requestPinAppWidget(provider, Bundle.EMPTY, callback)
            return accepted
        } finally {
            if (!accepted) callback.cancel()
        }
    }

    override fun render(id: Int) = McpWidgetProvider.updateWidget(app, manager, id)
    override fun schedule(minutes: Int) = McpWidgetRefreshScheduler.schedule(app, minutes)
    override fun cancel(minutes: Int) = McpWidgetRefreshScheduler.cancel(app, minutes)
    override fun refresh(ids: Set<Int>) = McpWidgetRefreshScheduler.refreshNow(app, ids)

    override fun copy(text: String) {
        app.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("MCP widget", text))
    }
}

class McpWidgetActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.component != ComponentName(context, McpWidgetActionReceiver::class.java)) return
        getKoin().get<McpWidgetBindingManager>().onAction(
            intent.action,
            intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID),
            intent.getStringExtra(EXTRA_NONCE),
        )
    }
}

class McpWidgetPinReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.component != ComponentName(context, McpWidgetPinReceiver::class.java)) return
        getKoin().get<McpWidgetBindingManager>().onPinned(
            intent.action,
            intent.dataString,
            intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID),
            intent.getStringExtra(EXTRA_NONCE),
        )
    }
}
