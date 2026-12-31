package me.rerere.rikkahub.data

import me.rerere.rikkahub.service.BehaviorDiaryScheduler
import me.rerere.rikkahub.service.buildBehaviorDiaryPrompt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class BehaviorDiaryTest {
    @Test
    fun summaryCalculatesTotalsTopAppsAndActivityBounds() {
        val summary = BehaviorDiaryCalculator.summarize(
            date = LocalDate.of(2026, 12, 31),
            foregroundMsByPackage = mapOf("chat" to 120_000L, "video" to 300_000L, "zero" to 0L),
            events = listOf(
                BehaviorDiaryEvent(1_000L, screenInteractive = true),
                BehaviorDiaryEvent(2_000L, keyguardHidden = true),
                BehaviorDiaryEvent(3_000L, countsAsActivity = false),
            ),
            appNames = mapOf("video" to "Video", "chat" to "Chat"),
            topCount = 1,
        )

        assertEquals(420_000L, summary.totalForegroundMs)
        assertEquals(listOf("video"), summary.topApps.map { it.packageName })
        assertEquals(1, summary.screenInteractiveCount)
        assertEquals(1, summary.unlockCount)
        assertEquals(1_000L, summary.firstActivityAt)
        assertEquals(2_000L, summary.lastActivityAt)
    }

    @Test
    fun noDataSummaryAndPromptStayExplicit() {
        val summary = BehaviorDiaryCalculator.summarize(
            LocalDate.of(2026, 12, 31),
            emptyMap(),
            emptyList()
        )
        assertTrue(!summary.hasData)
        assertTrue(buildBehaviorDiaryPrompt(summary).contains("没有可用的手机使用数据"))

        val permission = summary.copy(status = BehaviorDiarySummary.STATUS_NO_PERMISSION)
        assertTrue(buildBehaviorDiaryPrompt(permission).contains("Usage access"))
    }

    @Test
    fun schedulerIsIdempotentForSameInstantAndMovesAfterDateChanges() {
        val zone = ZoneOffset.ofHours(8)
        val now = Instant.parse("2026-12-31T13:00:00Z").toEpochMilli()
        val first = BehaviorDiaryScheduler.nextTriggerAt(now, 22 * 60 + 30, zone)
        val second = BehaviorDiaryScheduler.nextTriggerAt(now, 22 * 60 + 30, zone)
        assertEquals(first, second)
        assertEquals(LocalDate.of(2026, 12, 31), Instant.ofEpochMilli(first).atZone(zone).toLocalDate())
        assertEquals(22, Instant.ofEpochMilli(first).atZone(zone).hour)
        assertEquals(30, Instant.ofEpochMilli(first).atZone(zone).minute)

        val after = Instant.parse("2026-12-31T15:00:00Z").toEpochMilli()
        val nextDate = BehaviorDiaryScheduler.nextTriggerAt(after, 22 * 60 + 30, zone)
        assertEquals(LocalDate.of(2027, 1, 1), Instant.ofEpochMilli(nextDate).atZone(zone).toLocalDate())
    }

    @Test
    fun promptIncludesOnlyAvailableFieldsAndStyleGuidance() {
        val prompt = buildBehaviorDiaryPrompt(
            BehaviorDiarySummary(
                date = "2026-12-31",
                totalForegroundMs = 3_600_000L,
                topApps = listOf(BehaviorDiaryApp("p", "Example", 3_600_000L)),
                screenInteractiveCount = 4,
                unlockCount = 3,
                firstActivityAt = 0L,
                lastActivityAt = 60_000L,
            )
        )
        assertTrue(prompt.contains("Example"))
        assertTrue(prompt.contains("亮屏次数：4"))
        assertTrue(prompt.contains("2-4 句极简"))
        assertTrue(prompt.contains("不要编造缺失数据"))
    }
}
