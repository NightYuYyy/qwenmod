package me.rerere.rikkahub.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.BehaviorDiaryCalculator
import me.rerere.rikkahub.data.BehaviorDiaryEvent
import me.rerere.rikkahub.data.BehaviorDiaryPrefs
import me.rerere.rikkahub.data.BehaviorDiaryStore
import me.rerere.rikkahub.data.BehaviorDiarySummary
import me.rerere.rikkahub.data.WakePrefs
import me.rerere.rikkahub.data.ai.tools.local.computeForegroundTime
import me.rerere.rikkahub.data.ai.tools.local.resolveAppName
import me.rerere.rikkahub.data.ai.tools.local.resolveLauncherPackages
import me.rerere.rikkahub.utils.hasUsageStatsPermission
import org.koin.java.KoinJavaComponent
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.uuid.Uuid

private const val TAG = "BehaviorDiary"
private const val ACTION_BEHAVIOR_DIARY = "me.rerere.rikkahub.action.BEHAVIOR_DIARY"
private const val EXTRA_DATE = "date"
private const val REQUEST_CODE = 0x4244
private val behaviorDiaryDeliveryLock = Mutex()

internal object BehaviorDiaryScheduler {
    fun sync(context: Context, now: Long = System.currentTimeMillis()) {
        if (!BehaviorDiaryPrefs.enabled(context)) {
            cancel(context)
            return
        }
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val triggerAt = nextTriggerAt(
            now = now,
            sendMinutes = BehaviorDiaryPrefs.sendTimeMinutes(context),
            zone = ZoneId.systemDefault(),
        )
        val pending = pendingIntent(context)
        runCatching {
            val canExact = Build.VERSION.SDK_INT < 31 || alarmManager.canScheduleExactAlarms()
            if (canExact) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            } else {
                // Diary still works without the special exact-alarm access, with normal idle jitter.
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            }
        }.onFailure { Log.w(TAG, "schedule failed", it) }
    }

    internal fun nextTriggerAt(now: Long, sendMinutes: Int, zone: ZoneId): Long {
        val minutes = sendMinutes.coerceIn(0, 23 * 60 + 59)
        var target = ZonedDateTime.of(
            LocalDate.ofInstant(java.time.Instant.ofEpochMilli(now), zone),
            java.time.LocalTime.of(minutes / 60, minutes % 60),
            zone,
        )
        if (target.toInstant().toEpochMilli() <= now) target = target.plusDays(1)
        return target.toInstant().toEpochMilli()
    }

    fun cancel(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val pending = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, BehaviorDiaryReceiver::class.java).setAction(ACTION_BEHAVIOR_DIARY),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return
        runCatching { alarmManager?.cancel(pending) }
        runCatching { pending.cancel() }
    }

    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_CODE,
        Intent(context, BehaviorDiaryReceiver::class.java).apply {
            action = ACTION_BEHAVIOR_DIARY
            putExtra(EXTRA_DATE, LocalDate.now().toString())
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

class BehaviorDiaryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_BEHAVIOR_DIARY) return
        val pending = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                behaviorDiaryDeliveryLock.withLock {
                    deliver(appContext, intent.getStringExtra(EXTRA_DATE))
                }
            } catch (t: Throwable) {
                Log.w(TAG, "delivery failed", t)
            } finally {
                runCatching { BehaviorDiaryScheduler.sync(appContext) }
                pending.finish()
            }
        }
    }

    private suspend fun deliver(context: Context, scheduledDate: String?) {
        if (!BehaviorDiaryPrefs.enabled(context)) return
        val today = LocalDate.now()
        val date = today.toString()
        // A stale RTC alarm after a manual clock/time-zone change must not backfill another day.
        if (scheduledDate != null && scheduledDate != date) return
        if (BehaviorDiaryPrefs.lastSentDate(context) == date) return

        val summary = collectSummary(context, today)
        BehaviorDiaryStore.save(context, summary, BehaviorDiaryPrefs.retentionDays(context))
        val skip = !summary.hasData && BehaviorDiaryPrefs.skipWhenNoData(context)
        if (skip || !WakePrefs.aiMessageEnabled(context)) {
            // The global wake gate is intentionally respected. The summary remains local and no
            // background AI request is made while the gate is off.
            BehaviorDiaryPrefs.markSent(context, date)
            Log.i(TAG, "diary recorded without AI message for $date (status=${summary.status})")
            return
        }

        val chatService = KoinJavaComponent.getKoin().get<ChatService>()
        val fallback = CompanionPrefs.dailyConversationId(context)
        val configured = BehaviorDiaryPrefs.targetConversationId(context)
            .let { raw -> runCatching { Uuid.parse(raw) }.getOrNull() }
        val target = if (configured != null && chatService.getConversation(configured) != null) {
            configured
        } else {
            fallback
        }
        chatService.ensureConversationLoaded(target)
        chatService.postNotice(
            conversationId = target,
            key = "behavior-diary-$date",
            notice = UIMessagePart.Notice(
                title = "每日行为日记",
                text = buildBehaviorDiaryPrompt(summary),
                metadata = buildJsonObject {
                    put("behavior_diary", true)
                    put("date", date)
                    put("status", summary.status)
                },
            ),
            wakeWhenPaused = true,
        )
        BehaviorDiaryPrefs.markSent(context, date)
        Log.i(TAG, "diary posted for $date")
    }

    @Suppress("DEPRECATION", "NewApi")
    private fun collectSummary(context: Context, date: LocalDate): BehaviorDiarySummary {
        if (!context.hasUsageStatsPermission()) {
            return BehaviorDiarySummary(
                date = date.toString(),
                status = BehaviorDiarySummary.STATUS_NO_PERMISSION,
            )
        }
        val manager = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return BehaviorDiarySummary(date.toString(), status = BehaviorDiarySummary.STATUS_NO_DATA)
        val zone = ZoneId.systemDefault()
        val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val packages = resolveLauncherPackages(context.packageManager)
        val foreground = computeForegroundTime(manager, start, minOf(end, System.currentTimeMillis()), packages)
        val events = mutableListOf<BehaviorDiaryEvent>()
        val usageEvents = manager.queryEvents(start, minOf(end, System.currentTimeMillis()))
        val event = UsageEvents.Event()
        while (usageEvents.hasNextEvent()) {
            usageEvents.getNextEvent(event)
            val type = event.eventType
            events += BehaviorDiaryEvent(
                timestamp = event.timeStamp,
                packageName = event.packageName,
                countsAsActivity = type == UsageEvents.Event.ACTIVITY_RESUMED ||
                    type == UsageEvents.Event.MOVE_TO_FOREGROUND ||
                    type == UsageEvents.Event.SCREEN_INTERACTIVE ||
                    type == UsageEvents.Event.KEYGUARD_HIDDEN,
                screenInteractive = type == UsageEvents.Event.SCREEN_INTERACTIVE,
                keyguardHidden = type == UsageEvents.Event.KEYGUARD_HIDDEN,
            )
        }
        val appNames = foreground.keys.associateWith { resolveAppName(context.packageManager, it) }
        return BehaviorDiaryCalculator.summarize(date, foreground, events, appNames)
    }
}

internal fun buildBehaviorDiaryPrompt(summary: BehaviorDiarySummary): String = buildString {
    appendLine("这是今天的本地手机使用摘要，请用你平时的人格写成 2-4 句极简的行为日记。")
    appendLine("只使用下面明确提供的数据，不要编造缺失数据，不要复述原始 JSON，也不要说教。")
    if (summary.status == BehaviorDiarySummary.STATUS_NO_PERMISSION) {
        appendLine("今天没有可用的 Usage access 数据。请简短说明需要用户在系统设置里授予“使用情况访问权限”，不要假装有统计结果。")
        return@buildString
    }
    if (!summary.hasData) {
        appendLine("今天没有可用的手机使用数据。请简短说明今天没有可用记录，不要猜测原因。")
        return@buildString
    }
    appendLine("总前台使用时长：${formatDuration(summary.totalForegroundMs)}。")
    if (summary.topApps.isNotEmpty()) {
        appendLine("最常用应用：${summary.topApps.joinToString("、") { "${it.appName} ${formatDuration(it.foregroundMs)}" }}。")
    }
    appendLine("亮屏次数：${summary.screenInteractiveCount}，解锁次数：${summary.unlockCount}。")
    val formatter = DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())
    summary.firstActivityAt?.let {
        appendLine("首次活跃：${java.time.Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(formatter)}。")
    }
    summary.lastActivityAt?.let {
        appendLine("最后活跃：${java.time.Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(formatter)}。")
    }
    append("最后加一句轻量的关心或评论，保持自然简短。")
}

private fun formatDuration(milliseconds: Long): String {
    val minutes = (milliseconds / 60_000L).coerceAtLeast(0L)
    return if (minutes < 60) {
        "${minutes}分钟"
    } else {
        "${minutes / 60}小时${minutes % 60}分钟"
    }
}
