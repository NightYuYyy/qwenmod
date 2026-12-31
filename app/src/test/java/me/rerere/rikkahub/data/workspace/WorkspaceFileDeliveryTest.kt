package me.rerere.rikkahub.data.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class WorkspaceFileDeliveryTest {
    @Test fun knownMimeTypesUseStableFallbacks() {
        assertEquals("text/csv", WorkspaceFileDelivery.mimeTypeFor("/workspace/report.csv"))
        assertEquals("application/pdf", WorkspaceFileDelivery.mimeTypeFor("/workspace/report.pdf"))
        assertEquals("application/octet-stream", WorkspaceFileDelivery.mimeTypeFor("/workspace/report.unknown"))
    }

    @Test fun cleanupRemovesOnlyExpiredCacheEntries() {
        val dir = Files.createTempDirectory("workspace-delivery-test").toFile()
        try {
            val old = dir.resolve("old.bin").apply { writeText("old") }
            val fresh = dir.resolve("fresh.bin").apply { writeText("fresh") }
            val now = System.currentTimeMillis()
            old.setLastModified(now - WorkspaceFileDelivery.CACHE_MAX_AGE_MILLIS - TimeUnit.MINUTES.toMillis(1))
            fresh.setLastModified(now)

            WorkspaceFileDelivery.cleanupCache(dir, now)

            assertFalse(old.exists())
            assertTrue(fresh.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
