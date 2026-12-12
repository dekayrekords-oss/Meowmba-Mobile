package com.example.meowmba

import com.example.meowmba.core.audio.BargeInPartialPolicy
import com.example.meowmba.core.audio.SpokenInterruptionSensitivity
import org.junit.Assert.*
import org.junit.Test

class BargeInPartialPolicyTest {
    @Test fun sensitivityAlsoBoundsOrdinaryFinalsWithoutDelayingExplicitNonEchoControls() {
        for (sensitivity in SpokenInterruptionSensitivity.entries) {
            val policy = BargeInPartialPolicy.forSensitivity(sensitivity)
            assertTrue(policy.acceptsFinal("please explain the moon", echo = false))
            assertTrue(policy.acceptsFinal("stop", echo = false, explicit = true))
            assertFalse(policy.acceptsFinal("stop", echo = true, explicit = true))
            assertFalse(policy.acceptsFinal("uh", echo = false))
            assertFalse(policy.acceptsFinal("x".repeat(1_025), echo = false))
        }
        assertTrue(BargeInPartialPolicy.forSensitivity(SpokenInterruptionSensitivity.HIGH)
            .acceptsFinal("what next", echo = false))
        assertFalse(BargeInPartialPolicy.forSensitivity(SpokenInterruptionSensitivity.LOW)
            .acceptsFinal("what next", echo = false))
    }

    @Test fun sensitivitySelectsRealPhraseStabilityWindows() {
        for (sensitivity in SpokenInterruptionSensitivity.entries) {
            val policy = BargeInPartialPolicy.forSensitivity(sensitivity)
            assertEquals(sensitivity.stableMs, policy.stableMs)
            assertFalse(policy.observe("please explain the moon", false, 0).trigger)
            assertFalse(policy.observe("please explain the moon", false, sensitivity.stableMs - 1).trigger)
            assertTrue(policy.observe("please explain the moon", false, sensitivity.stableMs).trigger)
        }
        assertTrue(SpokenInterruptionSensitivity.LOW.stableMs > SpokenInterruptionSensitivity.BALANCED.stableMs)
        assertTrue(SpokenInterruptionSensitivity.BALANCED.stableMs > SpokenInterruptionSensitivity.HIGH.stableMs)
    }

    @Test fun higherSensitivityAdmitsShorterNovelPhrasesWithoutRelaxingEchoProtection() {
        val high = BargeInPartialPolicy.forSensitivity(SpokenInterruptionSensitivity.HIGH)
        high.observe("what next", false, 0)
        assertTrue(high.observe("what next", false, SpokenInterruptionSensitivity.HIGH.stableMs).trigger)
        for (sensitivity in listOf(SpokenInterruptionSensitivity.LOW, SpokenInterruptionSensitivity.BALANCED)) {
            val policy = BargeInPartialPolicy.forSensitivity(sensitivity)
            assertEquals(BargeInPartialPolicy.Reason.TOO_SHORT, policy.observe("what next", false, 0).reason)
            assertFalse(policy.observe("what next", false, 2_000).trigger)
        }
        for (sensitivity in SpokenInterruptionSensitivity.entries) {
            val policy = BargeInPartialPolicy.forSensitivity(sensitivity)
            assertFalse(policy.observe("hey meow", true, 0, explicit = true).trigger)
        }
    }
    @Test fun ordinaryNovelSpeechRequiresAStableWindow() {
        val policy = BargeInPartialPolicy()
        assertEquals(BargeInPartialPolicy.Reason.CANDIDATE, policy.observe("I have another question", false, 1_000).reason)
        assertFalse(policy.observe("I have another question", false, 1_179).trigger)
        assertTrue(policy.observe("I have another question", false, 1_180).trigger)
    }

    @Test fun growingWholeWordPrefixCanBecomeStable() {
        val policy = BargeInPartialPolicy()
        assertFalse(policy.observe("another question", false, 0).trigger)
        assertTrue(policy.observe("another question about tomorrow", false, 180).trigger)
    }

    @Test fun rewrittenOrRetractedHypothesisRestartsStability() {
        val policy = BargeInPartialPolicy()
        policy.observe("another question about tomorrow", false, 0)
        assertFalse(policy.observe("another question", false, 180).trigger)
        assertFalse(policy.observe("different request", false, 360).trigger)
        assertTrue(policy.observe("different request", false, 540).trigger)
    }

    @Test fun characterPrefixWithoutWholeWordBoundaryIsNotStable() {
        val policy = BargeInPartialPolicy()
        policy.observe("another question", false, 0)
        assertFalse(policy.observe("another questionnaire", false, 180).trigger)
    }

    @Test fun echoRejectsNovelAndExplicitCandidatesAndClearsPendingSpeech() {
        val policy = BargeInPartialPolicy()
        policy.observe("another question", false, 0)
        assertEquals(BargeInPartialPolicy.Reason.ECHO, policy.observe("another question", true, 180).reason)
        assertFalse(policy.observe("another question", false, 181).trigger)
        assertEquals(BargeInPartialPolicy.Reason.ECHO, policy.observe("stop", true, 400, explicit = true).reason)
        assertFalse(policy.observe("another question", false, 401).trigger)
    }

    @Test fun explicitWakeOrStopPreservesImmediateNonEchoInterruption() {
        for (phrase in listOf("hey meow", "stop", "wait stop that")) {
            val policy = BargeInPartialPolicy()
            val decision = policy.observe(phrase, false, 0, explicit = true)
            assertTrue(phrase, decision.trigger)
            assertEquals(BargeInPartialPolicy.Reason.EXPLICIT, decision.reason)
        }
    }

    @Test fun blankNoiseShortAndNumericOnlyPartialsDoNotInterrupt() {
        for (phrase in listOf("", " ... ", "uh", "hello", "a b", "1234 5678")) {
            val policy = BargeInPartialPolicy()
            assertFalse(phrase, policy.observe(phrase, false, 0).trigger)
            assertFalse(phrase, policy.observe(phrase, false, 1_000).trigger)
        }
        assertFalse(BargeInPartialPolicy().observe("a", false, 0, explicit = true).trigger)
    }

    @Test fun caseWhitespaceAndPunctuationNormalizeToTheSameCandidate() {
        val policy = BargeInPartialPolicy()
        policy.observe("Another,    QUESTION!", false, 0)
        assertTrue(policy.observe("another question", false, 180).trigger)
    }

    @Test fun triggerIsEmittedOncePerWatchAndResetDropsOldCandidate() {
        val policy = BargeInPartialPolicy()
        assertTrue(policy.observe("stop", false, 0, explicit = true).trigger)
        assertEquals(BargeInPartialPolicy.Reason.ALREADY_TRIGGERED, policy.observe("hey meow", false, 1, explicit = true).reason)
        policy.reset()
        assertFalse(policy.observe("another question", false, 2).trigger)
        policy.reset()
        assertFalse(policy.observe("another question", false, 500).trigger)
        assertTrue(policy.observe("another question", false, 680).trigger)
    }

    @Test fun oversizedCandidatesAreRejectedWithoutRetainingPrefix() {
        val policy = BargeInPartialPolicy()
        policy.observe("another question", false, 0)
        assertEquals(BargeInPartialPolicy.Reason.TOO_LONG, policy.observe("long words ".repeat(30), false, 180).reason)
        assertFalse(policy.observe("another question", false, 181).trigger)
        assertEquals(BargeInPartialPolicy.Reason.TOO_LONG, policy.observe("a".repeat(1_025), false, 1_000).reason)
    }

    @Test fun monotonicClockRegressionDoesNotSatisfyTheWindow() {
        val policy = BargeInPartialPolicy()
        policy.observe("another question", false, 1_000)
        assertFalse(policy.observe("another question", false, 500).trigger)
        assertFalse(policy.observe("another question", false, 679).trigger)
        assertTrue(policy.observe("another question", false, 680).trigger)
    }
}
