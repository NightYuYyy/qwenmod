package me.rerere.rikkahub.ui.pages.setting

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.phoneuse.isPhoneUseCheckedInSystem
import me.rerere.rikkahub.service.AccessibilityAutoRestore
import me.rerere.rikkahub.service.BackgroundKeepAlive
import me.rerere.rikkahub.service.BackgroundSelfTest
import me.rerere.rikkahub.service.AssistantRoleState
import me.rerere.rikkahub.service.KeepAliveLocationAuth
import me.rerere.rikkahub.service.KeepAliveLocationAuthorization
import me.rerere.rikkahub.service.KeepAlivePrefs
import me.rerere.rikkahub.service.KeepAliveShortcut
import me.rerere.rikkahub.service.FloatingWakePrefs
import me.rerere.rikkahub.service.assistantRoleState
import me.rerere.rikkahub.service.isShizukuServiceAlive
import me.rerere.rikkahub.service.isShizukuWakeReady
import me.rerere.rikkahub.service.requestDefaultAssistantRole
import me.rerere.rikkahub.service.requestShizukuWakePermission
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.theme.CustomColors
import kotlinx.coroutines.launch
import me.rerere.rikkahub.utils.RuntimePermissionGroupKey
import me.rerere.rikkahub.utils.RuntimePermissionState
import me.rerere.rikkahub.utils.canScheduleExactAlarms
import me.rerere.rikkahub.utils.canWriteSystemSettings
import me.rerere.rikkahub.utils.hasUsageStatsPermission
import me.rerere.rikkahub.utils.isNotificationListenerEnabled
import me.rerere.rikkahub.utils.isRuntimePermissionGranted
import me.rerere.rikkahub.utils.openAccessibilitySettings
import me.rerere.rikkahub.utils.openExactAlarmSettings
import me.rerere.rikkahub.utils.openNotificationListenerSettings
import me.rerere.rikkahub.utils.openUsageAccessSettings
import me.rerere.rikkahub.utils.openWriteSettingsSettings
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.utils.runtimePermissionGroups
import me.rerere.rikkahub.utils.runtimePermissionState
import org.koin.compose.koinInject

private data class SpecialPermissionStates(
    val overlay: Boolean,
    val exactAlarm: Boolean,
    val writeSettings: Boolean,
    val batteryOptimization: Boolean,
    val notificationListener: Boolean,
    val accessibility: Boolean,
    val usageStats: Boolean,
    val allFiles: Boolean,
    val shizuku: Boolean,
) {
    companion object {
        fun load(context: Context): SpecialPermissionStates {
            val powerManager = context.getSystemService(PowerManager::class.java)
            return SpecialPermissionStates(
                overlay = Settings.canDrawOverlays(context),
                exactAlarm = context.canScheduleExactAlarms(),
                writeSettings = context.canWriteSystemSettings(),
                batteryOptimization = powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true,
                notificationListener = context.isNotificationListenerEnabled(),
                accessibility = runCatching { isPhoneUseCheckedInSystem(context) }.getOrDefault(false),
                usageStats = context.hasUsageStatsPermission(),
                allFiles = !BuildConfig.IS_PLAY_STORE &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    runCatching { Environment.isExternalStorageManager() }.getOrDefault(false),
                shizuku = isShizukuWakeReady(),
            )
        }
    }
}

private data class SpecialPermissionRow(
    val titleRes: Int,
    val descRes: Int,
    val granted: Boolean,
    val onClick: () -> Unit,
)

@Composable
fun SettingPermissionCheckPage() {
    val context = LocalContext.current
    val settings by koinInject<SettingsStore>().settingsFlow.collectAsStateWithLifecycle()
    val wakeAutoListen = remember { mutableStateOf(FloatingWakePrefs.isAutoListenOnWake(context)) }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val groups = remember { runtimePermissionGroups() }

    var runtimeStates by remember {
        mutableStateOf(groups.associate { it.key to context.runtimePermissionState(it) })
    }
    var specialStates by remember { mutableStateOf(SpecialPermissionStates.load(context)) }
    var assistantRole by remember { mutableStateOf(assistantRoleState(context)) }
    var useSystemAssistant by remember {
        mutableStateOf(FloatingWakePrefs.isSystemAssistantEnabled(context))
    }
    val scope = rememberCoroutineScope()
    var keepAliveStatus by remember { mutableStateOf(BackgroundKeepAlive.loadStatus(context)) }
    var notificationTestResult by remember {
        mutableStateOf(BackgroundSelfTest.lastNotificationResult(context).orEmpty())
    }
    var alarmTestState by remember { mutableStateOf(BackgroundSelfTest.alarmTestState(context)) }
    var silentAudioEnabled by remember { mutableStateOf(KeepAlivePrefs.isSilentAudioEnabled(context)) }
    var locationProtectionEnabled by remember {
        mutableStateOf(KeepAlivePrefs.isLocationProtectionEnabled(context))
    }
    var a11yRestoreEnabled by remember { mutableStateOf(KeepAlivePrefs.isA11yRestoreEnabled(context)) }
    var locationAuth by remember { mutableStateOf(KeepAliveLocationAuth.state(context)) }

    fun refresh() {
        runtimeStates = groups.associate { it.key to context.runtimePermissionState(it) }
        specialStates = SpecialPermissionStates.load(context)
        assistantRole = assistantRoleState(context)
        useSystemAssistant = FloatingWakePrefs.isSystemAssistantEnabled(context)
        wakeAutoListen.value = FloatingWakePrefs.isAutoListenOnWake(context)
        keepAliveStatus = BackgroundKeepAlive.loadStatus(context)
        alarmTestState = BackgroundSelfTest.alarmTestState(context)
        silentAudioEnabled = KeepAlivePrefs.isSilentAudioEnabled(context)
        locationProtectionEnabled = KeepAlivePrefs.isLocationProtectionEnabled(context)
        a11yRestoreEnabled = KeepAlivePrefs.isA11yRestoreEnabled(context)
        locationAuth = KeepAliveLocationAuth.state(context)
        if (runCatching { isPhoneUseCheckedInSystem(context) }.getOrDefault(false)) {
            KeepAlivePrefs.markPhoneUseEnabled(context)
        }
        AccessibilityAutoRestore.maybeRestore(context, "permission_page")
    }

    // 从系统设置页返回后自动刷新
    LifecycleResumeEffect(Unit) {
        refresh()
        onPauseOrDispose {}
    }

    val runtimeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refresh()
    }
    val locationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refresh()
        if (locationProtectionEnabled &&
            KeepAliveLocationAuth.state(context) == KeepAliveLocationAuthorization.NEEDS_BACKGROUND
        ) {
            context.openAppDetailsSettings()
        }
    }

    fun locationAuthLabel(): String = when (locationAuth) {
        KeepAliveLocationAuthorization.MISSING_COARSE -> "未授予粗略位置权限"
        KeepAliveLocationAuthorization.NEEDS_BACKGROUND -> "未授予后台定位（需在系统设置选“始终允许”）"
        KeepAliveLocationAuthorization.SERVICES_OFF -> "系统定位开关已关闭"
        KeepAliveLocationAuthorization.READY -> "已就绪（粗略定位 + 后台定位）"
    }

    fun requestLocationAuthorization() {
        when (locationAuth) {
            KeepAliveLocationAuthorization.MISSING_COARSE -> locationPermissionLauncher.launch(
                arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION)
            )
            KeepAliveLocationAuthorization.NEEDS_BACKGROUND -> context.openAppDetailsSettings()
            KeepAliveLocationAuthorization.SERVICES_OFF -> runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.onFailure {
                context.openAppDetailsSettings()
            }
            KeepAliveLocationAuthorization.READY -> Unit
        }
    }

    val specialRows = buildList {
        add(
            SpecialPermissionRow(
                R.string.permission_check_special_overlay,
                R.string.permission_check_special_overlay_desc,
                specialStates.overlay,
            ) { context.openOverlaySettings() }
        )
        add(
            SpecialPermissionRow(
                R.string.permission_check_special_exact_alarm,
                R.string.permission_check_special_exact_alarm_desc,
                specialStates.exactAlarm,
            ) { context.openExactAlarmSettings() }
        )
        add(
            SpecialPermissionRow(
                R.string.permission_check_special_write_settings,
                R.string.permission_check_special_write_settings_desc,
                specialStates.writeSettings,
            ) { context.openWriteSettingsSettings() }
        )
        add(
            SpecialPermissionRow(
                R.string.permission_check_special_battery,
                R.string.permission_check_special_battery_desc,
                specialStates.batteryOptimization,
            ) { context.openBatteryOptimizationSettings(specialStates.batteryOptimization) }
        )
        add(
            SpecialPermissionRow(
                R.string.permission_check_special_notification_listener,
                R.string.permission_check_special_notification_listener_desc,
                specialStates.notificationListener,
            ) { context.openNotificationListenerSettings() }
        )
        add(
            SpecialPermissionRow(
                R.string.permission_check_special_accessibility,
                R.string.permission_check_special_accessibility_desc,
                specialStates.accessibility,
            ) { context.openAccessibilitySettings() }
        )
        add(
            SpecialPermissionRow(
                R.string.permission_check_special_usage_stats,
                R.string.permission_check_special_usage_stats_desc,
                specialStates.usageStats,
            ) { context.openUsageAccessSettings() }
        )
        if (!BuildConfig.IS_PLAY_STORE && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            add(
                SpecialPermissionRow(
                    R.string.permission_check_special_all_files,
                    R.string.permission_check_special_all_files_desc,
                    specialStates.allFiles,
                ) { context.openAllFilesAccessSettings() }
            )
        }
        add(
            SpecialPermissionRow(
                R.string.permission_check_special_shizuku,
                R.string.permission_check_special_shizuku_desc,
                specialStates.shizuku,
            ) { context.requestShizukuPermissionOrOpenApp() }
        )
    }

    val runtimeReady = groups.count { runtimeStates[it.key] == RuntimePermissionState.GRANTED }
    val specialReady = specialRows.count { it.granted }
    val totalReady = runtimeReady + specialReady
    val total = groups.size + specialRows.size

    val assistantOnClick: (() -> Unit)? = if (!useSystemAssistant) {
        null
    } else when (assistantRole) {
        AssistantRoleState.AVAILABLE -> {
            { requestDefaultAssistantRole(context) }
        }
        AssistantRoleState.HELD -> {
            {
                runCatching { context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }
            }
        }
        AssistantRoleState.UNSUPPORTED -> null
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.setting_permission_check_title)) },
                navigationIcon = { BackButton() },
                actions = {
                    IconButton(onClick = ::refresh) {
                        Icon(HugeIcons.Refresh01, contentDescription = stringResource(R.string.permission_check_refresh))
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { contentPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding + PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                CardGroup {
                    item(
                        headlineContent = {
                            Text(stringResource(R.string.permission_check_summary, totalReady, total))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.permission_check_summary_hint))
                        },
                    )
                    item(
                        onClick = {
                            val permissions = groups
                                .filter { runtimeStates[it.key] != RuntimePermissionState.GRANTED }
                                .flatMap { group ->
                                    group.permissions.filterNot { context.isRuntimePermissionGranted(it) }
                                }
                                .distinct()
                            if (permissions.isNotEmpty()) {
                                runtimeLauncher.launch(permissions.toTypedArray())
                            }
                        },
                        headlineContent = { Text(stringResource(R.string.permission_check_request_all_runtime)) },
                        supportingContent = { Text(stringResource(R.string.permission_check_request_all_runtime_desc)) },
                        trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
                    )
                }
            }

            item {
                CardGroup(title = { Text(stringResource(R.string.permission_check_section_runtime)) }) {
                    groups.forEach { group ->
                        val state = runtimeStates[group.key] ?: RuntimePermissionState.MISSING
                        item(
                            onClick = if (state == RuntimePermissionState.GRANTED) {
                                null
                            } else {
                                {
                                    val permissions = group.permissions
                                        .filterNot { context.isRuntimePermissionGranted(it) }
                                    if (permissions.isNotEmpty()) {
                                        runtimeLauncher.launch(permissions.toTypedArray())
                                    }
                                }
                            },
                            headlineContent = { Text(stringResource(group.key.titleRes())) },
                            supportingContent = {
                                Text(
                                    stringResource(group.key.descRes()) + "\n" + stringResource(
                                        when (state) {
                                            RuntimePermissionState.GRANTED -> R.string.permission_check_granted
                                            RuntimePermissionState.PARTIAL -> R.string.permission_check_partial
                                            RuntimePermissionState.MISSING -> R.string.permission_check_denied
                                        }
                                    )
                                )
                            },
                            trailingContent = {
                                if (state == RuntimePermissionState.GRANTED) {
                                    Icon(
                                        HugeIcons.Tick01,
                                        contentDescription = stringResource(R.string.permission_check_granted),
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                } else {
                                    Icon(HugeIcons.ArrowRight01, contentDescription = stringResource(R.string.permission_check_go_grant))
                                }
                            },
                        )
                    }
                }
            }

            item {
                CardGroup(title = { Text(stringResource(R.string.permission_check_section_special)) }) {
                    specialRows.forEach { row ->
                        item(
                            onClick = row.onClick,
                            headlineContent = { Text(stringResource(row.titleRes)) },
                            supportingContent = {
                                Text(
                                    stringResource(row.descRes) + "\n" + stringResource(
                                        if (row.granted) R.string.permission_check_granted else R.string.permission_check_denied
                                    )
                                )
                            },
                            trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
                        )
                    }
                }
            }

            item {
                CardGroup(title = { Text(stringResource(R.string.permission_check_section_role)) }) {
                    item(
                        onClick = assistantOnClick,
                        headlineContent = { Text(stringResource(R.string.permission_check_assistant)) },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    stringResource(
                                        if (useSystemAssistant) {
                                            R.string.permission_check_assistant_desc
                                        } else {
                                            R.string.permission_check_assistant_desc_disabled
                                        }
                                    )
                                )
                                if (useSystemAssistant) {
                                    Text(
                                        stringResource(R.string.permission_check_role_status_prefix) + stringResource(
                                            when (assistantRole) {
                                                AssistantRoleState.HELD -> R.string.permission_check_role_held
                                                AssistantRoleState.AVAILABLE -> R.string.permission_check_role_available
                                                AssistantRoleState.UNSUPPORTED -> R.string.permission_check_role_unsupported
                                            }
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        },
                        trailingContent = {
                            Switch(
                                checked = useSystemAssistant,
                                onCheckedChange = { checked ->
                                    useSystemAssistant = checked
                                    FloatingWakePrefs.setSystemAssistantEnabled(context, checked)
                                },
                            )
                        },
                    )
                    if (useSystemAssistant) {
                        wakeAutoListenItem(context, wakeAutoListen, settings.getSelectedASRProvider() != null)
                    }
                }
            }

            // MOD #27: 后台保活自检——状态展示、OEM 直达入口和测试通知/闹钟
            item {
                CardGroup(title = { Text("后台保活自检 · ${keepAliveStatus.oemName}") }) {
                    item(
                        headlineContent = { Text("省电与后台限制") },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("电池优化忽略：${if (keepAliveStatus.batteryOptimizationIgnored) "已忽略" else "未忽略（可能被杀后台）"}")
                                Text("后台限制：${if (keepAliveStatus.backgroundRestricted) "受限（系统限制后台运行）" else "未受限"}")
                                Text("精确闹钟：${if (keepAliveStatus.exactAlarmAllowed) "已允许" else "未允许"}")
                            }
                        },
                    )
                    item(
                        headlineContent = { Text("通知与关键权限") },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("通知总开关：${if (keepAliveStatus.notificationsEnabled) "已开启" else "已关闭"}")
                                Text("闹钟渠道：${if (keepAliveStatus.alarmChannelEnabled) "可送达" else "被关闭"}；提醒渠道：${if (keepAliveStatus.reminderChannelEnabled) "可送达" else "被关闭"}")
                                Text("悬浮窗：${if (keepAliveStatus.overlayAllowed) "已允许" else "未允许"}；无障碍：${if (keepAliveStatus.accessibilityEnabled) "已开启" else "未开启"}；通知使用权：${if (keepAliveStatus.notificationListenerEnabled) "已开启" else "未开启"}")
                            }
                        },
                    )
                }
            }

            // MOD 3.8.25: 可选保活增强；静音音频/定位默认关闭，无障碍自动补回默认开启
            item {
                CardGroup(title = { Text("后台保活增强（可选）") }) {
                    item(
                        headlineContent = { Text("静音音频保活") },
                        supportingContent = {
                            Text("默认关闭。仅在本机生成任务切到后台时循环播放无声 PCM 保活，略增耗电；不录音、不抢音频焦点，不影响通话和朗读。")
                        },
                        trailingContent = {
                            Switch(
                                checked = silentAudioEnabled,
                                onCheckedChange = { checked ->
                                    silentAudioEnabled = checked
                                    KeepAlivePrefs.setSilentAudioEnabled(context, checked)
                                },
                            )
                        },
                    )
                    item(
                        headlineContent = { Text("粗略定位保活") },
                        supportingContent = {
                            Text("默认关闭。仅在本机任务切到后台时订阅粗略定位保活，略增耗电；不保存、不上传坐标。\n当前定位权限：${locationAuthLabel()}")
                        },
                        trailingContent = {
                            Switch(
                                checked = locationProtectionEnabled,
                                onCheckedChange = { checked ->
                                    locationProtectionEnabled = checked
                                    KeepAlivePrefs.setLocationProtectionEnabled(context, checked)
                                    if (checked) {
                                        locationAuth = KeepAliveLocationAuth.state(context)
                                        requestLocationAuthorization()
                                    }
                                },
                            )
                        },
                    )
                    if (locationProtectionEnabled && locationAuth != KeepAliveLocationAuthorization.READY) {
                        item(
                            onClick = { requestLocationAuthorization() },
                            headlineContent = { Text("去授权定位权限") },
                            supportingContent = { Text("需要粗略位置，并把系统位置权限设为“始终允许”；点此按缺失项跳转。") },
                            trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
                        )
                    }
                    item(
                        headlineContent = { Text("无障碍自动补回") },
                        supportingContent = {
                            Text("默认开启，需要已授权 Shizuku。发现系统无障碍勾选丢失时，只追加千问自己的条目，不删除、不改动其他应用条目。")
                        },
                        trailingContent = {
                            Switch(
                                checked = a11yRestoreEnabled,
                                onCheckedChange = { checked ->
                                    a11yRestoreEnabled = checked
                                    KeepAlivePrefs.setA11yRestoreEnabled(context, checked)
                                    if (checked) {
                                        AccessibilityAutoRestore.maybeRestore(context, "settings_toggle")
                                    }
                                },
                            )
                        },
                    )
                }
            }

            item {
                CardGroup(title = { Text("厂商后台设置直达") }) {
                    val shortcuts = listOf(
                        Triple(KeepAliveShortcut.AUTO_START, "自启动 / 自动启动", "允许应用被系统拉起"),
                        Triple(KeepAliveShortcut.BACKGROUND_RUN, "后台运行 / 后台高耗电", "允许后台持续运行"),
                        Triple(KeepAliveShortcut.LOCK_SCREEN_CLEANUP, "锁屏清理 / 内存清理", "防止锁屏后被清理"),
                        Triple(KeepAliveShortcut.BATTERY_OPTIMIZATION, "电池优化", "系统电池优化白名单"),
                        Triple(KeepAliveShortcut.APP_DETAILS, "应用详情", "通用兜底入口"),
                    )
                    shortcuts.forEach { (shortcut, title, desc) ->
                        item(
                            onClick = {
                                BackgroundKeepAlive.openShortcut(context, keepAliveStatus.oemFamily, shortcut)
                            },
                            headlineContent = { Text(title) },
                            supportingContent = { Text("$desc · 页面不存在时自动降级到系统设置") },
                            trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
                        )
                    }
                }
            }

            item {
                CardGroup(title = { Text("后台行为自检") }) {
                    item(
                        onClick = {
                            scope.launch {
                                val result = BackgroundSelfTest.sendTestNotification(context)
                                notificationTestResult = result.message
                            }
                        },
                        headlineContent = { Text("发送测试通知") },
                        supportingContent = {
                            Text(notificationTestResult.ifBlank { "发送一条高优先级通知，检查通知栏是否可见" })
                        },
                        trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
                    )
                    item(
                        onClick = {
                            val result = BackgroundSelfTest.scheduleTestAlarm(context)
                            notificationTestResult = result.message
                            alarmTestState = BackgroundSelfTest.alarmTestState(context)
                        },
                        headlineContent = { Text("2 分钟后测试闹钟") },
                        supportingContent = {
                            val state = alarmTestState
                            Text(
                                buildString {
                                    append("安排 2 分钟后的测试提醒，锁屏等待可验证后台链路")
                                    if (state != null) append("；当前：${state.message}")
                                }
                            )
                        },
                        trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
                    )
                }
            }
        }
    }
}

private fun RuntimePermissionGroupKey.titleRes(): Int = when (this) {
    RuntimePermissionGroupKey.NOTIFICATION -> R.string.permission_check_notification
    RuntimePermissionGroupKey.CAMERA -> R.string.permission_check_camera
    RuntimePermissionGroupKey.MICROPHONE -> R.string.permission_check_microphone
    RuntimePermissionGroupKey.MEDIA -> R.string.permission_check_media
    RuntimePermissionGroupKey.CALENDAR -> R.string.permission_check_calendar
    RuntimePermissionGroupKey.LOCAL_NETWORK -> R.string.permission_check_local_network
}

private fun RuntimePermissionGroupKey.descRes(): Int = when (this) {
    RuntimePermissionGroupKey.NOTIFICATION -> R.string.permission_check_notification_desc
    RuntimePermissionGroupKey.CAMERA -> R.string.permission_check_camera_desc
    RuntimePermissionGroupKey.MICROPHONE -> R.string.permission_check_microphone_desc
    RuntimePermissionGroupKey.MEDIA -> R.string.permission_check_media_desc
    RuntimePermissionGroupKey.CALENDAR -> R.string.permission_check_calendar_desc
    RuntimePermissionGroupKey.LOCAL_NETWORK -> R.string.permission_check_local_network_desc
}

private fun Context.openOverlaySettings() {
    runCatching {
        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$packageName".toUri()))
    }.onFailure { openAppDetailsSettings() }
}

private fun Context.openAllFilesAccessSettings() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
    runCatching {
        startActivity(
            Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                "package:$packageName".toUri(),
            )
        )
    }.onFailure { openAppDetailsSettings() }
}

private fun Context.openAppDetailsSettings() {
    runCatching {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

@SuppressLint("BatteryLife")
private fun Context.openBatteryOptimizationSettings(ignoring: Boolean) {
    val intents = buildList {
        if (!ignoring && !BuildConfig.IS_PLAY_STORE) {
            add(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:$packageName".toUri()))
        }
        add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
    }
    for (intent in intents) {
        try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (_: ActivityNotFoundException) {
            // 换下一个
        }
    }
}

private fun Context.requestShizukuPermissionOrOpenApp() {
    if (requestShizukuWakePermission()) return
    if (isShizukuServiceAlive()) return
    val launched = runCatching {
        packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")?.let {
            startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } ?: false
    }.getOrDefault(false)
    if (!launched) {
        Toast.makeText(this, R.string.permission_check_shizuku_not_running, Toast.LENGTH_SHORT).show()
    }
}