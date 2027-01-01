package me.rerere.rikkahub.ui.pages.backup.tabs

import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ui.toast.ToastType
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.FileExport
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.data.sync.BackupManager
import me.rerere.rikkahub.data.sync.importer.DeepSeekImportResult
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.backup.BackupVM
import me.rerere.rikkahub.ui.pages.backup.LocalBackupTask
import me.rerere.rikkahub.ui.pages.backup.LocalImportSource
import me.rerere.rikkahub.ui.pages.backup.components.BackupActionIcon
import me.rerere.rikkahub.ui.pages.backup.components.backupContentItem

@Composable
fun ImportExportTab(
    vm: BackupVM,
    onShowRestartDialog: () -> Unit
) {
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val selectedBackupItems by vm.localBackupItems.collectAsStateWithLifecycle()
    val runningTask by vm.localTask.collectAsStateWithLifecycle()
    val isBusy = runningTask != null
    fun isImporting(source: LocalImportSource) = runningTask == LocalBackupTask.Import(source)
    var showImportConfirmDialog by remember { mutableStateOf(false) }
    var deepSeekImportResult by remember { mutableStateOf<DeepSeekImportResult?>(null) }
    // 系统文件选择器返回后才知道要走哪种导入
    var pendingImport by rememberSaveable { mutableStateOf<LocalImportSource?>(null) }

    LaunchedEffect(vm) {
        vm.localTaskOutcomes.collect { outcome ->
            outcome.result
                .onSuccess { deepSeekResult ->
                    when (outcome.kind) {
                        LocalBackupTask.Export -> toaster.show(
                            context.getString(R.string.backup_page_backup_success),
                            type = ToastType.Success
                        )

                        LocalBackupTask.Import(LocalImportSource.DEEPSEEK) -> deepSeekImportResult = deepSeekResult

                        else -> {
                            toaster.show(
                                context.getString(R.string.backup_page_restore_success),
                                type = ToastType.Success
                            )
                            onShowRestartDialog()
                        }
                    }
                }
                .onFailure { error ->
                    Log.e("ImportExportTab", "local backup task ${outcome.kind} failed", error)
                    toaster.show(
                        context.getString(R.string.backup_page_restore_failed, error.message ?: ""),
                        type = ToastType.Error
                    )
                }
        }
    }

    // 创建文件保存的launcher
    val createDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        uri?.let(vm::startLocalExport)
    }

    // 创建文件选择的launcher
    val openDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val source = pendingImport
        pendingImport = null
        if (uri != null && source != null) vm.startLocalImport(source, uri)
    }

    fun pickImportFile(source: LocalImportSource) {
        pendingImport = source
        openDocumentLauncher.launch(arrayOf("application/zip"))
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        CardGroup(
            title = { Text(stringResource(R.string.backup_page_local_backup_export)) },
        ) {
            backupContentItem(
                options = WebDavConfig.BackupItem.entries,
                selected = selectedBackupItems,
                onChange = { vm.updateLocalBackupItems(it) },
            ) { item ->
                when (item) {
                    WebDavConfig.BackupItem.DATABASE -> stringResource(R.string.backup_page_chat_records)
                    WebDavConfig.BackupItem.SETTINGS -> stringResource(R.string.backup_page_settings)
                    WebDavConfig.BackupItem.FILES -> stringResource(R.string.backup_page_files)
                    WebDavConfig.BackupItem.WORKSPACE -> stringResource(R.string.backup_page_workspace)
                }
            }
            item(
                onClick = if (!isBusy) {
                    {
                        createDocumentLauncher.launch(
                            BackupManager.backupFileName(
                                includeDatabase = WebDavConfig.BackupItem.DATABASE in selectedBackupItems,
                                includeSettings = WebDavConfig.BackupItem.SETTINGS in selectedBackupItems,
                                includeFiles = WebDavConfig.BackupItem.FILES in selectedBackupItems,
                                includeWorkspace = WebDavConfig.BackupItem.WORKSPACE in selectedBackupItems,
                            )
                        )
                    }
                } else null,
                headlineContent = { Text(stringResource(R.string.backup_page_local_backup_export)) },
                supportingContent = {
                    Text(
                        if (runningTask == LocalBackupTask.Export) {
                            stringResource(R.string.backup_page_exporting)
                        } else {
                            stringResource(R.string.backup_page_export_desc)
                        }
                    )
                },
                leadingContent = {
                    BackupActionIcon(HugeIcons.FileExport, loading = runningTask == LocalBackupTask.Export)
                },
            )

            item(
                onClick = if (!isBusy) {
                    {
                        showImportConfirmDialog = true
                    }
                } else null,
                headlineContent = { Text(stringResource(R.string.backup_page_local_backup_import)) },
                supportingContent = {
                    Text(
                        if (isImporting(LocalImportSource.BACKUP)) {
                            stringResource(R.string.backup_page_importing)
                        } else {
                            stringResource(R.string.backup_page_import_desc)
                        }
                    )
                },
                leadingContent = {
                    BackupActionIcon(HugeIcons.FileImport, loading = isImporting(LocalImportSource.BACKUP))
                },
            )
        }

        CardGroup(
            title = { Text(stringResource(R.string.backup_page_import_from_other_app)) },
        ) {
            item(
                onClick = if (!isBusy) {
                    { pickImportFile(LocalImportSource.DEEPSEEK) }
                } else null,
                headlineContent = { Text(stringResource(R.string.backup_page_import_from_deepseek)) },
                supportingContent = {
                    Text(stringResource(R.string.backup_page_import_deepseek_desc))
                },
                leadingContent = {
                    BackupActionIcon(HugeIcons.FileImport, loading = isImporting(LocalImportSource.DEEPSEEK))
                },
            )

            item(
                onClick = if (!isBusy) {
                    { pickImportFile(LocalImportSource.CHATBOX) }
                } else null,
                headlineContent = { Text(stringResource(R.string.backup_page_import_from_chatbox)) },
                supportingContent = { Text(stringResource(R.string.backup_page_import_chatbox_desc)) },
                leadingContent = {
                    BackupActionIcon(HugeIcons.FileImport, loading = isImporting(LocalImportSource.CHATBOX))
                },
            )

            item(
                onClick = if (!isBusy) {
                    { pickImportFile(LocalImportSource.CHERRY_STUDIO) }
                } else null,
                headlineContent = { Text(stringResource(R.string.backup_page_import_from_cherry_studio)) },
                supportingContent = { Text(stringResource(R.string.backup_page_import_cherry_studio_desc)) },
                leadingContent = {
                    BackupActionIcon(HugeIcons.FileImport, loading = isImporting(LocalImportSource.CHERRY_STUDIO))
                },
            )
        }
    }

    deepSeekImportResult?.let { result ->
        AlertDialog(
            onDismissRequest = { deepSeekImportResult = null },
            title = { Text(stringResource(R.string.backup_page_import_deepseek_complete)) },
            text = {
                Text(
                    stringResource(
                        R.string.backup_page_import_deepseek_summary,
                        result.importedConversations,
                        result.skippedExistingConversations,
                        result.skippedEmptyConversations,
                        result.missingAttachments,
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = { deepSeekImportResult = null }) {
                    Text(stringResource(R.string.confirm))
                }
            },
        )
    }

    if (showImportConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showImportConfirmDialog = false },
            title = { Text(stringResource(R.string.backup_page_local_backup_import)) },
            text = { Text(stringResource(R.string.backup_page_import_overwrite_confirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showImportConfirmDialog = false
                        pickImportFile(LocalImportSource.BACKUP)
                    }
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showImportConfirmDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}
