package me.rerere.rikkahub.ui.pages.setting

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.R
import me.rerere.rikkahub.companion.CompanionDanmakuConfig
import me.rerere.rikkahub.companion.CompanionDanmakuDensity
import me.rerere.rikkahub.companion.CompanionDanmakuPermissionActivity
import me.rerere.rikkahub.companion.CompanionDanmakuStyle
import me.rerere.rikkahub.data.WakePrefs
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.AssistantRoleState
import me.rerere.rikkahub.service.FloatingWakePrefs
import me.rerere.rikkahub.service.ScreenPeekNotifier
import me.rerere.rikkahub.service.assistantRoleState
import me.rerere.rikkahub.service.isShizukuWakeReady
import me.rerere.rikkahub.service.isWakeAccessibilityFallbackEnabled
import me.rerere.rikkahub.service.requestDefaultAssistantRole
import me.rerere.rikkahub.service.requestShizukuWakePermission
import me.rerere.rikkahub.service.shouldAutoListenOnWake
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupScope
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceLabel
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.PermissionNotification
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.NotificationUtil
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.utils.toLocalDateTime
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

private val UPDATE_PAUSE_DAY_OPTIONS = listOf(7, 14, 21)
private const val MILLIS_PER_DAY = 24 * 60 * 60 * 1_000L

internal fun CardGroupScope.wakeAutoListenItem(context: Context, preference: MutableState<Boolean>, hasAsr: Boolean) {
    switchItem(
        checked = shouldAutoListenOnWake(preference.value, hasAsr),
        onCheckedChange = { enabled ->
            if (enabled && !hasAsr) {
                Toast.makeText(context, R.string.assistant_wake_asr_setup, Toast.LENGTH_SHORT).show()
            } else {
                FloatingWakePrefs.setAutoListenOnWake(context, enabled)
                preference.value = enabled
            }
        },
        headlineContent = { Text(stringResource(R.string.assistant_wake_auto_listen)) },
        supportingContent = {
            Text(stringResource(if (hasAsr) R.string.assistant_wake_auto_listen_desc else R.string.assistant_wake_auto_listen_no_asr))
        },
    )
}

@Composable
fun SettingPreferencesNotificationPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    var displaySetting by remember(settings) { mutableStateOf(settings.displaySetting) }
    var showUpdatePauseDialog by remember { mutableStateOf(false) }
    var selectedUpdatePauseDays by remember { mutableStateOf(UPDATE_PAUSE_DAY_OPTIONS.first()) }

    fun updateDisplaySetting(setting: DisplaySetting) {
        displaySetting = setting
        vm.updateSettings { it.copy(displaySetting = setting) }
    }

    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val updateChecksEnabled =
        displaySetting.updateCheckDisabledUntilEpochMillis <= System.currentTimeMillis()

    val permissionState = rememberPermissionState(
        permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setOf(
            PermissionNotification
        ) else emptySet(),
    )
    PermissionManager(permissionState = permissionState)

    val context = LocalContext.current
    var canDrawOverlays by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var ignoringBatteryOptimizations by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    var canPostPromotedNotifications by remember {
        mutableStateOf(NotificationUtil.canPostPromotedNotifications(context))
    }
    var companionConfig by remember { mutableStateOf(CompanionDanmakuConfig.load(context)) }
    var screenPeekHidden by remember { mutableStateOf(ScreenPeekNotifier.isQuickEntryHidden(context)) }

    // MOD r18.6: 组合键小窗
    val conversationRepository: ConversationRepository = koinInject()
    val currentAssistantId = settings.getCurrentAssistant().id
    val conversations by remember(currentAssistantId) {
        conversationRepository.getConversationsOfAssistant(currentAssistantId)
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    var wakeShortcutEnabled by remember { mutableStateOf(FloatingWakePrefs.isEnabled(context)) }
    var wakeCustomId by remember { mutableStateOf(FloatingWakePrefs.customConversationId(context)) }
    var showWakeConversationDialog by remember { mutableStateOf(false) }
    var wakeShizukuReady by remember { mutableStateOf(isShizukuWakeReady()) }
    var wakeAccessibilityOn by remember { mutableStateOf(isWakeAccessibilityFallbackEnabled(context)) }
    var wakeAssistantRole by remember { mutableStateOf(assistantRoleState(context)) }
    val wakeAutoListen = remember { mutableStateOf(FloatingWakePrefs.isAutoListenOnWake(context)) }
    var morningBriefingEnabled by remember { mutableStateOf(WakePrefs.morningBriefingEnabled(context)) }
    var morningBriefingFeedsRaw by remember {
        mutableStateOf(WakePrefs.morningBriefingFeedUrls(context).joinToString("\n"))
    }

    // 从系统设置页授权回来后刷新
    LifecycleResumeEffect(Unit) {
        canDrawOverlays = Settings.canDrawOverlays(context)
        ignoringBatteryOptimizations = isIgnoringBatteryOptimizations(context)
        canPostPromotedNotifications = NotificationUtil.canPostPromotedNotifications(context)
        wakeShizukuReady = isShizukuWakeReady()
        wakeAccessibilityOn = isWakeAccessibilityFallbackEnabled(context)
        wakeAssistantRole = assistantRoleState(context)
        wakeAutoListen.value = FloatingWakePrefs.isAutoListenOnWake(context)
        morningBriefingEnabled = WakePrefs.morningBriefingEnabled(context)
        morningBriefingFeedsRaw = WakePrefs.morningBriefingFeedUrls(context).joinToString("\n")
        onPauseOrDispose {}
    }

    fun requestOverlayPermission() {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${context.packageName}".toUri())
        )
    }

    fun requestLiveUpdatePermission() {
        if (!NotificationUtil.openLiveUpdateSettings(context)) {
            Toast.makeText(
                context,
                R.string.setting_display_page_live_update_notification_permission_desc,
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = {
                    Text(stringResource(R.string.setting_page_preferences_notification))
                },
                navigationIcon = {
                    BackButton()
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor
    ) { contentPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding + PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Play 版由商店负责更新，不提供更新提醒
            if (!BuildConfig.IS_PLAY_STORE) {
                item {
                    CardGroup {
                        item(
                            onClick = {
                                selectedUpdatePauseDays = UPDATE_PAUSE_DAY_OPTIONS.first()
                                showUpdatePauseDialog = true
                            },
                            headlineContent = { Text(stringResource(R.string.setting_display_page_show_updates_title)) },
                            supportingContent = {
                                Text(
                                    if (updateChecksEnabled) {
                                        stringResource(R.string.setting_update_reminder_enabled)
                                    } else {
                                        stringResource(
                                            R.string.setting_update_reminder_paused_until,
                                            Instant.ofEpochMilli(displaySetting.updateCheckDisabledUntilEpochMillis)
                                                .toLocalDateTime(),
                                        )
                                    }
                                )
                            },
                            trailingContent = {
                                Icon(HugeIcons.ArrowRight01, contentDescription = null)
                            },
                        )
                    }
                }
            }
            item {
                CardGroup(title = { Text(stringResource(R.string.setting_page_preferences_notification_background_generation)) }) {
                    switchItem(
                        checked = displaySetting.enableNotificationOnMessageGeneration,
                        onCheckedChange = {
                            if (it && !permissionState.allPermissionsGranted) {
                                permissionState.requestPermissions()
                            }
                            updateDisplaySetting(displaySetting.copy(enableNotificationOnMessageGeneration = it))
                        },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_notification_message_generated_desc)) },
                        headlineContent = { Text(stringResource(R.string.setting_display_page_notification_message_generated)) },
                    )
                    if (displaySetting.enableNotificationOnMessageGeneration) {
                        switchItem(
                            checked = displaySetting.enableLiveUpdateNotification,
                            onCheckedChange = {
                                updateDisplaySetting(displaySetting.copy(enableLiveUpdateNotification = it))
                            },
                            supportingContent = { Text(stringResource(R.string.setting_display_page_live_update_notification_desc)) },
                            headlineContent = { Text(stringResource(R.string.setting_display_page_live_update_notification)) },
                        )
                        if (
                            displaySetting.enableLiveUpdateNotification &&
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
                            !canPostPromotedNotifications
                        ) {
                            item(
                                onClick = ::requestLiveUpdatePermission,
                                headlineContent = {
                                    Text(stringResource(R.string.setting_display_page_live_update_notification_permission))
                                },
                                supportingContent = {
                                    Text(stringResource(R.string.setting_display_page_live_update_notification_permission_desc))
                                },
                                trailingContent = {
                                    Icon(HugeIcons.ArrowRight01, contentDescription = null)
                                },
                            )
                        }
                    }
                    switchItem(
                        checked = displaySetting.enableFloatingChatWindow,
                        onCheckedChange = {
                            if (it && !canDrawOverlays) requestOverlayPermission()
                            updateDisplaySetting(displaySetting.copy(enableFloatingChatWindow = it))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_page_preferences_notification_floating_window_desc))
                        },
                        headlineContent = { Text(stringResource(R.string.setting_page_preferences_notification_floating_window)) },
                    )
                    if (displaySetting.enableFloatingChatWindow && !canDrawOverlays) {
                        item(
                            onClick = ::requestOverlayPermission,
                            headlineContent = { Text(stringResource(R.string.setting_page_preferences_notification_overlay_permission)) },
                            supportingContent = { Text(stringResource(R.string.setting_page_preferences_notification_overlay_permission_desc)) },
                            trailingContent = {
                                Icon(HugeIcons.ArrowRight01, contentDescription = null)
                            },
                        )
                    }
                    if (displaySetting.enableFloatingChatWindow) {
                        switchItem(
                            checked = wakeShortcutEnabled,
                            onCheckedChange = { enabled ->
                                wakeShortcutEnabled = enabled
                                FloatingWakePrefs.setEnabled(context, enabled)
                                if (enabled) {
                                    requestShizukuWakePermission()
                                    wakeShizukuReady = isShizukuWakeReady()
                                    wakeAccessibilityOn = isWakeAccessibilityFallbackEnabled(context)
                                }
                            },
                            supportingContent = {
                                Text(
                                    stringResource(R.string.setting_page_preferences_notification_wake_shortcut_desc) +
                                        "\n" + stringResource(
                                            R.string.setting_page_preferences_notification_wake_shortcut_status,
                                            stringResource(
                                                if (wakeShizukuReady) {
                                                    R.string.setting_page_preferences_notification_wake_shizuku_ready
                                                } else {
                                                    R.string.setting_page_preferences_notification_wake_shizuku_not_ready
                                                }
                                            ),
                                            stringResource(
                                                if (wakeAccessibilityOn) {
                                                    R.string.setting_page_preferences_notification_wake_accessibility_on
                                                } else {
                                                    R.string.setting_page_preferences_notification_wake_accessibility_off
                                                }
                                            ),
                                        )
                                )
                            },
                            headlineContent = { Text(stringResource(R.string.setting_page_preferences_notification_wake_shortcut)) },
                        )
                        val assistantOnClick: (() -> Unit)? = when (wakeAssistantRole) {
                            AssistantRoleState.AVAILABLE -> {
                                {
                                    if (!requestDefaultAssistantRole(context)) {
                                        Toast.makeText(
                                            context,
                                            R.string.setting_page_preferences_notification_wake_assistant_request_failed,
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                }
                            }
                            AssistantRoleState.HELD -> {
                                {
                                    runCatching {
                                        context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
                                    }.onFailure {
                                        Toast.makeText(
                                            context,
                                            R.string.setting_page_preferences_notification_wake_assistant_request_failed,
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                }
                            }
                            AssistantRoleState.UNSUPPORTED -> null
                        }
                        item(
                            onClick = assistantOnClick,
                            headlineContent = { Text(stringResource(R.string.setting_page_preferences_notification_wake_assistant)) },
                            supportingContent = {
                                Text(
                                    stringResource(
                                        when (wakeAssistantRole) {
                                            AssistantRoleState.AVAILABLE -> R.string.setting_page_preferences_notification_wake_assistant_available
                                            AssistantRoleState.HELD -> R.string.setting_page_preferences_notification_wake_assistant_held
                                            AssistantRoleState.UNSUPPORTED -> R.string.setting_page_preferences_notification_wake_assistant_unsupported
                                        }
                                    )
                                )
                            },
                            trailingContent = if (assistantOnClick != null) {
                                { Icon(HugeIcons.ArrowRight01, contentDescription = null) }
                            } else null,
                        )
                        item(
                            onClick = { showWakeConversationDialog = true },
                            headlineContent = { Text(stringResource(R.string.setting_page_preferences_notification_wake_conversation)) },
                            supportingContent = {
                                val customConversation = wakeCustomId?.let { id ->
                                    conversations.firstOrNull { it.id == id }
                                }
                                val label = when {
                                    wakeCustomId == null -> stringResource(R.string.setting_page_preferences_notification_wake_conversation_default)
                                    customConversation == null -> stringResource(R.string.setting_page_preferences_notification_wake_conversation_untitled)
                                    customConversation.title.isBlank() -> stringResource(R.string.setting_page_preferences_notification_wake_conversation_untitled)
                                    else -> customConversation.title
                                }
                                Text(label)
                            },
                            trailingContent = {
                                Icon(HugeIcons.ArrowRight01, contentDescription = null)
                            },
                        )
                    }
                    if (displaySetting.enableFloatingChatWindow || wakeAssistantRole == AssistantRoleState.HELD) {
                        wakeAutoListenItem(context, wakeAutoListen, settings.getSelectedASRProvider() != null)
                    }
                    switchItem(
                        checked = morningBriefingEnabled,
                        onCheckedChange = { enabled ->
                            morningBriefingEnabled = enabled
                            WakePrefs.setMorningBriefingEnabled(context, enabled)
                        },
                        headlineContent = { Text(stringResource(R.string.assistant_page_local_tools_morning_briefing_title)) },
                        supportingContent = { Text(stringResource(R.string.assistant_page_local_tools_morning_briefing_desc)) },
                    )
                    if (morningBriefingEnabled) {
                        formItem(
                            headlineContent = {
                                Text(stringResource(R.string.assistant_page_local_tools_morning_briefing_feeds_label))
                            },
                            supportingContent = {
                                Text(stringResource(R.string.assistant_page_local_tools_morning_briefing_feeds_desc))
                            },
                        ) {
                            OutlinedTextField(
                                value = morningBriefingFeedsRaw,
                                onValueChange = {
                                    morningBriefingFeedsRaw = it
                                    WakePrefs.setMorningBriefingFeedsRaw(context, it)
                                },
                                placeholder = {
                                    Text(stringResource(R.string.assistant_page_local_tools_morning_briefing_feeds_placeholder))
                                },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 2,
                                maxLines = 5,
                            )
                        }
                    }
                    item(
                        onClick = { openBatteryOptimizationSettings(context, ignoringBatteryOptimizations) },
                        headlineContent = { Text(stringResource(R.string.setting_page_preferences_notification_battery_optimization)) },
                        supportingContent = {
                            Text(
                                stringResource(
                                    if (ignoringBatteryOptimizations) {
                                        R.string.setting_page_preferences_notification_battery_optimization_on
                                    } else {
                                        R.string.setting_page_preferences_notification_battery_optimization_off
                                    }
                                )
                            )
                        },
                        trailingContent = {
                            Icon(HugeIcons.ArrowRight01, contentDescription = null)
                        },
                    )
                }
            }
            // MOD r16: AI 陪看弹幕（系统内录 + OCR + 视觉模型 + 透明弹幕层）
            item {
                CardGroup(title = { Text(stringResource(R.string.companion_danmaku_title)) }) {
                    item(
                        onClick = {
                            context.startActivity(Intent(context, CompanionDanmakuPermissionActivity::class.java))
                        },
                        headlineContent = { Text(stringResource(R.string.companion_danmaku_start)) },
                        supportingContent = { Text(stringResource(R.string.companion_danmaku_start_desc)) },
                        trailingContent = {
                            Icon(HugeIcons.ArrowRight01, contentDescription = null)
                        },
                    )
                    item {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.companion_danmaku_style),
                                style = MaterialTheme.typography.titleSmall,
                            )
                            ConnectedChoiceButtons(
                                options = CompanionDanmakuStyle.entries,
                                selected = companionConfig.style,
                                onSelect = { style ->
                                    companionConfig = companionConfig.copy(style = style)
                                    CompanionDanmakuConfig.save(context, companionConfig)
                                },
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ) { style, selected ->
                                ConnectedChoiceLabel(text = style.label, selected = selected)
                            }
                        }
                    }
                    item {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.companion_danmaku_density),
                                style = MaterialTheme.typography.titleSmall,
                            )
                            ConnectedChoiceButtons(
                                options = CompanionDanmakuDensity.entries,
                                selected = companionConfig.density,
                                onSelect = { density ->
                                    companionConfig = companionConfig.copy(density = density)
                                    CompanionDanmakuConfig.save(context, companionConfig)
                                },
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ) { density, selected ->
                                ConnectedChoiceLabel(text = density.label, selected = selected)
                            }
                        }
                    }
                    switchItem(
                        checked = !screenPeekHidden,
                        onCheckedChange = { visible ->
                            screenPeekHidden = !visible
                            if (visible) {
                                ScreenPeekNotifier.showQuickEntry(context, force = true)
                            } else {
                                ScreenPeekNotifier.hideQuickEntry(context)
                            }
                        },
                        headlineContent = { Text(stringResource(R.string.setting_page_preferences_notification_screen_peek)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_preferences_notification_screen_peek_desc)) },
                    )
                }
            }
        }
    }

    if (showUpdatePauseDialog) {
        AlertDialog(
            onDismissRequest = { showUpdatePauseDialog = false },
            title = { Text(stringResource(R.string.setting_update_reminder_pause_title)) },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Text(stringResource(R.string.setting_update_reminder_pause_description))
                    ConnectedChoiceButtons(
                        options = UPDATE_PAUSE_DAY_OPTIONS,
                        selected = selectedUpdatePauseDays,
                        onSelect = { selectedUpdatePauseDays = it },
                        // 对话框底色和默认的按钮底色一样，换一个能分开的
                        containerColor = MaterialTheme.colorScheme.surfaceBright,
                    ) { days, selected ->
                        ConnectedChoiceLabel(
                            text = stringResource(R.string.setting_update_reminder_pause_days, days),
                            selected = selected,
                        )
                    }
                    if (!updateChecksEnabled) {
                        TextButton(
                            onClick = {
                                updateDisplaySetting(
                                    displaySetting.copy(updateCheckDisabledUntilEpochMillis = 0L)
                                )
                                showUpdatePauseDialog = false
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.setting_update_reminder_resume_now))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        updateDisplaySetting(
                            displaySetting.copy(
                                updateCheckDisabledUntilEpochMillis =
                                    System.currentTimeMillis() + selectedUpdatePauseDays * MILLIS_PER_DAY,
                            )
                        )
                        showUpdatePauseDialog = false
                    }
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showUpdatePauseDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showWakeConversationDialog) {
        AlertDialog(
            onDismissRequest = { showWakeConversationDialog = false },
            title = { Text(stringResource(R.string.setting_page_preferences_notification_wake_conversation_dialog_title)) },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 380.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                FloatingWakePrefs.setCustomConversationId(context, null)
                                wakeCustomId = null
                                showWakeConversationDialog = false
                            }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = wakeCustomId == null, onClick = null)
                        Text(
                            text = stringResource(R.string.setting_page_preferences_notification_wake_conversation_dialog_default),
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                    if (conversations.isEmpty()) {
                        Text(
                            text = stringResource(R.string.setting_page_preferences_notification_wake_conversation_empty),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    }
                    conversations.take(80).forEach { conversation ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    FloatingWakePrefs.setCustomConversationId(context, conversation.id)
                                    wakeCustomId = conversation.id
                                    showWakeConversationDialog = false
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = wakeCustomId == conversation.id, onClick = null)
                            Text(
                                text = conversation.title.ifBlank {
                                    stringResource(R.string.setting_page_preferences_notification_wake_conversation_untitled)
                                },
                                modifier = Modifier.padding(start = 8.dp),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showWakeConversationDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean =
    context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true

/**
 * 还没加入白名单时，github 版直接弹出系统对话框；Play 版没有声明对应权限，打开系统的电池优化列表让用户自己找。
 * 已经加入时也打开列表，方便用户改回去。个别系统没有这些页面，退回应用详情页。
 */
@SuppressLint("BatteryLife")
private fun openBatteryOptimizationSettings(context: Context, ignoring: Boolean) {
    val intents = buildList {
        if (!ignoring && !BuildConfig.IS_PLAY_STORE) {
            add(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri())
            )
        }
        add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()))
    }
    for (intent in intents) {
        try {
            context.startActivity(intent)
            return
        } catch (_: ActivityNotFoundException) {
            // 换下一个
        }
    }
}
