package com.example.meowmba.core.prepared

import android.content.Context
import java.io.BufferedWriter
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * Keeps Qwen 4 loaded between the parts of one long draft.
 *
 * A one-shot engine reloads the model, starts with a cold expert cache and reads the whole draft
 * again for every part. In the engine's session mode the model stays loaded, the expert cache stays
 * warm, and a turn that continues the conversation reuses everything already read (KV prefix reuse),
 * so a part only pays for its own few new tokens before writing. A continued part resumes the same
 * answer from its exact last character (the engine's continue_answer), not a new reply: build 286
 * asked for the rest in a new turn and the model dropped a parenthesis at the join.
 *
 * The session holds the engine's file lock while it lives, so every other use of Qwen 4 closes it
 * first ([OfflineQwen4Model.runtimeCommand]). It also closes itself after a short idle time.
 * All calls are made while holding [OfflineQwen4Model.modelLock].
 */
object Qwen4Session {
    private const val IDLE_SECONDS = 240L

    class Reply(val text: String, val tokens: Int, val tokensPerSecond: Double, val promptTokens: Int, val promptSeconds: Double)

    private class Live(
        val process: Process,
        val input: BufferedWriter,
        val events: LinkedBlockingQueue<Pair<String, JSONObject>>,
        val context: Int,
        val model: String,
    ) {
        var request = ""
        var written = ""
        var nextId = 1
        var lastUsed = System.nanoTime()
    }

    private var live: Live? = null
    @Synchronized fun hasLiveJob(): Boolean = live?.process?.isAlive == true
    private val idle = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "Qwen 4 session idle").apply { isDaemon = true }
    }

    /**
     * Older engine builds force Flow's short structured draft on every session reply (build 283), or
     * cannot resume an answer mid-way (build 286). Only an engine whose packaged notice names both
     * flow_draft and continue_answer is used for sessions.
     */
    fun supported(context: Context): Boolean = synchronized(this) {
        supportedCache ?: runCatching {
            context.applicationContext.assets.open("licenses/qwen4-flow/NOTICE").bufferedReader().use { it.readText() }
        }.getOrDefault("").let { it.contains("flow_draft") && it.contains("continue_answer") }.also { supportedCache = it }
    }

    private var supportedCache: Boolean? = null

    /** The text the session has written for [request] so far, or null when it holds a different job. */
    @Synchronized
    fun writtenFor(request: String): String? = live?.takeIf { it.process.isAlive && it.request == request }?.written

    /** Starts a new job: a fresh conversation in a loaded (or newly loaded) model. */
    @Synchronized
    fun start(context: Context, request: String, tokens: Int, contextSize: Int, seconds: Long, attach: (Process) -> Unit): Reply {
        val session = open(context, contextSize)
        session.request = request
        session.written = ""
        val reply = turn(session, request, tokens, clear = true, seconds = seconds, attach = attach)
        session.written = reply.text
        return reply
    }

    /** Continues the job the session holds. The reply carries only the new text. */
    @Synchronized
    fun continueJob(request: String, tokens: Int, seconds: Long, attach: (Process) -> Unit): Reply {
        val session = checkNotNull(live?.takeIf { it.process.isAlive && it.request == request }) { "No session for this job." }
        val reply = turn(session, "", tokens, clear = false, seconds = seconds, attach = attach, resume = true)
        session.written += reply.text
        return reply
    }

    /** Ends the session and waits for the engine to exit, which releases its file lock. */
    @Synchronized
    fun close() {
        val session = live ?: return
        live = null
        runCatching { session.input.write("{\"cmd\":\"close\"}\n"); session.input.flush() }
        runCatching { session.input.close() }
        if (!session.process.waitFor(5, TimeUnit.SECONDS)) {
            session.process.destroyForcibly()
            session.process.waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Synchronized
    fun closeIfIdle() {
        val session = live ?: return
        if (System.nanoTime() - session.lastUsed > TimeUnit.SECONDS.toNanos(IDLE_SECONDS)) close()
    }

    private fun open(context: Context, contextSize: Int): Live {
        val app = context.applicationContext
        val model = checkNotNull(OfflineQwen4Model.installedModel(app)) { "Import Qwen 4 in Settings first." }
        live?.let { if (it.process.isAlive && it.context >= contextSize && it.model == model.absolutePath) return it }
        close()
        val runtime = checkNotNull(OfflineQwen4Model.runtime(app)) { "This build cannot run Qwen 4." }
        val engine = listOf(
            runtime.absolutePath, "--session", "--chatml", "-m", model.absolutePath,
            "-c", contextSize.toString(),
        ) + OfflineQwen4Model.runtimeOptions(app)
        val process = ProcessBuilder(OfflineQwen4Model.lockedCommand(app, engine))
            .redirectError(File("/dev/null")).start()
        val events = LinkedBlockingQueue<Pair<String, JSONObject>>()
        Thread({
            runCatching {
                process.inputStream.bufferedReader().forEachLine { line ->
                    val tag = line.substringBefore(' ')
                    if (tag in setOf("BMOE_READY", "BMOE_DONE", "BMOE_ERROR")) {
                        runCatching { JSONObject(line.substringAfter(' ')) }.getOrNull()?.let { events.put(tag to it) }
                    }
                }
            }
            events.put("EXIT" to JSONObject())
        }, "Qwen 4 session").apply { isDaemon = true }.start()
        return Live(process, process.outputStream.bufferedWriter(), events, contextSize, model.absolutePath).also { live = it }
    }

    private fun turn(
        session: Live, prompt: String, tokens: Int, clear: Boolean, seconds: Long, attach: (Process) -> Unit,
        resume: Boolean = false,
    ): Reply {
        attach(session.process)
        val id = session.nextId++
        val request = JSONObject().put("cmd", "generate").put("id", id).put("prompt", prompt)
            .put("n_predict", tokens).put("think", false).put("clear_kv", clear)
            .apply { if (resume) put("continue_answer", true) }
        try {
            session.input.write(request.toString())
            session.input.write("\n")
            session.input.flush()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
            while (true) {
                val left = deadline - System.nanoTime()
                check(left > 0) { "Qwen reached its time limit. Try a smaller app or edit." }
                val (tag, body) = session.events.poll(left, TimeUnit.NANOSECONDS) ?: continue
                when (tag) {
                    "EXIT" -> error("Qwen stopped during generation. Try a smaller app or edit.")
                    "BMOE_ERROR" -> if (body.optInt("id", id) == id) error(
                        if (body.optString("code").contains("ctx", ignoreCase = true) || body.optString("msg").contains("context"))
                            "This is more than Qwen 4 can hold in memory on this phone. Try a smaller piece of it."
                        else "Qwen stopped during generation. Try a smaller app or edit.")
                    "BMOE_DONE" -> if (body.optInt("id") == id) {
                        check(!body.optBoolean("cancelled", false)) { "Qwen stopped during generation. Try a smaller app or edit." }
                        session.lastUsed = System.nanoTime()
                        // Frees the model's memory and lock once the job has gone quiet.
                        idle.schedule({ closeIfIdle() }, IDLE_SECONDS + 5, TimeUnit.SECONDS)
                        return Reply(
                            body.optString("text"), body.optInt("tokens"), body.optDouble("tok_s", 0.0),
                            body.optInt("n_prompt", 0), body.optDouble("prefill_s", 0.0),
                        )
                    }
                }
            }
        } catch (failure: Throwable) {
            // A failed or stopped turn leaves the conversation in an unknown state: start clean next time.
            close()
            throw failure
        }
    }
}
