package me.rerere.rikkahub.data.ai.transformers

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.pebbletemplates.pebble.PebbleEngine
import io.pebbletemplates.pebble.loader.Loader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.withQuoteAnchor
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Reader
import java.io.StringReader
import kotlin.uuid.Uuid

class TemplateTransformerQuoteTest {
    @Test
    fun `quote anchor remains transformed by the message template`() = runBlocking {
        val loader = object : Loader<String> {
            override fun getReader(templateName: String?): Reader = StringReader("[{{ role }}] {{ message }}")
            override fun setCharset(charset: String?) = Unit
            override fun setPrefix(prefix: String?) = Unit
            override fun setSuffix(suffix: String?) = Unit
            override fun resolveRelativePath(relativePath: String?, anchorPath: String?): String? = relativePath
            override fun createCacheKey(templateName: String?): String? = templateName
            override fun resourceExists(templateName: String?): Boolean = true
        }
        val engine = PebbleEngine.Builder().loader(loader).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val transformer = TemplateTransformer(engine, SettingsStore(EmptyPreferencesDataStore(), scope))
        val assistant = Assistant(id = Uuid.random(), messageTemplate = "[{{ role }}] {{ message }}")
        val anchored = UIMessage.user("follow up").copy(
            quote = MessageQuote(Uuid.random(), quotedText = "answer"),
        ).withQuoteAnchor()

        assertFalse(anchored.isSynthetic)
        val transformed = transformer.transform(
            TransformerContext(
                context = ContextWrapper(null),
                model = Model(),
                assistant = assistant,
                settings = Settings(),
            ),
            listOf(anchored),
        ).single()

        assertEquals(null, transformed.quote)
        assertTrue(transformed.toText().startsWith("[user] Quote from the previous assistant"))
        assertTrue(transformed.toText().contains("follow up"))
    }

    @Test
    fun `quoted steer notice uses the user template before notice expansion`() = runBlocking {
        val loader = object : Loader<String> {
            override fun getReader(templateName: String?): Reader = StringReader("[{{ role }}] {{ message }}")
            override fun setCharset(charset: String?) = Unit
            override fun setPrefix(prefix: String?) = Unit
            override fun setSuffix(suffix: String?) = Unit
            override fun resolveRelativePath(relativePath: String?, anchorPath: String?): String? = relativePath
            override fun createCacheKey(templateName: String?): String? = templateName
            override fun resourceExists(templateName: String?): Boolean = true
        }
        val engine = PebbleEngine.Builder().loader(loader).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val transformer = TemplateTransformer(engine, SettingsStore(EmptyPreferencesDataStore(), scope))
        val assistant = Assistant(id = Uuid.random(), messageTemplate = "[{{ role }}] {{ message }}")
        val source = UIMessage.assistant("answer")
        val quote = MessageQuote(source.id, quotedText = source.toText())
        val steer = UIMessage(
            role = me.rerere.ai.core.MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Notice(
                    title = "steer",
                    text = quote.anchorText("continue"),
                    metadata = buildJsonObject { put("steer", "true") },
                )
            ),
        )

        val transformed = transformer.transform(
            TransformerContext(
                context = ContextWrapper(null),
                model = Model(),
                assistant = assistant,
                settings = Settings(),
            ),
            listOf(steer),
        ).single().parts.single() as UIMessagePart.Notice

        assertTrue(transformed.text.startsWith("[user] Quote from the previous assistant"))
        assertTrue(transformed.text.contains("> answer"))
        assertTrue(transformed.text.contains("continue"))
    }

    private class EmptyPreferencesDataStore : DataStore<Preferences> {
        override val data: Flow<Preferences> = flowOf(emptyPreferences())

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(emptyPreferences())
    }
}
