package dev.aiharness.core.data.todo

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/** A supported subset of recurrence rules, not a general RFC 5545 implementation. */
class TodoRecurrence private constructor(
    val frequency: Frequency,
    val interval: Int,
    private val byDay: List<DayOfWeek>,
) {
    val hasExplicitWeekdays: Boolean get() = byDay.isNotEmpty()

    internal fun acceptsAnchor(dueAt: Long, zone: ZoneId): Boolean =
        acceptsAnchor(Instant.ofEpochMilli(dueAt).atZone(zone).toLocalDate())

    private fun acceptsAnchor(date: LocalDate): Boolean =
        date.year in SUPPORTED_YEARS && (byDay.isEmpty() || date.dayOfWeek in byDay)

    /**
     * Returns the first occurrence strictly after [afterExclusive]. Both timestamps are epoch
     * milliseconds. Always pass the original [anchorDueAt] and the zone defining its wall time.
     * Returns null if the anchor is outside local years 1–9999, a weekly BYDAY excludes the
     * anchor weekday, or there is no later occurrence within those years.
     */
    fun nextOccurrence(anchorDueAt: Long, zone: ZoneId, afterExclusive: Long): Long? {
        val anchor = Instant.ofEpochMilli(anchorDueAt).atZone(zone)
        val anchorDate = anchor.toLocalDate()
        if (!acceptsAnchor(anchorDate)) return null
        if (afterExclusive < anchorDueAt) return anchorDueAt

        val thresholdDate = Instant.ofEpochMilli(afterExclusive).atZone(zone).toLocalDate()
        if (thresholdDate.year > SUPPORTED_YEARS.last) return null

        val anchorTime = anchor.toLocalTime()
        val rules = zone.rules
        fun occurrenceOn(date: LocalDate): Long? {
            // The original date never repeats, even when the anchor used the later offset.
            if (date <= anchorDate || date.year !in SUPPORTED_YEARS) return null
            val local = date.atTime(anchorTime)
            // No valid offset in a gap; the first offset gives the earlier instant in an overlap.
            val offset = rules.getValidOffsets(local).firstOrNull() ?: return null
            return local.toInstant(offset).toEpochMilli().takeIf { it > afterExclusive }
        }

        val base = when (frequency) {
            Frequency.DAILY -> anchorDate
            Frequency.WEEKLY -> anchorDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            Frequency.MONTHLY -> anchorDate.withDayOfMonth(1)
        }
        val unit = frequency.unit
        val elapsed = unit.between(base, thresholdDate).coerceAtLeast(0)
        // Start in the last aligned period at or before the threshold; never replay from the anchor.
        var period = base.plus(elapsed / interval * interval, unit)
        val days = byDay.ifEmpty { listOf(anchorDate.dayOfWeek) }
        val dayOfMonth = anchorDate.dayOfMonth
        while (period.year <= SUPPORTED_YEARS.last) {
            val next = when (frequency) {
                Frequency.DAILY -> occurrenceOn(period)
                Frequency.WEEKLY -> days.firstNotNullOfOrNull { day ->
                    occurrenceOn(period.plusDays((day.value - 1).toLong()))
                }
                Frequency.MONTHLY -> if (dayOfMonth <= period.lengthOfMonth()) {
                    occurrenceOn(period.withDayOfMonth(dayOfMonth))
                } else {
                    null
                }
            }
            if (next != null) return next
            period = period.plus(interval.toLong(), unit)
        }
        return null
    }

    enum class Frequency(internal val unit: ChronoUnit) {
        DAILY(ChronoUnit.DAYS), WEEKLY(ChronoUnit.WEEKS), MONTHLY(ChronoUnit.MONTHS),
    }

    companion object {
        private val SUPPORTED_YEARS = 1..9999
        private const val MAX_INTERVAL = 366

        /** Parses a single uppercase rule with no whitespace, or returns null for unsupported syntax. */
        fun parse(rule: String): TodoRecurrence? {
            var frequency: Frequency? = null
            var interval = 1
            var byDay = emptyList<DayOfWeek>()
            val seen = mutableSetOf<String>()
            for (field in rule.removePrefix("RRULE:").split(';')) {
                val name = field.substringBefore('=')
                val value = field.substringAfter('=', "")
                if (value.isEmpty() || !seen.add(name)) return null
                when (name) {
                    "FREQ" -> frequency = Frequency.entries.firstOrNull { it.name == value } ?: return null
                    "INTERVAL" -> {
                        if (value.any { it !in '0'..'9' }) return null
                        interval = value.toIntOrNull()?.takeIf { it in 1..MAX_INTERVAL } ?: return null
                    }
                    "BYDAY" -> {
                        val days = mutableSetOf<DayOfWeek>()
                        for (token in value.split(',')) {
                            val day = when (token) {
                                "MO" -> DayOfWeek.MONDAY
                                "TU" -> DayOfWeek.TUESDAY
                                "WE" -> DayOfWeek.WEDNESDAY
                                "TH" -> DayOfWeek.THURSDAY
                                "FR" -> DayOfWeek.FRIDAY
                                "SA" -> DayOfWeek.SATURDAY
                                "SU" -> DayOfWeek.SUNDAY
                                else -> return null
                            }
                            if (!days.add(day)) return null
                        }
                        byDay = days.sorted()
                    }
                    else -> return null
                }
            }
            val freq = frequency ?: return null
            if (freq != Frequency.WEEKLY && byDay.isNotEmpty()) return null
            return TodoRecurrence(freq, interval, byDay)
        }
    }
}
