package com.meowmba.projects

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.Assert.*

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectTeamTest {
    private val local = TeamRoute("device", "On device", "local-A", true)
    private val remote = TeamRoute("service", "Service A", "cloud-B", false)
    private val third = TeamRoute("third", "Service C", "model-C", false)
    private fun project(id: String = "A") = ProjectTeam(id, "Test project", "Compare red and green").let { t ->
        t.copy(members = t.members.map(local::select))
    }
    private inner class Fake : TeamBackend {
        var stored: String? = null
        var available = listOf(local, remote, third)
        val calls = mutableListOf<Pair<Teammate, String>>()
        var respond: suspend (Int) -> String = { "result-" + it }
        var failedWrite = -1
        var diskFull = false
        var writes = 0
        override fun routes() = available
        override fun load() = stored
        override fun store(data: String) {
            writes++
            if (diskFull || writes == failedWrite) error("write failed")
            stored = data
        }
        override suspend fun ask(member: Teammate, prompt: String): String {
            calls += member to prompt
            return respond(calls.size)
        }
    }

    @Test fun projectsChooseInstalledLocalBeforeAnyNetworkService() = runTest {
        val f = Fake()
        val qwen = TeamRoute("qwen4", "Qwen 4", "Phone model", true)
        f.available = listOf(remote, local.copy(unavailable = "Not installed"), qwen)
        val c = TeamCoordinator(this, f)
        val id = c.create("Local first")
        assertEquals("project-1", id)
        val draft = c.book.value.projects.single()
        assertTrue(draft.members.all { it.service == qwen.id && it.model == qwen.defaultModel })
        assertTrue(c.save(draft.copy(brief = "Offline test")))
        f.available = listOf(remote, local.copy(unavailable = "Not installed"))
        c.start(draft.id, listOf(remote))
        advanceUntilIdle()
        assertTrue(f.calls.isEmpty())
        assertTrue(c.newDraft("B", "Offline draft").members.all { it.service == local.id })
    }

    @Test fun deskShowsOnlyTheActiveTeamAndReportsRealProgress() = runTest {
        val f = Fake()
        val c = TeamCoordinator(this, f)
        val t = project()
        val four = t.members + listOf(local.select(Teammate("Sage", "Research")), local.select(Teammate("Kit", "Test")))
        assertFalse(c.save(t.copy(members = four + local.select(Teammate("Extra", "Overflow")))))
        assertTrue(c.save(t.copy(members = four)))
        val scenes = mutableListOf<TeamActivity>()
        f.respond = { n -> scenes += checkNotNull(c.activity.value); "result-" + n }
        c.start(t.id)
        runCurrent()
        assertEquals((0..5).toList(), scenes.map { it.completed })
        assertEquals(listOf("Planning", "Scout working", "Check working", "Sage working", "Kit working",
            "Combining results"), scenes.map { it.stage })
        assertTrue(scenes.all { it.projectId == t.id && it.names == four.drop(1).map { it.name } && !it.done })
        assertEquals(6, c.activity.value?.completed)
        assertTrue(c.activity.value?.done == true)
        assertTrue(c.remove(t.id))
        assertNull(c.activity.value)
        advanceUntilIdle()
    }

    @Test fun leadDelegatesThenSynthesizesAcrossIndependentServices() = runTest {
        val f = Fake()
        val c = TeamCoordinator(this, f)
        val t = project()
        val members = listOf(t.members[0], remote.select(t.members[1]), third.select(t.members[2]))
        assertTrue(c.save(t.copy(members = members)))
        c.start("A")
        advanceUntilIdle()
        assertTrue(f.calls.isEmpty())
        c.start("A", listOf(remote, third))
        c.start("A", listOf(remote, third))
        advanceUntilIdle()
        assertEquals(listOf("local-A", "cloud-B", "model-C", "local-A"), f.calls.map { it.first.model })
        assertTrue(f.calls[1].second.contains("result-1"))
        assertFalse(f.calls[2].second.contains("result-2"))
        assertTrue(f.calls[3].second.contains("result-2") && f.calls[3].second.contains("result-3"))
        assertEquals("result-4", TeamCoordinator(this, f).book.value.projects.single().answers.last())
        assertEquals("Complete", c.book.value.projects.single().phase)
        assertNull(c.active.value)
        assertNull(c.activity.value)
    }

    @Test fun lostRouteHasNoCloudFallbackAndRetryPreservesPrefix() = runTest {
        val f = Fake()
        val c = TeamCoordinator(this, f)
        c.save(project())
        f.respond = { n -> if (n == 1) f.available = listOf(remote); "saved-" + n }
        c.start("A")
        advanceUntilIdle()
        assertEquals(1, f.calls.size)
        assertEquals("Paused", c.book.value.projects.single().phase)
        f.available = listOf(local)
        val reopened = TeamCoordinator(this, f)
        reopened.start("A")
        advanceUntilIdle()
        assertEquals(listOf("Meow","Scout","Check","Meow"), f.calls.map { it.first.name })
        assertTrue(f.calls.all { it.first.service == "device" })
        assertTrue(reopened.book.value.projects.single().finished)
    }

    @Test fun interruptionDoesNotReplayAndStopDoesNotAdvance() = runTest {
        val wait = CompletableDeferred<String>()
        val f = Fake()
        f.respond = { if (it == 1) "assigned" else wait.await() }
        val c = TeamCoordinator(this, f)
        c.save(project())
        c.start("A")
        runCurrent()
        assertEquals("A", c.active.value)
        assertEquals(1, c.activity.value?.completed)
        assertFalse(c.remove("A"))
        assertFalse(c.save(project().copy(brief = "replace")))
        val recovered = TeamCoordinator(this, f)
        assertEquals("Paused", recovered.book.value.projects.single().phase)
        assertEquals(2, f.calls.size)
        c.stop("A")
        runCurrent()
        wait.complete("stale")
        advanceUntilIdle()
        assertEquals(listOf("assigned"), c.book.value.projects.single().answers)
        assertNull(c.active.value)
    }

    @Test fun changingServiceDestinationRequiresAnotherConfirmation() = runTest {
        val f = Fake()
        val c = TeamCoordinator(this, f)
        c.save(project().let { it.copy(members = it.members.map(remote::select)) })
        f.respond = { f.available = listOf(remote.copy(label = "different host")); "done" }
        c.start("A", listOf(remote))
        advanceUntilIdle()
        assertEquals(1, f.calls.size)
        assertEquals("Paused", c.book.value.projects.single().phase)
    }

    @Test fun invalidResultsStopBeforeAnotherCall() = runTest {
        for (x in listOf("", "x".repeat(6001))) {
            val f = Fake()
            val c = TeamCoordinator(this, f)
            c.save(project())
            f.respond = { x }
            c.start("A")
            advanceUntilIdle()
            assertEquals(1, f.calls.size)
            assertTrue(c.book.value.projects.single().answers.isEmpty())
            assertEquals("Paused", c.book.value.projects.single().phase)
        }
    }

    @Test fun transientWriteFailureSurvivesRelaunchWithoutChargingTwice() = runTest {
        val f = Fake()
        val c = TeamCoordinator(this, f)
        c.save(project().let { it.copy(members = it.members.map(remote::select)) })
        f.failedWrite = 3
        c.start("A", listOf(remote))
        advanceUntilIdle()
        assertEquals(1, f.calls.size)
        val reopened = TeamCoordinator(this, f)
        val paused = reopened.book.value.projects.single()
        assertEquals("Paused", paused.phase)
        assertEquals(listOf("result-1"), paused.answers)
        reopened.start("A", listOf(remote))
        advanceUntilIdle()
        assertEquals(listOf("Meow","Scout","Check","Meow"), f.calls.map { it.first.name })
    }

    @Test fun retrySavingNeverReplaysTheHelperOrFinalAnswer() = runTest {
        for (failedStep in listOf(2,4)) {
            val f = Fake()
            val c = TeamCoordinator(this, f)
            c.save(project())
            f.respond = { n -> if (n == failedStep) f.diskFull = true; "reply-" + n }
            c.start("A")
            advanceUntilIdle()
            assertTrue(c.unsaved.value)
            assertEquals("reply-" + failedStep, c.book.value.projects.single().answers.last())
            assertFalse(c.retrySave())
            f.diskFull = false
            c.start("A")
            advanceUntilIdle()
            assertEquals(failedStep, f.calls.size)
            assertTrue(c.retrySave())
            assertFalse(c.unsaved.value)
            val restored = TeamCoordinator(this, f)
            restored.start("A")
            advanceUntilIdle()
            assertTrue(restored.book.value.projects.single().finished)
            assertEquals(4, f.calls.size)
        }
    }

    @Test fun corruptFileNeverGetsOverwritten() = runTest {
        val f = Fake()
        f.stored = "{oops"
        val c = TeamCoordinator(this, f)
        assertFalse(c.save(project()))
        assertNull(c.create("Nothing"))
        assertEquals("{oops", f.stored)
    }

    @Test fun projectsStaySeparateAndNewBriefResetsOldAnswers() = runTest {
        val f = Fake()
        val c = TeamCoordinator(this, f)
        c.save(project("B").copy(brief = "Private text"))
        c.save(project("A"))
        c.start("A")
        advanceUntilIdle()
        assertTrue(f.calls.none { "Private text" in it.second })
        assertTrue(c.save(project("A").copy(brief = "Fresh brief")))
        assertTrue(c.book.value.projects.first().answers.isEmpty())
        assertTrue(c.remove("A"))
        assertEquals("Private text", TeamCoordinator(this, f).book.value.projects.single().brief)
    }

    @Test fun serviceTimeoutPausesAndDuplicateNamesAreRefused() = runTest {
        val f = Fake()
        val c = TeamCoordinator(this, f)
        val t = project()
        assertFalse(c.save(t.copy(members = listOf(t.members.first(), t.members.first()))))
        c.save(t)
        f.respond = { CompletableDeferred<String>().await() }
        c.start(t.id)
        advanceUntilIdle()
        assertEquals(1, f.calls.size)
        assertEquals("Paused", c.book.value.projects.single().phase)
        assertTrue("timed out" in c.book.value.projects.single().issue)
    }
}
