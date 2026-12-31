package me.rerere.rikkahub.service

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid

data class VoiceOverlaySessionState(
    val sessionToken: Any,
    val conversationId: Uuid? = null,
    val minimized: Boolean = false,
)

data class VoiceCoordinatorState(
    val activeSession: VoiceOverlaySessionState? = null,
    val captureHideCount: Int = 0,
) {
    val capturingOverlayScreen: Boolean get() = captureHideCount > 0
}

/** Only the current native wake may publish a conversation or a change of tier. */
class AssistantOverlayCoordinator(
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    private val _state = MutableStateFlow(VoiceCoordinatorState())
    val state: StateFlow<VoiceCoordinatorState> = _state.asStateFlow()
    private val revision = AtomicLong(0L)
    private val _notificationPresence = MutableStateFlow(NotificationPresenceSnapshot.Empty)
    val notificationPresence: StateFlow<NotificationPresenceSnapshot> = _notificationPresence.asStateFlow()

    fun onVoiceSessionShown(sessionToken: Any, conversationId: Uuid? = null, minimized: Boolean = false) {
        _state.update { it.copy(activeSession = VoiceOverlaySessionState(sessionToken, conversationId, minimized)) }
        publishPresence(
            sessionToken = sessionToken,
            conversationId = conversationId,
            visible = !minimized,
            attached = conversationId != null,
            // A visible overlay is itself a verified user-facing route. The value can be revoked
            // by a playback/permission owner through onVoiceSessionAudibilityChanged.
            systemAudible = conversationId != null,
        )
    }

    fun onVoiceSessionConversationBound(sessionToken: Any, conversationId: Uuid) {
        _state.update { state ->
            val session = state.activeSession
            if (session?.sessionToken === sessionToken) state.copy(activeSession = session.copy(conversationId = conversationId))
            else state
        }
        val session = _state.value.activeSession?.takeIf { it.sessionToken === sessionToken } ?: return
        publishPresence(
            sessionToken = sessionToken,
            conversationId = conversationId,
            visible = !session.minimized,
            attached = true,
            systemAudible = true,
        )
    }

    fun onVoiceSessionMinimizedChanged(sessionToken: Any, minimized: Boolean) {
        _state.update { state ->
            val session = state.activeSession
            if (session?.sessionToken === sessionToken) state.copy(activeSession = session.copy(minimized = minimized))
            else state
        }
        val session = _state.value.activeSession?.takeIf { it.sessionToken === sessionToken } ?: return
        publishPresence(
            sessionToken = sessionToken,
            conversationId = session.conversationId,
            visible = !minimized,
            attached = session.conversationId != null,
            systemAudible = _notificationPresence.value.systemAudible,
        )
    }

    /** Publish a verified system-audibility result for the currently attached voice session. */
    fun onVoiceSessionAudibilityChanged(sessionToken: Any, systemAudible: Boolean) {
        val session = _state.value.activeSession?.takeIf { it.sessionToken === sessionToken } ?: return
        publishPresence(
            sessionToken = sessionToken,
            conversationId = session.conversationId,
            visible = !session.minimized,
            attached = session.conversationId != null,
            systemAudible = systemAudible,
        )
    }

    fun onVoiceSessionHidden(sessionToken: Any) {
        val ownsSession = _state.value.activeSession?.sessionToken === sessionToken
        if (!ownsSession) return
        _state.update { it.copy(activeSession = null) }
        _notificationPresence.value = NotificationPresenceSnapshot(
            revision = revision.incrementAndGet(),
            timestampMillis = nowMillis(),
        )
    }

    /** Return whether [snapshot] still describes the active overlay and conversation. */
    fun isCurrentPresence(snapshot: NotificationPresenceSnapshot): Boolean {
        val current = _notificationPresence.value
        return current.revision == snapshot.revision &&
            current.conversationId == snapshot.conversationId &&
            current.reachable == snapshot.reachable
    }

    private fun publishPresence(
        sessionToken: Any,
        conversationId: Uuid?,
        visible: Boolean,
        attached: Boolean,
        systemAudible: Boolean,
    ) {
        if (_state.value.activeSession?.sessionToken !== sessionToken) return
        _notificationPresence.value = NotificationPresenceSnapshot(
            conversationId = conversationId,
            revision = revision.incrementAndGet(),
            timestampMillis = nowMillis(),
            visible = visible,
            attached = attached,
            systemAudible = systemAudible,
        )
    }

    internal fun screenHidden(acting: StateFlow<Boolean>, picking: StateFlow<Boolean>) = combine(
        state.map { it.capturingOverlayScreen }.distinctUntilChanged(), acting, picking,
    ) { _, _, _ ->
        // The other owner may have acquired a lease before this collector drains a release.
        state.value.capturingOverlayScreen || acting.value || picking.value
    }.distinctUntilChanged()

    internal suspend fun <T> withCaptureHidden(block: suspend () -> T): T {
        beginCaptureHide()
        return try {
            block()
        } finally {
            endCaptureHide()
        }
    }

    fun beginCaptureHide() = _state.update { it.copy(captureHideCount = it.captureHideCount + 1) }

    fun endCaptureHide() = _state.update {
        check(it.captureHideCount > 0) { "Unbalanced overlay capture" }
        it.copy(captureHideCount = it.captureHideCount - 1)
    }
}
