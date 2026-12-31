package me.rerere.rikkahub.service

import android.content.Context
import androidx.annotation.StringRes
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import me.rerere.rikkahub.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.MEDIA_CREATION_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.MEMORY_DREAM_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.WEB_SERVER_NOTIFICATION_CHANNEL_ID

internal enum class ForegroundChannel(
    private val id: String,
    @StringRes private val nameRes: Int,
    private val importance: Int = NotificationManagerCompat.IMPORTANCE_LOW,
    private val showBadge: Boolean = true,
) {
    ChatLiveUpdate(
        CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
        R.string.notification_channel_chat_live_update,
        // Android 16 只硬性排除 IMPORTANCE_MIN，但 ColorOS 16 流体云不会提升静默的低重要度渠道，
        // 同时新渠道必须静音，避免默认重要度产生提示音。
        NotificationManagerCompat.IMPORTANCE_DEFAULT,
        showBadge = false,
    ),
    WebServer(WEB_SERVER_NOTIFICATION_CHANNEL_ID, R.string.notification_channel_web_server, showBadge = false),
    MediaCreation(
        MEDIA_CREATION_NOTIFICATION_CHANNEL_ID,
        R.string.media_creation_title,
        NotificationManagerCompat.IMPORTANCE_DEFAULT,
    ),
    MemoryDream(MEMORY_DREAM_NOTIFICATION_CHANNEL_ID, R.string.memory_dream_title, showBadge = false);

    fun channel(getString: (Int) -> String): NotificationChannelCompat =
        NotificationChannelCompat.Builder(id, importance)
            .setName(getString(nameRes))
            .setVibrationEnabled(false)
            .setShowBadge(showBadge)
            .apply {
                if (this@ForegroundChannel == ChatLiveUpdate) setSound(null, null)
            }
            .build()

    fun notificationBuilder(context: Context): NotificationCompat.Builder {
        // Android validates the channel asynchronously; a catch around startForeground is too late.
        NotificationManagerCompat.from(context).createNotificationChannel(channel(context::getString))
        return NotificationCompat.Builder(context, id).setSmallIcon(R.drawable.ic_stat_rikkahub)
    }
}
