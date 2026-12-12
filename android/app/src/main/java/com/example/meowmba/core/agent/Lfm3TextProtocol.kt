package com.example.meowmba.core.agent

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/** Native token pieces may split a UTF-8 code point. Never publish replacements
 * for a partial code point or let model reasoning/control tokens enter chat. */
internal class Lfm3Utf8 {
    private var carry = byteArrayOf()
    fun append(piece: ByteArray): String {
        val bytes = carry + piece
        val input = ByteBuffer.wrap(bytes)
        val output = CharBuffer.allocate(bytes.size + 2)
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val result = decoder.decode(input, output, false)
        if (result.isError) result.throwException()
        carry = ByteArray(input.remaining()).also { input.get(it) }
        check(carry.size <= 3) { "Invalid UTF-8 token boundary" }
        output.flip()
        return output.toString()
    }
    fun finish() { check(carry.isEmpty()) { "Model output ended inside a UTF-8 code point" } }
}

internal class Lfm3PublicText(
    reasoningPrefixOpen: Boolean = false,
    private val bufferDirectCall: Boolean = false,
) {
    init { require(!bufferDirectCall || !reasoningPrefixOpen) }
    private var finished = false
    private val pending = StringBuilder()
    private val answer = StringBuilder()
    private var reasoning = reasoningPrefixOpen
    var stopped = false
        private set
    val text: String get() = if (bufferDirectCall && !finished) "" else answer.toString()
    val privateChannelOpen: Boolean get() = reasoning

    fun append(piece: String): String {
        if (stopped || finished) return ""
        pending.append(piece)
        val delta = StringBuilder()
        while (pending.isNotEmpty() && !stopped) {
            val value = pending.toString()
            when {
                value.startsWith("<think>") -> { reasoning = true; pending.delete(0, 7) }
                value.startsWith("</think>") -> {
                    // A closer cannot retroactively classify bytes already
                    // streamed as private. The caller verifies an open prefix;
                    // reject an unexpected closer instead of joining answers.
                    if (!reasoning) {
                        check(bufferDirectCall) { "Model closed an unopened private channel" }
                        // Some direct-mode replies close a missing opening tag. Nothing
                        // has left the buffer. Discard the entire ambiguous prefix.
                        answer.setLength(0)
                    }
                    reasoning = false
                    pending.delete(0, 8)
                }
                value.startsWith("<|") -> {
                    val end = value.indexOf("|>", 2)
                    if (end < 0) { check(value.length <= 128) { "Invalid model control token" }; break }
                    // Any role/media token terminates this text-only response.
                    // It is not a request to open tools or another modality.
                    pending.setLength(0)
                    stopped = true
                }
                listOf("<think>", "</think>", "<|").any { it.startsWith(value) } -> break
                else -> {
                    val next = pending[0]
                    pending.deleteCharAt(0)
                    if (!reasoning) {
                        if (!bufferDirectCall) delta.append(next)
                        answer.append(next)
                    }
                }
            }
        }
        return delta.toString()
    }

    /** An unfinished private marker is not a public answer. */
    fun finish(): String {
        if (bufferDirectCall && (reasoning || pending.startsWith("</"))) answer.setLength(0)
        pending.setLength(0)
        finished = true
        return text
    }
}

/** Classifies an incomplete generation using metadata, never its private text. */
internal class Lfm3NoPublicAnswer(val reason: Reason) : IllegalStateException(RECOVERY_MESSAGE) {
    enum class Reason { PRIVATE_OUTPUT_LIMIT, OUTPUT_LIMIT, PRIVATE_CHANNEL_UNFINISHED, CONTROL_STOP, EMPTY_OUTPUT }

    companion object {
        const val RECOVERY_MESSAGE = "Local AI did not finish an answer. Try a shorter request or retry. " +
            "For a stronger model, open Get better answers."
    }
}

internal object Lfm3CompletionPolicy {
    /** Empty/private-only output cannot become Complete or enter conversation history. */
    fun requirePublicAnswer(
        text: String,
        finishReason: String,
        privateChannelOpen: Boolean,
        filterStopped: Boolean,
    ): String {
        val answer = text.trim()
        if (answer.isNotEmpty()) return answer
        val reason = when {
            finishReason == "max_tokens" && privateChannelOpen -> Lfm3NoPublicAnswer.Reason.PRIVATE_OUTPUT_LIMIT
            finishReason == "max_tokens" -> Lfm3NoPublicAnswer.Reason.OUTPUT_LIMIT
            privateChannelOpen -> Lfm3NoPublicAnswer.Reason.PRIVATE_CHANNEL_UNFINISHED
            filterStopped -> Lfm3NoPublicAnswer.Reason.CONTROL_STOP
            else -> Lfm3NoPublicAnswer.Reason.EMPTY_OUTPUT
        }
        throw Lfm3NoPublicAnswer(reason)
    }
}
