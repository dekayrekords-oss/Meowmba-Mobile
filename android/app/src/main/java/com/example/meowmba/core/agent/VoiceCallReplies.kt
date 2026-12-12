package com.example.meowmba.core.agent

import com.example.meowmba.core.audio.VoiceEndpointing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Main-thread call state. Only a confirmed turn can publish a result or start Qwen.
 * Neither the preview nor a background result has a speech, action or database callback. */
internal class VoiceCallReplies(private val scope: CoroutineScope) {
    data class Detail(val chat: Long, val text: String? = null)
    private val state = MutableStateFlow<Detail?>(null)
    val detail = state.asStateFlow()
    private var serial = 0L
    private var worker: Job? = null
    private var preview: Deferred<String?>? = null
    private var key: Pair<Long, String>? = null
    private var started = 0L

    fun prepare(chat: Long, phrase: String, now: Long, generate: suspend (String) -> String?) {
        val words = canonical(phrase)
        if (words.isEmpty() || key == (chat to words)) return
        if (key != null) cancelPreview()
        if (!canPrepare(words)) return
        key = chat to words
        started = now
        preview = scope.async {
            try { withTimeoutOrNull(6_000L) { generate(phrase.trim().trimEnd('.', '!', '?') + "?") } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        }
    }

    /** Transfer only a matching recent draft. A changed word, number or chat starts afresh. */
    fun takeDraft(chat: Long, text: String, now: Long): Deferred<String?>? {
        if (key != (chat to canonical(text)) || now - started !in 0L..4_000L) {
            cancelPreview()
            return null
        }
        val job = preview
        preview = null
        key = null
        return job
    }

    fun cancelPreview() {
        preview?.cancel()
        preview = null
        key = null
    }

    fun clear() {
        cancelPreview()
        cancelDetail()
    }

    fun cancelDetail() {
        ++serial
        worker?.cancel()
        worker = null
        state.value = null
    }

    fun start(chat: Long, first: String, valid: () -> Boolean, deeper: suspend () -> String?) {
        cancelDetail()
        if (first.isBlank() || !valid()) return
        val id = serial
        state.value = Detail(chat)
        worker = scope.launch {
            try {
                val answer = withTimeoutOrNull(60_000L) { deeper() }?.trim().orEmpty()
                currentCoroutineContext().ensureActive()
                if (id == serial && valid() && useful(first, answer)) {
                    state.value = Detail(chat, answer)
                    System.err.println("MeowParallel detailReady=true")
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* The validated quick reply still owns the conversation. */ }
            finally {
                if (id == serial && state.value?.text == null) state.value = null
            }
        }
    }

    fun takeDetail(chat: Long): String? {
        val answer = state.value?.takeIf { it.chat == chat }?.text ?: return null
        cancelDetail()
        return answer
    }

    companion object {
        private val space = Regex("""\s+""")
        private val more = Regex("""(?:tell me more|go deeper|more details?|hear (?:qwen|gwen)(?: four| 4)?|what did (?:qwen|gwen)(?: four| 4)? say)""")
        fun wantsDetail(text: String) = more.matches(canonical(text))
        fun canonical(text: String) = text.trim().lowercase().trimEnd('.', '?', '!').trimEnd().replace(space," ")
        fun canPrepare(text: String): Boolean = text.length in 10..130 &&
            VoiceEndpointing.readyForFinalPass(text, text) && Lfm3QaChat.independentQuestion(text) &&
            !text.contains('<') && !text.contains('>') && !text.contains('\n')
        // A 64-token generation can end inside a sentence. Do not save or
        // speak a dangling clause, a list heading or an unfinished private tag.
        fun completeDetail(raw: String): String? {
            if (raw.contains("<|") || raw.contains("think>", true) || raw.contains('<')) return null
            val text = raw.trim().replace("**", "").replace(space, " ")
            if (text.isBlank()) return null
            val ends = Regex("""[.!?。！？](?:["”’])?(?=\s|$)""").findAll(text)
            val end = ends.lastOrNull { match ->
                val prefix = text.substring(0, match.range.last + 1)
                !Regex("""(?:^|\s)(?:\d{1,2}|[A-Z]|Dr|Mr|Ms|Mrs|e\.g|i\.e)\.$""").containsMatchIn(prefix)
            } ?: return null
            return text.substring(0, end.range.last + 1).takeIf { it.any(Char::isLetterOrDigit) }
        }

        fun useful(first: String, answer: String): Boolean {
            if (answer.isBlank() || answer.length > 1600 || answer.contains("<|") ||
                answer.contains("think>", ignoreCase = true) || ChatModelSuitability.isClassifierReply(answer)) return false
            fun words(s: String) = canonical(s).replace(Regex("""[\p{P}\s]+"""), " ").trim()
            val initial = words(first)
            val extra = words(answer)
            return extra.isNotEmpty() && initial != extra && !initial.startsWith("$extra ")
        }
    }
}
