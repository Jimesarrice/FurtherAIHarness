package dev.aiharness.automation

import org.junit.Assert.*
import org.junit.Test
import java.time.*

class AutomationTest {
    private val zone = ZoneOffset.ofHours(8)
    private fun at(value: String) = LocalDateTime.parse(value).atZone(zone).toInstant()
    private class TestClock(var now: Instant, private val zone: ZoneId) : Clock() {
        override fun instant() = now
        override fun getZone() = zone
        override fun withZone(zone: ZoneId) = TestClock(now, zone)
    }

    @Test fun dailyAndWeeklyCrossDayInFixedZone() {
        val clock = TestClock(at("2026-11-27T09:00"), zone)
        val plan = AutomationPlan(clock)
        assertEquals(at("2026-11-28T08:00"), plan.next(Trigger.Daily(LocalTime.of(8, 0))))
        assertEquals(at("2026-12-04T08:00"), plan.next(Trigger.Weekly(DayOfWeek.FRIDAY, LocalTime.of(8, 0))))
    }

    @Test fun sevenDaysWithOneCatchupAndNoDuplicateAfterRestart() {
        val clock = TestClock(at("2026-11-23T07:59"), zone)
        val trigger = Trigger.Daily(LocalTime.of(8, 0))
        val created = clock.now
        val durable = linkedMapOf<Instant, Boolean>()
        repeat(7) { day ->
            val scheduled = at("2026-11-23T08:00").plus(Duration.ofDays(day.toLong()))
            assertEquals(scheduled, AutomationPlan(clock).next(trigger))
            clock.now = scheduled.plusSeconds(if (day == 3) 2400 else 0)
            repeat(2) {
                val plan = AutomationPlan(clock)
                val claimed = durable.keys.map(Instant::toEpochMilli).toSet()
                for (due in plan.due(trigger, created, emptyList(), claimed)) {
                    assertFalse("A claimed slot became eligible again", durable.containsKey(due.at))
                    durable[due.at] = due.catchup
                }
            }
        }
        assertEquals(7, durable.size)
        assertEquals(listOf(at("2026-11-26T08:00")), durable.filterValues { it }.keys.toList())
    }

    @Test fun calendarLeadAndEventGates() {
        val plan = AutomationPlan(Clock.fixed(at("2026-11-23T08:00"), zone))
        val event = AgendaItem(1, at("2026-11-23T09:00"), "Fixture")
        assertEquals(at("2026-11-23T08:50"), plan.next(Trigger.Calendar(10), listOf(event)))
        assertFalse(Trigger.Notice("test.app").acceptsNotice("test.app", emptySet(), true))
        assertFalse(Trigger.Notice("test.app").acceptsNotice("test.app", setOf("test.app"), false))
        assertTrue(Trigger.Notice("test.app").acceptsNotice("test.app", setOf("test.app"), true))
        assertTrue(Trigger.Wifi("Home").acceptsWifi(null))
        assertFalse(Trigger.Wifi("Home").acceptsWifi("Other"))
    }

    @Test fun templateKeepsSensitiveTextOutOfStructuralLogAndWeekDraft() {
        val day = LocalDate.parse("2026-11-23")
        val input = TemplateInputs(listOf(AgendaItem(1, at("2026-11-23T09:00"), "Fixture event")), listOf("Fixture todo"),
            3, listOf("PRIVATE-MAIL"), listOf("file.txt"), true)
        val morning = Templates.render(TemplateKind.MORNING, day, input, titlesAllowed = true)
        assertTrue(morning.lines.contains("PRIVATE-MAIL"))
        assertTrue(morning.lines.contains("Fixture todo"))
        assertTrue(morning.lines.contains("Fixture event"))
        assertFalse(morning.log.contains("PRIVATE-MAIL"))
        assertFalse(Templates.render(TemplateKind.MORNING, day, input, titlesAllowed = false).lines.contains("PRIVATE-MAIL"))
        val weekly = Templates.render(TemplateKind.WEEKLY, day, input)
        assertTrue(weekly.document!!.contains("Fixture todo"))
        assertFalse(weekly.document!!.contains("PRIVATE-MAIL"))
        assertTrue(weekly.lines.isEmpty())
    }
}
