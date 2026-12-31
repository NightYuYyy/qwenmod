package me.rerere.rikkahub.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import me.rerere.rikkahub.data.ai.tools.local.AlarmEntry
import me.rerere.rikkahub.data.ai.tools.local.AlarmRegistry
import me.rerere.rikkahub.data.ai.tools.local.ReminderRepeat
import me.rerere.rikkahub.data.ai.tools.local.cancelAlarmEntry
import me.rerere.rikkahub.data.ai.tools.local.nextDailyTrigger
import me.rerere.rikkahub.data.ai.tools.local.scheduleAlarmEntry

private const val TAG = "BootReceiver"

/**
 * MOD r11: 开机 / 应用更新后重排闹钟与提醒（AlarmManager 里的闹钟重启后会全部丢失）。
 * 每日重复的提醒错过一次也会顺延到下一天；一次性且已经过期的不再补响。
 *
 * MOD r12: 沿用原 id 重排。覆盖安装时 AlarmManager 不会清掉旧闹钟，之前分配新 id 会让新旧两条
 * 同时存在（通知和 AI 消息都重复）；同 id 的 PendingIntent 会直接覆盖旧排期。
 * 丢弃的条目要显式取消残留的旧 PendingIntent/旧闹钟。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != Intent.ACTION_TIME_CHANGED &&
            action != Intent.ACTION_TIMEZONE_CHANGED
        ) {
            return
        }
        // Daily behavior diary uses the same receiver lifecycle as reminders. A clock/timezone
        // change invalidates the next RTC trigger, so always re-plan from the current local time.
        runCatching { BehaviorDiaryScheduler.sync(context) }
            .onFailure { Log.w(TAG, "sync behavior diary failed", it) }
        // MOD 3.8.25: 开机/覆盖安装后，有 Shizuku 授权时补回被系统丢掉的无障碍条目
        runCatching {
            AccessibilityAutoRestore.maybeRestore(context, "boot_or_update")
        }.onFailure { Log.w(TAG, "restore accessibility entry failed", it) }
        // MOD r14: 开机/覆盖安装后恢复通知栏读屏快捷入口
        runCatching {
            if (me.rerere.rikkahub.phoneuse.isPhoneUseCheckedInSystem(context)) {
                ScreenPeekNotifier.showQuickEntry(context)
            }
        }.onFailure { Log.w(TAG, "show quick peek entry failed", it) }
        val entries = AlarmRegistry.load(context)
        if (entries.isEmpty()) {
            runCatching { CompanionAlarmScheduler.sync(context) }
                .onFailure { Log.w(TAG, "sync companion alarm failed", it) }
            return
        }

        val now = System.currentTimeMillis()
        val rescheduled = mutableListOf<AlarmEntry>()
        for (entry in entries) {
            val triggerAt = when {
                entry.triggerAt > now -> entry.triggerAt
                entry.repeat == ReminderRepeat.DAILY -> nextDailyTrigger(entry.triggerAt, now)
                else -> null
            }
            // 先清掉旧排期（覆盖安装时旧闹钟可能还在；同 id 重排前取消不会留下重复项）
            runCatching { cancelAlarmEntry(context, entry) }
            if (triggerAt == null) {
                Log.i(TAG, "drop missed one-shot alarm #${entry.id} (${entry.label})")
                continue
            }
            val updated = entry.copy(triggerAt = triggerAt)
            // 开机广播里没有精确闹钟的临时豁免，拿不到精确权限时退化为不精确闹钟
            if (scheduleAlarmEntry(context, updated, allowInexactFallback = true)) {
                rescheduled += updated
            } else {
                Log.w(TAG, "failed to reschedule alarm #${entry.id} after $action")
            }
        }
        AlarmRegistry.save(context, rescheduled)
        // MOD r14: 开机/覆盖安装后同时重排 23:30 的催睡检查
        runCatching { CompanionAlarmScheduler.sync(context) }
            .onFailure { Log.w(TAG, "sync companion alarm failed", it) }
        Log.i(TAG, "rescheduled ${rescheduled.size}/${entries.size} alarms after $action")
    }
}
