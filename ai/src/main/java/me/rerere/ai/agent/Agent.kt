package me.rerere.ai.agent

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.channelFlow
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/**
 * 一次 agent 运行的输入。
 *
 * [messages] 的最后一条是助手消息时，从它继续：先处理它上面还没执行的工具调用（比如审批之后），
 * 再请求模型；否则新建一条助手消息。一次运行只产出这一条助手消息，其余消息只读，不会被改写。
 */
data class AgentRequest(
    val provider: Provider<ProviderSetting>,
    val providerSetting: ProviderSetting,
    val messages: List<UIMessage>,
    /** Stable ID used to associate all requests in this run with one chat message. */
    val messageId: Uuid? = null,
    /**
     * 当前能用的工具，声明给模型、审批判断和执行都只看它，运行中途可以增减
     *
     * 运行开始时和每次请求模型之前各取一次，取到的这份用到下一次请求为止：
     * 同一批工具执行中途补入的，要等下一步声明给模型之后才能调用，不会绕过审批
     *
     * 防死胡同保护停用工具之后不再取，当作一个工具都没有
     */
    val tools: () -> List<Tool> = { emptyList() },
    val stream: Boolean = true,
    /** 最多请求模型的次数 */
    val maxSteps: Int = 256,
    val retry: RetryPolicy = RetryPolicy.NONE,
)

/** 调用方在循环各个节点上的介入点 */
interface AgentHooks {
    /**
     * 每次请求模型之前调用，返回这一步实际发出的消息和参数，系统提示词、上下文裁剪、输入转换都在这里做。
     *
     * [messages] 是历史加上本轮的助手消息；第一步还没有内容时不包含它。
     * 返回的 [StepRequest.params] 里的 tools 不会被使用，总是换成 [AgentRequest.tools] 这时的结果（防死胡同保护停用工具之后是空的），
     * 要增减工具只能改那里
     */
    suspend fun prepareStep(messages: List<UIMessage>): StepRequest

    /**
     * 生成过程中每次发出更新之前调用，返回值只用于这一次 [AgentEvent.MessageUpdated]，不会写回循环内部。
     * 适合 think 标签这类要边生成边展示、等这一步结束才真正处理的转换；[newPartsFrom] 的含义同 [finishStep]。
     */
    suspend fun previewStep(message: UIMessage, newPartsFrom: Int): UIMessage = message

    /**
     * 每一步生成结束、执行工具之前调用，返回值作为这一步的结果。
     *
     * 下标 [newPartsFrom] 及之后的 part 是这一步新生成的；之前的来自更早的步骤，已经处理过一次。
     */
    suspend fun finishStep(message: UIMessage, newPartsFrom: Int): UIMessage = message

    /**
     * MOD r38: 工具路由自愈。返回 true 时撤回刚生成的这一步（保留更早步骤）并重试一次；
     * 要换用别的工具，在返回之前改好 [AgentRequest.tools]；[activeTools] 是这一步声明给模型的工具
     *
     * 默认不介入；只在非最终回答步骤调用，调用方需自行保证每轮最多一次。
     */
    suspend fun recoverStep(
        message: UIMessage,
        base: UIMessage,
        activeTools: List<Tool>,
    ): Boolean = false

    /** MOD r40: 模型调用了当前步骤用不了的工具，返回错误结果前留一条可观测记录；[activeTools] 是判断时用的那份工具 */
    suspend fun onToolCallDropped(toolName: String, activeTools: List<Tool>, reason: ToolCallDropReason) {}

    /**
     * 请求模型之前、[prepareStep] 之前调用，返回要追加到本轮助手消息末尾的 part，通常是 [UIMessagePart.Notice]。
     *
     * 只在轮到模型回复时调用：新的一轮开始时，一批工具执行完之后，或消息以通知结尾时；续写已有的回复时不调用，
     * 否则追加的内容会变成新的一轮。返回的 part 会立即写回消息，调用方取出后应当不再重复返回。
     */
    suspend fun pendingParts(): List<UIMessagePart> = emptyList()

    /**
     * 一批工具执行完、再次请求模型之前调用，返回 true 时以 [AgentFinishReason.Paused] 结束这次运行。
     *
     * 这时 [message] 上的工具调用都已经有结果，调用方可以在这里改写历史（比如压缩上下文）再开始下一次运行。
     */
    suspend fun shouldPause(message: UIMessage): Boolean = false

    /**
     * MOD r14: 任务运行期间用户插话时立即返回，用来取消正在进行的模型请求并尽快进入下一步。
     * 默认永远挂起（不打断），只有提供插话通道的调用方才覆写。
     */
    suspend fun awaitRedirect() {
        awaitCancellation()
    }

    /**
     * MOD r14: 每执行一个工具前调用。返回 true 表示有新的用户插话，剩余旧计划工具应跳过并交还模型重新决策。
     */
    suspend fun hasPendingInput(): Boolean = false

    /**
     * MOD r18: 本次运行返回终态前调用（等待审批不是终态，不调用）。
     * 上层在这里原子关闭插话接收入口，并把未被消费的插话确定地转成下一轮队首消息。
     */
    suspend fun sealPendingInput() {}
}

data class StepRequest(
    val messages: List<UIMessage>,
    val params: TextGenerationParams,
)

enum class ToolCallDropReason {
    /** 这一步没有声明过它，包括同一批里刚补入、还没来得及声明的 */
    NOT_DECLARED,

    /** 防死胡同保护已经停用全部工具，模型仍然发起调用 */
    TOOLS_DISABLED,
}

sealed interface AgentEvent {
    /** 本轮助手消息的最新内容，整次运行 id 不变 */
    data class MessageUpdated(val message: UIMessage) : AgentEvent

    /** 请求失败，即将重试；之后再收到 [MessageUpdated] 说明重试的请求已经返回内容 */
    data class Retrying(val attempt: RetryAttempt) : AgentEvent

    /** 运行结束，总是最后一个事件；出错时直接抛出异常，不会发出这个事件 */
    data class Finished(val message: UIMessage, val reason: AgentFinishReason) : AgentEvent
}

sealed interface AgentFinishReason {
    /** 模型最后一步没有再调用工具 */
    data object Completed : AgentFinishReason

    /** 有工具在等待用户审批；写入审批结果后，用这条消息再运行一次即可继续 */
    data class AwaitingApproval(val toolCallIds: Set<String>) : AgentFinishReason

    /** [AgentHooks.shouldPause] 要求停下：工具都已经执行，模型还没有回复；再运行一次即可继续 */
    data object Paused : AgentFinishReason

    /** 达到 [AgentRequest.maxSteps]，最后一步调用的工具已经执行，但模型还没有回复 */
    data object StepLimitReached : AgentFinishReason
}

/**
 * 运行 agent 循环：请求模型 → 执行工具 → 再请求模型，直到模型不再调用工具、有工具需要审批、调用方要求暂停或达到步数上限。
 *
 * 工具按调用顺序逐个执行，有任意一个需要审批时，同一批的工具都等审批后再一起执行。
 * 返回的 Flow 不切换调度器，Provider 请求和工具执行都在收集方的上下文里运行，需要时由调用方 flowOn。
 * 取消时直接抛出，最后一个 [AgentEvent.MessageUpdated] 就是取消前的状态，已经执行完的工具结果都在里面。
 */
// MOD r14.1: 插话打断把模型请求放进了子协程，过程中 preview/Retrying 事件会从子协程发出。
// 普通 flow 的 collector 不允许并发/跨协程 emit（会抛 Flow invariant is violated），改用 channelFlow + send，
// 它的发送端本来就是并发安全的，下游收集到的仍是同一组 AgentEvent。
fun runAgent(request: AgentRequest, hooks: AgentHooks): Flow<AgentEvent> = channelFlow {
    require(request.maxSteps > 0) { "maxSteps must be positive" }
    val collector = object : FlowCollector<AgentEvent> {
        override suspend fun emit(value: AgentEvent) {
            send(value)
        }
    }
    AgentLoop(request, hooks, collector).run()
}
