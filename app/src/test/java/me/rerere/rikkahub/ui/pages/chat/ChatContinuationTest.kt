package me.rerere.rikkahub.ui.pages.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatContinuationTest {
    private val prompt = "Continue from where the previous reply stopped without repeating it."

    @Test
    fun `empty draft is filled without sending`() {
        assertEquals(
            ContinuationDraftDecision.FILL,
            continuationDraftDecision("", hasOtherParts = false, prompt = prompt),
        )
    }

    @Test
    fun `non-empty draft requires confirmation before append`() {
        assertEquals(
            ContinuationDraftDecision.CONFIRM_APPEND,
            continuationDraftDecision("my own instruction", hasOtherParts = false, prompt = prompt),
        )
    }

    @Test
    fun `attachment-only draft requires confirmation before append`() {
        assertEquals(
            ContinuationDraftDecision.CONFIRM_APPEND,
            continuationDraftDecision("", hasOtherParts = true, prompt = prompt),
        )
    }

    @Test
    fun `existing continuation prompt is not duplicated`() {
        assertEquals(
            ContinuationDraftDecision.ALREADY_PRESENT,
            continuationDraftDecision("prefix\n$prompt", hasOtherParts = false, prompt = prompt),
        )
    }
}
