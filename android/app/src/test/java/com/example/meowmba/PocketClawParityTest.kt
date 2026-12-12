package com.example.meowmba

import com.example.meowmba.core.database.RoutineEntity
import com.example.meowmba.core.flow.Urgency
import com.example.meowmba.core.flow.sources.FlowNotificationHub.Posted
import com.example.meowmba.core.flow.watch.EntryKind
import com.example.meowmba.core.flow.watch.EntryStatus
import com.example.meowmba.core.flow.watch.MatterState
import com.example.meowmba.core.flow.watch.RoutineRuns
import com.example.meowmba.core.flow.watch.TopThree
import com.example.meowmba.core.flow.watch.Topic
import com.example.meowmba.core.flow.watch.Watch
import com.example.meowmba.core.flow.watch.WatchOrigin
import com.example.meowmba.core.flow.watch.WatchStatus
import com.example.meowmba.core.prepared.PreparedWork
import com.example.meowmba.core.prepared.Preparers
import com.example.meowmba.core.routines.RoutineDays
import com.example.meowmba.core.routines.RoutineScheduler
import com.example.meowmba.core.work.ToolRequestParser
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PocketClawParityTest {
    private val zone = ZoneId.of("America/Phoenix")
    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int = 0) = LocalDateTime.of(y, mo, d, h, mi).atZone(zone).toInstant().toEpochMilli()

    // ── Plain-language schedules ──

    @Test fun plainLanguageSchedulesAreUnderstood() {
        val weekday = ToolRequestParser.parse("remind me every weekday at 7 to take my pills")!!
        assertEquals("07:00", weekday.timeOfDay)
        assertEquals(RoutineDays.WEEKDAYS, weekday.days)
        assertEquals("Time for Take My Pills.", weekday.message)

        val named = ToolRequestParser.parse("remind me mondays and thursdays at 6pm to put the bins out")!!
        assertEquals("18:00", named.timeOfDay)
        assertEquals(setOf(DayOfWeek.MONDAY, DayOfWeek.THURSDAY), named.days)

        val interval = ToolRequestParser.parse("every 3 hours remind me to stretch")!!
        assertEquals(180, interval.intervalMinutes)
        assertNull(interval.timeOfDay)

        val weekend = ToolRequestParser.parse("make a tool that plays music on weekends at 9 am")!!
        assertEquals(RoutineDays.WEEKEND, weekend.days)
        assertEquals("play_music", weekend.action)

        // The existing kind still works, and ordinary chat is not taken as a routine.
        assertEquals("07:00", ToolRequestParser.parse("make a tool automatic music player at 7 am")!!.timeOfDay)
        assertNull(ToolRequestParser.parse("remind me to call dana"))
        assertNull(ToolRequestParser.parse("what do you do every day"))
        assertNull(ToolRequestParser.parseInterval("every 5 minutes"))
    }

    @Test fun describedTheWayAPersonWouldSayIt() {
        assertEquals("every weekday at 7:00 AM", RoutineDays.describe("07:00", null, RoutineDays.WEEKDAYS))
        assertEquals("Mondays and Thursdays at 6:00 PM",
            RoutineDays.describe("18:00", null, setOf(DayOfWeek.THURSDAY, DayOfWeek.MONDAY)).replaceFirstChar { it.uppercaseChar() })
        assertEquals("every 3 hours", RoutineDays.describe(null, 180, null))
        assertEquals("every day at 12:30 PM", RoutineDays.describe("12:30", null, null))
        assertEquals(RoutineDays.WEEKDAYS, RoutineDays.decode(RoutineDays.encode(RoutineDays.WEEKDAYS)))
        assertNull(RoutineDays.decode("1,2,3,4,5,6,7"))
    }

    @Test fun aWeekdayRoutineSkipsTheWeekend() {
        val tz = TimeZone.getTimeZone(zone)
        val routine = RoutineEntity(name = "pills", timeOfDay = "07:00")
        // Friday 2026-12-11 08:00: next is Monday 07:00, not Saturday.
        assertEquals(at(2026, 12, 14, 7), RoutineScheduler.nextTrigger(routine, at(2026, 12, 11, 8), tz, RoutineDays.WEEKDAYS))
        // Friday 06:00: still today.
        assertEquals(at(2026, 12, 11, 7), RoutineScheduler.nextTrigger(routine, at(2026, 12, 11, 6), tz, RoutineDays.WEEKDAYS))
        // No days: every day, as before.
        assertEquals(at(2026, 12, 12, 7), RoutineScheduler.nextTrigger(routine, at(2026, 12, 11, 8), tz))
    }

    // ── Top three ──

    private fun watch(id: String, title: String, deadline: Long? = null, urgency: Urgency = Urgency.USEFUL,
        status: WatchStatus = WatchStatus.ACTIVE, state: MatterState = MatterState.NOTICE, amount: Long? = null, topic: Topic = Topic.MONEY) =
        Watch(id = id, matterKey = id, title = title, reason = "r", origin = WatchOrigin.INFERRED, topic = topic,
            createdAt = 0, updatedAt = 0, status = status, state = state, deadlineAt = deadline, amountCents = amount, urgency = urgency)

    @Test fun theMostPressingOpenMattersComeFirst() {
        val now = at(2026, 12, 8, 7)
        val picked = TopThree.pick(listOf(
            watch("later", "Car insurance renewal", deadline = at(2026, 12, 12, 17)),
            watch("done", "Old refund", state = MatterState.COMPLETED),
            watch("stopped", "Muted thing", status = WatchStatus.STOPPED),
            watch("today", "Electric bill", deadline = at(2026, 12, 8, 17), amount = 8_450),
            watch("late", "Library books", deadline = at(2026, 12, 6, 12)),
            watch("quiet", "Newsletter", urgency = Urgency.NOT_NOW, topic = Topic.OTHER),
        ), now, zone)
        assertEquals(listOf("late", "today", "later"), picked.map { it.watchId })
        assertEquals("Library books, overdue since Sunday", picked[0].line)
        assertEquals("Electric bill ($84.50), due today", picked[1].line)
        assertEquals("Car insurance renewal, due Saturday", picked[2].line)
        val spoken = TopThree.spoken(picked.map { it.line })!!
        assertTrue(spoken.startsWith("Your top three today. First, Library books"))
        assertNull(TopThree.spoken(emptyList()))
    }

    // ── Reply drafts ──

    private fun message(sender: String, text: String, category: String = "msg", pkg: String = "com.google.android.apps.messaging") =
        Posted(pkg, "Messages", category, sender, "k-$text", 1_000, text = text)

    @Test fun aPersonsQuestionGetsAReplyDraftThatIsNeverSent() {
        val work = Preparers.prepare(message("Dana Lee", "Are you free for dinner on Friday?"), 2_000)!!
        assertEquals(PreparedWork.Kind.REPLY, work.kind)
        assertEquals("Reply to Dana Lee", work.title)
        assertTrue(work.draft.contains("Hi Dana, yes, that works for me."))
        assertTrue(work.draft.contains("Meow does not send this"))
        // A different question from the same person gets its own draft.
        val other = Preparers.prepare(message("Dana Lee", "Can you send me the photos?"), 2_000)!!
        assertFalse(other.id == work.id)
        assertTrue(other.draft.contains("[Your answer.]"))
    }

    @Test fun statementsCodesAndSocialPostsGetNoReplyDraft() {
        assertNull(Preparers.prepare(message("Dana Lee", "Running 5 minutes late"), 2_000))
        assertNull(Preparers.prepare(message("Bank", "Your verification code is 123456. Can you keep it safe?"), 2_000))
        assertNull(Preparers.prepare(message("Sam", "Sam commented on your post: lol what?", category = "social",
            pkg = "com.facebook.katana"), 2_000))
    }

    // ── Run records ──

    @Test fun eachRoutineRunIsItsOwnQuietFlowRecord() {
        val ok = RoutineRuns.entry(4, "Morning brief", "Good morning! Your top three today.", true, 5_000, "Dec 9, 2026, 8:00 AM", zone)
        assertEquals(EntryKind.ROUTINE, ok.kind)
        assertEquals("Morning brief ran", ok.title)
        assertEquals(EntryStatus.SEEN, ok.status)
        assertEquals("Next run: Dec 9, 2026, 8:00 AM.", ok.detail.nextStep)
        val failed = RoutineRuns.entry(5, "Music", "Spotify isn't installed.", false, 6_000, null, zone)
        assertEquals("Music could not finish", failed.title)
        assertEquals(EntryStatus.NEW, failed.status)
        val many = (1..25).map { RoutineRuns.entry(1, "R", "x", true, it.toLong(), null, zone) }
        val extra = RoutineRuns.overflow(many)
        assertEquals(5, extra.size)
        assertTrue(extra.all { it.createdAt <= 5 })
        assertNotNull(ok.detail.dates.singleOrNull())
    }
}
