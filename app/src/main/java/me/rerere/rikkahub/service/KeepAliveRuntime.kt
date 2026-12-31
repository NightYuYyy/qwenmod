package me.rerere.rikkahub.service

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log

private const val TAG_WAKE = "RuntimeWakeLock"

/**
 * 按需唤醒锁门控：活跃时立即持锁，短暂空闲宽限后释放，停止/超时可立即释放。
 * 纯逻辑，便于单测；只允许单线程（主线程）调用。
 */
internal class DemandWakeLock(
    private val idleGraceMs: Long,
    private val acquire: () -> Boolean,
    private val release: () -> Unit,
    private val schedule: (Long, Runnable) -> Unit,
    private val cancel: (Runnable) -> Unit,
) {
    private var held = false
    private var releasePending = false
    private var lastActive = false

    private val releaseTask = Runnable {
        releasePending = false
        if (!lastActive && held) {
            held = false
            release()
        }
    }

    val isHeld: Boolean get() = held
    val isGracePending: Boolean get() = releasePending

    fun update(active: Boolean) {
        lastActive = active
        if (active) {
            if (releasePending) {
                cancel(releaseTask)
                releasePending = false
            }
            if (!held && acquire()) {
                held = true
            }
            return
        }
        if (!held) return
        if (idleGraceMs <= 0L) {
            if (releasePending) {
                cancel(releaseTask)
                releasePending = false
            }
            held = false
            release()
            return
        }
        if (!releasePending) {
            releasePending = true
            schedule(idleGraceMs, releaseTask)
        }
    }

    fun releaseNow() {
        lastActive = false
        if (releasePending) {
            cancel(releaseTask)
            releasePending = false
        }
        if (held) {
            held = false
            release()
        }
    }
}

/**
 * 本机长任务（聊天生成、手机操控等）共用的一把按需 CPU 唤醒锁。
 * 参考 DSH Go 的 DemandWakeLock：只有任务确实在跑才持锁，空闲 8 秒后释放。
 */
object RuntimeWakeLock {
    private const val IDLE_GRACE_MS = 8_000L
    private const val WAKE_TAG = "qianwen:keepalive"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeReasons = linkedSetOf<String>()
    private var appContext: Context? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val gate = DemandWakeLock(
        idleGraceMs = IDLE_GRACE_MS,
        acquire = ::acquireLock,
        release = ::releaseLock,
        schedule = { delay, task -> mainHandler.postDelayed(task, delay) },
        cancel = { task -> mainHandler.removeCallbacks(task) },
    )

    fun setActive(context: Context, reason: String, active: Boolean) {
        val app = context.applicationContext
        runOnMain {
            appContext = app
            if (active) {
                activeReasons.add(reason)
            } else {
                activeReasons.remove(reason)
            }
            gate.update(activeReasons.isNotEmpty())
            if (active) {
                Log.i(TAG_WAKE, "wake lock reason=$reason active=${activeReasons.size} held=${gate.isHeld}")
            }
        }
    }

    /** 失败收尾/超时需要立即释放；正常任务结束仍走 8 秒宽限。 */
    fun releaseReasonNow(context: Context, reason: String) {
        val app = context.applicationContext
        runOnMain {
            appContext = app
            activeReasons.remove(reason)
            if (activeReasons.isEmpty()) {
                gate.releaseNow()
            }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun acquireLock(): Boolean {
        val context = appContext
        if (context == null) {
            Log.w(TAG_WAKE, "acquire skipped: context is unavailable")
            return false
        }
        return try {
            if (wakeLock?.isHeld == true) return true
            val powerManager = context.getSystemService(PowerManager::class.java)
            if (powerManager == null) {
                Log.w(TAG_WAKE, "acquire failed: PowerManager unavailable")
                return false
            }
            val lock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
            wakeLock = lock
            lock.isHeld
        } catch (t: Throwable) {
            Log.w(TAG_WAKE, "acquire failed", t)
            false
        }
    }

    private fun releaseLock() {
        val lock = wakeLock
        wakeLock = null
        if (lock == null) return
        try {
            if (lock.isHeld) lock.release()
        } catch (t: Throwable) {
            Log.w(TAG_WAKE, "release failed", t)
        }
    }
}
