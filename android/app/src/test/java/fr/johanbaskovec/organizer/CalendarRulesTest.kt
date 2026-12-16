package fr.johanbaskovec.organizer

import fr.johanbaskovec.organizer.data.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** The calendar's rules, shared with the website (recurrence.js, series.js). */
class CalendarRulesTest {
    private val paris = ZoneId.of("Europe/Paris")
    private fun at(date: String, hour: Int, minute: Int = 0) = LocalDate.parse(date).atTime(hour, minute).atZone(paris)
    private fun timed(id: String, start: ZonedDateTime, end: ZonedDateTime, repeat: Repeat? = null, reminder: Int? = null) =
        CalendarEvent(id, title = id, start = stored(start, false), end = stored(end, false), repeat = repeat, reminder = reminder)
    private fun dates(rule: Repeat, first: String, n: Int = 20) = ruleDates(rule, LocalDate.parse(first)).take(n).map { it.toString() }.toList()
    private fun draft(start: ZonedDateTime, end: ZonedDateTime, repeat: Repeat?, title: String = "changed") =
        Draft(title, "", false, stored(start, false), stored(end, false), null, repeat)
    private fun between(series: CalendarEvent, from: String, to: String) =
        occurrences(series, at(from, 0).toInstant(), at(to, 0).toInstant(), paris)

    @Test fun `stored times are UTC, as the browser's toISOString`() {
        assertEquals("2027-03-27T23:30:00.000Z", stored(at("2027-03-28", 0, 30), false))
        assertEquals("2027-03-28", stored(at("2027-03-28", 0, 30), true))
        val ev = timed("a", at("2027-07-01", 9), at("2027-07-01", 10))
        assertEquals(at("2027-07-01", 9).toInstant(), ev.range(paris).start.toInstant())
        // All-day: the end is exclusive.
        val holiday = CalendarEvent("h", allDay = true, start = "2027-07-01", end = "2027-07-04")
        assertEquals(listOf(true, true, true, false), (1..4).map { holiday in listOf(holiday).on(LocalDate.of(2027, 7, it), paris) })
    }

    @Test fun `repeat rules`() {
        assertEquals(listOf("2027-01-30", "2027-02-01", "2027-02-03"), dates(Repeat(Repeat.DAILY, 2, count = 3), "2027-01-30"))
        // Weekly on Monday and Thursday, from a Thursday: that Thursday first.
        assertEquals(listOf("2027-01-07", "2027-01-11", "2027-01-14", "2027-01-18"), dates(Repeat(Repeat.WEEKLY, 1, listOf(1, 4), count = 4), "2027-01-07"))
        // Every other week, Sunday is the end of the week.
        assertEquals(listOf("2027-01-04", "2027-01-10", "2027-01-18", "2027-01-24"), dates(Repeat(Repeat.WEEKLY, 2, listOf(0, 1), count = 4), "2027-01-04"))
        // The 31st: months without one are skipped. Until is included.
        assertEquals(listOf("2027-01-31", "2027-03-31", "2027-05-31"), dates(Repeat(Repeat.MONTHLY, until = "2027-05-31"), "2027-01-31"))
        // 29 February: leap years only.
        assertEquals(listOf("2028-02-29", "2032-02-29"), dates(Repeat(Repeat.YEARLY), "2028-02-29", 2))
    }

    @Test fun `occurrences keep their clock time across summer time, skip exdates`() {
        val series = timed("s", at("2027-03-26", 9), at("2027-03-26", 10, 30), Repeat(Repeat.DAILY)).copy(exdates = listOf("2027-03-27"))
        val occ = between(series, "2027-03-26", "2027-03-30")
        assertEquals(listOf("2027-03-26", "2027-03-28", "2027-03-29"), occ.map { it.occurrence })
        assertEquals(listOf(9, 9, 9), occ.map { it.range(paris).start.hour })
        assertEquals("2027-03-28T07:00:00.000Z", occ[1].start) // summer time from the 28th
        assertEquals("2027-03-28T08:30:00.000Z", occ[1].end)
        // One still going on at the start of the range is included.
        val night = timed("n", at("2027-01-01", 23), at("2027-01-02", 2), Repeat(Repeat.DAILY, count = 3))
        assertEquals(listOf("2027-01-01", "2027-01-02"), between(night, "2027-01-02", "2027-01-03").map { it.occurrence })
    }

    @Test fun `reminders - one event, all-day ones at 9`() {
        assertEquals(at("2027-07-01", 8, 45).toEpochSecond(), remindAt(false, at("2027-07-01", 9), 15))
        assertEquals(at("2027-07-01", 9).toEpochSecond() - 86_400, remindAt(true, at("2027-07-01", 0), 24 * 60))
        assertNull(remindAt(false, at("2027-07-01", 9), null))
    }

    @Test fun `this event - an event of its own, the series skips that day`() {
        val series = timed("s", at("2027-01-04", 18), at("2027-01-04", 19), Repeat(Repeat.WEEKLY, 1, listOf(1, 4)))
        val occ = between(series, "2027-01-07", "2027-01-08").single()
        val (head, own) = editThis(series, occ, draft(at("2027-01-07", 19), at("2027-01-07", 20), series.repeat), paris)
        assertEquals(listOf("2027-01-07"), head.exdates)
        assertEquals(listOf("s", null, false), listOf(own.seriesId, own.repeat, own.isSeries))
        assertEquals(stored(at("2027-01-07", 19), false), own.start)
        val (deleted) = deleteThis(series, occ)
        assertEquals(listOf("2027-01-07"), deleted.exdates)
    }

    @Test fun `all events - a moved day moves every occurrence and the weekdays`() {
        val series = timed("s", at("2027-01-04", 18), at("2027-01-04", 19), Repeat(Repeat.WEEKLY, 1, listOf(1, 3))).copy(exdates = listOf("2027-01-13"))
        val occ = between(series, "2027-01-11", "2027-01-12").single() // a Monday
        val (moved) = editAll(series, occ, draft(at("2027-01-12", 8), at("2027-01-12", 9), series.repeat), paris)
        assertEquals(Repeat(Repeat.WEEKLY, 1, listOf(2, 4)), moved.repeat)
        assertEquals(stored(at("2027-01-05", 8), false), moved.start)
        assertEquals(listOf("2027-01-14"), moved.exdates)
        assertEquals("changed", moved.title)
        assertNull(moved.remindAt) // a series' reminders go as a schedule
    }

    @Test fun `this and following - the series ends, a new one starts, counts still add up`() {
        val series = timed("s", at("2027-01-04", 18), at("2027-01-04", 19), Repeat(Repeat.DAILY, count = 10)).copy(exdates = listOf("2027-01-05", "2027-01-09"))
        val override = timed("o", at("2027-01-10", 7), at("2027-01-10", 8)).copy(seriesId = "s")
        val early = timed("e", at("2027-01-06", 7), at("2027-01-06", 8)).copy(seriesId = "s")
        val occ = between(series, "2027-01-08", "2027-01-09").single()
        val changes = editFollowing(series, occ, draft(at("2027-01-08", 20), at("2027-01-08", 21), series.repeat), listOf(override, early), paris)
        val (head, tail) = changes
        assertEquals(Repeat(Repeat.DAILY, until = "2027-01-07"), head.repeat)
        assertEquals(listOf("2027-01-05"), head.exdates)
        assertEquals(Repeat(Repeat.DAILY, count = 6), tail.repeat) // 4 dates before, 10 in all
        assertEquals(listOf("2027-01-09"), tail.exdates)
        assertEquals(listOf("o" to tail.id), changes.drop(2).map { it.id to it.seriesId })
        // From the first one: the same as all events.
        val first = between(series, "2027-01-04", "2027-01-05").single()
        assertEquals("s", editFollowing(series, first, draft(at("2027-01-04", 20), at("2027-01-04", 21), series.repeat), emptyList(), paris).single().id)

        val deleted = deleteFollowing(series, occ, listOf(override, early), paris)
        assertEquals(listOf("2027-01-07"), deleted.map { it.repeat?.until }.take(1))
        assertEquals(listOf("o" to true), deleted.drop(1).map { it.id to it.deleted })
        assertEquals(listOf(true, true), deleteAll(series, listOf(override)).map { it.deleted })
    }

    @Test fun `a rule is the same whatever the order of its days`() {
        assertTrue(sameRule(Repeat(Repeat.WEEKLY, 1, listOf(4, 1)), Repeat(Repeat.WEEKLY, 0, listOf(1, 4))))
        assertFalse(sameRule(Repeat(Repeat.WEEKLY, 1, listOf(1)), Repeat(Repeat.WEEKLY, 1, listOf(1), count = 3)))
        assertFalse(sameRule(null, Repeat(Repeat.DAILY)))
    }

    @Test fun `encrypted the website's way, bound to the event`() {
        val key = ByteArray(32) { it.toByte() }
        val ev = timed("e1", at("2027-07-01", 9), at("2027-07-01", 10), Repeat(Repeat.WEEKLY, 1, listOf(4), until = "2027-08-01"), 15)
            .copy(title = "Réunion 🚀", notes = "notes", exdates = listOf("2027-07-08"), updatedAt = 5)
        val wire = ev.encrypted(key)
        assertTrue(wire.data.startsWith("v1."))
        assertFalse(wire.data.contains("Réunion"))
        assertEquals(ev, wire.decrypted(key))
        assertNull("bound to its id", wire.copy(id = "e2").decrypted(key))
        // What the website writes for a single event: no repeat, no exdates.
        val web = WireEvent("w", E2ee.encrypt(key, """{"title":"Web","notes":"","reminder":null}""", "calendar-event:w"), false,
            stored(at("2027-07-01", 9), false), stored(at("2027-07-01", 10), false), updatedAt = 1)
        assertEquals(listOf("Web", null, emptyList<String>()), web.decrypted(key)!!.let { listOf(it.title, it.repeat, it.exdates) })
    }

    @Test fun `the server can read the times, not change them`() {
        val key = ByteArray(32) { it.toByte() }
        val ev = timed("e1", at("2027-07-01", 9), at("2027-07-01", 10), reminder = 15).copy(title = "Dentist", seriesId = "s1", updatedAt = 5)
        val wire = ev.encrypted(key)
        assertEquals(listOf(ev.start, ev.end), listOf(wire.start, wire.end)) // readable, for the server
        val moved = wire.copy(start = stored(at("2027-07-02", 9), false), end = stored(at("2027-07-02", 18), false), allDay = true, seriesId = null)
        assertEquals("what the phone saved counts", ev, moved.decrypted(key))
        // Saved by an older app or the website, without the copies: the readable times count.
        val old = WireEvent("o", E2ee.encrypt(key, """{"title":"Old","notes":"","reminder":null}""", "calendar-event:o"), false,
            stored(at("2027-07-01", 9), false), stored(at("2027-07-01", 10), false), seriesId = "s1", updatedAt = 1)
        assertEquals(listOf(old.start, old.end, "s1"), old.decrypted(key)!!.let { listOf(it.start, it.end, it.seriesId) })
    }
}
