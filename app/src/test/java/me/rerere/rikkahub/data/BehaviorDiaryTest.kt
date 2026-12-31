package me.rerere.rikkahub.data

import android.content.Intent
import me.rerere.rikkahub.R
import me.rerere.rikkahub.overlayTestStrings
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
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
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
        val strings = overlayTestStrings("values")
        val emptyPrompt = buildBehaviorDiaryPrompt(summary, Locale.US, strings)
        assertTrue(emptyPrompt.contains("No phone usage data is available today"))
        assertFalse(emptyPrompt.contains("Total foreground time"))

        val permission = summary.copy(status = BehaviorDiarySummary.STATUS_NO_PERMISSION)
        val permissionPrompt = buildBehaviorDiaryPrompt(permission, Locale.US, strings)
        assertTrue(permissionPrompt.contains("Usage access"))
        assertFalse(permissionPrompt.contains("No phone usage data"))
        assertFalse(permissionPrompt.contains("Total foreground time"))
    }

    @Test
    fun chineseDiaryResourcesFormatUsageAndDistinguishMissingPermissionFromEmptyData() {
        val summary = BehaviorDiarySummary(
            date = "2026-12-31",
            totalForegroundMs = 3_720_000L,
            topApps = listOf(BehaviorDiaryApp("a", "A", 3_600_000L), BehaviorDiaryApp("b", "B", 120_000L)),
            screenInteractiveCount = 4,
            unlockCount = 3,
        )
        val empty = BehaviorDiarySummary(summary.date, status = BehaviorDiarySummary.STATUS_NO_DATA)
        val permission = empty.copy(status = BehaviorDiarySummary.STATUS_NO_PERMISSION)
        for (directory in listOf("values-zh", "values-zh-rCN")) {
            val strings = overlayTestStrings(directory)
            assertEquals("每日行为日记", strings(R.string.behavior_diary_notice_title))
            assertEquals("每日行为日记", strings(R.string.assistant_page_local_tools_behavior_diary_title))
            val prompt = buildBehaviorDiaryPrompt(summary, Locale.CHINA, strings)
            assertTrue(prompt.contains("总前台使用时长：1小时2分钟"))
            assertTrue(prompt.contains("最常用应用：A 1小时0分钟、B 2分钟"))
            assertTrue(prompt.contains("亮屏次数：4，解锁次数：3"))
            assertFalse(prompt.contains("首次活跃"))
            assertFalse(prompt.contains("最后活跃"))
            assertTrue(buildBehaviorDiaryPrompt(empty, Locale.CHINA, strings).contains("没有可用的手机使用数据"))
            assertTrue(buildBehaviorDiaryPrompt(permission, Locale.CHINA, strings).contains("使用情况访问权限"))
        }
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
    fun timezoneChangeRecomputesTheNextLocalSendTime() {
        val now = Instant.parse("2026-12-31T15:00:00Z").toEpochMilli()
        val east = BehaviorDiaryScheduler.nextSchedule(now, 22 * 60 + 30, ZoneOffset.ofHours(8))
        val west = BehaviorDiaryScheduler.nextSchedule(now, 22 * 60 + 30, ZoneOffset.ofHours(-5))

        assertEquals(LocalDate.of(2027, 1, 1), east.date)
        assertEquals(Instant.parse("2027-01-01T14:30:00Z"), Instant.ofEpochMilli(east.triggerAt))
        assertEquals(LocalDate.of(2026, 12, 31), west.date)
        assertEquals(Instant.parse("2027-01-01T03:30:00Z"), Instant.ofEpochMilli(west.triggerAt))
    }

    @Test
    fun springForwardGapDoesNotShiftTheNextDaysConfiguredTime() {
        val zone = ZoneId.of("America/New_York")
        // 02:30 is skipped on March 14. The next day has a normal 02:30 again.
        val now = Instant.parse("2027-03-14T08:00:00Z").toEpochMilli()
        val next = BehaviorDiaryScheduler.nextSchedule(now, 2 * 60 + 30, zone)
        assertEquals(Instant.parse("2027-03-15T06:30:00Z"), Instant.ofEpochMilli(next.triggerAt))
    }

    @Test
    fun aDelayedAlarmCannotOverwriteTodaysSkipOrSendGuard() {
        val today = LocalDate.of(2027, 1, 1)
        assertFalse(shouldDeliverBehaviorDiary(today, today.minusDays(1), lastSentDate = today))
        assertFalse(shouldDeliverBehaviorDiary(today, today.plusDays(1), lastSentDate = null))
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
        val strings = overlayTestStrings("values")
        assertEquals("Daily behavior diary", strings(R.string.behavior_diary_notice_title))
        val prompt = buildBehaviorDiaryPrompt(
            BehaviorDiarySummary(
                date = "2026-12-31",
                totalForegroundMs = 3_600_000L,
                topApps = listOf(BehaviorDiaryApp("p", "Example", 3_600_000L)),
                screenInteractiveCount = 4,
                unlockCount = 3,
                firstActivityAt = 0L,
                lastActivityAt = 60_000L,
            ),
            Locale.US,
            strings,
        )
        assertTrue(prompt.contains("Example"))
        assertTrue(prompt.contains("First activity"))
        assertTrue(prompt.contains("Last activity"))
        assertTrue(prompt.contains("Screen-on count: 4"))
        assertTrue(prompt.contains("2-4 sentences"))
        assertTrue(prompt.contains("Do not invent missing data"))
    }
}
