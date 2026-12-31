package me.rerere.rikkahub.ui.pages.setting

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.ai.tools.selector.ToolRouterExport
import me.rerere.rikkahub.data.ai.tools.selector.ToolRouterLogger
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import org.koin.compose.koinInject
import java.io.File

/**
 * R38.2 3.6.5：工具路由事件观测与按版本导出。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingToolRouterPage() {
    val context = LocalContext.current
    val logger: ToolRouterLogger = koinInject()
    val settingsStore: SettingsStore = koinInject()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val recordUserText = settings.toolRouterRecordUserText
    val scope = rememberCoroutineScope()
    var versions by remember { mutableStateOf<List<ToolRouterExport.EventVersionInfo>>(emptyList()) }
    var filter by remember { mutableStateOf<String?>(null) }
    var selectedExport by remember { mutableStateOf<Set<String>>(emptySet()) }
    var includeLegacy by remember { mutableStateOf(true) }
    var statsText by remember { mutableStateOf("正在读取…") }
    var busy by remember { mutableStateOf(false) }
    var lastResult by remember { mutableStateOf<String?>(null) }
    var initialized by remember { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }

    suspend fun reload() {
        val scanned = withContext(Dispatchers.IO) { logger.listEventVersions() }
        versions = scanned
        if (!initialized) {
            selectedExport = scanned.filterNot { it.isLegacy }.map { it.appVersion }.toSet()
            includeLegacy = scanned.any { it.isLegacy }
            initialized = true
        }
    }

    LaunchedEffect(Unit) { reload() }
    LaunchedEffect(filter, versions) {
        statsText = if (versions.isEmpty()) {
            "暂无事件记录"
        } else {
            withContext(Dispatchers.IO) { logger.readStats(filter).format() }
        }
    }

    fun setRecordUserText(enabled: Boolean) {
        scope.launch { settingsStore.update { it.copy(toolRouterRecordUserText = enabled) } }
    }

    fun clearLogs() {
        if (busy) return
        showClearDialog = false
        busy = true
        scope.launch {
            val cleared = withContext(Dispatchers.IO) { logger.clearLogs() }
            if (cleared) {
                filter = null
                initialized = false
                versions = emptyList()
                selectedExport = emptySet()
                includeLegacy = true
                lastResult = "日志已清理"
                Toast.makeText(context, "日志已清理", Toast.LENGTH_SHORT).show()
                reload()
            } else {
                lastResult = "清理失败：部分日志文件无法删除"
                Toast.makeText(context, lastResult, Toast.LENGTH_LONG).show()
            }
            busy = false
        }
    }

    fun exportZip() {
        val chosen = selectedExport.filter { version -> versions.any { it.appVersion == version } }.toSet()
        val anyLegacy = versions.any { it.isLegacy }
        if (chosen.isEmpty() && !(includeLegacy && anyLegacy)) {
            Toast.makeText(context, "至少选择一个版本或 legacy", Toast.LENGTH_SHORT).show()
            return
        }
        busy = true
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val dir = File(context.cacheDir, "tool_router_export/${System.currentTimeMillis()}").apply { mkdirs() }
                    val result = logger.exportEvents(
                        outputDir = dir,
                        selectedVersions = chosen,
                        includeLegacy = includeLegacy,
                    )
                    saveZipToDownloads(context, result.zipFile)
                }
            }.onSuccess { path ->
                lastResult = "已导出：$path"
                Toast.makeText(context, "已导出到 $path", Toast.LENGTH_LONG).show()
            }.onFailure { error ->
                lastResult = "导出失败：${error.message ?: error::class.simpleName}"
                Toast.makeText(context, lastResult, Toast.LENGTH_LONG).show()
            }
            busy = false
        }
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text("清理日志") },
            text = { Text("将删除全部工具路由事件日志（包括轮转备份），清理后无法恢复。") },
            confirmButton = {
                TextButton(
                    onClick = { clearLogs() },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Text("清理")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) {
                    Text("取消")
                }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("工具路由观测", fontWeight = FontWeight.SemiBold) },
                navigationIcon = { BackButton() },
                colors = CustomColors.topBarColors,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        SectionTitle("版本过滤")
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            FilterChip(
                                selected = filter == null,
                                onClick = { filter = null },
                                label = { Text("全部版本", style = MaterialTheme.typography.labelLarge) },
                            )
                            versions.forEach { info ->
                                FilterChip(
                                    selected = filter == info.appVersion,
                                    onClick = {
                                        filter = if (filter == info.appVersion) null else info.appVersion
                                    },
                                    label = { Text("${info.label}（${info.lines}）", style = MaterialTheme.typography.labelLarge) },
                                )
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                        Text(
                            text = "统计概览",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = statsText,
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            )
                        }
                    }
                }
            }

            item {
                CardGroup {
                    item(
                        onClick = { setRecordUserText(!recordUserText) },
                        headlineContent = { Text("记录聊天内容", fontWeight = FontWeight.Medium) },
                        supportingContent = {
                            Text(
                                "开启后，事件里会保存你每条消息的前 500 字，方便排查为什么选错工具。关闭时不保存，导出时也会去掉以前保存的内容。",
                                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                            )
                        },
                        trailingContent = {
                            Switch(checked = recordUserText, onCheckedChange = ::setRecordUserText)
                        },
                    )
                }
            }

            item {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        SectionTitle("导出事件")
                        Text(
                            "按版本切片导出 events.jsonl / events.jsonl.1，同时生成 events-export-manifest.json 并打包为 ZIP。",
                            style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (recordUserText) {
                                MaterialTheme.colorScheme.errorContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerLow
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = if (recordUserText) {
                                    "导出文件包含聊天内容：已保存的消息原文会一起导出，分享前请先确认。"
                                } else {
                                    "导出文件不含消息原文，但仍包含会话和消息 ID、命中的关键词、工具名、技能名、" +
                                        "MCP 服务名、附件类型，以及模型用 request_tools 请求工具时填的参数。"
                                },
                                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                                color = if (recordUserText) {
                                    MaterialTheme.colorScheme.onErrorContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            )
                        }

                        Text(
                            text = "选择要导出的版本",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (versions.isEmpty()) {
                            Text(
                                text = "暂无事件记录",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                versions.filterNot { it.isLegacy }.forEach { info ->
                                    FilterChip(
                                        selected = info.appVersion in selectedExport,
                                        onClick = {
                                            selectedExport = if (info.appVersion in selectedExport) {
                                                selectedExport - info.appVersion
                                            } else {
                                                selectedExport + info.appVersion
                                            }
                                        },
                                        label = {
                                            Text(
                                                "${info.label} · ${info.lines} 条",
                                                style = MaterialTheme.typography.labelLarge,
                                            )
                                        },
                                    )
                                }
                                if (versions.any { it.isLegacy }) {
                                    val legacyLines = versions.first { it.isLegacy }.lines
                                    FilterChip(
                                        selected = includeLegacy,
                                        onClick = { includeLegacy = !includeLegacy },
                                        label = {
                                            Text(
                                                "legacy（无 app_version）· $legacyLines 条",
                                                style = MaterialTheme.typography.labelLarge,
                                            )
                                        },
                                    )
                                }
                            }
                        }

                        Button(onClick = { exportZip() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                            Text(if (busy) "正在导出…" else "导出 ZIP 到下载目录")
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedButton(
                                onClick = { scope.launch { reload() } },
                                enabled = !busy,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("刷新")
                            }
                            OutlinedButton(
                                onClick = { showClearDialog = true },
                                enabled = !busy,
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error,
                                ),
                            ) {
                                Text("清理日志")
                            }
                        }
                        lastResult?.let { result ->
                            Text(
                                text = result,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
}

private suspend fun saveZipToDownloads(context: Context, zip: File): String = withContext(Dispatchers.IO) {
    val displayName = zip.name
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/千问大小姐ToolRouter")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("无法在下载目录创建文件")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                zip.inputStream().buffered().use { it.copyTo(out) }
            } ?: error("无法打开下载文件")
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
        "下载/千问大小姐ToolRouter/$displayName"
    } else {
        val dir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
            "千问大小姐ToolRouter",
        ).apply { mkdirs() }
        val dst = File(dir, displayName)
        zip.copyTo(dst, overwrite = true)
        dst.absolutePath
    }
}
