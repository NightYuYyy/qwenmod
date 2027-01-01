package me.rerere.rikkahub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ReplyTargetTest {
    private val user = UIMessage.user("do it")
    private val stopped = UIMessage.assistant("half of the answer")
    private val pausedCard = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Notice(title = "paused", text = "task paused")),
    )

    @Test
    fun `regenerating an assistant message right after another one opens a branch on its own node`() {
        val conversation = conversationOf(user, stopped, pausedCard)
        val pausedNode = conversation.messageNodes[2].id

        val target = replyTargetOf(conversation, regenerateNodeId = pausedNode)

        assertEquals(pausedNode, target.nodeId)
        assertNull("Must start a new reply instead of continuing the stopped one", target.continuedMessageId)
        // 请求不能以助手消息结尾，否则不支持预填充的模型会报错
        assertEquals(listOf(user), target.history)
    }

    @Test
    fun `regenerating a reply to a user message keeps the history before it`() {
        val conversation = conversationOf(user, stopped)
        val replyNode = conversation.messageNodes[1].id

        val target = replyTargetOf(conversation, regenerateNodeId = replyNode)

        assertEquals(replyNode, target.nodeId)
        assertEquals(listOf(user), target.history)
    }

    @Test
    fun `regenerated branches have separate stable usage ids on the same node`() {
        val conversation = conversationOf(user, stopped)
        val nodeId = conversation.messageNodes.last().id
        val first = replyTargetOf(conversation, regenerateNodeId = nodeId)
        val second = replyTargetOf(conversation, regenerateNodeId = nodeId)

        assertEquals(first.nodeId, second.nodeId)
        assertNotEquals(stopped.id, first.replyMessageId)
        val id = first.replyMessageId
        assertNotEquals(id, second.replyMessageId)
        assertEquals(id, first.replyMessageId)
    }

    @Test
    fun `regenerating with only assistant messages before it is refused instead of sending nothing`() {
        val greeting = UIMessage.assistant("hello, I am your assistant")
        val conversation = conversationOf(greeting, stopped)

        val error = runCatching { replyTargetOf(conversation, regenerateNodeId = conversation.messageNodes[1].id) }

        assertTrue(error.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun `regeneration is refused up front when only assistant messages come before it`() {
        val greeting = UIMessage.assistant("hello, I am your assistant")
        val conversation = conversationOf(greeting, stopped, user, pausedCard)

        assertFalse(conversation.canRegenerate(greeting.id))
        assertFalse(conversation.canRegenerate(stopped.id))
        assertTrue(conversation.canRegenerate(user.id))
        assertTrue(conversation.canRegenerate(pausedCard.id))
    }

    @Test
    fun `continuing a turn writes into the trailing assistant message`() {
        val conversation = conversationOf(user, stopped)

        val target = replyTargetOf(conversation, regenerateNodeId = null)

        assertEquals(conversation.messageNodes[1].id, target.nodeId)
        assertEquals(stopped.id, target.continuedMessageId)
        assertEquals(stopped.id, target.replyMessageId)
        assertEquals(listOf(user, stopped), target.history)
    }

    @Test
    fun `continuing after approval sends every message of the branch`() {
        val answered = UIMessage.assistant("first part of the answer")
        val awaiting = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "call-1",
                    toolName = "write_file",
                    input = "{}",
                    approvalState = ToolApprovalState.Approved,
                ),
            ),
        )
        val conversation = conversationOf(user, answered, awaiting)

        val target = replyTargetOf(conversation, regenerateNodeId = null)

        assertEquals(listOf(user, answered, awaiting), target.history)
        assertEquals(awaiting.id, target.continuedMessageId)
    }

    @Test
    fun `a turn after a user message gets a new node`() {
        val conversation = conversationOf(user)

        val target = replyTargetOf(conversation, regenerateNodeId = null)

        assertNull(target.continuedMessageId)
        assertEquals(listOf(user), target.history)
        assertEquals(false, conversation.messageNodes.any { it.id == target.nodeId })
    }

    private fun conversationOf(vararg messages: UIMessage) =
        Conversation.ofId(Uuid.random()).copy(messageNodes = messages.map { it.toMessageNode() })
}
