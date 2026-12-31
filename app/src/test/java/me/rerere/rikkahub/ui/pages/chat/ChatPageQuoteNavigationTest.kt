package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class ChatPageQuoteNavigationTest {
    @Test
    fun `missing quote source returns a safe navigation miss`() {
        val existing = UIMessage.assistant("answer")
        val nodes = listOf(MessageNode.of(existing))

        assertEquals(-1, messageIndexForQuote(nodes, Uuid.random()))
    }

    @Test
    fun `trimmed source remains navigable from the saved quote snapshot`() {
        val trimmed = UIMessage.assistant("old context answer")
        val current = UIMessage.user("new turn")
        val nodes = listOf(MessageNode.of(trimmed), MessageNode.of(current))

        // Context trimming affects model visibility, while the persisted bubble
        // and its snapshot remain available for UI navigation.
        assertEquals(0, messageIndexForQuote(nodes, trimmed.id))
    }

    @Test
    fun `quote source resolves the selected message node`() {
        val existing = UIMessage.assistant("answer")
        val nodes = listOf(MessageNode.of(existing))

        assertEquals(0, messageIndexForQuote(nodes, existing.id))
    }
}
