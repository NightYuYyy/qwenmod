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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.Share08
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.workspace.WorkspaceFileDelivery
import me.rerere.rikkahub.data.workspace.WorkspaceFileInfo
import me.rerere.rikkahub.data.workspace.WorkspaceFileReference
import me.rerere.rikkahub.data.workspace.WorkspaceFileReferences
import me.rerere.rikkahub.data.workspace.launchWorkspaceDelivery
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.utils.fileSizeToString
import me.rerere.ui.toast.ToastType
import me.rerere.workspace.WorkspaceLayout
import org.koin.compose.koinInject

private const val DEFAULT_VISIBLE_COUNT = 3

@Composable
internal fun EditedFilesList(
    parts: List<UIMessagePart>,
    assistant: Assistant?,
) {
    val workspaceId = assistant?.workspaceId?.toString() ?: return
    key(workspaceId) { WorkspaceFileChips(parts, workspaceId) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorkspaceFileChips(parts: List<UIMessagePart>, workspaceId: String) {
    val repository: WorkspaceRepository = koinInject()
    val delivery = remember(repository) { WorkspaceFileDelivery(repository) }
    val layout by produceState<WorkspaceLayout?>(null, workspaceId) {
        value = try {
            repository.layout(workspaceId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }
    val references by produceState<List<WorkspaceFileReference>>(emptyList(), parts, layout) {
        value = withContext(Dispatchers.Default) { WorkspaceFileReferences.collect(parts, layout) }
    }
    if (references.isEmpty()) return

    val context = LocalContext.current.applicationContext
    val toaster = LocalToaster.current
    val onFailure: (Exception) -> Unit = {
        toaster.show(it.message ?: "Workspace file delivery failed", type = ToastType.Error)
    }
    val appScope: AppScope = koinInject()
    var inspected by remember(references) { mutableStateOf<List<WorkspaceFileInfo>?>(null) }
    LaunchedEffect(references) {
        inspected = coroutineScope {
            references.map { reference ->
                async { delivery.inspect(workspaceId, reference) }
            }.awaitAll().filterNotNull()
        }
    }

    var checking by remember(references) { mutableStateOf<WorkspaceFileReference?>(null) }
    var selected by remember(references) { mutableStateOf<WorkspaceFileInfo?>(null) }
    LaunchedEffect(checking) {
        val reference = checking ?: return@LaunchedEffect
        // An old message can stay visible long after its file has been deleted.
        selected = delivery.inspect(workspaceId, reference)
        if (selected == null) {
            inspected = inspected?.filterNot { it.reference == reference }
            toaster.show(WorkspaceFileDelivery.UNAVAILABLE, type = ToastType.Error)
        }
        checking = null
    }

    var exportPath by rememberSaveable { mutableStateOf<String?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        val path = exportPath.also { exportPath = null } ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        val reference = references.firstOrNull { it.path == path }
        if (reference == null) {
            toaster.show(WorkspaceFileDelivery.UNAVAILABLE, type = ToastType.Error)
            return@rememberLauncherForActivityResult
        }
        appScope.launchWorkspaceDelivery(onFailure) {
            delivery.saveToUri(context, workspaceId, reference, uri, toaster)
        }
    }

    val files = inspected ?: return
    val unavailable = remember(files, references) {
        val available = files.mapTo(mutableSetOf()) { it.reference }
        references.filter { it.source != WorkspaceFileReference.Source.SHELL && it !in available }
    }
    if (unavailable.isNotEmpty()) {
        Text(
            text = "Unavailable or deleted · " + unavailable.joinToString { it.path.substringAfterLast('/') },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (files.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    val visibleFiles = if (expanded) files else files.take(DEFAULT_VISIBLE_COUNT)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        visibleFiles.forEach { info ->
            ChatMessageFileChip(
                text = info.name,
                onClick = { checking = info.reference },
                icon = {
                    Icon(
                        imageVector = HugeIcons.File02,
                        contentDescription = info.mimeType,
                        modifier = Modifier.size(16.dp),
                    )
                },
            )
        }
        if (files.size > DEFAULT_VISIBLE_COUNT && !expanded) {
            ChatMessageFileChip(
                text = "+${files.size - DEFAULT_VISIBLE_COUNT}",
                onClick = { expanded = true },
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            )
        }
    }

    val info = selected ?: return
    ModalBottomSheet(
        onDismissRequest = { selected = null },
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
                text = info.name,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${info.mimeType} · ${info.sizeBytes.fileSizeToString()}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            DeliveryAction(
                icon = HugeIcons.File02,
                label = "Open",
                onClick = {
                    selected = null
                    appScope.launchWorkspaceDelivery(onFailure) {
                        delivery.open(context, workspaceId, info.reference)
                    }
                },
            )
            DeliveryAction(
                icon = HugeIcons.FileImport,
                label = stringResource(R.string.common_export),
                onClick = {
                    selected = null
                    exportPath = info.reference.path
                    exportLauncher.launch(info.name)
                },
            )
            DeliveryAction(
                icon = HugeIcons.Share08,
                label = stringResource(R.string.common_share),
                onClick = {
                    selected = null
                    appScope.launchWorkspaceDelivery(onFailure) {
                        delivery.share(context, workspaceId, info.reference)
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
