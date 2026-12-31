package me.rerere.rikkahub.data

import android.content.Intent
import me.rerere.rikkahub.service.BehaviorDiaryScheduler
import me.rerere.rikkahub.service.buildBehaviorDiaryPrompt
import me.rerere.rikkahub.service.chooseBehaviorDiaryTarget
import me.rerere.rikkahub.service.isBehaviorDiaryTimeChange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.uuid.Uuid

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
        assertTrue(buildBehaviorDiaryPrompt(summary).contains("No phone usage data is available today"))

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
    fun consecutiveSchedulesCarryTheNextDateAndDeliverOncePerDay() {
        val zone = ZoneOffset.ofHours(8)
        val first = BehaviorDiaryScheduler.nextSchedule(
            Instant.parse("2026-12-31T13:00:00Z").toEpochMilli(),
            22 * 60 + 30,
            zone,
        )
        val second = BehaviorDiaryScheduler.nextSchedule(first.triggerAt + 1, 22 * 60 + 30, zone)

        assertEquals(LocalDate.of(2026, 12, 31), first.date)
        assertEquals(LocalDate.of(2027, 1, 1), second.date)
        assertNotEquals(first.date, second.date)
        assertTrue(shouldDeliverBehaviorDiary(first.date, first.date, null))
        assertFalse(shouldDeliverBehaviorDiary(first.date, first.date, first.date))
        assertTrue(shouldDeliverBehaviorDiary(second.date, second.date, first.date))
    }

    @Test
    fun delayedDeliveryUsesScheduledDayAcrossMidnightAndOnlyOnce() {
        val scheduledDay = LocalDate.of(2026, 12, 31)
        val afterMidnight = LocalDate.of(2027, 1, 1)

        assertEquals(
            scheduledDay,
            behaviorDiaryDeliveryDate(afterMidnight, scheduledDay, lastSentDate = null),
        )
        assertEquals(
            null,
            behaviorDiaryDeliveryDate(afterMidnight, scheduledDay, lastSentDate = scheduledDay),
        )
        assertEquals(
            afterMidnight,
            behaviorDiaryDeliveryDate(afterMidnight, scheduledDate = null, lastSentDate = scheduledDay),
        )
        assertEquals(
            null,
            behaviorDiaryDeliveryDate(afterMidnight, scheduledDay.minusDays(1), lastSentDate = null),
        )
        assertTrue(isBehaviorDiaryAlarmDue(nowMillis = 2_000L, scheduledTriggerAt = 1_000L))
        assertFalse(isBehaviorDiaryAlarmDue(nowMillis = 999L, scheduledTriggerAt = 1_000L))
    }

    @Test
    fun reschedulingKeepsTheNextAlarmDateAndDoesNotBackfillOlderDates() {
        val zone = ZoneOffset.ofHours(8)
        val beforeSend = Instant.parse("2026-12-31T13:00:00Z").toEpochMilli()
        val afterSend = Instant.parse("2026-12-31T15:00:01Z").toEpochMilli()

        val current = BehaviorDiaryScheduler.nextSchedule(beforeSend, 22 * 60 + 30, zone)
        val next = BehaviorDiaryScheduler.nextSchedule(afterSend, 22 * 60 + 30, zone)
        assertEquals(LocalDate.of(2026, 12, 31), current.date)
        assertEquals(LocalDate.of(2027, 1, 1), next.date)
        assertEquals(
            null,
            behaviorDiaryDeliveryDate(
                today = LocalDate.of(2027, 1, 2),
                scheduledDate = LocalDate.of(2026, 12, 31),
                lastSentDate = null,
            ),
        )
    }

    @Test
    fun missingPermissionAndNoDataRemainVisibleByDefault() {
        assertFalse(BehaviorDiaryPrefs.DEFAULT_SKIP_WHEN_NO_DATA)
        assertFalse(shouldSkipBehaviorDiaryNoData(hasData = false, skipWhenNoData = false))
        assertTrue(shouldSkipBehaviorDiaryNoData(hasData = false, skipWhenNoData = true))
        assertFalse(shouldSkipBehaviorDiaryNoData(hasData = true, skipWhenNoData = true))
    }

    @Test
    fun fallbackConversationIsUsedWhenConfiguredSelectionIsUnavailable() {
        val configured = Uuid.parse("00000000-0000-0000-0000-000000000001")
        val fallback = Uuid.parse("00000000-0000-0000-0000-000000000002")

        assertEquals(fallback, chooseBehaviorDiaryTarget(configured, fallback) { false })
        assertEquals(configured, chooseBehaviorDiaryTarget(configured, fallback) { true })
        assertEquals(fallback, chooseBehaviorDiaryTarget(null, fallback) { true })
    }

    @Test
    fun timeChangesUseTheDiaryReceiverWithoutChangingBootReceiverSemantics() {
        assertTrue(isBehaviorDiaryTimeChange(Intent.ACTION_TIME_CHANGED))
        assertTrue(isBehaviorDiaryTimeChange(Intent.ACTION_TIMEZONE_CHANGED))
        assertFalse(isBehaviorDiaryTimeChange(Intent.ACTION_BOOT_COMPLETED))
        assertFalse(isBehaviorDiaryTimeChange(Intent.ACTION_MY_PACKAGE_REPLACED))
    }

    @Test
    fun clearingSummariesKeepsTheSameDaySendGuard() {
        val today = LocalDate.of(2026, 12, 31)
        val summary = BehaviorDiarySummary(today.toString(), totalForegroundMs = 1L)
        assertTrue(clearBehaviorDiarySummaries(listOf(summary)).isEmpty())
        assertFalse(shouldDeliverBehaviorDiary(today, today, today))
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
        assertTrue(prompt.contains("Screen-on count: 4"))
        assertTrue(prompt.contains("2-4 sentences"))
        assertTrue(prompt.contains("Do not invent missing data"))
    }
}
