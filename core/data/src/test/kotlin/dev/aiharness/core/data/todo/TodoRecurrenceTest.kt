package dev.aiharness.core.data.todo

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test

class TodoRecurrenceTest {
    private val utc = ZoneOffset.UTC
    private val newYork = ZoneId.of("America/New_York")

    @Test fun dailyUsesOriginalAnchorAndStrictlyExclusiveThreshold() {
        val rule = parse("RRULE:INTERVAL=2;FREQ=DAILY")
        val anchor = millis("2024-12-30T09:15:00.321Z")
        val second = millis("2025-01-01T09:15:00.321Z")
        val third = millis("2025-01-03T09:15:00.321Z")

        assertEquals(anchor, rule.nextOccurrence(anchor, utc, Long.MIN_VALUE))
        assertEquals(anchor, rule.nextOccurrence(anchor, utc, anchor - 1))
        assertEquals(second, rule.nextOccurrence(anchor, utc, anchor))
        assertEquals(second, rule.nextOccurrence(anchor, utc, second - 1))
        assertEquals(third, rule.nextOccurrence(anchor, utc, second))
    }

    @Test fun dailyStartsNearDistantThresholdAndSupportsMaximumInterval() {
        val rule = parse("FREQ=DAILY;INTERVAL=366")
        // 0010-01-01 plus 3,648,654 days (9,969 × 366) is 9999-09-05.
        val anchor = millis("0010-01-01T08:00:00Z")
        val occurrence = millis("9999-09-05T08:00:00Z")

        assertEquals(occurrence, rule.nextOccurrence(anchor, utc, occurrence - 1))
        assertNull(rule.nextOccurrence(anchor, utc, occurrence))
    }

    @Test fun weeklySortsDaysInMondayBasedAlignedWeeks() {
        val rule = parse("FREQ=WEEKLY;BYDAY=SU,WE,MO;INTERVAL=2")
        val anchor = millis("2024-12-25T10:00:00Z")
        val sunday = millis("2024-12-29T10:00:00Z")
        val monday = millis("2025-01-06T10:00:00Z")
        val wednesday = millis("2025-01-08T10:00:00Z")

        assertEquals(anchor, rule.nextOccurrence(anchor, utc, millis("2024-12-23T00:00:00Z")))
        assertEquals(sunday, rule.nextOccurrence(anchor, utc, anchor))
        assertEquals(monday, rule.nextOccurrence(anchor, utc, sunday))
        assertEquals(monday, rule.nextOccurrence(anchor, utc, millis("2025-01-02T23:00:00Z")))
        assertEquals(wednesday, rule.nextOccurrence(anchor, utc, monday))
    }

    @Test fun weeklyDefaultsToAnchorDayAndRejectsExplicitDaysThatExcludeIt() {
        val anchor = millis("2025-01-06T10:00:00Z") // Monday in UTC
        assertEquals(
            millis("2025-01-13T10:00:00Z"),
            parse("FREQ=WEEKLY").nextOccurrence(anchor, utc, anchor),
        )
        val incompatible = parse("FREQ=WEEKLY;BYDAY=TU,SU")
        assertNull(incompatible.nextOccurrence(anchor, utc, anchor - 1))
        assertNull(incompatible.nextOccurrence(anchor, utc, anchor))
        // The same instant is Sunday in this zone and satisfies BYDAY there.
        assertEquals(anchor, incompatible.nextOccurrence(anchor, ZoneOffset.ofHours(-11), anchor - 1))
    }

    @Test fun monthlySkipsShortMonthsWithoutMovingTheOriginalDayOrPhase() {
        val anchor = millis("2024-01-31T09:00:00Z")
        assertEquals(
            millis("2024-03-31T09:00:00Z"),
            parse("FREQ=MONTHLY").nextOccurrence(anchor, utc, anchor),
        )
        assertEquals(
            millis("2025-01-31T09:00:00Z"),
            parse("FREQ=MONTHLY;INTERVAL=2").nextOccurrence(anchor, utc, millis("2024-07-31T09:00:00Z")),
        )
    }

    @Test fun monthlyLeapDaySkipsNonLeapYearsIncludingCenturyBoundary() {
        val rule = parse("FREQ=MONTHLY;INTERVAL=12")
        val anchor = millis("2096-02-29T13:30:00Z")
        val next = millis("2104-02-29T13:30:00Z")

        assertEquals(next, rule.nextOccurrence(anchor, utc, anchor))
        assertEquals(next, rule.nextOccurrence(anchor, utc, next - 1))
        assertEquals(millis("2108-02-29T13:30:00Z"), rule.nextOccurrence(anchor, utc, next))
    }

    @Test fun dstGapSkipsOccurrenceAndKeepsOriginalWallTime() {
        val rule = parse("FREQ=DAILY")
        val anchor = millis("2024-03-09T07:30:00.412Z") // 02:30 EST
        val next = millis("2024-03-11T06:30:00.412Z") // 02:30 EDT; March 10 lacks 02:30

        assertEquals(next, rule.nextOccurrence(anchor, newYork, anchor))
        assertEquals(next, rule.nextOccurrence(anchor, newYork, millis("2024-03-10T07:30:00Z")))
        assertEquals(millis("2024-03-12T06:30:00.412Z"), rule.nextOccurrence(anchor, newYork, next))
        // The same instant in UTC recurs at its UTC wall time, unaffected by the New York calls.
        assertEquals(millis("2024-03-10T07:30:00.412Z"), rule.nextOccurrence(anchor, utc, anchor))
        assertEquals(next, rule.nextOccurrence(anchor, newYork, anchor))
    }

    @Test fun dstOverlapChoosesEarlierInstantAndComparesThresholdInInstantOrder() {
        val rule = parse("FREQ=DAILY")
        val anchor = millis("2024-11-02T05:30:00Z")
        val early = millis("2024-11-03T05:30:00Z") // 01:30 EDT
        val late = millis("2024-11-03T06:30:00Z") // 01:30 EST
        val next = millis("2024-11-04T06:30:00Z")

        assertEquals(early, rule.nextOccurrence(anchor, newYork, anchor))
        assertEquals(early, rule.nextOccurrence(anchor, newYork, early - 1))
        assertEquals(next, rule.nextOccurrence(anchor, newYork, early))
        assertEquals(next, rule.nextOccurrence(anchor, newYork, late - 1))
        assertEquals(next, rule.nextOccurrence(anchor, newYork, late))
    }

    @Test fun dstOverlapPreservesAnchorAtEitherOriginalOffset() {
        val rule = parse("FREQ=DAILY")
        val earlyAnchor = millis("2024-11-03T05:30:00Z")
        val lateAnchor = millis("2024-11-03T06:30:00Z")
        val next = millis("2024-11-04T06:30:00Z")

        assertEquals(earlyAnchor, rule.nextOccurrence(earlyAnchor, newYork, earlyAnchor - 1))
        assertEquals(lateAnchor, rule.nextOccurrence(lateAnchor, newYork, earlyAnchor))
        assertEquals(next, rule.nextOccurrence(earlyAnchor, newYork, earlyAnchor))
        assertEquals(next, rule.nextOccurrence(lateAnchor, newYork, lateAnchor))
    }

    @Test fun boundsUseLocalYearRatherThanInstantYear() {
        val rule = parse("FREQ=DAILY")
        val east = ZoneOffset.ofHours(14)
        val west = ZoneOffset.ofHours(-10)
        val first = millis("0000-12-31T10:00:00Z") // year 1 in east
        val last = millis("+10000-01-01T09:59:59.999Z") // year 9999 in west

        assertEquals(first, rule.nextOccurrence(first, east, first - 1))
        assertNull(rule.nextOccurrence(first - 1, east, Long.MIN_VALUE))
        assertEquals(last, rule.nextOccurrence(last, west, last - 1))
        assertEquals(last, rule.nextOccurrence(last - 86_400_000, west, last - 1))
        assertNull(rule.nextOccurrence(last, west, last))
        assertNull(rule.nextOccurrence(last + 1, west, last))
        assertNull(rule.nextOccurrence(last, west, Long.MAX_VALUE))
    }

    @Test fun weeklyDoesNotReturnNextYearOutsideSupportedRange() {
        val rule = parse("FREQ=WEEKLY;BYDAY=FR,SU")
        val lastFriday = millis("9999-12-31T12:00:00Z")
        assertEquals(lastFriday, rule.nextOccurrence(lastFriday, utc, lastFriday - 1))
        assertNull(rule.nextOccurrence(lastFriday, utc, lastFriday))
    }

    @Test fun rejectsInvalidAndUnsupportedRuleSyntax() {
        for (rule in listOf(
            "", "RRULE:", "FREQ", "FREQ=", "INTERVAL=2", "FREQ=YEARLY", "FREQ=DAILY;FREQ=MONTHLY",
            "FREQ=DAILY;INTERVAL=0", "FREQ=DAILY;INTERVAL=-1", "FREQ=DAILY;INTERVAL=+1",
            "FREQ=DAILY;INTERVAL=367", "FREQ=DAILY;INTERVAL=2147483648", "FREQ=DAILY;INTERVAL=1.5",
            "FREQ=DAILY;INTERVAL=", "FREQ=DAILY;INTERVAL=1;INTERVAL=2",
            "FREQ=DAILY;BYDAY=MO", "FREQ=MONTHLY;BYDAY=MO", "FREQ=WEEKLY;BYDAY=",
            "FREQ=WEEKLY;BYDAY=1MO", "FREQ=WEEKLY;BYDAY=-1SU", "FREQ=WEEKLY;BYDAY=MON",
            "FREQ=WEEKLY;BYDAY=MO,MO", "FREQ=WEEKLY;BYDAY=MO,", "FREQ=WEEKLY;BYDAY=MO;BYDAY=TU",
            "FREQ=DAILY;COUNT=3", "FREQ=DAILY;UNTIL=20250101", "FREQ=WEEKLY;WKST=SU",
            "FREQ=MONTHLY;BYMONTHDAY=31", "FREQ=DAILY;BOGUS=1", "FREQ=DAILY;", "FREQ=DAILY;;INTERVAL=2",
            "FREQ=DAILY\n", "FREQ=DAILY;\r\n INTERVAL=2", "FREQ=DAILY; INTERVAL=2", "FREQ==DAILY",
        )) {
            assertNull(TodoRecurrence.parse(rule), rule)
        }
    }

    private fun parse(rule: String): TodoRecurrence = assertNotNull(TodoRecurrence.parse(rule), rule)

    private fun millis(instant: String): Long = Instant.parse(instant).toEpochMilli()
}
