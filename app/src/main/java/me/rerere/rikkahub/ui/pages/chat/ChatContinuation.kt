package me.rerere.rikkahub.ui.pages.chat

internal enum class ContinuationDraftDecision {
    FILL,
    CONFIRM_APPEND,
    ALREADY_PRESENT,
}

internal fun continuationDraftDecision(
    text: String,
    hasOtherParts: Boolean,
    prompt: String,
): ContinuationDraftDecision = when {
    text.isBlank() && !hasOtherParts -> ContinuationDraftDecision.FILL
    text.contains(prompt) -> ContinuationDraftDecision.ALREADY_PRESENT
    else -> ContinuationDraftDecision.CONFIRM_APPEND
}
