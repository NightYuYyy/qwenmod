package me.rerere.rikkahub.service

import kotlin.uuid.Uuid

/** The event that caused a notification to be emitted. */
internal enum class NotificationKind {
    COMPLETION,
    ERROR,
    APPROVAL,
    TEST,
    PAYMENT,
    PASSWORD,
    VERIFICATION,
    ALARM,
    REMINDER,
}

/** The alert level selected by [NotificationSilencePolicy]. */
internal enum class NotificationSilence {
    /** The event must retain its normal, attention-seeking alert. */
    LOUD,

    /** The event is delivered through the low-importance silent channel. */
    SILENT,

    /** A regular completion notification is used because silence is unsafe. */
    NORMAL,
}

/**
 * A small immutable presence value used by the policy. The coordinator keeps the richer
 * snapshot, while this value deliberately contains only the inputs needed by the pure policy.
 */
internal data class NotificationPresence(
    val conversationId: Uuid? = null,
    val revision: Long = 0L,
    val timestampMillis: Long = 0L,
    val reachable: Boolean = false,
)

/**
 * Presence published by [AssistantOverlayCoordinator]. Revision and timestamp make a snapshot
 * self-describing, so a callback captured for an older overlay cannot be reused for a new chat.
 */
internal data class NotificationPresenceSnapshot(
    val conversationId: Uuid? = null,
    val revision: Long = 0L,
    val timestampMillis: Long = 0L,
    val visible: Boolean = false,
    val attached: Boolean = false,
    val systemAudible: Boolean = false,
) {
    val reachable: Boolean get() = visible && attached && conversationId != null

    fun toPolicyPresence(): NotificationPresence = NotificationPresence(
        conversationId = conversationId,
        revision = revision,
        timestampMillis = timestampMillis,
        reachable = reachable,
    )

    companion object {
        val Empty = NotificationPresenceSnapshot()
    }
}

/**
 * Decide whether a notification may be quiet. Only a completed response can be quiet. Every
 * other kind stays loud even when an assistant is visible, audible, or attached to the same chat.
 */
@Suppress("FunctionName")
internal fun NotificationSilencePolicy(
    kind: NotificationKind,
    presence: NotificationPresence,
    systemAudible: Boolean,
    sameConversation: Boolean,
): NotificationSilence = when {
    kind != NotificationKind.COMPLETION -> NotificationSilence.LOUD
    presence.reachable && systemAudible && sameConversation -> NotificationSilence.SILENT
    else -> NotificationSilence.NORMAL
}

