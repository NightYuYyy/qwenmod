package me.rerere.rikkahub.data.workspace

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.rerere.rikkahub.AppScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.TimeUnit

class WorkspaceFileDeliveryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val info = WorkspaceFileInfo(
        reference = WorkspaceFileReference("/mnt/out.csv", WorkspaceFileReference.Source.TOOL),
        name = "out.csv",
        sizeBytes = 4L,
        mimeType = "text/csv",
    )

    @Test
    fun fileProviderUsesCoveredFilesDirectlyAndCachesUncoveredMounts() = runTest {
        val cache = temp.newFolder("cache")
        val local = temp.newFile("out.csv").apply { writeText("data") }
        val direct = WorkspaceFileDelivery.provideFile(info, local, cache, { it }) {
            error("A covered file should not be copied")
        }
        assertEquals(local, direct)
        val copied = WorkspaceFileDelivery.provideFile(
            info = info,
            local = local,
            cacheDir = cache,
            uriForFile = { file ->
                require(file.parentFile == cache) { "Failed to find configured root" }
                file
            },
            export = { output -> local.inputStream().use { it.copyTo(output) } },
        )
        assertEquals(cache, copied.parentFile)
        assertEquals("csv", copied.extension)
        assertEquals("data", copied.readText())
    }

    @Test
    fun cancelledRemoteCopyRemovesItsPartialFile() = runTest {
        val cache = temp.newFolder("cache")
        val error = runCatching {
            WorkspaceFileDelivery.provideFile(info, null, cache, { it }) { output ->
                output.write(1)
                throw CancellationException("cancelled")
            }
        }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertTrue(cache.listFiles().orEmpty().isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun leavingMessageDoesNotCancelInFlightDelivery() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val appScope = AppScope()
        try {
            val cache = temp.newFolder("cache")
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            lateinit var delivery: Job
            val message = launch {
                delivery = appScope.launchWorkspaceDelivery(onFailure = { throw it }) {
                    WorkspaceFileDelivery.provideFile(info, null, cache, { assertEquals(2L, it.length()) }) { output ->
                        output.write(1)
                        started.complete(Unit)
                        resume.await()
                        output.write(2)
                    }
                }
                awaitCancellation()
            }
            started.await()
            message.cancelAndJoin()
            assertTrue(delivery.isActive)
            resume.complete(Unit)
            delivery.join()
            assertFalse(delivery.isCancelled)
            assertEquals(listOf<Byte>(1, 2), cache.listFiles().orEmpty().single().readBytes().toList())
        } finally {
            appScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun knownMimeTypesUseStableFallbacks() {
        assertEquals("text/csv", WorkspaceFileDelivery.mimeTypeFor("/workspace/report.csv"))
        assertEquals("application/pdf", WorkspaceFileDelivery.mimeTypeFor("/workspace/report.pdf"))
        assertEquals("application/octet-stream", WorkspaceFileDelivery.mimeTypeFor("/workspace/report.unknown"))
    }

    @Test
    fun cleanupRemovesOnlyExpiredCacheEntries() {
        val dir = temp.newFolder("cache")
        val old = dir.resolve("old.bin").apply { writeText("old") }
        val fresh = dir.resolve("fresh.bin").apply { writeText("fresh") }
        val now = System.currentTimeMillis()
        old.setLastModified(now - WorkspaceFileDelivery.CACHE_MAX_AGE_MILLIS - TimeUnit.MINUTES.toMillis(1))
        fresh.setLastModified(now)

        WorkspaceFileDelivery.cleanupCache(dir, now)

        assertFalse(old.exists())
        assertTrue(fresh.exists())
    }
}
