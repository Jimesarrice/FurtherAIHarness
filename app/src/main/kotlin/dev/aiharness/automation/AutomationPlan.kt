package dev.aiharness.automation

import java.time.*

internal sealed interface Trigger {
    data class Daily(val time: LocalTime) : Trigger
    data class Weekly(val day: DayOfWeek, val time: LocalTime) : Trigger
    data class Calendar(val minutes: Int) : Trigger
    data class Notice(val pkg: String) : Trigger {
        fun acceptsNotice(source: String, allowlist: Set<String>, granted: Boolean) =
            granted && source == pkg && source in allowlist
    }
    data class Wifi(val ssid: String?) : Trigger {
        fun acceptsWifi(connectedSsid: String?) = connectedSsid == null || ssid == null || connectedSsid == ssid
    }
}

internal data class AgendaItem(val id: Long, val start: Instant, val title: String)
internal data class Occurrence(val at: Instant, val catchup: Boolean, val event: AgendaItem? = null)

internal class AutomationPlan(private val clock: Clock) {
    fun next(trigger: Trigger, agenda: List<AgendaItem> = emptyList()): Instant? {
        val now = clock.instant()
        return slots(trigger, now, now.plus(Duration.ofDays(31)), agenda).firstOrNull { it.at > now }?.at
    }

    fun due(trigger: Trigger, enabledSince: Instant, agenda: List<AgendaItem>, claimed: Set<Long> = emptySet()): List<Occurrence> {
        val now = clock.instant()
        val from = maxOf(enabledSince, now.minus(LOOKBACK))
        return slots(trigger, from, now, agenda).filterNot { it.at.toEpochMilli() in claimed }
            .map { it.copy(catchup = Duration.between(it.at, now) > GRACE) }
    }

    private fun slots(trigger: Trigger, from: Instant, to: Instant, agenda: List<AgendaItem>): List<Occurrence> {
        if (from > to) return emptyList()
        val candidates = when (trigger) {
            is Trigger.Calendar -> agenda.map { Occurrence(it.start.minusSeconds(trigger.minutes * 60L), false, it) }
            is Trigger.Daily, is Trigger.Weekly -> {
                val startDay = from.atZone(clock.zone).toLocalDate()
                val endDay = to.atZone(clock.zone).toLocalDate()
                generateSequence(startDay) { it.plusDays(1) }.takeWhile { it <= endDay }.mapNotNull { day ->
                    val time = when (trigger) {
                        is Trigger.Daily -> trigger.time
                        is Trigger.Weekly -> trigger.time.takeIf { day.dayOfWeek == trigger.day }
                        else -> null
                    } ?: return@mapNotNull null
                    Occurrence(day.atTime(time).atZone(clock.zone).toInstant(), false)
                }.toList()
            }
            else -> emptyList()
        }
        return candidates.filter { it.at in from..to }.sortedBy { it.at }.distinctBy { it.at }
    }

    companion object {
        val LOOKBACK: Duration = Duration.ofDays(14)
        val GRACE: Duration = Duration.ofMinutes(5)
    }
}

internal enum class TemplateKind { MORNING, MEETING, WEEKLY, CUSTOM }
internal data class TemplateInputs(
    val agenda: List<AgendaItem> = emptyList(),
    val todos: List<String> = emptyList(),
    val unread: Int = 0,
    val subjects: List<String> = emptyList(),
    val files: List<String> = emptyList(),
    val previousMinutesAvailable: Boolean = false,
    val previousMinutesTitle: String? = null,
)

internal data class TemplateOutput(val lines: List<String>, val log: String, val document: String? = null)

internal object Templates {
    // Presentation only. Structural log is generated independently, never by truncating presentation text.
    fun render(kind: TemplateKind, day: LocalDate, input: TemplateInputs, titlesAllowed: Boolean = false): TemplateOutput = when (kind) {
        TemplateKind.MORNING -> TemplateOutput(
            input.agenda.map { it.title } + input.todos + input.subjects.takeIf { titlesAllowed }.orEmpty(),
            "calendar=${input.agenda.size}; todo=${input.todos.size}; unread=${input.unread}",
        )
        TemplateKind.MEETING -> TemplateOutput(
            input.agenda.map { it.title } + input.files + listOfNotNull(input.previousMinutesTitle.takeIf { titlesAllowed }),
            "calendar=${input.agenda.size}; files=${input.files.size}; prior_minutes=${if (input.previousMinutesAvailable) 1 else 0}",
        )
        TemplateKind.WEEKLY -> TemplateOutput(emptyList(), "completed=${input.todos.size}; meetings=${input.agenda.size}", buildString {
            appendLine("# $day")
            appendLine("## Completed tasks / 完成待办")
            input.todos.forEach { appendLine("- $it") }
            appendLine("## Meetings / 会议条目")
            input.agenda.forEach { appendLine("- ${it.title}") }
        })
        TemplateKind.CUSTOM -> TemplateOutput(emptyList(), "triggered")
    }
}
