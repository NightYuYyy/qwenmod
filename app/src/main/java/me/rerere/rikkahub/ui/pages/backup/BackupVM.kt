package me.rerere.rikkahub.ui.pages.backup

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.sync.BackupManager
import me.rerere.rikkahub.data.sync.S3BackupItem
import me.rerere.rikkahub.data.sync.S3Sync
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.data.sync.importer.ChatboxImporter
import me.rerere.rikkahub.data.sync.importer.CherryStudioProviderImporter
import me.rerere.rikkahub.data.sync.importer.DeepSeekImportResult
import me.rerere.rikkahub.data.sync.importer.DeepSeekMigrator
import me.rerere.rikkahub.data.sync.importer.withImportedAttachments
import me.rerere.rikkahub.data.sync.webdav.WebDavBackupItem
import me.rerere.rikkahub.data.sync.webdav.WebDavSync
import me.rerere.rikkahub.utils.UiState
import me.rerere.rikkahub.utils.deleteExportTarget
import me.rerere.rikkahub.utils.exportViaTempFile
import me.rerere.rikkahub.utils.openOutputStreamForOverwrite
import java.io.File
import kotlin.uuid.Uuid

private const val TAG = "BackupVM"
private const val WEBDAV_CONFIG_RELOAD_DEBOUNCE_MS = 700L
private const val S3_CONFIG_RELOAD_DEBOUNCE_MS = 700L
private val DEFAULT_BACKUP_ITEMS = listOf(
    WebDavConfig.BackupItem.DATABASE,
    WebDavConfig.BackupItem.SETTINGS,
)

enum class LocalImportSource { BACKUP, CHATBOX, CHERRY_STUDIO, DEEPSEEK }

/** 备份页的本地导出/导入操作，同一时间只允许一个 */
sealed interface LocalBackupTask {
    data object Export : LocalBackupTask
    data class Import(val source: LocalImportSource) : LocalBackupTask
}

class BackupVM(
    private val context: Context,
    private val settingsStore: SettingsStore,
    private val webDavSync: WebDavSync,
    private val s3Sync: S3Sync,
    private val conversationRepository: ConversationRepository,
    private val filesManager: FilesManager,
    private val deepSeekMigrator: DeepSeekMigrator,
    private val backupManager: BackupManager,
) : ViewModel() {
    val settings = settingsStore.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = Settings.dummy()
    )

    val webDavBackupItems = MutableStateFlow<UiState<List<WebDavBackupItem>>>(UiState.Idle)
    val s3BackupItems = MutableStateFlow<UiState<List<S3BackupItem>>>(UiState.Idle)
    val localBackupItems = MutableStateFlow(DEFAULT_BACKUP_ITEMS)
    private var webDavReloadJob: Job? = null
    private var s3ReloadJob: Job? = null
    private var webDavLoadJob: Job? = null
    private var s3LoadJob: Job? = null

    // MOD: 本地导出/导入放在 VM 作用域里跑，切换标签页不会中断，复制和解析都在 IO 线程
    private val localTaskRunner = SingleTaskRunner<LocalBackupTask, DeepSeekImportResult?>(viewModelScope)
    val localTask = localTaskRunner.running
    val localTaskOutcomes = localTaskRunner.outcomes

    init {
        viewModelScope.launch {
            val loaded = settingsStore.awaitLoaded()
            localBackupItems.value = loaded.localBackupItems.ifEmpty { DEFAULT_BACKUP_ITEMS }
        }
    }

    private fun Settings.selectedWebDavConfig(): WebDavConfig =
        webDavConfigs.firstOrNull { it.id == selectedWebDavConfigId }
            ?: webDavConfigs.firstOrNull()
            ?: webDavConfig

    private fun Settings.selectedS3Config(): S3Config =
        s3Configs.firstOrNull { it.id == selectedS3ConfigId }
            ?: s3Configs.firstOrNull()
            ?: s3Config

    private fun nextProfileName(prefix: String, existingNames: List<String>): String {
        var index = existingNames.size + 1
        while ("$prefix $index" in existingNames) index++
        return "$prefix $index"
    }

    fun updateSettings(fn: (Settings) -> Settings) {
        viewModelScope.launch {
            settingsStore.update(fn)
        }
    }

    fun updateLocalBackupItems(items: List<WebDavConfig.BackupItem>) {
        val selected = items.ifEmpty { DEFAULT_BACKUP_ITEMS }
        localBackupItems.value = selected
        viewModelScope.launch {
            settingsStore.update { it.copy(localBackupItems = selected) }
        }
    }

    fun addWebDavConfig(): String {
        val id = Uuid.random().toString()
        viewModelScope.launch {
            settingsStore.update { settings ->
                val profiles = settings.webDavConfigs.ifEmpty { listOf(settings.webDavConfig) }
                val config = WebDavConfig(
                    id = id,
                    name = nextProfileName("WebDAV", profiles.map { it.name }),
                )
                settings.copy(
                    webDavConfigs = profiles + config,
                    selectedWebDavConfigId = id,
                )
            }
        }
        return id
    }

    fun selectWebDavConfig(id: String) {
        webDavReloadJob?.cancel()
        viewModelScope.launch {
            settingsStore.update { it.copy(selectedWebDavConfigId = id) }
        }
    }

    fun deleteWebDavConfig(id: String) {
        if (settings.value.selectedWebDavConfigId == id) {
            webDavReloadJob?.cancel()
        }
        viewModelScope.launch {
            settingsStore.update { settings ->
                val profiles = settings.webDavConfigs
                if (profiles.size <= 1) return@update settings
                val remaining = profiles.filterNot { it.id == id }
                settings.copy(
                    webDavConfigs = remaining,
                    selectedWebDavConfigId = settings.selectedWebDavConfigId
                        .takeIf { selected -> remaining.any { it.id == selected } }
                        ?: remaining.firstOrNull()?.id.orEmpty(),
                )
            }
        }
    }

    fun updateWebDavConfig(newConfig: WebDavConfig) {
        viewModelScope.launch {
            settingsStore.update { settings ->
                val profiles = settings.webDavConfigs
                val updated = if (profiles.any { it.id == newConfig.id }) {
                    profiles.map { if (it.id == newConfig.id) newConfig else it }
                } else {
                    profiles + newConfig
                }
                settings.copy(webDavConfigs = updated)
            }
        }
        // 配置每次键盘输入都会变，防抖后再去远端列目录，避免边打字边请求
        webDavReloadJob?.cancel()
        webDavReloadJob = viewModelScope.launch {
            delay(WEBDAV_CONFIG_RELOAD_DEBOUNCE_MS)
            loadBackupFileItems(newConfig)
        }
    }

    fun loadBackupFileItems(config: WebDavConfig = settings.value.selectedWebDavConfig()) {
        webDavLoadJob?.cancel()
        webDavLoadJob = viewModelScope.launch {
            try {
                webDavBackupItems.emit(UiState.Loading)
                webDavBackupItems.emit(
                    value = UiState.Success(
                        data = webDavSync.listBackupFiles(
                            config = config
                        ).sortedByDescending { it.lastModified }
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                webDavBackupItems.emit(UiState.Error(e))
            }
        }
    }

    suspend fun testWebDav(config: WebDavConfig) {
        webDavSync.testConnection(config)
    }

    suspend fun backupWebDav(config: WebDavConfig) {
        webDavSync.backup(config)
        recordBackupTime()
    }

    suspend fun restoreWebDav(config: WebDavConfig, item: WebDavBackupItem) {
        webDavSync.restore(config = config, item = item)
    }

    suspend fun deleteWebDavBackupFile(config: WebDavConfig, item: WebDavBackupItem) {
        webDavSync.deleteBackupFile(config, item)
    }

    /** 导出备份到用户选的位置；已有本地备份任务在进行时忽略（界面此时已禁用入口） */
    fun startLocalExport(target: Uri) {
        localTaskRunner.start(LocalBackupTask.Export) {
            exportBackupTo(target)
            null
        }
    }

    /** 从用户选的文件导入；DeepSeek 导入成功时结果里带统计，其余为 null */
    fun startLocalImport(source: LocalImportSource, uri: Uri) {
        localTaskRunner.start(LocalBackupTask.Import(source)) {
            when (source) {
                LocalImportSource.DEEPSEEK -> restoreFromDeepSeek(uri)
                LocalImportSource.BACKUP -> {
                    withTempCopy(uri, "temp_restore_") { restoreFromLocalFile(it) }
                    null
                }
                LocalImportSource.CHATBOX -> {
                    withTempCopy(uri, "temp_chatbox_") { restoreFromChatBox(it) }
                    null
                }
                LocalImportSource.CHERRY_STUDIO -> {
                    withTempCopy(uri, "temp_cherry_") { restoreFromCherryStudio(it) }
                    null
                }
            }
        }
    }

    private suspend fun exportBackupTo(target: Uri) {
        val items = localBackupItems.value
        exportViaTempFile(
            newTempFile = backupManager::newArchiveFile,
            fillTempFile = { archive ->
                backupManager.createBackup(
                    archive = archive,
                    includeDatabase = WebDavConfig.BackupItem.DATABASE in items,
                    includeSettings = WebDavConfig.BackupItem.SETTINGS in items,
                    includeFiles = WebDavConfig.BackupItem.FILES in items,
                    includeWorkspace = WebDavConfig.BackupItem.WORKSPACE in items,
                )
            },
            openTarget = { context.contentResolver.openOutputStreamForOverwrite(target) },
            deleteTarget = { context.contentResolver.deleteExportTarget(target) },
        )
        recordBackupTime()
    }

    private suspend fun <T> withTempCopy(source: Uri, prefix: String, block: suspend (File) -> T): T = withTempCopy(
        cacheDir = context.cacheDir,
        prefix = prefix,
        openSource = { context.contentResolver.openInputStream(source) },
        ioDispatcher = Dispatchers.IO,
        block = block,
    )

    private suspend fun restoreFromLocalFile(file: File) {
        webDavSync.restoreFromLocalFile(
            file,
            WebDavConfig(items = localBackupItems.value),
        )
    }

    private suspend fun restoreFromChatBox(file: File): ChatboxRestoreResult = withContext(Dispatchers.IO) {
        val currentSettings = settings.value
        var importedConversations = 0
        var skippedExistingConversations = 0
        val result = withImportedAttachments(
            deleteFiles = { urls -> filesManager.deleteChatFiles(urls.map { it.toUri() }) },
        ) { attachments ->
            ChatboxImporter.importStreaming(
                file = file,
                assistantId = currentSettings.assistantId,
                providers = currentSettings.providers,
                shouldImportConversation = { conversationId ->
                    val exists = conversationRepository.existsConversationById(conversationId)
                    if (exists) skippedExistingConversations++
                    !exists
                },
                saveImage = { resource ->
                    val entity = filesManager.saveUploadFromBytes(
                        bytes = resource.bytes,
                        displayName = resource.fileName,
                        mimeType = resource.mimeType,
                    )
                    attachments.saved(filesManager.getFile(entity).toUri().toString())
                },
                onConversation = { conversation ->
                    conversationRepository.insertConversation(conversation)
                    attachments.committed(conversation)
                    importedConversations++
                }
            )
        }

        val targetAssistantId = currentSettings.assistantId
        settingsStore.update { latestSettings ->
            latestSettings.copy(
                providers = result.providers + latestSettings.providers.filterNot { existing ->
                    result.providers.any { imported -> imported.id == existing.id }
                },
                assistants = latestSettings.assistants.map { assistant ->
                    if (result.hasConversationSystemPrompt && assistant.id == targetAssistantId) {
                        assistant.copy(allowConversationSystemPrompt = true)
                    } else {
                        assistant
                    }
                }
            )
        }

        Log.i(
            TAG,
            "restoreFromChatBox: import ${result.providers.size} providers, " +
                "$importedConversations conversations, skip $skippedExistingConversations existing, " +
                "import ${result.importedImageParts} images, drop ${result.skippedImageParts} images, " +
                "skip ${result.skippedForkMessages} fork messages and ${result.skippedSessions} sessions"
        )
        ChatboxRestoreResult(
            importedProviders = result.providers.size,
            importedConversations = importedConversations,
            skippedExistingConversations = skippedExistingConversations,
            importedImageParts = result.importedImageParts,
            skippedImageParts = result.skippedImageParts,
            skippedEmptyMessages = result.skippedEmptyMessages,
            skippedForkMessages = result.skippedForkMessages,
            skippedSessions = result.skippedSessions,
        )
    }

    private suspend fun restoreFromDeepSeek(uri: Uri): DeepSeekImportResult = deepSeekMigrator.import(uri)

    private suspend fun restoreFromCherryStudio(file: File) {
        val importProviders = withContext(Dispatchers.IO) { CherryStudioProviderImporter.importProviders(file) }

        if (importProviders.isEmpty()) {
            throw IllegalArgumentException("No importable providers found in Cherry Studio backup")
        }

        // MOD: ProviderSetting 的 toString 带 apiKey，只记数量
        Log.i(TAG, "restoreFromCherryStudio: import ${importProviders.size} providers")

        settingsStore.update {
            it.copy(
                providers = importProviders + it.providers,
            )
        }
    }

    // S3 Backup methods
    fun addS3Config(): String {
        val id = Uuid.random().toString()
        viewModelScope.launch {
            settingsStore.update { settings ->
                val profiles = settings.s3Configs.ifEmpty { listOf(settings.s3Config) }
                val config = S3Config(
                    id = id,
                    name = nextProfileName("S3", profiles.map { it.name }),
                )
                settings.copy(
                    s3Configs = profiles + config,
                    selectedS3ConfigId = id,
                )
            }
        }
        return id
    }

    fun selectS3Config(id: String) {
        s3ReloadJob?.cancel()
        viewModelScope.launch {
            settingsStore.update { it.copy(selectedS3ConfigId = id) }
        }
    }

    fun deleteS3Config(id: String) {
        if (settings.value.selectedS3ConfigId == id) {
            s3ReloadJob?.cancel()
        }
        viewModelScope.launch {
            settingsStore.update { settings ->
                val profiles = settings.s3Configs
                if (profiles.size <= 1) return@update settings
                val remaining = profiles.filterNot { it.id == id }
                settings.copy(
                    s3Configs = remaining,
                    selectedS3ConfigId = settings.selectedS3ConfigId
                        .takeIf { selected -> remaining.any { it.id == selected } }
                        ?: remaining.firstOrNull()?.id.orEmpty(),
                )
            }
        }
    }

    fun updateS3Config(newConfig: S3Config) {
        viewModelScope.launch {
            settingsStore.update { settings ->
                val profiles = settings.s3Configs
                val updated = if (profiles.any { it.id == newConfig.id }) {
                    profiles.map { if (it.id == newConfig.id) newConfig else it }
                } else {
                    profiles + newConfig
                }
                settings.copy(s3Configs = updated)
            }
        }
        // 与 WebDAV 一致：配置每次键盘输入都会变，防抖后重新列目录，避免边打字边请求
        s3ReloadJob?.cancel()
        s3ReloadJob = viewModelScope.launch {
            delay(S3_CONFIG_RELOAD_DEBOUNCE_MS)
            loadS3BackupFileItems(newConfig)
        }
    }

    fun loadS3BackupFileItems(config: S3Config = settings.value.selectedS3Config()) {
        s3LoadJob?.cancel()
        s3LoadJob = viewModelScope.launch {
            try {
                s3BackupItems.emit(UiState.Loading)
                s3BackupItems.emit(
                    value = UiState.Success(
                        data = s3Sync.listBackupFiles(config = config)
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                s3BackupItems.emit(UiState.Error(e))
            }
        }
    }

    suspend fun testS3(config: S3Config) {
        s3Sync.testS3(config)
    }

    suspend fun backupToS3(config: S3Config) {
        s3Sync.backupToS3(config)
        recordBackupTime()
    }

    suspend fun restoreFromS3(config: S3Config, item: S3BackupItem) {
        s3Sync.restoreFromS3(config = config, item = item)
    }

    suspend fun deleteS3BackupFile(config: S3Config, item: S3BackupItem) {
        s3Sync.deleteS3BackupFile(config, item)
    }

    private suspend fun recordBackupTime() {
        settingsStore.update { settings ->
            settings.copy(
                backupReminderConfig = settings.backupReminderConfig.copy(
                    lastBackupTime = System.currentTimeMillis()
                )
            )
        }
    }
}

data class ChatboxRestoreResult(
    val importedProviders: Int,
    val importedConversations: Int,
    val skippedExistingConversations: Int,
    val importedImageParts: Int,
    val skippedImageParts: Int,
    val skippedEmptyMessages: Int,
    val skippedForkMessages: Int,
    val skippedSessions: Int,
)
