package me.rerere.rikkahub.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import org.koin.android.ext.android.inject
import kotlin.uuid.Uuid

private const val TAG = "ChatGenerationFgs"

/**
 * Keeps the app process in the foreground while one or more chat generations are active.
 *
 * Generation itself remains owned by [ChatService]. This service only provides the Android
 * foreground-service lifetime required for streaming to continue after the activity is hidden.
 */
class ChatGenerationForegroundService : Service() {
    companion object {
        private const val ACTION_ACQUIRE = "me.rerere.rikkahub.action.CHAT_GENERATION_ACQUIRE"
        private const val ACTION_RELEASE = "me.rerere.rikkahub.action.CHAT_GENERATION_RELEASE"
        private const val EXTRA_GENERATION_ID = "generation_id"
        private const val EXTRA_CONVERSATION_ID = "conversation_id"
        private const val EXTRA_ACTIVITY = "activity"

        const val NOTIFICATION_ID = 2002
        internal const val WAKE_REASON = "chat_generation"

        // 供通知管理器判断是否还有其他生成正在进行，避免一轮结束时覆盖/误取消另一轮的 Live Update
        @Volatile
        var activeConversationIds: Set<String> = emptySet()

        fun acquire(
            context: Context,
            generationId: Uuid,
            conversationId: Uuid,
            activity: SessionActivity = SessionActivity.Generating,
        ): Boolean {
            val intent = Intent(context, ChatGenerationForegroundService::class.java).apply {
                action = ACTION_ACQUIRE
                putExtra(EXTRA_GENERATION_ID, generationId.toString())
                putExtra(EXTRA_CONVERSATION_ID, conversationId.toString())
                putExtra(EXTRA_ACTIVITY, activity.name)
            }
            return runCatching {
                ContextCompat.startForegroundService(context, intent)
                true
            }.onFailure {
                Log.e(TAG, "Unable to start chat generation foreground service", it)
            }.getOrDefault(false)
        }

        fun release(context: Context, generationId: Uuid) {
            val intent = Intent(context, ChatGenerationForegroundService::class.java).apply {
                action = ACTION_RELEASE
                putExtra(EXTRA_GENERATION_ID, generationId.toString())
            }
            runCatching {
                context.startService(intent)
            }.onFailure {
                Log.e(TAG, "Unable to release chat generation foreground service", it)
            }
        }
    }

    private data class ActiveGeneration(val conversationId: String, val activity: SessionActivity)

    private val activeGenerations = linkedMapOf<String, ActiveGeneration>()
    private var isForeground = false
    private var locationForeground = false
    private lateinit var protection: KeepAliveProtectionController
    private val foregroundListener: () -> Unit = { refreshKeepAliveProtection() }
    private val appScope: AppScope by inject()
    private val chatService: ChatService by inject()
    private val settingsStore: SettingsStore by inject()

    override fun onCreate() {
        super.onCreate()
        protection = KeepAliveProtectionController(applicationContext, foregroundListener)
        AppForegroundTracker.addListener(foregroundListener)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ACQUIRE -> acquire(intent, startId)
            ACTION_RELEASE -> release(intent, startId)
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        AppForegroundTracker.removeListener(foregroundListener)
        if (::protection.isInitialized) protection.stop()
        activeGenerations.clear()
        activeConversationIds = emptySet()
        locationForeground = false
        RuntimeWakeLock.setActive(applicationContext, WAKE_REASON, false)
        if (isForeground) {
            // Live Update 开启时把通知从“前台服务通知”解绑保留下来，
            // 交给 ChatNotificationManager 展示 5 秒“完成”状态后再主动取消。
            val detachForLiveUpdateCompleted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
                settingsStore.settingsFlow.value.displaySetting.let {
                    it.enableNotificationOnMessageGeneration && it.enableLiveUpdateNotification
                }
            stopForeground(
                if (detachForLiveUpdateCompleted) STOP_FOREGROUND_DETACH else STOP_FOREGROUND_REMOVE
            )
            isForeground = false
        }
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.e(TAG, "Foreground service timed out (type=$fgsType)")
        RuntimeWakeLock.releaseReasonNow(applicationContext, WAKE_REASON)
        if (::protection.isInitialized) protection.stop()
        activeGenerations.values
            .mapNotNull { runCatching { Uuid.parse(it.conversationId) }.getOrNull() }
            .distinct()
            .forEach { conversationId ->
                appScope.launch {
                    chatService.stopGeneration(conversationId)
                }
            }
        // Android only allows a few seconds after onTimeout before raising RemoteServiceException.
        stopService()
    }

    private fun acquire(intent: Intent, startId: Int) {
        val generationId = intent.getStringExtra(EXTRA_GENERATION_ID) ?: return stopSelf(startId)
        val conversationId = intent.getStringExtra(EXTRA_CONVERSATION_ID) ?: return stopSelf(startId)
        val activity = SessionActivity.entries.find { it.name == intent.getStringExtra(EXTRA_ACTIVITY) }
            ?: SessionActivity.Generating
        val generation = ActiveGeneration(conversationId, activity)
        activeGenerations[generationId] = generation
        activeConversationIds = activeGenerations.values.map { it.conversationId }.toSet()
        RuntimeWakeLock.setActive(applicationContext, WAKE_REASON, true)
        updateForegroundNotification(generation)
    }

    private fun release(intent: Intent, startId: Int) {
        intent.getStringExtra(EXTRA_GENERATION_ID)?.let(activeGenerations::remove)
        activeConversationIds = activeGenerations.values.map { it.conversationId }.toSet()
        if (activeGenerations.isEmpty()) {
            RuntimeWakeLock.setActive(applicationContext, WAKE_REASON, false)
            // Only stop if no newer start request is queued. A pending ACQUIRE came from
            // startForegroundService(), and stopping before it calls startForeground() crashes
            // with ForegroundServiceDidNotStartInTimeException. onDestroy() removes the notification.
            stopSelf(startId)
        } else {
            updateForegroundNotification(activeGenerations.values.last())
        }
    }

    private fun updateForegroundNotification(generation: ActiveGeneration) {
        val background = !AppForegroundTracker.isResumed()
        val includeLocation = background && protection.wantsLocation(backgroundTaskActive = true)
        if (!enterForeground(generation, includeLocation)) return
        refreshKeepAliveProtection()
    }

    private fun refreshKeepAliveProtection() {
        if (!isForeground || activeGenerations.isEmpty()) {
            if (::protection.isInitialized) protection.stop()
            return
        }
        val background = !AppForegroundTracker.isResumed()
        val wantLocation = background && protection.wantsLocation(backgroundTaskActive = true)
        if (wantLocation != locationForeground) {
            val generation = activeGenerations.values.lastOrNull() ?: return
            if (!enterForeground(generation, wantLocation)) return
        }
        protection.refresh(
            backgroundTaskActive = background,
            locationForegroundAllowed = locationForeground,
        )
    }

    private fun enterForeground(generation: ActiveGeneration, includeLocation: Boolean): Boolean {
        return try {
            val notification = buildNotification(generation)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                if (includeLocation) {
                    types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                }
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    types,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForeground = true
            locationForeground = includeLocation
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enter foreground (location=$includeLocation)", e)
            locationForeground = false
            activeGenerations.clear()
            activeConversationIds = emptySet()
            if (::protection.isInitialized) protection.stop()
            RuntimeWakeLock.releaseReasonNow(applicationContext, WAKE_REASON)
            stopSelf()
            false
        }
    }

    private fun stopService() {
        if (::protection.isInitialized) protection.stop()
        if (isForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isForeground = false
        }
        locationForeground = false
        stopSelf()
    }

    private fun buildNotification(generation: ActiveGeneration): android.app.Notification {
        val displaySetting = settingsStore.settingsFlow.value.displaySetting
        val liveUpdateEnabled = displaySetting.enableNotificationOnMessageGeneration &&
            displaySetting.enableLiveUpdateNotification
        return ForegroundChannel.ChatLiveUpdate.notificationBuilder(this)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(
                getString(
                    when (generation.activity) {
                        SessionActivity.Generating -> R.string.notification_live_update_title
                        SessionActivity.Compressing -> R.string.chat_page_compressing
                    }
                )
            )
            // 点按通知/流体云时优先展开悬浮小窗，未开启或没有权限则回退到全屏会话页
            .setContentIntent(
                conversationPendingIntent(
                    context = this,
                    conversationId = generation.conversationId,
                    requestCode = NOTIFICATION_ID,
                    preferFloatingPanel = true,
                    floatingPanelEnabled = displaySetting.enableFloatingChatWindow,
                )
            )
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply {
                if (liveUpdateEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                    // 前台服务与 ChatNotificationManager 共用同一个通知 ID；服务端更新时也
                    // 必须带上标准 Live Update 字段，否则会把推广通知降级成普通常驻通知。
                    setStyle(NotificationCompat.ProgressStyle().setProgressIndeterminate(true))
                    setRequestPromotedOngoing(true)
                    setShortCriticalText(
                        getString(
                            when (generation.activity) {
                                SessionActivity.Generating -> R.string.notification_live_update_chip_thinking
                                SessionActivity.Compressing -> R.string.notification_live_update_chip_writing
                            }
                        )
                    )
                }
            }
            .build()
    }
}
