package me.rerere.rikkahub.ui.components.message

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.Share08
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.workspace.WorkspaceFileDelivery
import me.rerere.rikkahub.data.workspace.WorkspaceFileInfo
import me.rerere.rikkahub.data.workspace.WorkspaceFileReferences
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.utils.fileSizeToString
import me.rerere.ui.toast.ToastType
import org.koin.compose.koinInject

private const val DEFAULT_VISIBLE_COUNT = 3

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EditedFilesList(
    parts: List<UIMessagePart>,
    assistant: Assistant?,
) {
    val workspaceId = assistant?.workspaceId?.toString() ?: return
    val repository: WorkspaceRepository = koinInject()
    val delivery = remember(repository) { WorkspaceFileDelivery(repository) }
    val layout by produceState<me.rerere.workspace.WorkspaceLayout?>(null, workspaceId) {
        value = try {
            repository.layout(workspaceId)
        } catch (_: Exception) {
            null
        }
    }
    val files = remember(parts, layout) {
        WorkspaceFileReferences.collect(parts, layout)
    }
    if (files.isEmpty()) return

    val infos by produceState<Map<String, WorkspaceFileInfo?>>(emptyMap(), workspaceId, files) {
        value = coroutineScope {
            files.map { reference ->
                async {
                    reference.path to try {
                        delivery.inspect(workspaceId, reference.path)
                    } catch (_: Exception) {
                        null
                    }
                }
            }.awaitAll().toMap()
        }
    }
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    var selectedPath by remember { mutableStateOf<String?>(null) }
    var expanded by remember { mutableStateOf(false) }
    val visibleFiles = if (expanded) files else files.take(DEFAULT_VISIBLE_COUNT)
    val hasMore = files.size > DEFAULT_VISIBLE_COUNT

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        val path = selectedPath.also { selectedPath = null } ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                delivery.saveToUri(context, workspaceId, path, uri, toaster)
            } catch (error: Exception) {
                toaster.show(error.message ?: "Unable to save workspace file", type = ToastType.Error)
            }
        }
    }

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        visibleFiles.forEach { reference ->
            val info = infos[reference.path]
            val fileName = info?.name ?: reference.path.substringAfterLast('/').ifBlank { reference.path }
            ChatMessageFileChip(
                text = fileName,
                onClick = { selectedPath = reference.path },
                icon = {
                    Icon(
                        imageVector = HugeIcons.File02,
                        contentDescription = info?.mimeType,
                        modifier = Modifier.size(16.dp),
                    )
                },
            )
        }
        if (hasMore && !expanded) {
            ChatMessageFileChip(
                text = "+${files.size - DEFAULT_VISIBLE_COUNT}",
                onClick = { expanded = true },
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            )
        }
    }

    val path = selectedPath ?: return
    val info = infos[path]
    val fileName = info?.name ?: path.substringAfterLast('/').ifBlank { path }
    ModalBottomSheet(
        onDismissRequest = { selectedPath = null },
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = fileName,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = when {
                    info == null -> "File information unavailable"
                    info.sizeBytes == null -> info.mimeType
                    else -> "${info.mimeType} · ${info.sizeBytes.fileSizeToString()}"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            DeliveryAction(
                icon = HugeIcons.File02,
                label = "Open",
                onClick = {
                    selectedPath = null
                    scope.launch {
                        try {
                            delivery.open(context, workspaceId, path)
                        } catch (error: Exception) {
                            toaster.show(error.message ?: "Unable to open workspace file", type = ToastType.Error)
                        }
                    }
                },
            )
            DeliveryAction(
                icon = HugeIcons.FileImport,
                label = stringResource(R.string.common_export),
                onClick = { exportLauncher.launch(fileName) },
            )
            DeliveryAction(
                icon = HugeIcons.Share08,
                label = stringResource(R.string.common_share),
                onClick = {
                    selectedPath = null
                    scope.launch {
                        try {
                            delivery.share(context, workspaceId, path)
                        } catch (error: Exception) {
                            toaster.show(error.message ?: "Unable to share workspace file", type = ToastType.Error)
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun DeliveryAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Card(onClick = onClick, shape = MaterialTheme.shapes.medium) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.padding(16.dp).fillMaxWidth(),
        ) {
            Icon(imageVector = icon, contentDescription = null, modifier = Modifier.padding(4.dp))
            Text(text = label, style = MaterialTheme.typography.titleMedium)
        }
    }
}
