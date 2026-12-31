package me.rerere.rikkahub.data.ai.tools.local

import android.content.ContextWrapper
import android.content.pm.PackageManager
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.health.HealthConnectSyncOutcome
import me.rerere.rikkahub.health.MealNutritionEntry
import me.rerere.rikkahub.health.NutritionHealthSyncer
import me.rerere.rikkahub.health.NutritionLedger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

class NutritionHealthToolTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val fixedClock = Clock.fixed(Instant.parse("2026-12-30T04:30:00Z"), ZoneId.of("Asia/Shanghai"))

    private fun createContext(filesRoot: File) = object : ContextWrapper(null) {
        override fun getFilesDir(): File = filesRoot
        override fun checkSelfPermission(permission: String): Int = PackageManager.PERMISSION_DENIED
    }

    private suspend fun executeJson(tool: me.rerere.ai.core.Tool, args: JsonObject): JsonObject {
        val part = tool.execute(args).single() as UIMessagePart.Text
        return Json.parseToJsonElement(part.text).jsonObject
    }

    @Test
    fun endToEndLogQueryExportDeleteWithLocalFallbackWhenHealthConnectUnavailable() = runTest {
        val context = createContext(tempFolder.root)
        // Use default ledger & default syncer wired from Context (filesDir/nutrition_health + < API 34 fallback)
        val tool = buildNutritionHealthTool(
            context = context,
            clockProvider = { fixedClock },
        )
        assertEquals("nutrition_health", tool.name)

        // 1) log_meal (breakfast via dishes array + ISO timestamp)
        val logBreakfast = executeJson(
            tool,
            buildJsonObject {
                put("action", "log_meal")
                put("meal_type", "breakfast")
                put("timestamp", "2026-12-30T08:10:00+08:00")
                put("dishes", JsonArray(listOf(JsonPrimitive("全麦吐司 2片"), JsonPrimitive("煎蛋"), JsonPrimitive("无糖豆浆"))))
                put("calories_kcal", 410.0)
                put("protein_g", 22.5)
                put("carbs_g", 44.0)
                put("fat_g", 14.0)
                put("fiber_g", 5.5)
                put("sugar_g", 3.0)
                put("sodium_mg", 460.0)
                put("notes", "餐食照片估算")
            },
        )
        assertEquals("saved_to_local_ledger", logBreakfast["status"]?.jsonPrimitive?.content)
        assertTrue(logBreakfast["saved_to_local_ledger"]!!.jsonPrimitive.boolean)
        assertFalse(logBreakfast["health_connect_synced"]!!.jsonPrimitive.boolean)
        val breakfastId = logBreakfast["entry_id"]!!.jsonPrimitive.content
        assertTrue(File(tempFolder.root, "nutrition_health/ledger.json").exists())

        // 2) log_meal (lunch via string summary + default timestamp from clock)
        val logLunch = executeJson(
            tool,
            buildJsonObject {
                put("action", "log_meal")
                put("meal_type", "lunch")
                put("dishes", "牛肉面, 凉拌黄瓜")
                put("calories_kcal", 690.0)
                put("protein_g", 35.5)
                put("carbs_g", 82.0)
                put("fat_g", 21.0)
                put("sodium_mg", 1120.0)
            },
        )
        val lunchId = logLunch["entry_id"]!!.jsonPrimitive.content
        assertFalse(logLunch["health_connect_synced"]!!.jsonPrimitive.boolean)

        // 3) query_summary for 2026-12-30
        val summary = executeJson(
            tool,
            buildJsonObject {
                put("action", "query_summary")
                put("date", "2026-12-30")
            },
        )
        assertEquals(2, summary["total_meals"]!!.jsonPrimitive.int)
        val totals = summary["totals"]!!.jsonObject
        assertEquals(1100.0, totals["calories_kcal"]!!.jsonPrimitive.double, 0.001)
        assertEquals(58.0, totals["protein_g"]!!.jsonPrimitive.double, 0.001)
        assertEquals(126.0, totals["carbs_g"]!!.jsonPrimitive.double, 0.001)
        assertEquals(35.0, totals["fat_g"]!!.jsonPrimitive.double, 0.001)
        assertEquals(5.5, totals["fiber_g"]!!.jsonPrimitive.double, 0.001)
        assertEquals(1580.0, totals["sodium_mg"]!!.jsonPrimitive.double, 0.001)
        assertEquals(2, summary["entries"]!!.jsonArray.size)
        assertEquals(1, summary["daily_summaries"]!!.jsonArray.size)

        // 4) export CSV & Markdown
        val csvExport = executeJson(
            tool,
            buildJsonObject {
                put("action", "export")
                put("format", "csv")
            },
        )
        val csvPath = csvExport["export_path"]!!.jsonPrimitive.content
        val csvContent = csvExport["content"]!!.jsonPrimitive.content
        assertTrue(csvPath.endsWith("nutrition_export.csv"))
        assertEquals("nutrition_health", File(csvPath).parentFile?.name)
        assertEquals(2, csvExport["entry_count"]!!.jsonPrimitive.int)
        assertEquals(csvContent, File(csvPath).readText(Charsets.UTF_8))
        assertTrue(csvContent.contains("全麦吐司 2片, 煎蛋, 无糖豆浆"))

        val mdExport = executeJson(
            tool,
            buildJsonObject {
                put("action", "export")
                put("format", "markdown")
                put("start_date", "2026-12-30")
                put("end_date", "2026-12-30")
            },
        )
        val mdPath = mdExport["export_path"]!!.jsonPrimitive.content
        val mdContent = mdExport["content"]!!.jsonPrimitive.content
        assertTrue(mdPath.endsWith("nutrition_export.md"))
        assertEquals("nutrition_health", File(mdPath).parentFile?.name)
        assertEquals(mdContent, File(mdPath).readText(Charsets.UTF_8))
        assertTrue(mdContent.contains("牛肉面, 凉拌黄瓜"))

        // 5) delete_entry for user correction / QA teardown
        val deleted = executeJson(
            tool,
            buildJsonObject {
                put("action", "delete_entry")
                put("entry_id", breakfastId)
            },
        )
        assertTrue(deleted["deleted"]!!.jsonPrimitive.boolean)
        assertEquals(breakfastId, deleted["entry_id"]!!.jsonPrimitive.content)

        val afterDelete = executeJson(
            tool,
            buildJsonObject {
                put("action", "query_summary")
                put("date", "2026-12-30")
            },
        )
        assertEquals(1, afterDelete["total_meals"]!!.jsonPrimitive.int)
        assertEquals(lunchId, afterDelete["entries"]!!.jsonArray.single().jsonObject["entry_id"]!!.jsonPrimitive.content)

        val deleteMissing = executeJson(
            tool,
            buildJsonObject {
                put("action", "delete_entry")
                put("entry_id", breakfastId)
            },
        )
        assertTrue(deleteMissing["error"]!!.jsonPrimitive.content.startsWith("ENTRY_NOT_FOUND"))
    }

    @Test
    fun syncsToHealthConnectWhenAvailableAndValidatesInvalidInputsExplicitly() = runTest {
        val context = createContext(tempFolder.root)
        val ledger = NutritionLedger.forContext(context)
        val syncedEntries = mutableListOf<MealNutritionEntry>()
        val fakeGrantedSyncer = object : NutritionHealthSyncer {
            override suspend fun syncMeal(entry: MealNutritionEntry): HealthConnectSyncOutcome {
                syncedEntries += entry
                return HealthConnectSyncOutcome.Synced("hc_meal_777")
            }

            override suspend fun deleteMeal(entry: MealNutritionEntry): Boolean = true
        }

        val tool = buildNutritionHealthTool(
            context = context,
            ledger = ledger,
            syncer = fakeGrantedSyncer,
            clockProvider = { fixedClock },
        )

        val logged = executeJson(
            tool,
            buildJsonObject {
                put("action", "log_meal")
                put("meal_type", "dinner")
                put("dishes", JsonArray(listOf(JsonPrimitive("清蒸鲈鱼"), JsonPrimitive("杂粮饭"))))
                put("calories_kcal", 540.0)
                put("protein_g", 42.0)
                put("carbs_g", 55.0)
                put("fat_g", 15.0)
            },
        )
        assertEquals("synced_to_health_connect", logged["status"]?.jsonPrimitive?.content)
        assertTrue(logged["health_connect_synced"]!!.jsonPrimitive.boolean)
        assertEquals("synced", logged["health_connect_status"]?.jsonPrimitive?.content)
        assertEquals("hc_meal_777", logged["entry"]!!.jsonObject["health_connect_record_id"]?.jsonPrimitive?.content)
        assertEquals(1, syncedEntries.size)

        // Invalid meal_type, negative calories, malformed timestamp, and invalid format fail fast without writing
        val badMealType = executeJson(
            tool,
            buildJsonObject {
                put("action", "log_meal")
                put("meal_type", "brunch")
                put("dishes", "沙拉")
                put("calories_kcal", 200)
                put("protein_g", 10)
                put("carbs_g", 15)
                put("fat_g", 8)
            },
        )
        assertTrue(badMealType["error"]!!.jsonPrimitive.content.startsWith("INVALID_MEAL_TYPE"))

        val negativeCalories = executeJson(
            tool,
            buildJsonObject {
                put("action", "log_meal")
                put("meal_type", "snack")
                put("dishes", "苹果")
                put("calories_kcal", -50)
                put("protein_g", 0.5)
                put("carbs_g", 20)
                put("fat_g", 0.2)
            },
        )
        assertTrue(negativeCalories["error"]!!.jsonPrimitive.content.startsWith("INVALID_MACRO"))

        val badTimestamp = executeJson(
            tool,
            buildJsonObject {
                put("action", "log_meal")
                put("meal_type", "snack")
                put("timestamp", "not-a-timestamp")
                put("dishes", "酸奶")
                put("calories_kcal", 120)
                put("protein_g", 6)
                put("carbs_g", 14)
                put("fat_g", 4)
            },
        )
        assertTrue(badTimestamp["error"]!!.jsonPrimitive.content.startsWith("INVALID_TIMESTAMP"))

        val badFormat = executeJson(
            tool,
            buildJsonObject {
                put("action", "export")
                put("format", "pdf")
            },
        )
        assertTrue(badFormat["error"]!!.jsonPrimitive.content.startsWith("INVALID_FORMAT"))

        val badRange = executeJson(
            tool,
            buildJsonObject {
                put("action", "query_summary")
                put("start_date", "2026-12-31")
                put("end_date", "2026-12-01")
            },
        )
        assertTrue(badRange["error"]!!.jsonPrimitive.content.startsWith("INVALID_DATE_RANGE"))

        // Confirm none of the rejected calls polluted the ledger
        assertEquals(1, ledger.listAll().size)
        assertNotNull(ledger.listAll().single().healthConnectRecordId)
    }
}
