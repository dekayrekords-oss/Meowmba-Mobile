package com.example.meowmba.core.audio

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import java.util.concurrent.atomic.AtomicInteger

/** One ordered worker per listening session. Stopping discards queued work and
 * forbids late delivery; native decode itself may finish before cancellation.
 * The bound prevents runaway RAM/CPU backlog. Overflow is reported to the UI,
 * never silently accepted as a successful transcription.
 */
internal class SpeechFinalizer(
    scope: CoroutineScope,
    private val refine: suspend (ShortArray) -> String?,
    /** The final and its original audio cross the delivery boundary together. */
    private val deliver: suspend (String, ShortArray) -> Unit,
    capacity: Int = 8,
    private val discard: suspend () -> Unit = {},
    private val onTooQuiet: suspend () -> Unit = discard,
    private val timing: (queueMs: Long, refinementMs: Long) -> Unit = { _, _ -> },
) {
    private data class Utterance(val text: String, val pcm: ShortArray, val enqueuedNanos: Long)
    private val pending = Channel<Utterance>(capacity)
    private val outstanding = AtomicInteger(0)
    val hasPending: Boolean get() = outstanding.get() > 0 && worker.isActive
    private val worker = scope.launch {
        for (utterance in pending) {
            try {
            coroutineContext.ensureActive()
            if (utterance.pcm.isNotEmpty()) {
                val peak = utterance.pcm.maxOf { kotlin.math.abs(it.toInt()) }
                if (peak == 0) {
                    discard()
                    continue
                }
                if (peak < MIN_PEAK_WITHOUT_LIVE_WORDS && !hasLiveSpeech(utterance.text)) {
                    onTooQuiet()
                    continue
                }
            }
            val started = System.nanoTime()
            val refined = try {
                refine(utterance.pcm)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null // Recover from unavailable refiner using streaming ASR.
            }
            coroutineContext.ensureActive()
            timing((started - utterance.enqueuedNanos).coerceAtLeast(0L) / 1_000_000L,
                (System.nanoTime() - started).coerceAtLeast(0L) / 1_000_000L)
            val text = SpokenText.refinedTranscript(utterance.text, refined)
            if (text != null) deliver(text, utterance.pcm) else discard()
            } finally { outstanding.decrementAndGet() }
        }
    }

    fun offer(text: String, pcm: ShortArray): Boolean {
        outstanding.incrementAndGet()
        val accepted = pending.trySend(Utterance(text, pcm, System.nanoTime())).isSuccess
        if (!accepted) outstanding.decrementAndGet()
        return accepted
    }

    fun close() {
        pending.cancel()
        worker.cancel()
    }

    private companion object {
        // About -24 dBFS. Includes the Fold's failed peak-1507 utterance.
        const val MIN_PEAK_WITHOUT_LIVE_WORDS = 2_000

        fun hasLiveSpeech(text: String): Boolean {
            // The draft display drops tentative words like "okay", and never
            // displays a number by itself. Both can be real spoken replies.
            val reply = text.trim().trimEnd('.', '!', '?')
            return SpokenText.isUsable(text) || reply.equals("okay", ignoreCase = true) ||
                reply.isNotEmpty() && reply.all(Char::isDigit)
        }
    }
}
