package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.map
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.widget.MAX_WIDGET_DOCUMENT_LENGTH
import me.rerere.rikkahub.widget.McpWidgetBindingManager
import me.rerere.rikkahub.widget.McpWidgetStore
import me.rerere.rikkahub.widget.PinResult
import me.rerere.rikkahub.widget.WidgetReview
import me.rerere.rikkahub.widget.generateWidgetConfig
import me.rerere.rikkahub.widget.reviewWidget
import org.koin.compose.koinInject

private const val MANUAL_PLACEMENT =
    "Long press your home screen, open Widgets and add this app’s MCP widget. Tap it, then choose its number below."

@Composable
fun McpWidgetPage() {
    val settingsStore = koinInject<SettingsStore>()
    val mcp = koinInject<McpManager>()
    val store = koinInject<McpWidgetStore>()
    val manager = koinInject<McpWidgetBindingManager>()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val active by mcp.activeTools.collectAsStateWithLifecycle()
    val servers = settings.mcpServers.filter { it.commonOptions.enable }
    val widgets by remember(store, manager) {
        store.changes.map {
            Triple(store.widgetIds().sorted(), manager.unconfiguredIds(), store.pendingBinding()?.nonce)
        }
    }.collectAsStateWithLifecycle(
        initialValue = Triple<List<Int>, List<Int>, String?>(emptyList(), emptyList(), null),
        minActiveState = Lifecycle.State.RESUMED,
    )
    val (installed, available, pending) = widgets
    var document by rememberSaveable { mutableStateOf("") }
    var notice by rememberSaveable { mutableStateOf("") }
    var choosing by remember { mutableStateOf(false) }
    var confirmation by remember { mutableStateOf<Pair<WidgetReview, Int?>?>(null) }
    var deleting by remember { mutableStateOf<Int?>(null) }

    fun review(id: Int?) {
        try {
            confirmation = reviewWidget(document, servers, active) to id
            notice = ""
        } catch (error: IllegalArgumentException) {
            notice = error.message.orEmpty()
        }
    }

    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("MCP widgets") },
                navigationIcon = { BackButton() },
                colors = CustomColors.topBarColors,
                scrollBehavior = scrollBehavior,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor,
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).imePadding(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                CardGroup(title = { Text("Create a widget") }) {
                    item(
                        onClick = { choosing = true },
                        headlineContent = { Text("Generate from a read-only tool") },
                        supportingContent = {
                            Box {
                                Text("Select a tool or paste a configuration below. Edit arguments and refreshMinutes before review.")
                                DropdownMenu(expanded = choosing, onDismissRequest = { choosing = false }) {
                                    val choices = servers.flatMap { server ->
                                        active[server.id].orEmpty()
                                            .filter { it.enable && it.readOnly && !it.needsApproval }
                                            .map { server to it }
                                    }
                                    if (choices.isEmpty()) {
                                        Text("Connect a server with read-only tools in MCP settings.", Modifier.padding(16.dp))
                                    }
                                    choices.forEach { (server, tool) ->
                                        DropdownMenuItem(
                                            text = { Text("${server.commonOptions.name} · ${tool.name}") },
                                            onClick = {
                                                document = generateWidgetConfig(server, tool)
                                                notice = ""
                                                choosing = false
                                            },
                                        )
                                    }
                                }
                            }
                        },
                    )
                    formItem {
                        OutlinedTextField(
                            value = document,
                            onValueChange = {
                                if (it.length <= MAX_WIDGET_DOCUMENT_LENGTH) {
                                    document = it
                                    notice = ""
                                } else {
                                    notice = "Widget configuration is too large"
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 5,
                            maxLines = 10,
                            label = { Text("rikka.widget/v1 JSON") },
                        )
                    }
                }
            }
            if (pending != null) {
                item {
                    Text("Confirm placement in your launcher. A dismissed request expires after 10 minutes.")
                    TextButton(onClick = {
                        manager.cancelPending(pending)
                        notice = MANUAL_PLACEMENT
                    }) { Text("Cancel pending request") }
                }
            } else {
                item {
                    Button(onClick = { review(null) }, modifier = Modifier.fillMaxWidth()) { Text("Review and add widget") }
                }
                if (available.isNotEmpty()) {
                    item {
                        CardGroup(title = { Text("Already on your home screen") }) {
                            available.forEach { id ->
                                item(onClick = { review(id) }, headlineContent = { Text("Review and bind widget #$id") })
                            }
                        }
                    }
                }
            }
            if (notice.isNotBlank()) item { Text(notice) }
            item {
                CardGroup(title = { Text("Installed widgets") }) {
                    if (installed.isEmpty()) item(headlineContent = { Text("No widgets configured") })
                    installed.forEach { id ->
                        val config = store.getConfig(id)
                        item(
                            headlineContent = { Text("${config?.header?.title.orEmpty()} #$id") },
                            supportingContent = { Text("${config?.source?.toolName.orEmpty()} · ${config?.refreshMinutes} min") },
                            trailingContent = {
                                TextButton(onClick = { deleting = id }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                            },
                        )
                    }
                }
            }
        }
    }

    confirmation?.let { (reviewed, id) ->
        AlertDialog(
            onDismissRequest = { confirmation = null },
            title = { Text(if (id == null) "Add widget?" else "Configure widget #$id?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(reviewed.config.header.title, style = MaterialTheme.typography.titleMedium)
                    Text(reviewed.details)
                    Text("This tool will run in the background. Its output will be visible on your home screen.")
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmation = null
                    val latest = runCatching {
                        reviewWidget(document, settingsStore.settingsFlow.value.mcpServers, mcp.activeTools.value)
                    }.getOrNull()
                    notice = when {
                        latest != reviewed -> "The tool or configuration changed. Review it again."
                        id != null -> {
                            val bound = manager.confirmAndBind(id, reviewed.config, reviewed.tool, userConfirmed = true)
                            if (bound) "Widget #$id configured" else "This widget is no longer available."
                        }
                        else -> when (manager.requestPin(reviewed, userConfirmed = true)) {
                            PinResult.REQUESTED -> ""
                            PinResult.MANUAL -> MANUAL_PLACEMENT
                            PinResult.REJECTED -> "Check the tool and any pending placement request."
                        }
                    }
                }) { Text("Confirm") }
            },
            dismissButton = { TextButton(onClick = { confirmation = null }) { Text("Cancel") } },
        )
    }

    deleting?.let { id ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete widget #$id configuration?") },
            text = { Text("This clears its data and stops refreshes. Remove the empty widget from your home screen separately.") },
            confirmButton = {
                TextButton(onClick = {
                    manager.delete(id)
                    deleting = null
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}
