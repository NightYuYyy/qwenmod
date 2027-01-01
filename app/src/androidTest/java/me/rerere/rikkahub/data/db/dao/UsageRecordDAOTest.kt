package me.rerere.rikkahub.data.db.dao

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.UsageRecordEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDateTime
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class UsageRecordDAOTest {
    private lateinit var database: AppDatabase
    private lateinit var dao: UsageRecordDAO

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java,
        ).openHelperFactory(RequerySQLiteOpenHelperFactory()).build()
        dao = database.usageRecordDao()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun requestsAreCountedPerLocalDayForTheSourceSinceTheStart() = runBlocking {
        insert("2026-08-11T23:00:00", "CHAT")
        insert("2026-08-12T00:30:00", "CHAT")
        insert("2026-08-12T23:59:00", "CHAT")
        insert("2026-08-12T12:00:00", "TITLE")
        insert("2026-08-13T08:00:00", "CHAT")

        val counts = dao.getRequestCountPerDay("CHAT", epochMillis("2026-08-12T00:00:00"))

        assertEquals(mapOf("2026-08-12" to 2, "2026-08-13" to 1), counts.associate { it.day to it.count })
    }

    @Test
    fun totalsKeepUnpricedRequestsOutOfCostSum() = runBlocking {
        dao.insert(
            UsageRecordEntity(
                createdAt = 1L,
                source = "CHAT",
                providerId = "p",
                modelId = "m",
                modelName = "m",
                assistantId = null,
                conversationId = "c",
                promptTokens = 10,
                completionTokens = 2,
                cachedTokens = 3,
                costMicros = 17,
                costCurrency = "USD",
            )
        )
        dao.insert(
            UsageRecordEntity(
                createdAt = 2L,
                source = "TITLE",
                providerId = "p",
                modelId = "m",
                modelName = "m",
                assistantId = null,
                conversationId = null,
                promptTokens = 4,
                completionTokens = 1,
                cachedTokens = 0,
            )
        )
        val totals = dao.getTotals()
        assertEquals(14L, totals.promptTokens)
        assertEquals(17L, totals.costMicros)
        assertEquals(1L, totals.unpricedCount)
    }

    @Test
    fun totalsExposeMixedCurrenciesWithoutPretendingTheyAreComparable() = runBlocking {
        dao.insert(
            UsageRecordEntity(
                createdAt = 1L, source = "CHAT", providerId = "p", modelId = "m", modelName = "m",
                assistantId = null, conversationId = "c", promptTokens = 1, completionTokens = 1,
                cachedTokens = 0, costMicros = 10, costCurrency = "CNY",
            )
        )
        dao.insert(
            UsageRecordEntity(
                createdAt = 2L, source = "CHAT", providerId = "p", modelId = "m", modelName = "m",
                assistantId = null, conversationId = "c", promptTokens = 1, completionTokens = 1,
                cachedTokens = 0, costMicros = 20, costCurrency = "USD",
            )
        )
        val totals = dao.getTotals()
        assertEquals(2L, totals.currencyCount)
        assertEquals(null, totals.costCurrency)
    }

    @Test
    fun messageUsageAggregatesChatRequestsAndKeepsUnpricedCount() = runBlocking {
        dao.insert(
            UsageRecordEntity(
                createdAt = 1L, source = "CHAT", providerId = "p", modelId = "m", modelName = "m",
                assistantId = null, conversationId = "c", messageId = "message", promptTokens = 10,
                completionTokens = 2, cachedTokens = 4, costMicros = 16, costCurrency = "USD",
            )
        )
        dao.insert(
            UsageRecordEntity(
                createdAt = 2L, source = "CHAT", providerId = "p", modelId = "m", modelName = "m",
                assistantId = null, conversationId = "c", messageId = "message", promptTokens = 3,
                completionTokens = 1, cachedTokens = 0,
            )
        )
        dao.insert(
            UsageRecordEntity(
                createdAt = 3L, source = "TITLE", providerId = "p", modelId = "m", modelName = "m",
                assistantId = null, conversationId = "c", messageId = "message", promptTokens = 100,
                completionTokens = 100, cachedTokens = 0, costMicros = 99, costCurrency = "USD",
            )
        )

        val totals = dao.getMessageUsage("message")
        assertEquals(13L, totals.promptTokens)
        assertEquals(3L, totals.completionTokens)
        assertEquals(16L, totals.costMicros)
        assertEquals(1L, totals.unpricedCount)
        assertEquals(2L, totals.requestCount)
        assertEquals("USD", totals.costCurrency)
    }

    @Test
    fun regeneratedReplyObservesOnlyItsOwnLateUsageAndPriceSnapshot() = runBlocking {
        val original = UsageRecordEntity(
            createdAt = 1L, source = "CHAT", providerId = "p", modelId = "m", modelName = "model",
            assistantId = null, conversationId = "c", messageId = "original",
            promptTokens = 10, completionTokens = 2, cachedTokens = 4,
            costMicros = 16, costCurrency = "USD", inputPriceMicros = 1_000_000,
            cachedPriceMicros = 250_000, outputPriceMicros = 2_000_000, priceMultiplierMicros = 1_500_000,
        )
        dao.insert(original)
        val free = original.copy(
            createdAt = 2L,
            messageId = "regenerated",
            costMicros = 0,
            costCurrency = "CNY",
            priceMultiplierMicros = 0,
        )
        val observed = withTimeout(10_000) {
            dao.observeMessageUsage("regenerated")
                .onEach { if (it.requestCount == 0L) dao.insert(free) }
                .first { it.requestCount > 0L }
        }

        assertEquals(1L, observed.requestCount)
        assertEquals("CNY", observed.costCurrency)
        assertEquals(0L, observed.costMicros)
        assertEquals(0L, observed.unpricedCount)
        assertEquals(0L, dao.observeMessageCostRows("regenerated").first().single().multiplierMicros)
        val previous = dao.getMessageCostRows("original").single()
        assertEquals("USD", previous.costCurrency)
        assertEquals(16L, previous.costMicros)
        assertEquals(250_000L, previous.cachedPriceMicros)
        assertEquals(1_500_000L, previous.multiplierMicros)
    }

    private suspend fun insert(localDateTime: String, source: String) {
        dao.insert(
            UsageRecordEntity(
                createdAt = epochMillis(localDateTime),
                source = source,
                providerId = null,
                modelId = null,
                modelName = null,
                assistantId = null,
                conversationId = null,
                promptTokens = 10,
                completionTokens = 1,
                cachedTokens = 0,
            )
        )
    }

    private fun epochMillis(localDateTime: String): Long =
        LocalDateTime.parse(localDateTime).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
}
