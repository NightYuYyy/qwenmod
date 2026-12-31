package me.rerere.rikkahub.service

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.delay
import me.rerere.common.android.RedactedLog
import me.rerere.rikkahub.ALARM_CLOCK_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.ALARM_REMINDER_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.conversationIntent
import me.rerere.rikkahub.data.ai.tools.local.AlarmEntry
import me.rerere.rikkahub.data.ai.tools.local.AlarmRegistry
import me.rerere.rikkahub.data.ai.tools.local.cancelAlarmEntry
import me.rerere.rikkahub.data.ai.tools.local.hasExactAlarmPermission
import me.rerere.rikkahub.data.ai.tools.local.scheduleAlarmEntry
import me.rerere.rikkahub.utils.canScheduleExactAlarms
import me.rerere.rikkahub.utils.isNotificationListenerEnabled
import me.rerere.rikkahub.phoneuse.isPhoneUseCheckedInSystem
import java.util.concurrent.TimeUnit

/** #27: 后台保活自检——厂商识别、直达设置和状态检查（纯逻辑部分便于单测）。 */
enum class OemFamily {
    XIAOMI,
    HUAWEI,
    HONOR,
    VIVO,
    OPPO,
    ONEPLUS,
    REALME,
    OTHER,
}

enum class KeepAliveShortcut {
    AUTO_START,
    BACKGROUND_RUN,
    LOCK_SCREEN_CLEANUP,
    BATTERY_OPTIMIZATION,
    APP_DETAILS,
}

/** 可以单测的 Intent 描述（不依赖 Android 运行时）。 */
data class OemIntentSpec(
    val action: String? = null,
    val componentPackage: String? = null,
    val componentClass: String? = null,
)

fun detectOemFamily(manufacturer: String, brand: String = manufacturer): OemFamily {
    val raw = "$manufacturer $brand".lowercase()
    return when {
        "xiaomi" in raw || "redmi" in raw || "poco" in raw || "miui" in raw -> OemFamily.XIAOMI
        "honor" in raw -> OemFamily.HONOR
        "huawei" in raw || "harmony" in raw -> OemFamily.HUAWEI
        "vivo" in raw || "iqoo" in raw -> OemFamily.VIVO
        "oneplus" in raw -> OemFamily.ONEPLUS
        "realme" in raw -> OemFamily.REALME
        "oppo" in raw || "oplus" in raw || "coloros" in raw -> OemFamily.OPPO
        else -> OemFamily.OTHER
    }
}

fun oemDisplayName(family: OemFamily): String = when (family) {
    OemFamily.XIAOMI -> "小米 / Redmi"
    OemFamily.HUAWEI -> "华为"
    OemFamily.HONOR -> "荣耀"
    OemFamily.VIVO -> "vivo / iQOO"
    OemFamily.OPPO -> "OPPO / ColorOS"
    OemFamily.ONEPLUS -> "一加"
    OemFamily.REALME -> "realme"
    OemFamily.OTHER -> "通用 Android"
}

/** 各厂商常见设置页候选；调用方逐个 resolveActivity，失败自动降级到应用详情/系统电池优化页。 */
fun oemIntentSpecs(family: OemFamily): Map<KeepAliveShortcut, List<OemIntentSpec>> = when (family) {
    OemFamily.XIAOMI -> mapOf(
        KeepAliveShortcut.AUTO_START to listOf(
            OemIntentSpec(componentPackage = "com.miui.securitycenter", componentClass = "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            OemIntentSpec(action = "miui.intent.action.OP_AUTO_START"),
        ),
        KeepAliveShortcut.BACKGROUND_RUN to listOf(
            OemIntentSpec(componentPackage = "com.miui.powerkeeper", componentClass = "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"),
            OemIntentSpec(componentPackage = "com.miui.securitycenter", componentClass = "com.miui.powercenter.PowerSettings"),
        ),
        KeepAliveShortcut.LOCK_SCREEN_CLEANUP to listOf(
            OemIntentSpec(componentPackage = "com.miui.securitycenter", componentClass = "com.miui.cleanmaster.activity.MainActivity"),
        ),
        KeepAliveShortcut.BATTERY_OPTIMIZATION to listOf(
            OemIntentSpec(action = Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        ),
        KeepAliveShortcut.APP_DETAILS to listOf(OemIntentSpec(action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS)),
    )

    OemFamily.HUAWEI, OemFamily.HONOR -> {
        val packages = if (family == OemFamily.HONOR) {
            listOf("com.hihonor.systemmanager", "com.huawei.systemmanager")
        } else {
            listOf("com.huawei.systemmanager")
        }
        mapOf(
            KeepAliveShortcut.AUTO_START to packages.flatMap { pkg ->
                listOf(
                    OemIntentSpec(componentPackage = pkg, componentClass = "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                    OemIntentSpec(componentPackage = pkg, componentClass = "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"),
                )
            },
            KeepAliveShortcut.BACKGROUND_RUN to packages.map { pkg ->
                OemIntentSpec(componentPackage = pkg, componentClass = "com.huawei.systemmanager.optimize.process.ProtectActivity")
            },
            KeepAliveShortcut.LOCK_SCREEN_CLEANUP to packages.map { pkg ->
                OemIntentSpec(componentPackage = pkg, componentClass = "com.huawei.systemmanager.optimize.process.ProtectActivity")
            },
            KeepAliveShortcut.BATTERY_OPTIMIZATION to packages.map { pkg ->
                OemIntentSpec(componentPackage = pkg, componentClass = "com.huawei.systemmanager.power.ui.HwPowerManagerActivity")
            } + OemIntentSpec(action = Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            KeepAliveShortcut.APP_DETAILS to listOf(OemIntentSpec(action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS)),
        )
    }

    OemFamily.VIVO -> mapOf(
        KeepAliveShortcut.AUTO_START to listOf(
            OemIntentSpec(componentPackage = "com.iqoo.secure", componentClass = "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
            OemIntentSpec(componentPackage = "com.vivo.permissionmanager", componentClass = "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
        ),
        KeepAliveShortcut.BACKGROUND_RUN to listOf(
            OemIntentSpec(componentPackage = "com.iqoo.secure", componentClass = "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
            OemIntentSpec(componentPackage = "com.vivo.permissionmanager", componentClass = "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
        ),
        KeepAliveShortcut.LOCK_SCREEN_CLEANUP to listOf(
            OemIntentSpec(componentPackage = "com.iqoo.secure", componentClass = "com.iqoo.secure.ui.phoneoptimize.SpaceCleanActivity"),
        ),
        KeepAliveShortcut.BATTERY_OPTIMIZATION to listOf(
            OemIntentSpec(componentPackage = "com.iqoo.secure", componentClass = "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
            OemIntentSpec(action = Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        ),
        KeepAliveShortcut.APP_DETAILS to listOf(OemIntentSpec(action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS)),
    )

    OemFamily.OPPO, OemFamily.ONEPLUS, OemFamily.REALME -> mapOf(
        KeepAliveShortcut.AUTO_START to listOf(
            OemIntentSpec(componentPackage = "com.coloros.safecenter", componentClass = "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            OemIntentSpec(componentPackage = "com.oppo.safe", componentClass = "com.oppo.safe.permission.startup.StartupAppListActivity"),
        ),
        KeepAliveShortcut.BACKGROUND_RUN to listOf(
            OemIntentSpec(componentPackage = "com.oplus.battery", componentClass = "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"),
            OemIntentSpec(componentPackage = "com.coloros.safecenter", componentClass = "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
        ),
        KeepAliveShortcut.LOCK_SCREEN_CLEANUP to listOf(
            OemIntentSpec(componentPackage = "com.coloros.phonemanager", componentClass = "com.coloros.phonemanager.ClearSpaceActivity"),
        ),
        KeepAliveShortcut.BATTERY_OPTIMIZATION to listOf(
            OemIntentSpec(componentPackage = "com.oplus.battery", componentClass = "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"),
            OemIntentSpec(action = Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        ),
        KeepAliveShortcut.APP_DETAILS to listOf(OemIntentSpec(action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS)),
    )

    else -> emptyMap()
}

data class KeepAliveStatus(
    val oemFamily: OemFamily,
    val oemName: String,
    val batteryOptimizationIgnored: Boolean,
    val backgroundRestricted: Boolean,
    val exactAlarmAllowed: Boolean,
    val notificationsEnabled: Boolean,
    val alarmChannelEnabled: Boolean,
    val reminderChannelEnabled: Boolean,
    val overlayAllowed: Boolean,
    val accessibilityEnabled: Boolean,
    val notificationListenerEnabled: Boolean,
)

object BackgroundKeepAlive {
    private const val TAG = "KeepAliveCheck"

    fun loadStatus(context: Context): KeepAliveStatus {
        val powerManager = context.getSystemService(PowerManager::class.java)
        val activityManager = context.getSystemService(ActivityManager::class.java)
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        val family = detectOemFamily(Build.MANUFACTURER, Build.BRAND)
        fun channelEnabled(id: String): Boolean {
            val channel = notificationManager?.getNotificationChannel(id) ?: return true
            return channel.importance != NotificationManager.IMPORTANCE_NONE
        }
        return KeepAliveStatus(
            oemFamily = family,
            oemName = oemDisplayName(family),
            batteryOptimizationIgnored = powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true,
            backgroundRestricted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                activityManager?.isBackgroundRestricted == true,
            exactAlarmAllowed = context.canScheduleExactAlarms(),
            notificationsEnabled = notificationsEnabled,
            alarmChannelEnabled = notificationsEnabled && channelEnabled(ALARM_CLOCK_NOTIFICATION_CHANNEL_ID),
            reminderChannelEnabled = notificationsEnabled && channelEnabled(ALARM_REMINDER_NOTIFICATION_CHANNEL_ID),
            overlayAllowed = Settings.canDrawOverlays(context),
            accessibilityEnabled = runCatching { isPhoneUseCheckedInSystem(context) }.getOrDefault(false),
            notificationListenerEnabled = context.isNotificationListenerEnabled(),
        )
    }

    /** 打开厂商/通用后台设置入口；每个候选先 resolveActivity，失败降级，不假装修改 OEM 白名单。 */
    fun openShortcut(context: Context, family: OemFamily, shortcut: KeepAliveShortcut): Boolean {
        val candidates = buildList {
            addAll(oemIntentSpecs(family)[shortcut].orEmpty())
            when (shortcut) {
                KeepAliveShortcut.BATTERY_OPTIMIZATION ->
                    add(OemIntentSpec(action = Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                KeepAliveShortcut.APP_DETAILS, KeepAliveShortcut.AUTO_START,
                KeepAliveShortcut.BACKGROUND_RUN, KeepAliveShortcut.LOCK_SCREEN_CLEANUP -> Unit
            }
            add(OemIntentSpec(action = Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            add(OemIntentSpec(action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS))
        }.distinct()
        for (spec in candidates) {
            val intent = buildIntent(context, spec) ?: continue
            val resolved = runCatching { context.packageManager.resolveActivity(intent, 0) != null }
                .getOrDefault(false)
            if (!resolved) continue
            val started = runCatching {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrDefault(false)
            if (started) {
                RedactedLog.i(TAG, "opened shortcut $shortcut for $family")
                return true
            }
        }
        RedactedLog.i(TAG, "no shortcut activity available for $shortcut on $family")
        return false
    }

    private fun buildIntent(context: Context, spec: OemIntentSpec): Intent? {
        val intent = when {
            spec.componentPackage != null && spec.componentClass != null ->
                Intent().setComponent(ComponentName(spec.componentPackage, spec.componentClass))
            spec.action != null -> Intent(spec.action)
            else -> return null
        }
        if (intent.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) {
            intent.data = Uri.parse("package:${context.packageName}")
        }
        // 部分厂商页面需要包名 extra；系统页忽略未知 extra
        intent.putExtra("package", context.packageName)
        return intent
    }
}

data class SelfTestResult(val ok: Boolean, val message: String, val at: Long = System.currentTimeMillis())

object BackgroundSelfTest {
    private const val TAG = "KeepAliveSelfTest"
    private const val TEST_CHANNEL_ID = "keep_alive_self_test"
    private const val NOTIFICATION_ID = 0x4B41
    private const val PREFS = "background_self_test"
    private const val KEY_PENDING_ALARM_ID = "pending_alarm_id"
    private const val KEY_PENDING_TARGET_AT = "pending_target_at"
    private const val KEY_DELIVERED_AT = "delivered_at"
    private const val KEY_LAST_NOTIFICATION_RESULT = "last_notification_result"
    private const val KEY_LAST_ALARM_RESULT = "last_alarm_result"
    private const val TEST_ALARM_DELAY_MS = 2 * 60 * 1000L

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 发一条测试通知并检查是否进入本应用通知栏；记录结果但不记录任何隐私。 */
    suspend fun sendTestNotification(context: Context): SelfTestResult {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) {
            val result = SelfTestResult(false, "系统通知总开关已关闭，无法送达")
            prefs(context).edit().putString(KEY_LAST_NOTIFICATION_RESULT, result.message).apply()
            return result
        }
        ensureTestChannel(context)
        val contentIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(
                context,
                NOTIFICATION_ID,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val notification = NotificationCompat.Builder(context, TEST_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_rikkahub)
            .setContentTitle("后台保活自检")
            .setContentText("这是一条测试通知；如果锁屏后也能收到，说明通知链路正常。")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()
        val postedAt = System.currentTimeMillis()
        val posted = runCatching {
            manager.notify(NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
        if (!posted) {
            val result = SelfTestResult(false, "通知发送失败（系统拒绝）")
            prefs(context).edit().putString(KEY_LAST_NOTIFICATION_RESULT, result.message).apply()
            return result
        }
        delay(400)
        val visible = runCatching {
            context.getSystemService(NotificationManager::class.java)
                ?.activeNotifications
                ?.any { it.id == NOTIFICATION_ID && it.packageName == context.packageName } == true
        }.getOrDefault(false)
        val result = if (visible) {
            SelfTestResult(true, "测试通知已送达（可见）", postedAt)
        } else {
            SelfTestResult(
                false,
                "已提交系统，但通知栏未查到（可能被省电策略延迟或拦截）",
                postedAt,
            )
        }
        val latency = System.currentTimeMillis() - postedAt
        prefs(context).edit()
            .putString(KEY_LAST_NOTIFICATION_RESULT, "${result.message}（${latency}ms）")
            .apply()
        RedactedLog.i(TAG, "test notification ok=$visible latency=${latency}ms")
        return result
    }

    private fun ensureTestChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(TEST_CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(TEST_CHANNEL_ID, "后台保活自检", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "测试后台保活自检通知"
            }
        )
    }

    /** 排一条 2 分钟后的测试闹钟（走现有 AlarmReceiver，不发 AI 消息）。 */
    fun scheduleTestAlarm(context: Context): SelfTestResult {
        val targetAt = System.currentTimeMillis() + TEST_ALARM_DELAY_MS
        if (!hasExactAlarmPermission(context)) {
            val result = SelfTestResult(false, "缺少「闹钟和提醒」权限，请在权限检查里授予后再试")
            prefs(context).edit().putString(KEY_LAST_ALARM_RESULT, result.message).apply()
            return result
        }
        // 先清掉上一次测试闹钟，避免堆叠
        cancelPendingTestAlarm(context)
        val id = AlarmRegistry.nextId(context)
        val entry = AlarmEntry(
            id = id,
            triggerAt = targetAt,
            label = "后台保活自检测试闹钟",
            kind = "reminder",
            conversationId = null,
            note = null,
            aiMessage = false,
            repeat = null,
            preset = null,
        )
        if (!scheduleAlarmEntry(context, entry)) {
            val result = SelfTestResult(false, "闹钟调度失败")
            prefs(context).edit().putString(KEY_LAST_ALARM_RESULT, result.message).apply()
            return result
        }
        AlarmRegistry.add(context, entry)
        prefs(context).edit()
            .putInt(KEY_PENDING_ALARM_ID, id)
            .putLong(KEY_PENDING_TARGET_AT, targetAt)
            .remove(KEY_DELIVERED_AT)
            .putString(KEY_LAST_ALARM_RESULT, "已排期，等待 $targetAt 触发")
            .apply()
        RedactedLog.i(TAG, "test alarm scheduled #$id delay=2min")
        return SelfTestResult(true, "已排 2 分钟后的测试闹钟，请锁屏等待", targetAt)
    }

    fun cancelPendingTestAlarm(context: Context) {
        val id = prefs(context).getInt(KEY_PENDING_ALARM_ID, -1)
        if (id < 0) return
        AlarmRegistry.find(context, id)?.let { cancelAlarmEntry(context, it) }
        AlarmRegistry.remove(context, id)
        prefs(context).edit().remove(KEY_PENDING_ALARM_ID).remove(KEY_PENDING_TARGET_AT).apply()
    }

    /** AlarmReceiver 送达时调用（只记录匹配的测试闹钟）。 */
    fun onAlarmDelivered(context: Context, id: Int, now: Long = System.currentTimeMillis()) {
        val p = prefs(context)
        val pendingId = p.getInt(KEY_PENDING_ALARM_ID, -1)
        if (pendingId != id) return
        val targetAt = p.getLong(KEY_PENDING_TARGET_AT, 0L)
        val delay = (now - targetAt).coerceAtLeast(0L)
        val message = if (delay > 60_000L) {
            "已送达（延迟 ${TimeUnit.MILLISECONDS.toSeconds(delay)} 秒）"
        } else {
            "已送达（延迟 ${delay}ms）"
        }
        p.edit()
            .putLong(KEY_DELIVERED_AT, now)
            .putString(KEY_LAST_ALARM_RESULT, message)
            .apply()
        RedactedLog.i(TAG, "test alarm delivered #$id delay=${delay}ms")
    }

    fun lastNotificationResult(context: Context): String? =
        prefs(context).getString(KEY_LAST_NOTIFICATION_RESULT, null)

    data class AlarmTestState(
        val pending: Boolean,
        val targetAt: Long,
        val deliveredAt: Long,
        val message: String,
    )

    fun alarmTestState(context: Context, now: Long = System.currentTimeMillis()): AlarmTestState? {
        val p = prefs(context)
        val pendingId = p.getInt(KEY_PENDING_ALARM_ID, -1)
        val targetAt = p.getLong(KEY_PENDING_TARGET_AT, 0L)
        val deliveredAt = p.getLong(KEY_DELIVERED_AT, 0L)
        if (targetAt <= 0L && deliveredAt <= 0L) return null
        val message = when {
            deliveredAt > 0L -> p.getString(KEY_LAST_ALARM_RESULT, "已送达") ?: "已送达"
            pendingId >= 0 && now > targetAt + 2 * 60_000L -> "超过预计时间 2 分钟仍未收到，可能被系统拦截"
            pendingId >= 0 -> "等待触发（预计 ${targetAt}）"
            else -> p.getString(KEY_LAST_ALARM_RESULT, "") ?: ""
        }
        return AlarmTestState(
            pending = pendingId >= 0 && deliveredAt <= 0L,
            targetAt = targetAt,
            deliveredAt = deliveredAt,
            message = message,
        )
    }
}