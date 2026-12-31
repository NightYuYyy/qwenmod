package me.rerere.rikkahub.ui.pages.setting

import android.app.Activity
import android.appwidget.AppWidgetManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.clickable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.JsonInstantPretty
import me.rerere.rikkahub.widget.McpWidgetBindingManager
import me.rerere.rikkahub.widget.McpWidgetConfig
import me.rerere.rikkahub.widget.McpWidgetSource
import me.rerere.rikkahub.widget.McpWidgetStore
import me.rerere.rikkahub.widget.McpWidgetToolInfo
import me.rerere.rikkahub.widget.McpWidgetValidator
import me.rerere.rikkahub.widget.WidgetHeader
import me.rerere.rikkahub.widget.McpWidgetRefreshScheduler
import org.koin.compose.koinInject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun McpWidgetPage() {
    val context = LocalContext.current
    val settingsStore = koinInject<SettingsStore>()
    val mcpManager = koinInject<McpManager>()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val store = remember { McpWidgetStore(context) }
    val bindingManager = remember { McpWidgetBindingManager(store) }
    val scope = rememberCoroutineScope()
    val servers = settings.mcpServers
    var selectedServerId by remember { mutableStateOf(servers.firstOrNull()?.id?.toString().orEmpty()) }
    var selectedToolName by remember { mutableStateOf("") }
    var configText by remember { mutableStateOf("") }
    var serverMenu by remember { mutableStateOf(false) }
    var toolMenu by remember { mutableStateOf(false) }
    var confirmConfig by remember { mutableStateOf<McpWidgetConfig?>(null) }
    var confirmTool by remember { mutableStateOf<McpWidgetToolInfo?>(null) }
    var validationMessage by remember { mutableStateOf<String?>(null) }
    var pendingNonce by remember { mutableStateOf<String?>(null) }
    var widgetIds by remember { mutableStateOf(store.widgetIds().toList()) }
    val fallbackLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val nonce = pendingNonce ?: return@rememberLauncherForActivityResult
        pendingNonce = null
        val id = result.data?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            ?: AppWidgetManager.INVALID_APPWIDGET_ID
        if (result.resultCode == Activity.RESULT_OK && id != AppWidgetManager.INVALID_APPWIDGET_ID) {
            val validation = bindingManager.confirmFallback(context, id, nonce)
            validationMessage = if (validation.valid) "Widget added" else validation.errors.joinToString("; ")
        } else {
            bindingManager.cancelPending(nonce)
            runCatching { AppWidgetManager.getInstance(context).deleteAppWidgetId(id) }
            validationMessage = "Widget placement was cancelled"
        }
        widgetIds = store.widgetIds().toList()
        McpWidgetRefreshScheduler.ensureScheduled(context)
    }
    val selectedServer = servers.firstOrNull { it.id.toString() == selectedServerId }
    val tools = selectedServer?.let { mcpManager.getTools(it.id) }.orEmpty()
    val selectedTool = tools.firstOrNull { it.name == selectedToolName }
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
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(
                    "Generate a safe rikka.widget/v1 config from a read-only MCP tool, or paste one to review.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            item {
                Box {
                    OutlinedTextField(
                        value = selectedServer?.commonOptions?.name.orEmpty().ifBlank { "Select MCP server" },
                        onValueChange = {},
                        readOnly = true,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("MCP server") },
                    )
                    DropdownMenu(expanded = serverMenu, onDismissRequest = { serverMenu = false }) {
                        servers.forEach { server ->
                            DropdownMenuItem(
                                text = { Text(server.commonOptions.name.ifBlank { server.id.toString() }) },
                                onClick = {
                                    selectedServerId = server.id.toString()
                                    selectedToolName = ""
                                    serverMenu = false
                                },
                            )
                        }
                    }
                    Box(Modifier.matchParentSize().clickable { serverMenu = true })
                }
            }
            item {
                Box {
                    OutlinedTextField(
                        value = selectedTool?.name.orEmpty().ifBlank { "Select MCP tool" },
                        onValueChange = {},
                        readOnly = true,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Tool") },
                    )
                    DropdownMenu(expanded = toolMenu, onDismissRequest = { toolMenu = false }) {
                        tools.forEach { tool ->
                            DropdownMenuItem(
                                text = { Text("${tool.name}${if (tool.readOnly) " · read-only" else ""}") },
                                onClick = { selectedToolName = tool.name; toolMenu = false },
                            )
                        }
                    }
                    Box(Modifier.matchParentSize().clickable { toolMenu = true })
                }
            }
            item {
                Button(
                    onClick = {
                        val server = selectedServer
                        val tool = selectedTool
                        if (server == null || tool == null) {
                            validationMessage = "Select an MCP server and tool first"
                        } else {
                            val generated = McpWidgetConfig(
                                template = "digest",
                                header = WidgetHeader(server.commonOptions.name.ifBlank { tool.name }),
                                body = "Latest response",
                                source = McpWidgetSource(serverId = server.id.toString(), toolName = tool.name),
                            )
                            configText = JsonInstantPretty.encodeToString(generated)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Generate config") }
            }
            item {
                OutlinedTextField(
                    value = configText,
                    onValueChange = { configText = it; validationMessage = null },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 8,
                    label = { Text("rikka.widget/v1 config") },
                )
            }
            item {
                Button(
                    onClick = {
                        val config = runCatching { JsonInstant.decodeFromString<McpWidgetConfig>(configText) }.getOrNull()
                        val server = config?.source?.serverId?.let { id -> servers.firstOrNull { it.id.toString() == id } }
                        val tool = server?.let { mcpManager.getTools(it.id).firstOrNull { item -> item.name == config.source.toolName } }
                        val info = toolInfo(server, tool)
                        if (config == null || info == null) {
                            validationMessage = "Config must reference a configured MCP server and tool"
                        } else {
                            val validation = McpWidgetValidator.validate(config, info)
                            if (validation.valid) {
                                confirmConfig = config
                                confirmTool = info
                            } else {
                                validationMessage = validation.errors.joinToString("; ")
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Review and add widget") }
            }
            validationMessage?.let { message ->
                item { Text(message, color = MaterialTheme.colorScheme.error) }
            }
            item { Text("Installed widgets", style = MaterialTheme.typography.titleMedium) }
            if (widgetIds.isEmpty()) item { Text("No widgets have been added yet") }
            items(widgetIds, key = { it }) { id ->
                Card(colors = CardDefaults.cardColors(containerColor = CustomColors.listItemColors.containerColor)) {
                    Row(
                        Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        val config = store.getConfig(id)
                        Column(Modifier.weight(1f)) {
                            Text(config?.header?.title ?: "MCP widget")
                            Text("${config?.source?.toolName.orEmpty()} · ${config?.refreshMinutes ?: 0} min")
                        }
                        IconButton(onClick = {
                            McpWidgetRefreshScheduler.cancelWidget(context, id)
                            store.removeWidget(id)
                            runCatching { AppWidgetManager.getInstance(context).deleteAppWidgetId(id) }
                            widgetIds = store.widgetIds().toList()
                        }) { Icon(HugeIcons.Delete01, "Delete") }
                    }
                }
            }
        }
    }

    val config = confirmConfig
    val tool = confirmTool
    if (config != null && tool != null) {
        AlertDialog(
            onDismissRequest = { confirmConfig = null; confirmTool = null },
            title = { Text("Confirm widget") },
            text = {
                Text(
                    "Server: ${servers.firstOrNull { it.id.toString() == config.source.serverId }?.commonOptions?.name.orEmpty()}\n" +
                        "Tool: ${config.source.toolName}\n" +
                        "Parameters: ${config.source.arguments}\n" +
                        "Refresh: ${config.refreshMinutes} minutes\n\n" +
                        "Only trusted readOnlyHint tools can run in the background.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmConfig = null
                    confirmTool = null
                    val request = bindingManager.preparePin(context, config, tool, true)
                    if (request == null) {
                        validationMessage = "Widget config is no longer valid"
                    } else if (!bindingManager.requestPreparedPin(context, request)) {
                        pendingNonce = request.nonce
                        fallbackLauncher.launch(bindingManager.launcherFallbackIntent(context, request))
                    } else {
                        validationMessage = "Confirm placement in your launcher"
                    }
                    scope.launch { widgetIds = store.widgetIds().toList() }
                }) { Text("Add") }
            },
            dismissButton = { TextButton(onClick = { confirmConfig = null; confirmTool = null }) { Text("Cancel") } },
        )
    }
}

private fun toolInfo(server: McpServerConfig?, tool: McpTool?): McpWidgetToolInfo? {
    if (server == null || tool == null) return null
    return McpWidgetToolInfo(
        serverId = server.id.toString(),
        enabled = server.commonOptions.enable,
        serverEnabled = server.commonOptions.enable,
        toolEnabled = tool.enable,
        needsApproval = tool.needsApproval,
        name = tool.name,
        description = tool.description,
        readOnly = tool.readOnly,
    )
}
