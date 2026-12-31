package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class KeepAliveEnhancementTest {
    private class FakeScheduler {
        var pending: Pair<Long, Runnable>? = null
        var cancelled = 0
        val schedule: (Long, Runnable) -> Unit = { delay, task -> pending = delay to task }
        val cancel: (Runnable) -> Unit = {
            if (pending?.second === it) pending = null
            cancelled++
        }
        fun runPending() {
            val task = pending?.second ?: return
            pending = null
            task.run()
        }
    }

    @Test
    fun `demand wake lock holds while active and releases after grace when idle`() {
        val scheduler = FakeScheduler()
        var acquireCalls = 0
        var releaseCalls = 0
        val gate = DemandWakeLock(
            idleGraceMs = 8_000L,
            acquire = { acquireCalls++; true },
            release = { releaseCalls++ },
            schedule = scheduler.schedule,
            cancel = scheduler.cancel,
        )
        assertFalse(gate.isHeld)
        gate.update(true)
        assertTrue(gate.isHeld)
        assertEquals(1, acquireCalls)
        assertEquals(0, releaseCalls)

        gate.update(false)
        assertTrue(gate.isHeld)
        assertTrue(gate.isGracePending)
        assertEquals(8_000L, scheduler.pending?.first)
        assertEquals(0, releaseCalls)

        scheduler.runPending()
        assertFalse(gate.isHeld)
        assertFalse(gate.isGracePending)
        assertEquals(1, releaseCalls)

        gate.update(false)
        assertEquals(1, releaseCalls)
    }

    @Test
    fun `demand wake lock cancels grace when active again and supports immediate release`() {
        val scheduler = FakeScheduler()
        var releaseCalls = 0
        var acquireCalls = 0
        val gate = DemandWakeLock(
            idleGraceMs = 8_000L,
            acquire = { acquireCalls++; true },
            release = { releaseCalls++ },
            schedule = scheduler.schedule,
            cancel = scheduler.cancel,
        )
        gate.update(true)
        gate.update(false)
        assertTrue(gate.isGracePending)
        gate.update(true)
        assertFalse(gate.isGracePending)
        assertNull(scheduler.pending)
        assertEquals(1, acquireCalls)
        gate.update(false)
        gate.releaseNow()
        assertFalse(gate.isHeld)
        assertFalse(gate.isGracePending)
        assertEquals(1, releaseCalls)
    }

    @Test
    fun `merge accessibility only appends missing own entry and preserves others`() {
        val pkg = "me.rerere.rikkahub.mod"
        val cls = "me.rerere.rikkahub.phoneuse.PhoneUseAccessibilityService"
        assertEquals("$pkg/$cls", mergeAccessibilityServices(null, pkg, cls))
        assertEquals("$pkg/$cls", mergeAccessibilityServices("null", pkg, cls))
        assertEquals(
            "com.other/.Svc:$pkg/$cls",
            mergeAccessibilityServices("com.other/.Svc", pkg, cls),
        )
        assertNull(mergeAccessibilityServices("com.other/.Svc:$pkg/$cls", pkg, cls))
        assertNull(mergeAccessibilityServices("$pkg/$cls:", pkg, cls))
        assertEquals(
            "com.other/.Svc:$pkg/$pkg.Second",
            mergeAccessibilityServices("com.other/.Svc:", pkg, ".Second"),
        )
    }

    @Test
    fun `restore backoff grows exponentially and caps`() {
        val backoff = RestoreBackoff(baseMs = 5_000L, maxMs = 600_000L)
        val now = 10_000L
        assertTrue(backoff.canAttempt(now))
        assertEquals(5_000L, backoff.onFailure(now))
        assertFalse(backoff.canAttempt(now + 4_999L))
        assertTrue(backoff.canAttempt(now + 5_000L))
        assertEquals(10_000L, backoff.onFailure(now))
        assertEquals(20_000L, backoff.onFailure(now))
        repeat(20) { backoff.onFailure(now) }
        assertEquals(600_000L, backoff.onFailure(now))
        backoff.onSuccess()
        assertTrue(backoff.canAttempt(now))
        assertEquals(5_000L, backoff.onFailure(now))
    }

    @Test
    fun `manifest declares optional keep alive permissions and service types`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android.permission.WAKE_LOCK"))
        assertTrue(manifest.contains("android.permission.FOREGROUND_SERVICE_LOCATION"))
        assertTrue(manifest.contains("android.permission.ACCESS_COARSE_LOCATION"))
        assertTrue(manifest.contains("android.permission.ACCESS_BACKGROUND_LOCATION"))
        assertTrue(manifest.contains("android:foregroundServiceType=\"dataSync|location\""))
    }

    @Test
    fun `keep alive page no longer special cases motorola`() {
        val source = File("src/main/java/me/rerere/rikkahub/service/BackgroundKeepAlive.kt").readText()
        assertFalse(source.contains("MOTOROLA", ignoreCase = true))
        assertFalse(source.contains("motorola", ignoreCase = true))
    }
}
