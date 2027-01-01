package me.rerere.rikkahub.data.db.migrations

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.UsageRecordEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Migration_35_36_Test {
    private val testDb = "migration-35-36-test"
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @get:Rule
    val helper = MigrationTestHelper(
        instrumentation,
        AppDatabase::class.java,
        emptyList(),
        RequerySQLiteOpenHelperFactory(),
    )

    @Test
    fun legacyUsageRemainsUnpricedAlongsideFreeRequests() = runBlocking {
        helper.createDatabase(testDb, 35).use { db ->
            db.execSQL(
                "INSERT INTO usage_record (created_at, source, model_id, prompt_tokens, completion_tokens, cached_tokens) " +
                    "VALUES (1, 'CHAT', 'm', 10, 2, 4)"
            )
        }
        helper.runMigrationsAndValidate(testDb, 36, true).close()

        // Reopen with the generated database to verify the exported schema identity as well.
        val database = Room.databaseBuilder(instrumentation.targetContext, AppDatabase::class.java, testDb)
            .openHelperFactory(RequerySQLiteOpenHelperFactory())
            .build()
        try {
            val dao = database.usageRecordDao()
            val legacy = dao.getTotals()
            assertEquals(10L, legacy.promptTokens)
            assertEquals(2L, legacy.completionTokens)
            assertEquals(4L, legacy.cachedTokens)
            assertEquals(1L, legacy.unpricedCount)
            assertEquals(0L, legacy.costMicros)
            assertEquals(0L, legacy.currencyCount)
            assertNull(legacy.costCurrency)

            dao.insert(
                UsageRecordEntity(
                    createdAt = 2L, source = "CHAT", providerId = "p", modelId = "m", modelName = "model",
                    assistantId = null, conversationId = null, promptTokens = 1, completionTokens = 1,
                    cachedTokens = 0, costMicros = 0, costCurrency = "USD",
                )
            )
            val combined = dao.getTotals()
            assertEquals(2L, combined.requestCount)
            assertEquals(1L, combined.unpricedCount)
            assertEquals(0L, combined.costMicros)
            assertEquals(1L, combined.currencyCount)
            assertEquals("USD", combined.costCurrency)
            assertEquals(1L, dao.getTotalsByModel(0).single().unpricedCount)
            assertEquals(1L, dao.getTotalsBySource(0).single().currencyCount)
            assertEquals("USD", dao.getTotalsByBucket("%Y-%m-%d", 0).single().costCurrency)
        } finally {
            database.close()
        }
    }
}
