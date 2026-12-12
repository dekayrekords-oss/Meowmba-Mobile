package com.example.meowmba

import com.example.meowmba.core.agent.Lfm3SpeechOwnership
import org.junit.Assert.*
import org.junit.Test

class Lfm3SpeechOwnershipIsolationTest {
    @Test fun twoAdaptersCleanOnlyTheirOwnUnclaimedSpeechFiles() {
        val ownership = Lfm3SpeechOwnership()
        val first = Any()
        val second = Any()
        ownership.created("first-1.wav", first)
        ownership.created("second.wav", second)
        ownership.created("first-2.wav", first)
        val deleted = mutableListOf<String>()
        ownership.cleanupOwner(first) { deleted += it }
        assertEquals(listOf("first-1.wav", "first-2.wav"), deleted)
        assertFalse(ownership.claim("first-1.wav"))
        assertFalse(ownership.claim("first-2.wav"))
        assertTrue(ownership.claim("second.wav"))
        ownership.cleanup { fail("All remaining files were already claimed") }
    }

    @Test fun equalButDifferentTokensDoNotShareCleanupAuthority() {
        data class EqualToken(val value: Int)
        val first = EqualToken(7)
        val second = EqualToken(7)
        assertEquals(first, second)
        assertNotSame(first, second)
        val ownership = Lfm3SpeechOwnership()
        ownership.created("first.wav", first)
        ownership.created("second.wav", second)
        val deleted = mutableListOf<String>()
        ownership.cleanupOwner(first) { deleted += it }
        assertEquals(listOf("first.wav"), deleted)
        assertTrue(ownership.claim("second.wav"))
        ownership.cleanup { fail("No pending path should remain") }
    }

    @Test fun aSuccessfulClaimTransfersOwnershipBeforeAnyScopedCleanup() {
        val owner = Any()
        val other = Any()
        val ownership = Lfm3SpeechOwnership()
        ownership.created("claimed.wav", owner)
        ownership.created("unclaimed.wav", owner)
        ownership.created("other.wav", other)
        val accepted = mutableListOf<String>()
        assertTrue(ownership.claim("claimed.wav") { accepted += "claimed.wav" })
        val deleted = mutableListOf<String>()
        ownership.cleanupOwner(owner) { deleted += it }
        assertEquals(listOf("claimed.wav"), accepted)
        assertEquals(listOf("unclaimed.wav"), deleted)
        ownership.cleanup { deleted += it }
        assertEquals(listOf("unclaimed.wav", "other.wav"), deleted)
        assertFalse(ownership.claim("claimed.wav"))
    }

    @Test fun failedDeletionKeepsItsOwnerForRetryAndLeavesOtherOwnersAlone() {
        val owner = Any()
        val other = Any()
        val ownership = Lfm3SpeechOwnership()
        ownership.created("first.wav", owner)
        ownership.created("other.wav", other)
        ownership.created("second.wav", owner)
        val failure = IllegalStateException("synthetic delete failure")
        try {
            ownership.cleanupOwner(owner) { throw failure }
            fail("Deletion failure must retain pending ownership")
        } catch (actual: IllegalStateException) { assertSame(failure, actual) }
        val deleted = mutableListOf<String>()
        ownership.cleanupOwner(Any()) { fail("Unrelated owner cannot retry these files") }
        ownership.cleanupOwner(owner) { deleted += it }
        assertEquals(listOf("first.wav", "second.wav"), deleted)
        assertTrue(ownership.claim("other.wav"))
        ownership.cleanup { fail("Retry and claim should empty ownership") }
    }

    @Test fun partialCleanupDoesNotReDeleteSuccessfulFilesOnRetry() {
        val owner = Any()
        val other = Any()
        val ownership = Lfm3SpeechOwnership()
        ownership.created("first.wav", owner)
        ownership.created("other.wav", other)
        ownership.created("second.wav", owner)
        val deleted = mutableListOf<String>()
        val failure = IllegalStateException("second deletion failed")
        try {
            ownership.cleanupOwner(owner) {
                if (it == "second.wav") throw failure
                deleted += it
            }
            fail("Expected the second deletion to fail")
        } catch (actual: IllegalStateException) { assertSame(failure, actual) }
        assertEquals(listOf("first.wav"), deleted)
        ownership.cleanupOwner(owner) { deleted += it }
        assertEquals(listOf("first.wav", "second.wav"), deleted)
        ownership.cleanupOwner(other) { deleted += it }
        assertEquals(listOf("first.wav", "second.wav", "other.wav"), deleted)
        ownership.cleanup { fail("All pending paths were deleted") }
    }

    @Test fun duplicateCreationCannotReplaceTheOriginalOwner() {
        val originalOwner = Any()
        val unexpectedOwner = Any()
        val ownership = Lfm3SpeechOwnership()
        ownership.created("same.wav", originalOwner)
        try {
            ownership.created("same.wav", unexpectedOwner)
            fail("A duplicate path must not overwrite ownership")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("already pending"))
        }
        ownership.cleanupOwner(unexpectedOwner) { fail("Duplicate creation must not acquire the file") }
        val deleted = mutableListOf<String>()
        ownership.cleanupOwner(originalOwner) { deleted += it }
        assertEquals(listOf("same.wav"), deleted)
    }

    @Test fun failedCollectorClaimRetainsTheExactOriginalOwner() {
        val originalOwner = Any()
        val other = Any()
        val ownership = Lfm3SpeechOwnership()
        ownership.created("claim.wav", originalOwner)
        val failure = OutOfMemoryError("synthetic collector ownership allocation")
        try {
            ownership.claim("claim.wav") { throw failure }
            fail("A failed collector must not take ownership")
        } catch (actual: OutOfMemoryError) { assertSame(failure, actual) }
        ownership.cleanupOwner(other) { fail("Failed claim must not transfer to another owner") }
        val deleted = mutableListOf<String>()
        ownership.cleanupOwner(originalOwner) { deleted += it }
        assertEquals(listOf("claim.wav"), deleted)
        ownership.cleanup { fail("The retained file was cleaned") }
    }

    @Test fun abandoningAPathAllowsNewOwnershipWithoutGrantingOldCleanupAuthority() {
        val oldOwner = Any()
        val newOwner = Any()
        val ownership = Lfm3SpeechOwnership()
        ownership.created("reused-fixture.wav", oldOwner)
        ownership.abandon("reused-fixture.wav")
        ownership.created("reused-fixture.wav", newOwner)
        ownership.cleanupOwner(oldOwner) { fail("Abandoned ownership must not affect the new owner") }
        assertTrue(ownership.claim("reused-fixture.wav"))
        ownership.cleanup { fail("The new owner already claimed the file") }
    }

    @Test fun legacyUnscopedCreationClaimAbandonAndGlobalCleanupKeepTheirContract() {
        val scoped = Any()
        val ownership = Lfm3SpeechOwnership()
        ownership.created("legacy-claimed.wav")
        ownership.created("legacy-abandoned.wav")
        ownership.created("legacy-pending.wav")
        ownership.created("scoped.wav", scoped)
        assertTrue(ownership.claim("legacy-claimed.wav"))
        assertFalse(ownership.claim("legacy-claimed.wav"))
        ownership.abandon("legacy-abandoned.wav")
        val deleted = mutableListOf<String>()
        ownership.cleanupOwner(scoped) { deleted += it }
        assertEquals(listOf("scoped.wav"), deleted)
        ownership.cleanup { deleted += it }
        assertEquals(listOf("scoped.wav", "legacy-pending.wav"), deleted)
        ownership.cleanup { fail("Global cleanup must remove successful entries") }
    }

    @Test fun repeatedOwnerCyclesLeaveNoExtraPendingPaths() {
        val ownership = Lfm3SpeechOwnership()
        val oldOwner = Any()
        val newOwner = Any()
        repeat(100) {
            // Reusing fixture paths deliberately exposes accidental retention:
            // a still-pending entry would make the next created() fail.
            ownership.created("claimed.wav", oldOwner)
            ownership.created("old.wav", oldOwner)
            ownership.created("new.wav", newOwner)
            ownership.created("legacy.wav")
            assertTrue(ownership.claim("claimed.wav"))
            val deleted = mutableListOf<String>()
            ownership.cleanupOwner(oldOwner) { deleted += it }
            assertEquals(listOf("old.wav"), deleted)
            ownership.cleanupOwner(newOwner) { deleted += it }
            assertEquals(listOf("old.wav", "new.wav"), deleted)
            ownership.cleanup { deleted += it }
            assertEquals(listOf("old.wav", "new.wav", "legacy.wav"), deleted)
            ownership.cleanup { fail("No extra pending owner/path should survive a cycle") }
        }
    }
}
