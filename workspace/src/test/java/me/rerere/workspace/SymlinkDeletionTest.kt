package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/** 工作区内的软链可能指向共享存储, 任何清理和删除都不能波及链接指向的内容 (#2513) */
class SymlinkDeletionTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val root = "test-workspace"
    private lateinit var sdcard: File
    private lateinit var photo: File
    private lateinit var manager: WorkspaceManager

    @Before
    fun setUp() {
        sdcard = tempFolder.newFolder("sdcard")
        photo = File(sdcard, "tmp/DCIM/a.jpg").apply {
            parentFile!!.mkdirs()
            writeText("photo")
        }
        manager = WorkspaceManager(baseDir = tempFolder.newFolder("workspaces")).also { it.ensureWorkspace(root) }
    }

    @Test
    fun cleanupDoesNotFollowLinksInsideTempDirs() {
        val linux = manager.linuxDir(root)
        val tempDirs = listOf(manager.tempDir(root), File(linux, "tmp"), File(linux, "var/tmp"))
        tempDirs.forEach { dir ->
            File(dir, "nested").mkdirs()
            File(dir, "nested/file").writeText("temp")
            link(File(dir, "sdcard"), sdcard)
            link(File(dir, "nested/photo"), photo)
            link(File(dir, "nested/dangling"), File("/does/not/exist"))
        }

        manager.cleanupAllTempDirs()

        assertPhotoIntact()
        tempDirs.forEach { assertFalse("$it should be removed", it.exists()) }
    }

    @Test
    fun cleanupSkipsTempDirsThatAreLinks() {
        val linux = manager.linuxDir(root)
        link(File(linux, "tmp"), sdcard)
        link(File(linux, "var"), sdcard)

        manager.cleanupAllTempDirs()

        assertPhotoIntact()
        assertTrue(Files.isSymbolicLink(File(linux, "tmp").toPath()))
        assertTrue(Files.isSymbolicLink(File(linux, "var").toPath()))
    }

    @Test
    fun deleteWorkspaceDoesNotFollowLinks() {
        link(File(manager.filesDir(root), "phone"), sdcard)
        link(File(manager.linuxDir(root), "sdcard"), sdcard)

        assertTrue(manager.deleteWorkspace(root))

        assertPhotoIntact()
        assertFalse(manager.workspaceDir(root).exists())
    }

    @Test
    fun deleteAndOverwriteDirectoryDoNotFollowNestedLinks() {
        val files = manager.filesDir(root)
        listOf("deleted", "overwritten").forEach { name ->
            File(files, name).mkdirs()
            link(File(files, "$name/phone"), sdcard)
        }
        File(files, "source").writeText("new")

        assertTrue(manager.deleteFile(root, "deleted", recursive = true))
        manager.moveFile(root, "source", "overwritten", overwrite = true)

        assertPhotoIntact()
        assertFalse(File(files, "deleted").exists())
        assertEquals("new", File(files, "overwritten").readText())
    }

    @Test
    fun deletingLinkRemovesOnlyTheLink() {
        val link = File(tempFolder.root, "link")
        link(link, sdcard)

        assertTrue(SafeDelete.deleteTree(link))

        assertPhotoIntact()
        assertFalse(Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun deletingMissingPathSucceeds() {
        assertTrue(SafeDelete.deleteTree(File(tempFolder.root, "missing")))
    }

    private fun link(link: File, target: File) {
        link.parentFile?.mkdirs()
        try {
            Files.createSymbolicLink(link.toPath(), target.toPath())
        } catch (e: UnsupportedOperationException) {
            assumeTrue("symbolic links are not supported on this platform", false)
        } catch (e: IOException) {
            assumeTrue("symbolic links are unavailable in this environment: ${e.message}", false)
        } catch (e: SecurityException) {
            assumeTrue("symbolic links are not permitted in this environment", false)
        }
    }

    private fun assertPhotoIntact() {
        assertTrue("linked content must survive", photo.isFile)
        assertEquals("photo", photo.readText())
    }
}
