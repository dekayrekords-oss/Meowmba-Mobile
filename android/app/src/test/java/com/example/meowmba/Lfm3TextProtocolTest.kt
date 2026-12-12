package com.example.meowmba

import com.example.meowmba.core.agent.Lfm3PublicText
import com.example.meowmba.core.agent.Lfm3Utf8
import com.example.meowmba.core.agent.Lfm3CompletionPolicy
import com.example.meowmba.core.agent.Lfm3NoPublicAnswer
import org.junit.Assert.*
import org.junit.Test

class Lfm3TextProtocolTest {
    @Test fun directVoiceNeverSpeaksAnUnpairedReasoningPrefix() {
        val raw = "Ambiguous sentence.</think>Only this answer."
        for (i in 0..raw.length) {
            val filter = Lfm3PublicText(bufferDirectCall = true)
            assertEquals("", filter.append(raw.take(i)))
            assertEquals("", filter.text)
            assertEquals("", filter.append(raw.drop(i)))
            assertEquals("", filter.text)
            assertEquals("Only this answer.", filter.finish())
            assertEquals("", filter.append("late"))
        }
    }
    @Test fun directVoiceKeepsControlsPrivateAndWaitsForCompletion() {
        for ((raw, expected) in listOf(
            "A short answer." to "A short answer.",
            "<think>private</think>Hi<|im_end|>more" to "Hi",
            "private</think>" to "",
            "ambiguous</thi" to "",
            "<think>unfinished" to "",
            "ambiguous</think>also hidden</think>Final" to "Final",
        )) {
            val filter = Lfm3PublicText(bufferDirectCall = true)
            for (c in raw) assertEquals("", filter.append(c.toString()))
            assertEquals(expected, filter.finish())
        }
    }

    @Test fun everyUtf8TokenBoundaryPreservesTheSamePublicAnswer() {
        val bytes = "Café 🐈 東京".toByteArray()
        for (boundary in 0..bytes.size) {
            val utf8 = Lfm3Utf8()
            val result = utf8.append(bytes.copyOfRange(0, boundary)) + utf8.append(bytes.copyOfRange(boundary, bytes.size))
            utf8.finish()
            assertEquals("Café 🐈 東京", result)
        }
    }
    @Test fun fragmentedReasoningNeverAppearsInPublicDeltas() {
        val filter = Lfm3PublicText()
        val deltas = listOf("<th", "ink>private", " thought</thi", "nk>The answer is 42.").map(filter::append)
        assertEquals("The answer is 42.", deltas.joinToString(""))
        assertEquals("The answer is 42.", filter.finish())
    }
    @Test fun templateOpenReasoningPrefixIsHiddenUntilClosingTag() {
        val filter = Lfm3PublicText(true)
        assertEquals("", filter.append("private analysis"))
        assertEquals("Answer", filter.append("</think>Answer"))
    }
    @Test fun controlTokensFenceAllLaterCallbacks() {
        val filter = Lfm3PublicText()
        assertEquals("OK", filter.append("OK<|im_"))
        assertEquals("", filter.append("start|>user fabricated turn"))
        assertTrue(filter.stopped)
        assertEquals("", filter.append("late callback"))
        assertEquals("OK", filter.finish())
    }
    @Test fun trustedOpenPrefixKeepsEverySplitCloserPrivate() {
        val closer = "</think>"
        for (boundary in 0..closer.length) {
            val filter = Lfm3PublicText(true)
            assertEquals("", filter.append("unclassified prefix"))
            val public = filter.append(closer.take(boundary)) +
                filter.append(closer.drop(boundary) + "final answer")
            assertEquals("final answer", public)
            assertEquals("final answer", filter.finish())
        }
    }
    @Test fun unexpectedCloserCannotPromoteAnotherAnswer() {
        val closer = "</think>"
        for (boundary in 0..closer.length) {
            val filter = Lfm3PublicText(false)
            filter.append("already public")
            try {
                filter.append(closer.take(boundary))
                filter.append(closer.drop(boundary) + "must not be published")
                fail("Unopened private closer accepted")
            } catch (_: IllegalStateException) { }
            assertEquals("already public", filter.finish())
        }
    }
    @Test fun trustedOpenPrefixWithoutACloserCannotInventAPublicAnswer() {
        val filter = Lfm3PublicText(true)
        assertEquals("", filter.append("unclassified output with no final channel"))
        assertEquals("", filter.finish())
    }
    @Test fun ordinaryLessThanTextIsNotAControlToken() {
        val filter = Lfm3PublicText()
        assertEquals("2 < 3", filter.append("2 < 3"))
        assertEquals("2 < 3", filter.finish())
    }
    @Test fun incompleteReasoningCannotBecomeACompleteAnswer() {
        val filter = Lfm3PublicText()
        filter.append("<think>private")
        assertEquals("", filter.finish())
    }
    @Test fun brokenUtf8FailsInsteadOfPublishingReplacementCharacters() {
        val utf8 = Lfm3Utf8()
        try { utf8.append(byteArrayOf(0xFF.toByte())); fail("Invalid UTF-8 accepted") }
        catch (_: java.nio.charset.CharacterCodingException) { }
        val partial = Lfm3Utf8()
        assertEquals("", partial.append(byteArrayOf(0xF0.toByte())))
        try { partial.finish(); fail("Truncated UTF-8 accepted") } catch (_: IllegalStateException) { }
    }
    @Test fun privateOnlyOutputAtBudgetCannotBecomeACompleteAnswer() {
        val filter = Lfm3PublicText(true)
        assertEquals("", filter.append("synthetic private-only fixture"))
        try {
            Lfm3CompletionPolicy.requirePublicAnswer(filter.finish(), "max_tokens", filter.privateChannelOpen, filter.stopped)
            fail("Private-only generation became a completion")
        } catch (error: Lfm3NoPublicAnswer) {
            assertEquals(Lfm3NoPublicAnswer.Reason.PRIVATE_OUTPUT_LIMIT, error.reason)
        }
        assertEquals("", filter.text)
    }
    @Test fun emptyEosHasADistinctReasonFromPrivateBudgetExhaustion() {
        try {
            Lfm3CompletionPolicy.requirePublicAnswer(" ", "eog", false, false)
            fail("Empty EOS became a completion")
        } catch (error: Lfm3NoPublicAnswer) {
            assertEquals(Lfm3NoPublicAnswer.Reason.EMPTY_OUTPUT, error.reason)
        }
    }
    @Test fun unfinishedPrivateChannelWithoutBudgetProofDoesNotClaimExhaustion() {
        try {
            Lfm3CompletionPolicy.requirePublicAnswer("", "eog", true, false)
            fail("Unfinished private channel became a completion")
        } catch (error: Lfm3NoPublicAnswer) {
            assertEquals(Lfm3NoPublicAnswer.Reason.PRIVATE_CHANNEL_UNFINISHED, error.reason)
        }
    }
    @Test fun controlStopWithoutPublicTextIsNotAnAnswer() {
        val filter = Lfm3PublicText()
        assertEquals("", filter.append("<|im_end|>"))
        try {
            Lfm3CompletionPolicy.requirePublicAnswer(filter.finish(), "template_stop", filter.privateChannelOpen, filter.stopped)
            fail("Control-only generation became a completion")
        } catch (error: Lfm3NoPublicAnswer) {
            assertEquals(Lfm3NoPublicAnswer.Reason.CONTROL_STOP, error.reason)
        }
    }
    @Test fun actualPublicAnswerSurvivesCompletionClassification() {
        val filter = Lfm3PublicText(true)
        assertEquals(" 42 ", filter.append("synthetic private fixture</think> 42 "))
        assertEquals("42", Lfm3CompletionPolicy.requirePublicAnswer(
            filter.finish(), "eog", filter.privateChannelOpen, filter.stopped))
    }

}
