package me.rerere.rikkahub.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import kotlin.uuid.Uuid

/** Owns runtime sessions; loading and message dispatch belong to ChatService, persistence goes through [ConversationStore]. */
class ConversationSessionManager(
    private val scope: CoroutineScope,
    private val store: ConversationStore,
    private val createInitialConversation: (Uuid) -> Conversation,
    private val onGenerationFinished: (ConversationSession, Throwable?) -> Unit,
    // 会话没有页面引用也不在生成，被回收了
    private val onSessionRemoved: (Uuid) -> Unit = {},
) {
    private val lock = Any()
    private val sessions = MutableStateFlow<Map<Uuid, ConversationSession>>(emptyMap())

    fun get(conversationId: Uuid): ConversationSession? = sessions.value[conversationId]

    fun snapshot(): List<ConversationSession> = sessions.value.values.toList()

    fun getOrCreate(conversationId: Uuid): ConversationSession = synchronized(lock) {
        get(conversationId)?.let { return it }
        lateinit var session: ConversationSession
        session = ConversationSession(
            id = conversationId,
            initial = createInitialConversation(conversationId),
            scope = scope,
            store = store,
            onIdle = { removeIfIdle(session) },
            onGenerationFinished = { id, cause ->
                if (get(id) === session) onGenerationFinished(session, cause)
            },
        )
        // Publish the actual registry, so collectors never observe a version before insertion.
        sessions.value = sessions.value + (conversationId to session)
        session
    }

    fun acquire(conversationId: Uuid): ConversationSession = synchronized(lock) {
        getOrCreate(conversationId).also { it.acquire() }
    }

    fun release(conversationId: Uuid) {
        get(conversationId)?.release()
    }

    suspend fun <T> withSession(
        conversationId: Uuid,
        block: suspend (ConversationSession) -> T,
    ): T {
        val session = acquire(conversationId)
        try {
            return block(session)
        } finally {
            session.release()
        }
    }

    fun launchWithSession(
        conversationId: Uuid,
        block: suspend (ConversationSession) -> Unit,
    ): Job = scope.launch { withSession(conversationId, block) }

    internal fun removeIfIdle(session: ConversationSession) {
        val removed = synchronized(lock) {
            if (get(session.id) !== session || session.isInUse) return
            sessions.value = sessions.value - session.id
            session
        }
        // Job completion can call back into the registry; never hold its lock during cleanup.
        removed.cleanup()
        onSessionRemoved(removed.id)
    }

    fun cleanup() {
        val removed = synchronized(lock) {
            snapshot().also { sessions.value = emptyMap() }
        }
        removed.forEach { it.cleanup() }
    }

    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation> =
        getOrCreate(conversationId).state

    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> =
        getOrCreate(conversationId).processingStatus

    fun getReplyMessageIdFlow(conversationId: Uuid): StateFlow<Uuid?> =
        getOrCreate(conversationId).replyMessageId

    fun getGenerationStartedAtFlow(conversationId: Uuid): StateFlow<Long?> =
        getOrCreate(conversationId).generationStartedAt

    fun getInboxFlow(conversationId: Uuid): StateFlow<InboxState> =
        getOrCreate(conversationId).inbox.state

    fun getGenerationJobStateFlow(conversationId: Uuid): Flow<Job?> =
        sessions.map { it[conversationId] }.distinctUntilChanged().flatMapLatest { session ->
            session?.generationJob ?: flowOf(null)
        }

    fun getActivityFlow(conversationId: Uuid): Flow<SessionActivity?> =
        sessions.map { it[conversationId] }.distinctUntilChanged().flatMapLatest { session ->
            session?.activity ?: flowOf(null)
        }

    fun getSteerGateFlow(conversationId: Uuid): Flow<Boolean> =
        sessions.map { it[conversationId] }.distinctUntilChanged().flatMapLatest { session ->
            session?.steerGateOpen ?: flowOf(false)
        }

    fun getConversationJobs(): Flow<Map<Uuid, Job?>> = jobs(ConversationSession::generationJob)

    fun getFloatingTrackableJobs(): Flow<Map<Uuid, Job>> = jobs(ConversationSession::backgroundTrackableJob)

    /** 正在等待用户审批/回答的会话，即使没有生成任务也要让悬浮球显示出来 */
    fun getAwaitingApprovalConversations(): Flow<Set<Uuid>> = sessions.flatMapLatest { current ->
        if (current.isEmpty()) {
            flowOf(emptySet())
        } else {
            combine(current.values.map { session ->
                session.state.map { conversation ->
                    session.id.takeIf { conversation.isAwaitingToolApproval }
                }.distinctUntilChanged()
            }) { ids ->
                ids.filterNotNull().toSet()
            }
        }
    }

    private fun jobs(slot: (ConversationSession) -> StateFlow<Job?>): Flow<Map<Uuid, Job>> = sessions.flatMapLatest { current ->
        if (current.isEmpty()) {
            flowOf(emptyMap())
        } else {
            combine(current.values.map { session ->
                slot(session).map { job -> job?.let { session.id to it } }
            }) { pairs ->
                pairs.filterNotNull().toMap()
            }
        }
    }
}
