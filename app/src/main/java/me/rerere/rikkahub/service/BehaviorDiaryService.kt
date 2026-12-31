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
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.BehaviorDiaryCalculator
import me.rerere.rikkahub.data.BehaviorDiaryEvent
import me.rerere.rikkahub.data.BehaviorDiaryPrefs
import me.rerere.rikkahub.data.BehaviorDiaryStore
import me.rerere.rikkahub.data.BehaviorDiarySummary
import me.rerere.rikkahub.data.WakePrefs
import me.rerere.rikkahub.data.ai.tools.local.computeForegroundTime
import me.rerere.rikkahub.data.ai.tools.local.resolveAppName
import me.rerere.rikkahub.data.ai.tools.local.resolveLauncherPackages
import me.rerere.rikkahub.data.behaviorDiaryDeliveryDate
import me.rerere.rikkahub.data.isBehaviorDiaryAlarmDue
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
private const val REQUEST_CODE = 0x4244
private val behaviorDiaryDeliveryLock = Mutex()

internal data class BehaviorDiarySchedule(
    val triggerAt: Long,
    val date: LocalDate,
)

internal object BehaviorDiaryScheduler {
    fun sync(context: Context, now: Long = System.currentTimeMillis()) {
        if (!BehaviorDiaryPrefs.enabled(context)) {
            cancel(context)
            return
        }
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val schedule = nextSchedule(
            now = now,
            sendMinutes = BehaviorDiaryPrefs.sendTimeMinutes(context),
            zone = ZoneId.systemDefault(),
        )
        BehaviorDiaryPrefs.setScheduledDate(context, schedule.date.toString())
        BehaviorDiaryPrefs.setScheduledTriggerAt(context, schedule.triggerAt)
        val pending = pendingIntent(context)
        runCatching {
            val canExact = Build.VERSION.SDK_INT < 31 || alarmManager.canScheduleExactAlarms()
            if (canExact) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, schedule.triggerAt, pending)
            } else {
                // Diary still works without the special exact-alarm access, with normal idle jitter.
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, schedule.triggerAt, pending)
            }
        }.onFailure { Log.w(TAG, "schedule failed", it) }
    }

    internal fun nextSchedule(now: Long, sendMinutes: Int, zone: ZoneId): BehaviorDiarySchedule {
        val triggerAt = nextTriggerAt(now, sendMinutes, zone)
        return BehaviorDiarySchedule(
            triggerAt = triggerAt,
            date = LocalDate.ofInstant(java.time.Instant.ofEpochMilli(triggerAt), zone),
        )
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
        BehaviorDiaryPrefs.clearScheduledDate(context)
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
                    deliver(appContext)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "delivery failed", t)
            } finally {
                runCatching { BehaviorDiaryScheduler.sync(appContext) }
                pending.finish()
            }
        }
    }

    private suspend fun deliver(context: Context) {
        if (!BehaviorDiaryPrefs.enabled(context)) return
        val nowMillis = System.currentTimeMillis()
        val today = LocalDate.ofInstant(java.time.Instant.ofEpochMilli(nowMillis), ZoneId.systemDefault())
        val scheduledTriggerAt = BehaviorDiaryPrefs.scheduledTriggerAt(context)
        // A duplicate PendingIntent can arrive after the first delivery has already scheduled the
        // next day. Do not treat that future alarm as due yet.
        if (!isBehaviorDiaryAlarmDue(nowMillis, scheduledTriggerAt)) return
        // The date is persisted when the alarm is scheduled. The PendingIntent is intentionally
        // date-free, so this remains stable when the receiver schedules the next alarm. A delivery
        // after midnight therefore completes the persisted scheduled date rather than today's
        // partial summary.
        val scheduledDate = BehaviorDiaryPrefs.scheduledDate(context)
            ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val lastSentDate = BehaviorDiaryPrefs.lastSentDate(context)
            ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val deliveryDate = behaviorDiaryDeliveryDate(today, scheduledDate, lastSentDate) ?: return
        val date = deliveryDate.toString()

        val summary = collectSummary(context, deliveryDate)
        BehaviorDiaryStore.save(context, summary, BehaviorDiaryPrefs.retentionDays(context))
        val skip = me.rerere.rikkahub.data.shouldSkipBehaviorDiaryNoData(
            hasData = summary.hasData,
            skipWhenNoData = BehaviorDiaryPrefs.skipWhenNoData(context),
        )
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
        val configuredAvailable = configured?.let { chatService.getConversation(it) != null } == true
        val target = chooseBehaviorDiaryTarget(configured, fallback) { id ->
            id == configured && configuredAvailable
        }
        chatService.ensureConversationLoaded(target)
        chatService.postNotice(
            conversationId = target,
            key = "behavior-diary-$date",
            notice = UIMessagePart.Notice(
                title = context.getString(R.string.behavior_diary_notice_title),
                text = buildBehaviorDiaryPrompt(context, summary),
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

internal fun chooseBehaviorDiaryTarget(
    configured: Uuid?,
    fallback: Uuid,
    exists: (Uuid) -> Boolean,
): Uuid = configured?.takeIf(exists) ?: fallback

internal fun isBehaviorDiaryTimeChange(action: String?): Boolean =
    action == Intent.ACTION_TIME_CHANGED || action == Intent.ACTION_TIMEZONE_CHANGED

class BehaviorDiaryTimeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!isBehaviorDiaryTimeChange(intent.action)) return
        runCatching { BehaviorDiaryScheduler.sync(context.applicationContext) }
            .onFailure { Log.w(TAG, "reschedule after time change failed", it) }
    }
}

private data class BehaviorDiaryPromptStrings(
    val intro: String,
    val rules: String,
    val noPermission: String,
    val noData: String,
    val totalForeground: String,
    val topApps: String,
    val screenStats: String,
    val firstActivity: String,
    val lastActivity: String,
    val closing: String,
    val durationMinutes: String,
    val durationHours: String,
    val topApp: String,
    val topAppsSeparator: String,
)

private fun behaviorDiaryPromptStrings(context: Context): BehaviorDiaryPromptStrings =
    BehaviorDiaryPromptStrings(
        intro = context.getString(R.string.behavior_diary_prompt_intro),
        rules = context.getString(R.string.behavior_diary_prompt_rules),
        noPermission = context.getString(R.string.behavior_diary_prompt_no_permission),
        noData = context.getString(R.string.behavior_diary_prompt_no_data),
        totalForeground = context.getString(R.string.behavior_diary_prompt_total_foreground),
        topApps = context.getString(R.string.behavior_diary_prompt_top_apps),
        screenStats = context.getString(R.string.behavior_diary_prompt_screen_stats),
        firstActivity = context.getString(R.string.behavior_diary_prompt_first_activity),
        lastActivity = context.getString(R.string.behavior_diary_prompt_last_activity),
        closing = context.getString(R.string.behavior_diary_prompt_closing),
        durationMinutes = context.getString(R.string.behavior_diary_prompt_duration_minutes),
        durationHours = context.getString(R.string.behavior_diary_prompt_duration_hours),
        topApp = context.getString(R.string.behavior_diary_prompt_top_app),
        topAppsSeparator = context.getString(R.string.behavior_diary_prompt_top_apps_separator),
    )

private fun defaultBehaviorDiaryPromptStrings(): BehaviorDiaryPromptStrings =
    BehaviorDiaryPromptStrings(
        intro = "This is today's local phone usage summary. Using your usual persona, write a very short behavior diary entry in 2-4 sentences.",
        rules = "Use only the data explicitly provided below. Do not invent missing data, repeat the original JSON, or preach.",
        noPermission = "No Usage access data is available today. Briefly explain that the user needs to grant Usage access in system settings. Do not pretend there are statistics.",
        noData = "No phone usage data is available today. Briefly say that there are no available records today, without guessing why.",
        totalForeground = "Total foreground time: %1$s.",
        topApps = "Most-used apps: %1$s.",
        screenStats = "Screen-on count: %1$d, unlock count: %2$d.",
        firstActivity = "First activity: %1$s.",
        lastActivity = "Last activity: %1$s.",
        closing = "Add one light, brief expression of care or comment, keeping it natural and concise.",
        durationMinutes = "%1$d minutes",
        durationHours = "%1$d hours %2$d minutes",
        topApp = "%1$s %2$s",
        topAppsSeparator = ", ",
    )

internal fun buildBehaviorDiaryPrompt(
    context: Context,
    summary: BehaviorDiarySummary,
): String = buildBehaviorDiaryPrompt(summary, behaviorDiaryPromptStrings(context))

internal fun buildBehaviorDiaryPrompt(summary: BehaviorDiarySummary): String =
    buildBehaviorDiaryPrompt(summary, defaultBehaviorDiaryPromptStrings())

private fun buildBehaviorDiaryPrompt(
    summary: BehaviorDiarySummary,
    strings: BehaviorDiaryPromptStrings,
): String = buildString {
    appendLine(strings.intro)
    appendLine(strings.rules)
    if (summary.status == BehaviorDiarySummary.STATUS_NO_PERMISSION) {
        appendLine(strings.noPermission)
        return@buildString
    }
    if (!summary.hasData) {
        appendLine(strings.noData)
        return@buildString
    }
    appendLine(formatPrompt(strings.totalForeground, formatDuration(summary.totalForegroundMs, strings)))
    if (summary.topApps.isNotEmpty()) {
        val topApps = summary.topApps.joinToString(strings.topAppsSeparator) {
            formatPrompt(strings.topApp, it.appName, formatDuration(it.foregroundMs, strings))
        }
        appendLine(formatPrompt(strings.topApps, topApps))
    }
    appendLine(formatPrompt(strings.screenStats, summary.screenInteractiveCount, summary.unlockCount))
    val formatter = DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())
    summary.firstActivityAt?.let {
        appendLine(
            formatPrompt(
                strings.firstActivity,
                java.time.Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(formatter),
            )
        )
    }
    summary.lastActivityAt?.let {
        appendLine(
            formatPrompt(
                strings.lastActivity,
                java.time.Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(formatter),
            )
        )
    }
    append(strings.closing)
}

private fun formatDuration(milliseconds: Long, strings: BehaviorDiaryPromptStrings): String {
    val minutes = (milliseconds / 60_000L).coerceAtLeast(0L)
    return if (minutes < 60) {
        formatPrompt(strings.durationMinutes, minutes)
    } else {
        formatPrompt(strings.durationHours, minutes / 60, minutes % 60)
    }
}

private fun formatPrompt(template: String, vararg args: Any): String =
    String.format(Locale.getDefault(), template, *args)
