package com.example.meowmba.core.prepared

import android.content.Context
import com.example.meowmba.core.agent.ModelResponse
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/**
 * Sends the hard questions and long research in ordinary Chat to Qwen 4 when it is installed.
 * Everyday messages stay with the small included model, which answers in seconds; Qwen 4 writes
 * about two and a half tokens a second, so it is only worth the wait when the question needs it.
 * On the phone, no network, no account. A busy, missing or failed Qwen 4 falls back to the
 * included model, so Chat never gets worse by having it.
 */
object Qwen4Chat {
    enum class Depth(val tokens: Int, val context: Int) {
        /** A question that needs reasoning: a full answer in a few minutes. */
        HARD(900, 4096),
        /** Research, reports and long explanations. */
        LONG(2400, 8192),
    }

    internal const val PREF = "chat.qwen4_hard_questions"
    private const val ASSISTANT = "<|im_start|>assistant\n<think></think>"
    private const val HISTORY_TURNS = 8
    // A long chat history makes the phone reread thousands of tokens before it can emit
    // the first word. Keep enough recent context for continuity while keeping interactive
    // replies responsive. The full Qwen context remains available to dedicated long drafts.
    internal const val MAX_INTERACTIVE_PROMPT_TOKENS = 6_144
    private val history = LinkedHashMap<String, ArrayDeque<Pair<String, String>>>()

    private val LONG_WORDS = Regex(
        "(?i)\\b(?:research|deep dive|in[- ]depth|comprehensive|thorough(?:ly)?|detailed|full report|write (?:a|an|the) " +
            "(?:report|essay|article|guide|analysis|review|proposal|plan|paper)|literature review|everything (?:about|on)|" +
            "long[- ]form|step[- ]by[- ]step guide|business plan|study guide|white ?paper)\\b"
    )
    private val HARD_WORDS = Regex(
        "(?i)\\b(?:explain (?:why|how)|why (?:does|do|did|is|are|would|can't|doesn't)|how (?:does|would|should) .{20,}|" +
            "compare|versus|\\bvs\\.?\\b|pros and cons|trade-?offs?|analy[sz]e|analysis|evaluate|critique|prove|proof|derive|" +
            "calculate|solve|optimi[sz]e|debug|refactor|algorithm|complexity|write (?:a |an |some |the )?(?:function|program|" +
            "script|code|query|regex|class)|step[- ]by[- ]step|strategy|diagnos(?:e|is)|what (?:would|should) (?:happen|i do)|" +
            "difference between|implications?|root cause|plan (?:a|an|my|the)|summari[sz]e .{60,}|translate .{80,}|" +
            "think (?:carefully|hard)|use qwen|ask qwen)\\b"
    )
    private val CODE_OR_MATH = Regex("```|[{};]\\s*$|\\b(?:def|function|class|SELECT|import)\\b .*[({]|\\d\\s*[-+*/^=]\\s*\\d.*[-+*/^=]|\\b\\d+x\\b|∫|√|∑")
    private val SMALL_TALK = Regex(
        "(?i)^\\s*(?:hi|hey|hello|yo|thanks|thank you|ok(?:ay)?|good (?:morning|night|evening)|how are you|what's up|lol|" +
            "bye|cool|nice|great|sure|yes|no|please|stop)\\b[\\s\\S]{0,24}$"
    )

    private val explicitRequest = Regex("""(?i)\b(?:use|ask|switch to)\s+qwen(?:\s*(?:4|four))?\b""")

    // Speech recognition commonly spells the name "Gwen". Require a command and the
    // spoken version number for aliases, and never remove a model name from a question.
    private val command = Regex("""(?i)^(?:please\s+)?(?:use|ask|switch to)\s+(?:qwen(?:\s*(?:4|four))?|(?:gwen|gwyn|quinn|kwen|when|quen)\s+(?:4|four)|(?:gwynfort|gwynfor|(?:when|gwen|kwen)\s+for)(?=[\s,.!?]+(?:what|why|how|where|who|which|tell|explain|compare|solve|calculate)\b)|the big model)\b[\s,:.!?\-]*(?:to\s+)?""")
    internal fun question(message: String, voiceCall: Boolean): String {
        val text = message.trim()
        if (!voiceCall && !explicitRequest.containsMatchIn(text)) return text
        return text.replaceFirst(command, "").ifBlank { text }
    }
    internal fun restoreQuestion(question: String, earlier: List<Pair<String, String>>, room: Int): String {
        var left = room - OfflineQwen4Model.promptTokens(question)
        val exchanges = earlier.asReversed().asSequence().map { (q, a) ->
            "Earlier question: $q\nEarlier answer: $a\n"
        }.takeWhile { (left - OfflineQwen4Model.promptTokens(it)).also { n -> left = n } >= 0 }.toList()
        return if (exchanges.isEmpty()) question else exchanges.asReversed().joinToString("") + "Now: $question"
    }

    /** Spoken turns favor latency unless the caller specifically asks for Qwen. */
    fun depth(message: String, voiceCall: Boolean = false): Depth? {
        val text = message.trim()
        if (explicitRequest.containsMatchIn(text) || (voiceCall && command.containsMatchIn(text))) return if (LONG_WORDS.containsMatchIn(text)) Depth.LONG else Depth.HARD
        if (voiceCall) return null
        if (text.length < 12 || SMALL_TALK.matches(text)) return null
        if (LONG_WORDS.containsMatchIn(text)) return Depth.LONG
        val questions = text.count { it == '?' }
        val sentences = text.split(Regex("[.!?]\\s+")).count { it.isNotBlank() }
        return when {
            HARD_WORDS.containsMatchIn(text) || CODE_OR_MATH.containsMatchIn(text) -> Depth.HARD
            // A long, many-part message is rarely small talk.
            text.length >= 420 || questions >= 3 || (sentences >= 4 && text.length >= 240) -> Depth.HARD
            else -> null
        }
    }

    fun enabled(context: Context): Boolean = context.applicationContext
        .getSharedPreferences(com.example.meowmba.core.flow.FlowSettingsStore.PREFS_NAME, Context.MODE_PRIVATE)
        .getString(PREF, null) != "false"

    /** The depth to answer at, or null when this message should not go to Qwen 4 right now. */
    fun route(context: Context, message: String, voiceCall: Boolean = false): Depth? {
        val requested = depth(message, voiceCall) ?: return null
        val app = context.applicationContext
        if (!enabled(app) || !OfflineQwen4Model.isSupported(app) || !OfflineQwen4Model.isInstalled(app)) return null
        return requested
    }

    internal fun prompt(message: String, earlier: List<Pair<String, String>>, depth: Depth, budget: Int = 2048): String {
        val clean = { value: String -> value.replace("<|", "‹|") }
        // Newest turns first, whole, until the earlier conversation would crowd out the answer.
        var room = budget
        val turns = earlier.asReversed().asSequence().map { (asked, answered) ->
            "<|im_start|>user\n${clean(asked)}<|im_end|>\n<|im_start|>assistant\n${clean(answered)}<|im_end|>\n"
        }.takeWhile { turn -> (room - OfflineQwen4Model.promptTokens(turn)).also { room = it } >= 0 }
            .toList().asReversed().joinToString("")
        val guide = "You are Meow, offline on a phone. Flag unverifiable current facts. Show math steps and give working code when asked. " +
            if (depth == Depth.LONG) "Cover the topic fully with short headings." else "Answer directly and accurately."
        return "<|im_start|>system\n$guide<|im_end|>\n$turns<|im_start|>user\n${clean(message)}<|im_end|>\n$ASSISTANT"
    }

    /** The answer so far from the engine's output file, which echoes the prompt and ends with its timing lines. */
    internal fun answerIn(output: String): String? {
        val start = output.lastIndexOf(ASSISTANT)
        if (start < 0) return null
        return output.substring(start + ASSISTANT.length)
            .split(Regex("\\n\\s*generation:"), limit = 2)[0]
            .removeSuffix("<|im_end|>").trim()
    }

    /**
     * Streams one answer. Throws [Unavailable] before any text when Qwen 4 cannot take the message,
     * so the caller can hand it to the included model instead.
     */
    fun stream(context: Context, scope: String, message: String, depth: Depth, voiceCall: Boolean = false,
               backgroundDetail: Boolean = false, prior: List<Pair<String, String>>? = null): Flow<ModelResponse> = flow {
        val turn = currentCoroutineContext()[com.example.meowmba.core.agent.LocalInferenceCancellation]
        turn?.ensureNotStopped()
        val app = context.applicationContext
        val runtime = OfflineQwen4Model.runtime(app) ?: throw Unavailable("unsupported")
        val model = OfflineQwen4Model.installedModel(app) ?: throw Unavailable("not installed")
        if (!OfflineQwen4Model.modelLock.tryLock()) throw Unavailable("busy")
        var temporaryOutput: File? = null
        var process: Process? = null
        try {
            val earlier = prior ?: synchronized(history) { history[scope]?.toList().orEmpty() }
            // Earlier turns get what is left of this phone's context after the question and the answer.
            val ceiling = OfflineQwen4Model.contextCeiling(app)
            val query = question(message, voiceCall).replace("<|", "‹|")
            // Use the model's own template and suppress native reasoning. Do not feed
            // routing instructions back as conversational content or identity claims.
            val spoken = when {
                backgroundDetail -> "Explain in one short spoken sentence without lists: $query"
                voiceCall && depth == Depth.HARD -> "Briefly: $query"
                else -> query
            }
            val tokens = if (backgroundDetail) 64 else if (voiceCall) 96 else depth.tokens
            val capacity = minOf(depth.context, ceiling)
            if (depth == Depth.HARD && Qwen4Session.supported(app) &&
                OfflineQwen4Model.promptTokens(spoken) + tokens + 160 <= capacity) {
                emit(ModelResponse.Progress("Using Qwen 4 on this phone."))
                turn?.ensureNotStopped()
                val reply = try {
                    Qwen4Conversation.generate(app, model, runtime, capacity, scope, spoken, earlier, tokens, this, backgroundDetail,
                        authoritativeHistory = prior != null)
                } catch (_: java.io.IOException) {
                    throw Unavailable("could not start")
                } catch (_: org.json.JSONException) {
                    throw Unavailable("invalid response")
                }
                turn?.ensureNotStopped()
                if (!backgroundDetail && prior == null) remember(scope, query, reply)
                emit(ModelResponse.Complete(reply))
                return@flow
            }
            if (backgroundDetail) throw Unavailable("no background session")
            val output = File.createTempFile("chat-qwen4-", ".txt", app.cacheDir)
            temporaryOutput = output
            val asked = OfflineQwen4Model.promptTokens(query) + 256
            val availablePrompt = (ceiling - asked - depth.tokens - 128).coerceAtLeast(0)
            val text = prompt(query, earlier, depth, minOf(availablePrompt, MAX_INTERACTIVE_PROMPT_TOKENS))
            val reading = OfflineQwen4Model.promptTokens(text)
            val size = OfflineQwen4Model.contextFor(reading, depth.tokens, minOf(depth.context, ceiling), ceiling)
                ?: throw Unavailable("too long")
            val engine = listOf(
                runtime.absolutePath, "-m", model.absolutePath, "-c", size.toString(), "--no-think",
                "-n", depth.tokens.toString(), "-p", text,
            ) + OfflineQwen4Model.runtimeOptions(app)
            emit(ModelResponse.Progress(if (depth == Depth.LONG)
                "This needs a long answer, so I'm using Qwen 4 on this phone. It can take 10 to 25 minutes; you can leave Chat open."
                else "This is a hard one, so I'm using Qwen 4 on this phone. It can take a few minutes."))
            turn?.ensureNotStopped()
            val child = ProcessBuilder(OfflineQwen4Model.runtimeCommand(app, engine))
                .redirectOutput(output).redirectError(File("/dev/null")).start()
            process = child
            child.outputStream.close()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(OfflineQwen4Model.limitSeconds(reading, depth.tokens))
            var shown = ""
            val started = System.nanoTime()
            var lastNotice = started
            var lastSize = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                turn?.ensureNotStopped()
                // Don't block the collector or reread the whole prompt during prefill.
                val finished = !child.isAlive
                val bytes = output.length()
                val answer = if (bytes != lastSize && bytes in 1..MAX_OUTPUT_BYTES) {
                    lastSize = bytes
                    answerIn(output.readText().trimEnd('\uFFFD'))
                } else null
                // Chat appends each Partial to the reply, so only the new text is sent.
                val added = answer?.let { added(shown, it) }
                if (!added.isNullOrEmpty()) {
                    shown += added
                    emit(ModelResponse.Partial(added))
                } else if (shown.isEmpty() && System.nanoTime() - lastNotice > TimeUnit.SECONDS.toNanos(20)) {
                    // Qwen 4 reads the question for a minute or more before its first word.
                    lastNotice = System.nanoTime()
                    val waited = TimeUnit.NANOSECONDS.toSeconds(lastNotice - started)
                    emit(ModelResponse.Progress("Qwen 4 is reading your question on this phone (${waited}s)."))
                }
                if (finished) break
                if (System.nanoTime() > deadline) {
                    if (shown.isBlank()) throw Unavailable("timed out")
                    break
                }
                delay(120)
            }
            // 75 means another Meow process holds the model. Nothing was shown, so the included model can answer.
            if (shown.isBlank()) throw Unavailable(if (child.isAlive || child.exitValue() == 75) "busy" else "no answer")
            turn?.ensureNotStopped()
            if (prior == null) remember(scope, query, shown)
            emit(ModelResponse.Complete(shown))
        } finally {
            process?.let { if (it.isAlive) it.destroyForcibly() }
            temporaryOutput?.delete()
            OfflineQwen4Model.modelLock.unlock()
        }
    }.flowOn(Dispatchers.IO)

    private fun remember(scope: String, query: String, answer: String) = synchronized(history) {
        val turns = history.getOrPut(scope) { ArrayDeque() }
        turns.addLast(query to answer)
        while (turns.size > HISTORY_TURNS) turns.removeFirst()
        while (history.size > 12) history.remove(history.keys.first())
    }

    /** The text after what was already sent. A changed beginning (rare) sends nothing until it grows past it. */
    internal fun added(shown: String, answer: String): String =
        if (answer.length > shown.length && answer.startsWith(shown)) answer.substring(shown.length) else ""

    class Unavailable(reason: String) : IllegalStateException("Qwen 4 chat unavailable: $reason")

    private const val MAX_OUTPUT_BYTES = 524_288L
}
