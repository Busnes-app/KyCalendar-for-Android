package org.kysecurity.calendar.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.edit.Edit
import org.kysecurity.calendar.core.edit.EditSession
import org.kysecurity.calendar.core.edit.EntryServer
import org.kysecurity.calendar.core.edit.Sealer
import org.kysecurity.calendar.core.edit.Step
import org.kysecurity.calendar.core.view.KeptTimes
import org.kysecurity.calendar.core.view.RepeatPreset
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class WorkDraftTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val session = EditSession(EntryServer(), Sealer { _, _, _, _ -> null }, "cal", null, { null }, { "new.ics" })

    @Test
    fun `every field of a new event comes back, also an hour the clock shows twice`() {
        val second = Instant.parse("2026-10-25T01:30:00Z").atZone(zone)
        val draft = newDraft(LocalDate.of(2026, 10, 25), zone).copy(
            title = "Night \"shift\"", location = "Gate 2", notes = "a\nb", allDay = false,
            startTime = LocalTime.of(2, 30), endTime = LocalTime.of(3, 30, 15), zone = ZoneId.of("Asia/Tokyo"),
            repeat = RepeatPreset.entries.last(), weekdays = setOf(DayOfWeek.MONDAY, DayOfWeek.SUNDAY),
            kept = KeptTimes(second, second.plusHours(1)),
        )
        val work = EventWork("1 2", session, "cal", null, "", null, zone, draft)
        val bytes = WorkDraft.encode(work)!!
        val back = WorkDraft.decode(bytes, "1 2", { null }) { _, _, component, name ->
            assertEquals("VEVENT" to "new.ics", component to name)
            session
        } as EventWork
        assertEquals(draft, back.draft)
        val later = String(bytes).replace("\"v\":1", "\"v\":2").toByteArray()
        assertThrows(IllegalArgumentException::class.java) { WorkDraft.decode(later, "1 2", { null }) { _, _, _, _ -> session } }
    }

    @Test
    fun `a sent deletion round-trips and resumes as Step Unknown`() {
        val server = EntryServer()
        val base = server.put("a.ics", "v1").copy(component = "VEVENT", late = emptyList())
        server.losesAnswer = true
        val live = EditSession(server, Sealer { _, _, _, _ -> null }, "cal", base, { "0" }, { "new.ics" })
        val draft = newDraft(LocalDate.of(2026, 12, 27), zone).copy(title = "Dentist")
        val work = EventWork("1 2", live, "cal", null, "", null, zone, draft)
        live.save(Edit.Delete)
        assertEquals(Step.Saved, live.step.value)

        val bytes = WorkDraft.encode(work)!!
        val restoredSession = EditSession(server, Sealer { _, _, _, _ -> null }, "cal", base, { "0" }, { "new.ics" })
        val back = WorkDraft.decode(bytes, "1 2", { null }) { _, _, _, _ -> restoredSession }
        assertEquals(Step.Unknown, back.session.step.value)
        server.losesAnswer = false
        back.session.check()
        assertEquals(Step.Saved, back.session.step.value)
    }
}
