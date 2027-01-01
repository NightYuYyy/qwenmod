package me.rerere.rikkahub.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.core.graphics.ColorUtils
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import org.koin.java.KoinJavaComponent.getKoin
import java.text.DateFormat
import java.util.Date

/** Non-exported. System lifecycle callbacks only enqueue work, never wait on a network request. */
class McpWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        getKoin().get<McpWidgetBindingManager>().onUpdate(ids.toSet())
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        val bindings = getKoin().get<McpWidgetBindingManager>()
        appWidgetIds.forEach(bindings::delete)
    }

    override fun onDisabled(context: Context) {
        val bindings = getKoin().get<McpWidgetBindingManager>()
        val live = AppWidgetManager.getInstance(context).getAppWidgetIds(component(context)).toSet()
        (McpWidgetStore(context).widgetIds() - live).forEach(bindings::delete)
    }

    companion object {
        fun component(context: Context) = ComponentName(context, McpWidgetProvider::class.java)

        internal fun updateWidget(context: Context, manager: AppWidgetManager, id: Int) {
            val store = McpWidgetStore(context)
            val binding = store.binding(id)
            val config = binding?.config
            val snapshot = store.getSnapshot(id) ?: McpWidgetSnapshot()
            val render = snapshot.render
            val views = RemoteViews(context.packageName, R.layout.widget_mcp_fixed)
            val open = Intent(context, RouteActivity::class.java)
                .setAction(ACTION_OPEN_WIDGET)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            views.setOnClickPendingIntent(
                R.id.widget_root,
                PendingIntent.getActivity(context, id, open, PendingIntent.FLAG_IMMUTABLE),
            )
            fun action(view: Int, name: String, visible: Boolean) {
                views.setViewVisibility(view, if (visible) View.VISIBLE else View.GONE)
                if (!visible || binding == null) return
                val intent = Intent(context, McpWidgetActionReceiver::class.java)
                    .setAction(name)
                    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                    .putExtra(EXTRA_NONCE, binding.nonce)
                views.setOnClickPendingIntent(
                    view,
                    PendingIntent.getBroadcast(
                        context,
                        id,
                        intent,
                        PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    ),
                )
            }
            action(R.id.widget_refresh, ACTION_REFRESH, binding != null)
            action(R.id.widget_copy, ACTION_COPY, binding != null && render != null)

            val theme = render?.theme ?: config?.presentation?.theme ?: config?.theme
            val night = when (theme) {
                "night" -> true
                "light" -> false
                else -> (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
            }
            val surface = if (night) 0xff202124.toInt() else 0xfff5f5f5.toInt()
            val background = (render?.background ?: config?.background)?.let {
                ColorUtils.compositeColors(Color.parseColor(it), surface)
            } ?: surface
            val foreground = if (ColorUtils.calculateLuminance(background) > 0.179) Color.BLACK else Color.WHITE
            views.setInt(R.id.widget_root, "setBackgroundColor", background)
            views.setTextColor(R.id.widget_refresh, foreground)
            views.setTextColor(R.id.widget_copy, foreground)
            fun text(view: Int, value: String) {
                views.setTextViewText(view, value)
                views.setTextColor(view, foreground)
                views.setViewVisibility(view, if (value.isBlank() &&
                    view != R.id.widget_body) {
                    View.GONE
                } else {
                    View.VISIBLE
                })
            }
            text(R.id.widget_title, render?.title ?: config?.header?.title ?: "MCP widget #$id")
            text(R.id.widget_hero, render?.heroText().orEmpty())
            text(R.id.widget_metrics, render?.metricsText().orEmpty())
            val body = if (binding == null) {
                "Tap to configure widget #$id"
            } else {
                listOf(snapshot.statusText(), render?.body.orEmpty()).filter(String::isNotBlank).joinToString("\n")
            }
            text(R.id.widget_body, body)
            text(
                R.id.widget_footer,
                snapshot.footerText { DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it)) }
            )
            val size = render?.size ?: config?.presentation?.size ?: config?.size
            val heroSize = when (size) {
                "2x2" -> 18f
                "4x4" -> 30f
                else -> 23f
            }
            views.setTextViewTextSize(R.id.widget_hero, TypedValue.COMPLEX_UNIT_SP, heroSize)
            views.setInt(R.id.widget_metrics, "setMaxLines", if (size == "4x4") 4 else 1)
            manager.updateAppWidget(id, views)
        }
    }
}
