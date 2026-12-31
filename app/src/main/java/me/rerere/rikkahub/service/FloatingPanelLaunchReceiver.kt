package me.rerere.rikkahub.service

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import me.rerere.rikkahub.conversationIntent
import me.rerere.rikkahub.data.datastore.SettingsStore
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.uuid.Uuid

/**
 * Live Update / 流体云 / 胶囊通知被点开时，若悬浮小窗已开启且有悬浮窗权限，
 * 直接展开对应会话的悬浮小窗（与点悬浮球一致），不再跳到全屏聊天页。
 */
class FloatingPanelLaunchReceiver : BroadcastReceiver(), KoinComponent {
    private val tracker: ChatFloatingTracker by inject()
    private val settingsStore: SettingsStore by inject()

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_OPEN_FLOATING_PANEL) return
        val conversationId = intent.getStringExtra(EXTRA_CONVERSATION_ID)
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
            ?: return
        val floatingEnabled = settingsStore.settingsFlow.value.displaySetting.enableFloatingChatWindow
        if (floatingEnabled && Settings.canDrawOverlays(context)) {
            tracker.wake(conversationId)
        } else {
            // 通知发出后用户关了悬浮小窗或撤了权限，退回到普通聊天页。
            runCatching {
                context.startActivity(
                    conversationIntent(context, conversationId.toString())
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.onFailure {
                Log.w(TAG, "Unable to open conversation from notification", it)
            }
        }
    }

    companion object {
        private const val TAG = "FloatingPanelLaunch"
        const val ACTION_OPEN_FLOATING_PANEL = "me.rerere.rikkahub.action.OPEN_FLOATING_PANEL"
        const val EXTRA_CONVERSATION_ID = "conversation_id"
    }
}

/**
 * 会话通知的点击跳转：需要悬浮小窗且可用时用广播唤起悬浮小窗，否则按原方式打开全屏会话页。
 */
internal fun conversationPendingIntent(
    context: Context,
    conversationId: String,
    requestCode: Int,
    preferFloatingPanel: Boolean,
    floatingPanelEnabled: Boolean,
): PendingIntent {
    val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    if (preferFloatingPanel && floatingPanelEnabled && Settings.canDrawOverlays(context)) {
        val intent = Intent(context, FloatingPanelLaunchReceiver::class.java).apply {
            action = FloatingPanelLaunchReceiver.ACTION_OPEN_FLOATING_PANEL
            putExtra(FloatingPanelLaunchReceiver.EXTRA_CONVERSATION_ID, conversationId)
        }
        return PendingIntent.getBroadcast(context, requestCode, intent, flags)
    }
    return PendingIntent.getActivity(
        context,
        requestCode,
        conversationIntent(context, conversationId),
        flags,
    )
}
