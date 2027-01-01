package me.rerere.ai.provider.providers.openai

import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatCompletionsStreamDecoderImageTest {
    private fun imageEvent(vararg urls: String): String {
        val images = urls.joinToString(",") { url ->
            """{"type":"image_url","image_url":{"url":"$url"}}"""
        }
        return """{"id":"r1","choices":[{"index":0,"delta":{"content":null,"images":[$images]},"finish_reason":null}]}"""
    }

    private fun decode(vararg events: String): List<StreamChunk> {
        val decoder = ChatCompletionsStreamDecoder()
        val chunks = mutableListOf<StreamChunk>()
        events.forEach { chunks += decoder.accept(SseEvent(data = it)).chunks }
        chunks += decoder.accept(SseEvent(data = "[DONE]")).chunks
        chunks += decoder.onClosed()
        return chunks
    }

    @Test
    fun `two images in one event become two separate image parts`() {
        val chunks = decode(
            imageEvent("data:image/png;base64,AAA", "data:image/jpeg;base64,BBB")
        )

        val starts = chunks.filterIsInstance<StreamChunk.ImageStart>()
        val deltas = chunks.filterIsInstance<StreamChunk.ImageDelta>()
        assertEquals(2, starts.size)
        assertEquals(2, deltas.size)
        assertEquals(2, starts.map { it.id }.toSet().size)
        assertEquals("AAA", deltas[0].data)
        assertEquals("BBB", deltas[1].data)
        assertEquals(starts[0].id, deltas[0].id)
        assertEquals(starts[1].id, deltas[1].id)

        val firstEndIndex = chunks.indexOfFirst {
            it is StreamChunk.ImageEnd && it.id == starts[0].id
        }
        val secondStartIndex = chunks.indexOf(starts[1])
        assertTrue("first image must close before second starts", firstEndIndex in 0 until secondStartIndex)
    }

    @Test
    fun `two images in separate events are not concatenated`() {
        val chunks = decode(
            imageEvent("data:image/png;base64,AAA"),
            imageEvent("data:image/png;base64,BBB"),
        )

        val starts = chunks.filterIsInstance<StreamChunk.ImageStart>()
        val deltas = chunks.filterIsInstance<StreamChunk.ImageDelta>()
        assertEquals(2, starts.size)
        assertEquals(listOf("AAA", "BBB"), deltas.map { it.data })
        assertEquals(2, starts.map { it.id }.toSet().size)
        assertEquals(2, chunks.filterIsInstance<StreamChunk.ImageEnd>().size)
    }
}
