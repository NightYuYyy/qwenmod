package me.rerere.rikkahub.service

import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.ai.tools.local.ShizukuInternalShell
import me.rerere.rikkahub.phoneuse.PHONE_USE_SERVICE_CLASS
import me.rerere.rikkahub.phoneuse.isPhoneUseCheckedInSystem

private const val TAG_A11Y_KEEPER = "AccessibilityAutoRestore"

private fun normalizeAccessibilityComponent(raw: String): Pair<String, String>? {
    val value = raw.trim()
    val slash = value.indexOf('/')
    if (slash <= 0 || slash >= value.lastIndex) return null
    val packageName = value.substring(0, slash)
    val rawClass = value.substring(slash + 1)
    val className = if (rawClass.startsWith(".")) packageName + rawClass else rawClass
    return packageName to className
}

/**
 * 只在系统列表里缺失自己的无障碍条目时追加，原样保留其他条目和顺序。
 * 返回 null 表示已存在（无需写入）；返回新字符串表示应写回的值。
 */
internal fun mergeAccessibilityServices(
    current: String?,
    packageName: String,
    className: String,
): String? {
    val targetClass = if (className.startsWith(".")) packageName + className else className
    val entries = current.orEmpty()
        .split(':')
        .map { it.trim() }
        .filter { it.isNotEmpty() && it != "null" }
    val target = packageName to targetClass
    if (entries.any { normalizeAccessibilityComponent(it) == target }) return null
    return (entries + "$packageName/$targetClass").joinToString(":")
}

/** 失败后 5 秒起指数退避，最长 10 分钟；成功后清零。纯逻辑便于单测。 */
internal class RestoreBackoff(
    private val baseMs: Long = 5_000L,
    private val maxMs: Long = 600_000L,
) {
    private var failures = 0
    private var nextAttemptAt = 0L

    @Synchronized
    fun canAttempt(now: Long): Boolean = now >= nextAttemptAt

    @Synchronized
    fun onFailure(now: Long): Long {
        val delay = (baseMs shl failures.coerceIn(0, 20)).coerceAtMost(maxMs)
        failures = (failures + 1).coerceAtMost(30)
        nextAttemptAt = now + delay
        return delay
    }

    @Synchronized
    fun onSuccess() {
        failures = 0
        nextAttemptAt = 0L
    }
}

private fun shellSingleQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

/**
 * 参考 DSH Go 的 A11yKeeper：有 Shizuku 授权时，发现 Phone Use 无障碍条目被系统丢掉就补回去。
 * 只追加以往自己这一个条目，不删除、不重排其他应用的条目；事件驱动，不做周期轮询。
 */
object AccessibilityAutoRestore {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val backoff = RestoreBackoff()
    private val inFlightLock = Any()
    private var inFlight = false

    fun maybeRestore(context: Context, reason: String) {
        val app = context.applicationContext
        if (!KeepAlivePrefs.isA11yRestoreEnabled(app)) return
        if (!KeepAlivePrefs.wasPhoneUseEnabled(app)) return
        if (runCatching { isPhoneUseCheckedInSystem(app) }.getOrDefault(false)) return
        if (!isShizukuWakeReady()) return
        if (!backoff.canAttempt(SystemClock.elapsedRealtime())) return
        synchronized(inFlightLock) {
            if (inFlight) return
            inFlight = true
        }
        scope.launch {
            try {
                restore(app, reason)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val delay = backoff.onFailure(SystemClock.elapsedRealtime())
                Log.w(TAG_A11Y_KEEPER, "restore failed reason=$reason retryIn=${delay}ms", t)
            } finally {
                synchronized(inFlightLock) { inFlight = false }
            }
        }
    }

    private suspend fun restore(app: Context, reason: String) {
        val component = ComponentName(app, PHONE_USE_SERVICE_CLASS)
        val get = ShizukuInternalShell.exec(
            context = app,
            command = "settings get secure enabled_accessibility_services",
            timeoutMs = 4_000,
        )
        if (get.exitCode != 0) {
            throw IllegalStateException(
                "read enabled_accessibility_services failed exit=${get.exitCode} err=${get.error ?: get.stderr}"
            )
        }
        val merged = mergeAccessibilityServices(
            current = get.stdout.trim().takeUnless { it == "null" },
            packageName = component.packageName,
            className = component.className,
        )
        if (merged == null) {
            backoff.onSuccess()
            Log.i(TAG_A11Y_KEEPER, "accessibility entry already present reason=$reason")
            return
        }
        val put = ShizukuInternalShell.exec(
            context = app,
            command = "settings put secure enabled_accessibility_services ${shellSingleQuote(merged)}",
            timeoutMs = 4_000,
        )
        if (put.exitCode != 0) {
            throw IllegalStateException(
                "write enabled_accessibility_services failed exit=${put.exitCode} err=${put.error ?: put.stderr}"
            )
        }
        backoff.onSuccess()
        Log.i(TAG_A11Y_KEEPER, "restored phone-use accessibility entry reason=$reason")
    }
}
