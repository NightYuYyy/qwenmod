package me.rerere.rikkahub.data.sync

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.ai.mcp.McpToolCatalog
import me.rerere.rikkahub.data.ai.mcp.McpToolCatalogFile
import me.rerere.rikkahub.data.ai.mcp.resolveRestoredPreferences
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.migration.SettingsJsonMigrator
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.MediaCreationFiles
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Shared archive format and restore lifecycle for local, WebDAV and S3 backups. */
class BackupManager(
    private val context: Context,
    private val database: AppDatabase,
    private val settingsStore: SettingsStore,
    private val json: Json,
    private val mcpToolCatalog: McpToolCatalog,
) {
    private val restoreMutex = Mutex()

    /**
     * MOD: 新建一个空的临时备份包文件，调用方拿到后自己负责删除；保存到本地或上传远端时使用 [backupFileName]。
     * 由调用方先建好再交给 [createBackup]，打包中途取消时调用方手里已经有这个文件，能在 finally 里删掉
     */
    fun newArchiveFile(): File {
        return File.createTempFile("qwen_backup_", ".zip", context.cacheDir)
    }

    /** 把备份写进 [archive]；失败或取消时删掉它，不留半截的包 */
    suspend fun createBackup(
        archive: File,
        includeDatabase: Boolean,
        includeFiles: Boolean,
        includeSettings: Boolean = true,
        includeWorkspace: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        require(includeDatabase || includeSettings || includeFiles || includeWorkspace) {
            "No backup items selected"
        }
        val staging = Files.createTempDirectory(context.cacheDir.toPath(), "backup-").toFile()
        try {
            val settings = settingsStore.awaitLoaded()
            ZipOutputStream(FileOutputStream(archive)).use { zip ->
                if (includeSettings) {
                    zip.putNextEntry(ZipEntry("settings.json"))
                    val settingsJson = json.encodeSettings(settings, settingsStore.launchCountFlow.first())
                    zip.write(settingsJson.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                    // 偏好要在设置之后读：旧配置迁移先写偏好再清掉设置里的旧字段，反过来读可能两边都没有
                    zip.putNextEntry(ZipEntry(MCP_PREFERENCES_ENTRY))
                    zip.write(json.encodeToString(mcpToolCatalog.snapshot()).toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                    addSharedPreferences(zip)
                }
                if (includeDatabase) {
                    val snapshot = File(staging, SQLiteConfiguration.DATABASE_NAME)
                    createDatabaseSnapshot(snapshot)
                    addFile(zip, snapshot, DatabaseBackup.ARCHIVE_DATABASE)
                }
                if (includeFiles) {
                    for (folder in ATTACHMENT_FOLDERS) {
                        val directory = File(context.filesDir, folder)
                        val files = if (folder in NESTED_ATTACHMENT_FOLDERS) {
                            directory.walkTopDown().asSequence()
                        } else {
                            directory.listFiles().orEmpty().asSequence()
                        }
                        for (file in files.filter { it.isFile }) {
                            currentCoroutineContext().ensureActive()
                            // A media result still being downloaded is incomplete and gets renamed when it finishes.
                            if (folder == FileFolders.MEDIA_CREATION &&
                                file.name.endsWith(MediaCreationFiles.PARTIAL_SUFFIX)
                            ) {
                                continue
                            }
                            val relative = file.relativeTo(directory).invariantSeparatorsPath
                            PendingRestore.resolveInside(directory, relative)
                            addFile(zip, file, "$folder/$relative")
                        }
                    }
                    addNutritionLedger(zip)
                }
                if (includeWorkspace) {
                    addWorkspaceFiles(zip)
                }
            }
        } catch (e: Throwable) {
            archive.delete()
            throw e
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun addSharedPreferences(zip: ZipOutputStream) {
        val directory = sharedPrefsDir()
        for (name in SharedPreferencesBackup.NAMES) {
            val file = File(directory, "$name.xml")
            // 先 flush 再看文件是否存在：刚 apply() 还没落盘的 SharedPreferences 也要纳入备份
            flushSharedPreferences(name)
            if (file.isFile) {
                addFile(zip, file, "${SharedPreferencesBackup.ENTRY_PREFIX}$name.xml")
            }
        }
    }

    private fun flushSharedPreferences(name: String) {
        val liveDirectory = runCatching {
            File(context.applicationInfo.dataDir, SharedPreferencesBackup.DIRECTORY).canonicalFile
        }.getOrNull() ?: return
        if (liveDirectory != sharedPrefsDir().canonicalFile) return
        runCatching {
            val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            // 只有文件且没有内存数据时不要 commit，避免凭空创建空的偏好文件
            if (prefs.all.isNotEmpty()) prefs.edit().commit()
        }.onFailure { Log.w(TAG, "Failed to flush shared preferences: $name", it) }
    }

    private fun addNutritionLedger(zip: ZipOutputStream) {
        val ledger = File(context.filesDir, NUTRITION_LEDGER_ENTRY)
        if (ledger.isFile) addFile(zip, ledger, NUTRITION_LEDGER_ENTRY)
    }

    private suspend fun addWorkspaceFiles(zip: ZipOutputStream) {
        val workspacesRoot = File(context.filesDir, WORKSPACES_FOLDER)
        val workspaceDirs = workspacesRoot.listFiles()
            ?.filter { it.isDirectory && !Files.isSymbolicLink(it.toPath()) }
            ?.sortedBy { it.name }
            .orEmpty()
        for (workspaceDir in workspaceDirs) {
            currentCoroutineContext().ensureActive()
            val filesDir = File(workspaceDir, WORKSPACE_FILES_FOLDER)
            if (!filesDir.isDirectory || Files.isSymbolicLink(filesDir.toPath())) continue
            val id = workspaceDir.name
            if (!isValidWorkspaceSegment(id)) continue
            addWorkspaceDirectory(
                zip = zip,
                directory = filesDir,
                workspaceRoot = workspacesRoot,
                archiveDirectory = "$WORKSPACES_FOLDER/$id/$WORKSPACE_FILES_FOLDER",
            )
        }
    }

    private suspend fun addWorkspaceDirectory(
        zip: ZipOutputStream,
        directory: File,
        workspaceRoot: File,
        archiveDirectory: String,
    ) {
        zip.putNextEntry(ZipEntry("$archiveDirectory/"))
        zip.closeEntry()
        val children = directory.listFiles()?.sortedBy { it.name } ?: return
        for (child in children) {
            currentCoroutineContext().ensureActive()
            if (Files.isSymbolicLink(child.toPath())) continue
            val relative = child.relativeTo(workspaceRoot).invariantSeparatorsPath
            PendingRestore.resolveInside(workspaceRoot, relative)
            val archivePath = "$archiveDirectory/${child.name}"
            when {
                child.isDirectory -> addWorkspaceDirectory(zip, child, workspaceRoot, archivePath)
                child.isFile -> addFile(zip, child, archivePath)
            }
        }
    }

    suspend fun stageRestore(
        archive: File,
        includeDatabase: Boolean,
        includeFiles: Boolean,
        includeSettings: Boolean = true,
        includeWorkspace: Boolean = false,
    ) =
        withContext(Dispatchers.IO) {
            restoreMutex.withLock {
                val restore = pendingRestore(context)
                val staging = restore.createStagingDirectory()
                try {
                    val payload = File(staging, "payload")
                    val stagedDatabase = File(payload, "database/${SQLiteConfiguration.DATABASE_NAME}")
                    val stagedWal = File(stagedDatabase.path + "-wal")
                    val archivedPreferences = File(staging, "mcp-preferences.json")
                    val seen = mutableSetOf<String>()
                    var restoredEntries = 0
                    ZipFile(archive).use { zip ->
                        for (entry in zip.entries()) {
                            currentCoroutineContext().ensureActive()
                            if (entry.isDirectory) {
                                if (includeWorkspace && isWorkspaceDirectoryEntry(entry.name)) {
                                    val directory = PendingRestore.resolveInside(
                                        File(payload, "files"),
                                        entry.name.trimEnd('/')
                                    )
                                    check(directory.isDirectory || directory.mkdirs()) {
                                        "Cannot create backup staging directory"
                                    }
                                    restoredEntries++
                                }
                                continue
                            }
                            val target = when (entry.name) {
                                "settings.json" -> if (includeSettings) File(staging, "settings.json") else null
                                MCP_PREFERENCES_ENTRY -> if (includeSettings) archivedPreferences else null
                                DatabaseBackup.ARCHIVE_DATABASE -> if (includeDatabase) stagedDatabase else null
                                DatabaseBackup.WAL -> if (includeDatabase) stagedWal else null
                                DatabaseBackup.SHM -> null // Rebuilt by SQLite; never restore shared-memory state.
                                else -> when {
                                    entry.name.startsWith(SharedPreferencesBackup.ENTRY_PREFIX) ->
                                        if (includeSettings && isSharedPreferenceEntry(entry.name)) {
                                            File(payload, entry.name)
                                        } else {
                                            null
                                        }
                                    includeWorkspace && isWorkspaceFileEntry(entry.name) ->
                                        PendingRestore.resolveInside(File(payload, "files"), entry.name)
                                    includeFiles && isAttachment(entry.name) ->
                                        PendingRestore.resolveInside(File(payload, "files"), entry.name)
                                    else -> null
                                }
                            } ?: continue
                            require(seen.add(entry.name)) { "Duplicate backup entry: ${entry.name}" }
                            check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs()) {
                                "Cannot create backup staging directory"
                            }
                            zip.getInputStream(entry).use { input ->
                                FileOutputStream(target).use { output ->
                                    input.copyTo(output)
                                    output.fd.sync()
                                }
                            }
                            restoredEntries++
                        }
                    }
                    require(restoredEntries > 0) { "No selected data found in the backup" }
                    require(!stagedWal.exists() || stagedDatabase.exists()) { "Backup WAL has no matching database" }
                    if (stagedDatabase.exists()) {
                        DatabaseBackup.normalize(context, stagedDatabase)
                        // Reject unsupported schemas before publishing; run supported old migrations on the copy.
                        val room = AppDatabaseFactory.create(context, stagedDatabase.absolutePath)
                        try {
                            DatabaseBackup.checkpoint(room.openHelper.writableDatabase)
                        } finally {
                            room.close()
                        }
                        DatabaseBackup.removeSidecars(stagedDatabase)
                    }

                    val settingsFile = File(staging, "settings.json")
                    if (settingsFile.exists()) {
                        val migrated = SettingsJsonMigrator.migrate(settingsFile.readText())
                        val settings = json.decodeFromString<Settings>(migrated)
                        require(!settings.init) { "Backup contains uninitialized settings" }
                        // Persist the migrated value once, including generated IDs, for restart/retry consistency.
                        PendingRestore.writeDurably(
                            settingsFile,
                            json.encodeSettings(settings, json.launchCountOf(migrated))
                        )
                        stageMcpPreferences(archivedPreferences, settings, payload)
                    }
                    currentCoroutineContext().ensureActive()
                    restore.publish(staging)
                } finally {
                    staging.deleteRecursively()
                }
            }
        }

    // 作为普通文件放进 payload，和数据库、附件一起安装，设置写入失败时一起回滚
    private fun stageMcpPreferences(archived: File, settings: Settings, payload: File) {
        val preferences = resolveRestoredPreferences(
            archived = if (archived.exists()) decodeMcpPreferences(archived) else null,
            local = mcpToolCatalog.snapshot(),
            servers = settings.mcpServers,
        ) ?: return
        val target = File(payload, "files/${McpToolCatalog.DIRECTORY}/${McpToolCatalog.FILE_NAME}")
        check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs()) {
            "Cannot create backup staging directory"
        }
        PendingRestore.writeDurably(target, json.encodeToString(preferences))
    }

    // 读不出来就拒绝整次恢复：按默认值继续会让需要审批的工具变成直接执行
    private fun decodeMcpPreferences(file: File): McpToolCatalogFile = try {
        json.decodeFromString<McpToolCatalogFile>(file.readText())
    } catch (e: SerializationException) {
        throw IllegalArgumentException("Backup contains invalid MCP tool preferences", e)
    }

    private fun createDatabaseSnapshot(destination: File) {
        try {
            DatabaseBackup.createSnapshot(database.openHelper.writableDatabase, destination)
        } catch (e: Exception) {
            // 迁移失败、降级安装时 Room 打不开库，应用一碰数据库就崩，只能进安全模式导出。
            // 迁移在事务里，失败会回滚，盘上还是迁移前的完整数据，直接从文件拍快照
            Log.w(TAG, "Room snapshot failed, falling back to the database file", e)
            check(!destination.exists() || destination.delete()) { "Cannot remove partial snapshot" }
            try {
                DatabaseBackup.createFileSnapshot(
                    context,
                    context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME),
                    destination
                )
            } catch (fallback: Exception) {
                e.addSuppressed(fallback)
                throw e
            }
        }
    }

    private fun isAttachment(name: String): Boolean {
        if (name == NUTRITION_LEDGER_ENTRY) return true
        val folder = name.substringBefore('/')
        if (folder !in ATTACHMENT_FOLDERS || '/' !in name) return false
        val relative = name.substringAfter('/')
        require(relative.isNotBlank()) { "Invalid backup attachment: $name" }
        require(folder in NESTED_ATTACHMENT_FOLDERS || '/' !in relative) { "Invalid backup attachment: $name" }
        return true
    }

    private fun isSharedPreferenceEntry(name: String): Boolean =
        SharedPreferencesBackup.ENTRIES.any { name == "${SharedPreferencesBackup.ENTRY_PREFIX}$it" }

    private fun isWorkspaceFileEntry(name: String): Boolean {
        val parts = name.split('/')
        return parts.size >= 4 &&
            parts[0] == WORKSPACES_FOLDER &&
            isValidWorkspaceSegment(parts[1]) &&
            parts[2] == WORKSPACE_FILES_FOLDER &&
            parts.drop(3).all(::isValidWorkspaceSegment)
    }

    private fun isWorkspaceDirectoryEntry(name: String): Boolean {
        if (!name.endsWith("/")) return false
        val parts = name.trimEnd('/').split('/')
        return parts.size >= 3 &&
            parts[0] == WORKSPACES_FOLDER &&
            isValidWorkspaceSegment(parts[1]) &&
            parts[2] == WORKSPACE_FILES_FOLDER &&
            parts.drop(3).all(::isValidWorkspaceSegment)
    }

    private fun isValidWorkspaceSegment(segment: String): Boolean =
        segment.isNotBlank() && segment != "." && segment != ".."

    private fun sharedPrefsDir() = File(
        requireNotNull(context.filesDir.parentFile) { "Files directory has no parent" },
        SharedPreferencesBackup.DIRECTORY,
    )

    private fun addFile(zip: ZipOutputStream, file: File, name: String) {
        zip.putNextEntry(ZipEntry(name))
        file.inputStream().use { it.copyTo(zip) }
        zip.closeEntry()
    }

    companion object {
        private const val TAG = "BackupManager"

        private val BACKUP_DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd")
        private val BACKUP_FILE_NAME_REGEX = Regex("""^(?:backup_.*|qwen\d{8}[a-d]{0,4})\.zip$""")

        /**
         * MOD: 备份文件名格式：qwen + 日期（yyyyMMdd）+ 内容标记 a/b/c/d。
         * 聊天记录=a，软件设置=b，文件=c，工作区=d，例如 qwen20270101abcd.zip。
         */
        fun backupFileName(
            includeDatabase: Boolean,
            includeSettings: Boolean,
            includeFiles: Boolean,
            includeWorkspace: Boolean,
            date: LocalDate = LocalDate.now(),
        ): String {
            val flags = buildString {
                if (includeDatabase) append('a')
                if (includeSettings) append('b')
                if (includeFiles) append('c')
                if (includeWorkspace) append('d')
            }
            require(flags.isNotEmpty()) { "No backup items selected" }
            return "qwen${date.format(BACKUP_DATE_FORMATTER)}$flags.zip"
        }

        /** 远端备份列表识别新旧两种命名：新格式 qwen日期+abcd，旧备份 backup_* 继续显示。 */
        fun isBackupFileName(name: String): Boolean = BACKUP_FILE_NAME_REGEX.matches(name)

        private const val MCP_PREFERENCES_ENTRY = "${McpToolCatalog.DIRECTORY}/${McpToolCatalog.FILE_NAME}"
        private const val NUTRITION_LEDGER_ENTRY = "nutrition_health/ledger.json"
        private const val WORKSPACES_FOLDER = "workspaces"
        private const val WORKSPACE_FILES_FOLDER = "files"

        private val ATTACHMENT_FOLDERS =
            listOf(FileFolders.UPLOAD, FileFolders.SKILLS, FileFolders.FONTS, FileFolders.MEDIA_CREATION)

        /** Backed up with their subdirectories; the other folders only contain top-level files. */
        private val NESTED_ATTACHMENT_FOLDERS = setOf(FileFolders.SKILLS, FileFolders.MEDIA_CREATION)

        // 启动次数不在 Settings 里，备份文件里仍放在 settings.json 的这个字段，和旧备份保持一致
        private const val LAUNCH_COUNT_KEY = "launchCount"

        private fun Json.encodeSettings(settings: Settings, launchCount: Int): String {
            val fields = encodeToJsonElement(settings).jsonObject + (LAUNCH_COUNT_KEY to JsonPrimitive(launchCount))
            return encodeToString(JsonObject(fields))
        }

        // 更早的备份没有这个字段，按 0 恢复，和它还在 Settings 里时的默认值一致
        private fun Json.launchCountOf(settingsJson: String): Int =
            parseToJsonElement(settingsJson).jsonObject[LAUNCH_COUNT_KEY]?.jsonPrimitive?.intOrNull ?: 0

        private fun pendingRestore(context: Context) = PendingRestore(
            root = File(context.noBackupFilesDir, "backup-restore"),
            databaseFile = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME),
            filesDir = context.filesDir,
            sharedPrefsDir = File(
                requireNotNull(context.filesDir.parentFile) { "Files directory has no parent" },
                SharedPreferencesBackup.DIRECTORY,
            ),
        )

        /** Must finish before Koin, Room, SettingsStore or any background consumers are initialized. */
        suspend fun applyPendingRestore(context: Context, json: Json): Boolean = withContext(Dispatchers.IO) {
            pendingRestore(context).apply { settingsJson ->
                SettingsStore.restoreBeforeInitialization(
                    context = context,
                    settings = json.decodeFromString<Settings>(settingsJson),
                    launchCount = json.launchCountOf(settingsJson),
                )
            }
        }
    }
}
