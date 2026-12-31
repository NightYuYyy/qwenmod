package me.rerere.rikkahub.service

import android.app.Application
import android.app.NotificationManager
import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.data.ai.tools.local.PHONE_USE_TOOL_NAME
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.utils.NotificationUtil
import kotlin.uuid.Uuid
import java.util.concurrent.atomic.AtomicLong

/** 悬浮窗要显示的会话，[expanded] 为 true 时展开成面板；[focusRequestId] 非 0 时本次展开自动拉起输入法（每次唤起用新 id，保证同会话再次唤起也能触发） */
data class FloatingChatWindow(
    val conversationId: Uuid,
    val expanded: Boolean,
    val focusRequestId: Long = 0,
)

/**
 * 决定后台悬浮窗显示哪个会话、是否展开，不涉及窗口本身。
 *
 * 只在开关打开、应用在后台时工作：切到后台时正在生成的会话，以及之后开始生成的会话成为目标；
 * 助手自己的回合和在助手里批准的任务，等助手离开后才算开始；
 * 生成结束后继续显示，方便直接回复推进，用户关掉后等下一个开始生成的会话。
 * 在有可用 Live Update / 流体云能力的设备上，生成期间先隐藏自动出现的气泡，由流体云/灵动岛展示进度；
 * 只有 Live Update 真正发布成功后才会隐藏，避免刚退出应用时两者都不显示。
 * 任务结束后再显示带“完成”状态的悬浮球；等待工具审批/回答时也始终显示悬浮球。
 * 手动展开的小窗和 Phone Use 自动展开不受影响。
 * 在不支持 Live Update 的设备上保持全程显示悬浮球。
 * 用了 Phone Use 的一轮结束时自动展开成面板。
 * 回到前台时全部重置，在应用里看着生成完的会话，切到后台不会再弹出来。
 */
class ChatFloatingTracker(
    private val context: Application,
    appScope: AppScope,
    lazyChatService: Lazy<ChatService>,
    private val settingsStore: SettingsStore,
    private val liveUpdateStatus: LiveUpdateStatus,
) {
    // 只在后台用到，进程启动时不急着创建 ChatService
    private val chatService by lazyChatService

    // 启动时当作在前台，不为后台启动的进程创建 ChatService；助手移交回合时由 [syncForeground] 校准
    private val isForeground = MutableStateFlow(true)
    private val actions = MutableSharedFlow<Action>(extraBufferCapacity = 8)

    // r18.6: 组合键手动唤起的小窗。优先于后台生成状态，收起/关闭只影响这一路
    private val manual = MutableStateFlow<ManualWindow?>(null)
    private val focusRequestCounter = AtomicLong(0)

    private val enabledFlow = settingsStore.settingsFlow
        .map { it.displaySetting.enableFloatingChatWindow }
        .distinctUntilChanged()

    private val backgroundWindow: Flow<FloatingChatWindow?> = combine(enabledFlow, isForeground) { enabled, foreground ->
        enabled && !foreground
    }
        .distinctUntilChanged()
        .flatMapLatest { active -> if (active) trackInBackground() else flowOf(null) }

    val window: StateFlow<FloatingChatWindow?> = combine(enabledFlow, backgroundWindow, manual) { enabled, bg, manualWindow ->
        when {
            !enabled -> null
            manualWindow != null -> FloatingChatWindow(
                manualWindow.conversationId,
                manualWindow.expanded,
                manualWindow.focusRequestId,
            )
            else -> bg
        }
    }
        .distinctUntilChanged()
        .stateIn(appScope, SharingStarted.Eagerly, null)

    init {
        appScope.launch {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_START -> {
                            isForeground.value = true
                            // 打开应用本身（比如点了小窗的“打开对话”）后不再让手动小窗盖在自己界面上
                            manual.value = null
                        }
                        Lifecycle.Event.ON_STOP -> isForeground.value = false
                        else -> {}
                    }
                }
            )
        }
        // 持有目标会话的引用，悬浮窗显示期间会话不会因为没有页面打开而被回收；换会话或不再显示时释放
        appScope.launch {
            window.map { it?.conversationId }.distinctUntilChanged().collectLatest { id ->
                if (id == null) return@collectLatest
                chatService.addConversationReference(id)
                try {
                    awaitCancellation()
                } finally {
                    chatService.removeConversationReference(id)
                }
            }
        }
    }

    /** 助手窗口不是 Activity，进程没开过界面时等不到 ON_STOP，移交回合时按实际状态校准一次 */
    fun syncForeground() {
        isForeground.value = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }

    /** r18.6: 主动弹出手动小窗，直接展开到指定会话；r18.7: 展开后自动拉起输入法 */
    fun wake(conversationId: Uuid) {
        manual.value = ManualWindow(
            conversationId,
            expanded = true,
            focusRequestId = focusRequestCounter.incrementAndGet(),
        )
    }

    fun expand() {
        val current = manual.value
        if (current != null) {
            manual.value = current.copy(
                expanded = true,
                focusRequestId = focusRequestCounter.incrementAndGet(),
            )
        } else {
            actions.tryEmit(Action.ExpandFocus(focusRequestCounter.incrementAndGet()))
        }
    }

    fun collapse() {
        val current = manual.value
        if (current != null) {
            manual.value = current.copy(expanded = false, focusRequestId = 0)
        } else {
            actions.tryEmit(Action.Collapse)
        }
    }

    /** 关掉悬浮窗，等下一个开始生成的会话 */
    fun dismiss() {
        val current = manual.value
        if (current != null) {
            manual.value = null
        } else {
            actions.tryEmit(Action.Dismiss)
        }
    }

    private data class ManualWindow(
        val conversationId: Uuid,
        val expanded: Boolean,
        val focusRequestId: Long = 0,
    )

    // 每次切到后台从头开始，这时已经在生成或等待审批的会话也算刚开始
    private fun trackInBackground(): Flow<FloatingChatWindow?> =
        merge(
            combine(
                chatService.getFloatingTrackableJobs(),
                chatService.getAwaitingApprovalConversations(),
            ) { jobs, awaitingApproval ->
                Action.JobsChanged(jobs.keys, awaitingApproval)
            },
            actions,
            liveUpdateStatus.conversationId.map { Action.LiveUpdateChanged(it) },
        )
            .scan(TrackingState()) { state, action ->
                state.reduce(
                    action,
                    suppressBubbleWhileGenerating = isLiveUpdateActive(),
                    expandWhenFinished = ::usedPhoneUse,
                )
            }
            .map { it.window }

    /**
     * 当前设备/设置是否真的会展示 Android 16 标准 Live Update。
     * 一切条件都满足时才在生成期间隐藏悬浮球；不满足则继续全程显示悬浮球。
     */
    private fun isLiveUpdateActive(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) return false
        val displaySetting = settingsStore.settingsFlow.value.displaySetting
        if (!displaySetting.enableNotificationOnMessageGeneration) return false
        if (!displaySetting.enableLiveUpdateNotification) return false
        if (!NotificationUtil.hasNotificationPermission(context)) return false
        if (!NotificationUtil.canPostPromotedNotifications(context)) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return true
        val channel = runCatching {
            manager.getNotificationChannel(CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID)
        }.getOrNull()
        return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    // 生成结束时本轮的回复还留着，下一轮开始才清掉
    private fun usedPhoneUse(conversationId: Uuid): Boolean {
        val replyId = chatService.getReplyMessageIdFlow(conversationId).value ?: return false
        return chatService.getConversationFlow(conversationId).value.messageNodes.any { node ->
            node.messages.any { message ->
                message.id == replyId && message.getTools().any { it.toolName == PHONE_USE_TOOL_NAME }
            }
        }
    }

    internal sealed interface Action {
        data class JobsChanged(
            val running: Set<Uuid>,
            val awaitingApproval: Set<Uuid> = emptySet(),
        ) : Action
        data class LiveUpdateChanged(val conversationId: Uuid?) : Action
        data object Expand : Action
        data class ExpandFocus(val focusRequestId: Long) : Action
        data object Collapse : Action
        data object Dismiss : Action
    }

    // 状态转移是纯函数，单测直接覆盖
    internal data class TrackingState(
        val running: Set<Uuid> = emptySet(),
        val awaitingApproval: Set<Uuid> = emptySet(),
        val target: Uuid? = null,
        val expanded: Boolean = false,
        val focusRequestId: Long = 0,
        val suppressBubbleWhileGenerating: Boolean = false,
        val liveUpdateConversationId: Uuid? = null,
    ) {
        val window: FloatingChatWindow?
            get() {
                val target = target ?: return null
                // 生成中且未展开、且 Live Update 已为该会话成功发布时才隐藏悬浮球；
                // 等待审批/回答时始终显示悬浮球；任务结束后恢复完成态悬浮球。
                if (
                    !expanded &&
                    suppressBubbleWhileGenerating &&
                    target in running &&
                    target !in awaitingApproval &&
                    liveUpdateConversationId == target
                ) {
                    return null
                }
                return FloatingChatWindow(target, expanded, focusRequestId)
            }

        /**
         * [expandWhenFinished] 决定目标会话这一轮结束时要不要自动展开面板。
         * Phone Use 的轮次停下来（做完、出错、等审批或等回答）时用户正看着别的应用，结果或要处理的事直接展开给他看；
         * 普通聊天不展开，切出去做别的事时不被打断。
         * [suppressBubbleWhileGenerating] 为 true 表示当前会展示 Live Update，生成中隐藏自动气泡。
         */
        fun reduce(
            action: Action,
            suppressBubbleWhileGenerating: Boolean = false,
            expandWhenFinished: (Uuid) -> Boolean = { false },
        ): TrackingState {
            val updated = when (action) {
                is Action.JobsChanged -> {
                    // 同时开始的会话任取一个；新出现的待审批会话优先成为目标
                    val started = (action.running - running).lastOrNull()
                    val newlyAwaiting = (action.awaitingApproval - awaitingApproval).lastOrNull()
                    val finished = target?.takeIf { started == null && it in running && it !in action.running }
                    val newTarget = newlyAwaiting ?: started ?: target
                    val newExpanded = expanded || (finished != null && expandWhenFinished(finished))
                    copy(
                        running = action.running,
                        awaitingApproval = action.awaitingApproval,
                        target = newTarget,
                        expanded = newExpanded,
                        focusRequestId = if (newTarget != target || !newExpanded) 0 else focusRequestId,
                    )
                }

                is Action.LiveUpdateChanged -> copy(liveUpdateConversationId = action.conversationId)
                Action.Expand -> copy(expanded = target != null, focusRequestId = 0)
                is Action.ExpandFocus -> copy(
                    expanded = target != null,
                    focusRequestId = if (target != null) action.focusRequestId else 0,
                )
                Action.Collapse -> copy(expanded = false, focusRequestId = 0)
                Action.Dismiss -> copy(target = null, expanded = false, focusRequestId = 0)
            }
            return updated.copy(suppressBubbleWhileGenerating = suppressBubbleWhileGenerating)
        }
    }
}
