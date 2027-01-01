package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.KeyRoulette
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.EOFException

class OpenAIStreamCallbackErrorTest {
    private val params = TextGenerationParams(model = Model(modelId = "test-model"))
    private val messages = listOf(UIMessage.user("hello"))

    @Test
    fun `chat completions propagates decoder EOF through callback flow`() {
        val api = ChatCompletionsAPI(emptySseClient(), fixedKeyRoulette())
        val setting = ProviderSetting.OpenAI(
            apiKey = "test-key",
            baseUrl = "https://example.com/v1",
        )

        val error = assertThrows(EOFException::class.java) {
            collect { api.streamText(setting, messages, params) }
        }

        assertEquals("Chat stream closed before [DONE] or finish_reason", error.message)
    }

    @Test
    fun `responses propagates decoder EOF through callback flow`() {
        val api = ResponseAPI(emptySseClient())
        val endpoint = ResponsesEndpoint(
            url = "https://example.com/v1/responses",
            configureRequest = {},
        )

        val error = assertThrows(EOFException::class.java) {
            collect { api.streamText(endpoint, messages, params) }
        }

        assertEquals("Response stream closed before a terminal event", error.message)
    }

    @Test
    fun `explicit decoder callback errors propagate through both OpenAI callback flows`() {
        val chat = ChatCompletionsAPI(
            sseClient("""{"error":{"message":"chat callback failed"}}"""),
            fixedKeyRoulette(),
        )
        val setting = ProviderSetting.OpenAI(
            apiKey = "test-key",
            baseUrl = "https://example.com/v1",
        )
        val chatError = assertThrows(HttpException::class.java) {
            collect { chat.streamText(setting, messages, params) }
        }
        assertEquals("chat callback failed", chatError.message)

        val responses = ResponseAPI(
            sseClient("""{"type":"error","message":"responses callback failed"}"""),
        )
        val endpoint = ResponsesEndpoint(
            url = "https://example.com/v1/responses",
            configureRequest = {},
        )
        val responsesError = assertThrows(HttpException::class.java) {
            collect { responses.streamText(endpoint, messages, params) }
        }
        assertEquals("responses callback failed", responsesError.message)
    }

    private fun collect(stream: suspend () -> Flow<StreamChunk>) = runBlocking {
        withTimeout(5_000) { stream().toList() }
    }

    private fun emptySseClient() = OkHttpClient.Builder()
        .addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_2)
                .code(200)
                .message("")
                .body("".toResponseBody("text/event-stream".toMediaType()))
                .build()
        }
        .build()

    private fun sseClient(data: String) = OkHttpClient.Builder()
        .addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_2)
                .code(200)
                .message("")
                .body("data: $data\n\n".toResponseBody("text/event-stream".toMediaType()))
                .build()
        }
        .build()

    private fun fixedKeyRoulette() = object : KeyRoulette {
        override fun next(keys: String, providerId: String): String = keys
    }
}
