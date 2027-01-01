package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.UsageRecordEntity

@Dao
interface UsageRecordDAO {
    @Insert
    suspend fun insert(record: UsageRecordEntity)

    @Query(
        "SELECT COALESCE(SUM(prompt_tokens), 0) AS promptTokens, " +
            "COALESCE(SUM(completion_tokens), 0) AS completionTokens, " +
            "COALESCE(SUM(cached_tokens), 0) AS cachedTokens, " +
            "COALESCE(SUM(cost_micros), 0) AS costMicros, " +
            "COALESCE(SUM(CASE WHEN cost_micros IS NULL THEN 1 ELSE 0 END), 0) AS unpricedCount, " +
            "COUNT(*) AS requestCount, " +
            "CASE WHEN COUNT(DISTINCT cost_currency) = 1 THEN MIN(cost_currency) ELSE NULL END AS costCurrency, " +
            "COUNT(DISTINCT cost_currency) AS currencyCount " +
            "FROM usage_record WHERE created_at >= :since"
    )
    suspend fun getTotals(since: Long = 0): UsageTotals

    /** 按本地时间分桶汇总，[format] 是 strftime 格式，比如按天用 `%Y-%m-%d`、按月用 `%Y-%m` */
    @Query(
        "SELECT strftime(:format, created_at / 1000, 'unixepoch', 'localtime') AS bucket, " +
            "SUM(prompt_tokens) AS promptTokens, SUM(completion_tokens) AS completionTokens, " +
            "SUM(cached_tokens) AS cachedTokens, COALESCE(SUM(cost_micros), 0) AS costMicros, " +
            "COALESCE(SUM(CASE WHEN cost_micros IS NULL THEN 1 ELSE 0 END), 0) AS unpricedCount, " +
            "CASE WHEN COUNT(DISTINCT cost_currency) = 1 THEN MIN(cost_currency) ELSE NULL END AS costCurrency, " +
            "COUNT(DISTINCT cost_currency) AS currencyCount " +
            "FROM usage_record WHERE created_at >= :since GROUP BY bucket ORDER BY bucket"
    )
    suspend fun getTotalsByBucket(format: String, since: Long): List<UsageBucket>

    /** 每天（本地日期 `yyyy-MM-dd`）某类请求的次数 */
    @Query(
        "SELECT strftime('%Y-%m-%d', created_at / 1000, 'unixepoch', 'localtime') AS day, COUNT(*) AS count " +
            "FROM usage_record WHERE source = :source AND created_at >= :since GROUP BY day"
    )
    suspend fun getRequestCountPerDay(source: String, since: Long): List<DayCount>

    // 回填的旧记录可能只有 model_id 没有 model_name，按 model_id 归并，名称取任意一条非空的
    @Query(
        "SELECT model_id AS modelId, MAX(model_name) AS modelName, " +
            "SUM(prompt_tokens) AS promptTokens, SUM(completion_tokens) AS completionTokens, " +
            "SUM(cached_tokens) AS cachedTokens, COALESCE(SUM(cost_micros), 0) AS costMicros, " +
            "COALESCE(SUM(CASE WHEN cost_micros IS NULL THEN 1 ELSE 0 END), 0) AS unpricedCount, " +
            "CASE WHEN COUNT(DISTINCT cost_currency) = 1 THEN MIN(cost_currency) ELSE NULL END AS costCurrency, " +
            "COUNT(DISTINCT cost_currency) AS currencyCount " +
            "FROM usage_record WHERE created_at >= :since " +
            "GROUP BY COALESCE(model_id, model_name) " +
            "ORDER BY SUM(prompt_tokens + completion_tokens) DESC"
    )
    suspend fun getTotalsByModel(since: Long): List<ModelUsage>

    @Query(
        "SELECT source, SUM(prompt_tokens) AS promptTokens, SUM(completion_tokens) AS completionTokens, " +
            "SUM(cached_tokens) AS cachedTokens, COALESCE(SUM(cost_micros), 0) AS costMicros, " +
            "COALESCE(SUM(CASE WHEN cost_micros IS NULL THEN 1 ELSE 0 END), 0) AS unpricedCount, " +
            "CASE WHEN COUNT(DISTINCT cost_currency) = 1 THEN MIN(cost_currency) ELSE NULL END AS costCurrency, " +
            "COUNT(DISTINCT cost_currency) AS currencyCount " +
            "FROM usage_record WHERE created_at >= :since " +
            "GROUP BY source ORDER BY SUM(prompt_tokens + completion_tokens) DESC"
    )
    suspend fun getTotalsBySource(since: Long): List<SourceUsage>

    @Query(
        "SELECT COALESCE(SUM(prompt_tokens), 0) AS promptTokens, " +
            "COALESCE(SUM(completion_tokens), 0) AS completionTokens, " +
            "COALESCE(SUM(cached_tokens), 0) AS cachedTokens, " +
            "COALESCE(SUM(cost_micros), 0) AS costMicros, " +
            "COALESCE(SUM(CASE WHEN cost_micros IS NULL THEN 1 ELSE 0 END), 0) AS unpricedCount, " +
            "COUNT(*) AS requestCount, CASE WHEN COUNT(DISTINCT cost_currency) = 1 THEN MIN(cost_currency) ELSE NULL END AS costCurrency, " +
            "COUNT(DISTINCT cost_currency) AS currencyCount " +
            "FROM usage_record WHERE message_id = :messageId AND source = 'CHAT'"
    )
    suspend fun getMessageUsage(messageId: String): UsageTotals

    /** Room invalidates this query whenever a matching usage row is inserted. */
    @Query(
        "SELECT COALESCE(SUM(prompt_tokens), 0) AS promptTokens, " +
            "COALESCE(SUM(completion_tokens), 0) AS completionTokens, " +
            "COALESCE(SUM(cached_tokens), 0) AS cachedTokens, " +
            "COALESCE(SUM(cost_micros), 0) AS costMicros, " +
            "COALESCE(SUM(CASE WHEN cost_micros IS NULL THEN 1 ELSE 0 END), 0) AS unpricedCount, " +
            "COUNT(*) AS requestCount, CASE WHEN COUNT(DISTINCT cost_currency) = 1 THEN MIN(cost_currency) ELSE NULL END AS costCurrency, " +
            "COUNT(DISTINCT cost_currency) AS currencyCount " +
            "FROM usage_record WHERE message_id = :messageId AND source = 'CHAT'"
    )
    fun observeMessageUsage(messageId: String): Flow<UsageTotals>

    @Query(
        "SELECT prompt_tokens AS promptTokens, completion_tokens AS completionTokens, cached_tokens AS cachedTokens, " +
            "cost_micros AS costMicros, cost_currency AS costCurrency, input_price_micros AS inputPriceMicros, " +
            "cached_price_micros AS cachedPriceMicros, output_price_micros AS outputPriceMicros, " +
            "price_multiplier_micros AS multiplierMicros " +
            "FROM usage_record WHERE message_id = :messageId AND source = 'CHAT' ORDER BY id"
    )
    suspend fun getMessageCostRows(messageId: String): List<UsageCostRow>

    @Query(
        "SELECT prompt_tokens AS promptTokens, completion_tokens AS completionTokens, cached_tokens AS cachedTokens, " +
            "cost_micros AS costMicros, cost_currency AS costCurrency, input_price_micros AS inputPriceMicros, " +
            "cached_price_micros AS cachedPriceMicros, output_price_micros AS outputPriceMicros, " +
            "price_multiplier_micros AS multiplierMicros " +
            "FROM usage_record WHERE message_id = :messageId AND source = 'CHAT' ORDER BY id"
    )
    fun observeMessageCostRows(messageId: String): Flow<List<UsageCostRow>>
}

data class UsageTotals(
    val promptTokens: Long = 0,
    val completionTokens: Long = 0,
    val cachedTokens: Long = 0,
    val costMicros: Long = 0,
    val unpricedCount: Long = 0,
    val requestCount: Long = 0,
    val costCurrency: String? = null,
    val currencyCount: Long = 0,
)

data class DayCount(
    val day: String,
    val count: Int,
)

data class UsageCostRow(
    val promptTokens: Int,
    val completionTokens: Int,
    val cachedTokens: Int,
    val costMicros: Long?,
    val costCurrency: String?,
    val inputPriceMicros: Long?,
    val cachedPriceMicros: Long?,
    val outputPriceMicros: Long?,
    val multiplierMicros: Long?,
)

data class UsageBucket(
    val bucket: String,
    val promptTokens: Long,
    val completionTokens: Long,
    val cachedTokens: Long,
    val costMicros: Long = 0,
    val unpricedCount: Long = 0,
    val costCurrency: String? = null,
    val currencyCount: Long = 0,
)

data class ModelUsage(
    val modelId: String?,
    val modelName: String?,
    val promptTokens: Long,
    val completionTokens: Long,
    val cachedTokens: Long,
    val costMicros: Long = 0,
    val unpricedCount: Long = 0,
    val costCurrency: String? = null,
    val currencyCount: Long = 0,
)

data class SourceUsage(
    val source: String,
    val promptTokens: Long,
    val completionTokens: Long,
    val cachedTokens: Long,
    val costMicros: Long = 0,
    val unpricedCount: Long = 0,
    val costCurrency: String? = null,
    val currencyCount: Long = 0,
)
