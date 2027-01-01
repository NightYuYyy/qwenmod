package me.rerere.rikkahub.data.sync

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.mcp.McpToolCatalog
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.data.db.AppDatabase_Impl
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate
import java.util.zip.ZipFile

class BackupScopeTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() = runBlocking { scope.coroutineContext.job.cancelAndJoin() }

    @Test
    fun `default backup items are chat records and app settings`() {
        assertEquals(
            listOf(WebDavConfig.BackupItem.DATABASE, WebDavConfig.BackupItem.SETTINGS),
            WebDavConfig().items,
        )
        assertEquals(
            listOf(S3Config.BackupItem.DATABASE, S3Config.BackupItem.SETTINGS),
            S3Config().items,
        )
    }

    @Test
    fun `backup file name encodes date and selected items`() {
        val date = LocalDate.of(2027, 1, 1)
        assertEquals(
            "qwen20270101abcd.zip",
            BackupManager.backupFileName(
                includeDatabase = true,
                includeSettings = true,
                includeFiles = true,
                includeWorkspace = true,
                date = date,
            ),
        )
        assertEquals(
            "qwen20270101bd.zip",
            BackupManager.backupFileName(
                includeDatabase = false,
                includeSettings = true,
                includeFiles = false,
                includeWorkspace = true,
                date = date,
            ),
        )
        assertTrue(BackupManager.isBackupFileName("qwen20270101abcd.zip"))
        assertTrue(BackupManager.isBackupFileName("backup_20261231_120000_123.zip"))
        assertFalse(BackupManager.isBackupFileName("qwen20270101abcd.jpg"))
        assertFalse(BackupManager.isBackupFileName("random.zip"))
    }

    @Test
    fun `backup scopes include selected data and skip unselected data`() = runBlocking {
        val device = Device()
        device.write("files/upload/chat.png", "chat")
        device.write("files/nutrition_health/ledger.json", "ledger")
        device.write("files/nutrition_health/export.csv", "export")
        device.write("files/workspaces/w1/files/note.md", "note")
        device.write("files/workspaces/w1/linux/rootfs.bin", "rootfs")
        device.write("files/workspaces/w1/tmp/tmp.txt", "tmp")
        device.write("shared_prefs/wake_prefs.xml", "<map />")
        device.write("shared_prefs/skill_store.xml", "<map />")
        device.write("shared_prefs/rikkahub.preferences.xml", "<map />")
        device.write("shared_prefs/other.xml", "<map />")

        val archive = device.backup(
            includeDatabase = false,
            includeSettings = true,
            includeFiles = true,
            includeWorkspace = true,
        )
        ZipFile(archive).use { zip ->
            val names = zip.entries().asSequence().filterNot { it.isDirectory }.map { it.name }.toSet()
            assertTrue("settings.json" in names)
            assertTrue("mcp/tool_catalog.json" in names)
            assertTrue("shared_prefs/wake_prefs.xml" in names)
            assertTrue("shared_prefs/skill_store.xml" in names)
            assertTrue("shared_prefs/rikkahub.preferences.xml" in names)
            assertTrue("upload/chat.png" in names)
            assertTrue("nutrition_health/ledger.json" in names)
            assertTrue("workspaces/w1/files/note.md" in names)

            assertFalse("shared_prefs/other.xml" in names)
            assertFalse("nutrition_health/export.csv" in names)
            assertFalse("workspaces/w1/linux/rootfs.bin" in names)
            assertFalse("workspaces/w1/tmp/tmp.txt" in names)
            assertTrue(zip.getEntry("workspaces/w1/files/") != null)
        }

        val settingsOnly = device.backup(
            includeDatabase = false,
            includeSettings = true,
            includeFiles = false,
            includeWorkspace = false,
        )
        ZipFile(settingsOnly).use { zip ->
            val names = zip.entries().asSequence().filterNot { it.isDirectory }.map { it.name }.toSet()
            assertTrue("settings.json" in names)
            assertTrue("shared_prefs/rikkahub.preferences.xml" in names)
            assertFalse("upload/chat.png" in names)
            assertFalse("nutrition_health/ledger.json" in names)
            assertFalse("workspaces/w1/files/note.md" in names)
        }
    }

    @Test
    fun `settings backup restores shared preferences without touching files`() = runBlocking {
        val source = Device()
        source.write("shared_prefs/wake_prefs.xml", "<map><string name=\"weather_city\">郑州</string></map>")
        source.write("files/upload/from-source.txt", "do not restore")

        val target = Device()
        target.write("shared_prefs/wake_prefs.xml", "<map><string name=\"weather_city\">旧城市</string></map>")
        target.write("files/upload/keep.txt", "keep")

        val archive = source.backup(
            includeDatabase = false,
            includeSettings = true,
            includeFiles = false,
            includeWorkspace = false,
        )
        var settingsRestored = false
        target.stage(archive, includeSettings = true, includeFiles = false, includeWorkspace = false)
        assertTrue(target.apply { settingsRestored = true })

        assertTrue(settingsRestored)
        assertTrue(target.file("shared_prefs/wake_prefs.xml").readText().contains("郑州"))
        assertEquals("keep", target.file("files/upload/keep.txt").readText())
        assertFalse(target.file("files/upload/from-source.txt").exists())
    }

    @Test
    fun `files and workspace restore ledger files and ignore rootfs and tmp`() = runBlocking {
        val source = Device()
        source.write("files/upload/chat.png", "chat")
        source.write("files/nutrition_health/ledger.json", "ledger")
        source.write("files/workspaces/w1/files/note.md", "note")
        source.write("files/workspaces/w1/linux/rootfs.bin", "rootfs")
        source.write("files/workspaces/w1/tmp/tmp.txt", "tmp")
        File(source.filesDir, "workspaces/empty/files").mkdirs()
        source.write("shared_prefs/wake_prefs.xml", "<map />")

        val target = Device()
        val archive = source.backup(
            includeDatabase = false,
            includeSettings = false,
            includeFiles = true,
            includeWorkspace = true,
        )
        var settingsRestored = false
        target.stage(archive, includeSettings = false, includeFiles = true, includeWorkspace = true)
        assertTrue(target.apply { settingsRestored = true })

        assertFalse(settingsRestored)
        assertEquals("chat", target.file("files/upload/chat.png").readText())
        assertEquals("ledger", target.file("files/nutrition_health/ledger.json").readText())
        assertEquals("note", target.file("files/workspaces/w1/files/note.md").readText())
        assertFalse(target.file("files/workspaces/w1/linux/rootfs.bin").exists())
        assertFalse(target.file("files/workspaces/w1/tmp/tmp.txt").exists())
        assertFalse(target.file("shared_prefs/wake_prefs.xml").exists())
        assertTrue(target.file("files/workspaces/empty/files").isDirectory)
    }

    private inner class Device : AutoCloseable {
        val root: File = temporary.newFolder()
        val filesDir = File(root, "files").apply { mkdirs() }
        private val cacheDir = File(root, "cache").apply { mkdirs() }
        private val noBackupDir = File(root, "no-backup").apply { mkdirs() }
        private val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = File(root, "files")
            override fun getCacheDir(): File = File(root, "cache")
            override fun getNoBackupFilesDir(): File = File(root, "no-backup")
            override fun getDatabasePath(name: String): File = File(root, "databases/$name")
        }
        private val store = SettingsStore(InMemoryPreferences(), scope)
        private val catalog = McpToolCatalog(File(filesDir, McpToolCatalog.DIRECTORY))

        init {
            runBlocking { store.awaitLoaded() }
        }

        private fun manager() = BackupManager(context, AppDatabase_Impl(), store, JsonInstant, catalog)

        fun write(relative: String, content: String): File =
            file(relative).apply {
                parentFile.mkdirs()
                writeText(content)
            }

        fun file(relative: String) = File(root, relative)

        suspend fun backup(
            includeDatabase: Boolean,
            includeSettings: Boolean,
            includeFiles: Boolean,
            includeWorkspace: Boolean,
        ): File {
            val archive = File(root, "backup-${System.nanoTime()}.zip")
            manager().createBackup(
                archive = archive,
                includeDatabase = includeDatabase,
                includeSettings = includeSettings,
                includeFiles = includeFiles,
                includeWorkspace = includeWorkspace,
            )
            return archive
        }

        suspend fun stage(
            archive: File,
            includeSettings: Boolean,
            includeFiles: Boolean,
            includeWorkspace: Boolean,
        ) = manager().stageRestore(
            archive = archive,
            includeDatabase = false,
            includeSettings = includeSettings,
            includeFiles = includeFiles,
            includeWorkspace = includeWorkspace,
        )

        fun apply(onSettings: () -> Unit): Boolean = runBlocking {
            PendingRestore(
                root = File(noBackupDir, "backup-restore"),
                databaseFile = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME),
                filesDir = filesDir,
            ).apply { onSettings() }
        }

        override fun close() {
            root.deleteRecursively()
        }
    }

    private class InMemoryPreferences : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(state.value).also { state.value = it }
    }
}
