package com.example.meowmba.core.prepared

import android.content.Context
import android.os.PowerManager
import com.example.meowmba.core.agent.LocalInferenceCancellation
import com.example.meowmba.core.agent.ModelResponse
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import org.json.JSONObject

/**
 * The chat process owns a native conversation, not a draft. All access to live is serialized
 * by modelLock, including eviction. No generated tokens or user text are written to logs.
 */
internal object Qwen4Conversation {
    private const val TTL_SECONDS = 75L
    private val timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "Qwen chat expiry").apply { isDaemon = true }
    }
    private class Engine(val child: Process, val model: String, val size: Int, val options: List<String>) {
        val writer = child.outputStream.bufferedWriter()
        val events = LinkedBlockingQueue<String>()
        var scope: String? = null
        var expectedHistory: List<Pair<String, String>>? = null
        var past = 0
        var id = 0
        init {
            Thread({
                try {
                    child.inputStream.bufferedReader().useLines { lines ->
                        for (line in lines) if (line.startsWith("BMOE_") && !line.startsWith("BMOE_LOAD ")) events.offer(line)
                    }
                } catch (_: java.io.IOException) {
                    // A cancelled turn closes the pipe.
                } finally { events.offer("EXIT") }
            }, "Qwen chat output").apply { isDaemon = true }.start()
        }
    }
    private var live: Engine? = null

    /** Called under modelLock before another engine, a model replacement, or a one-shot turn. */
    fun closeLocked() {
        val engine = live ?: return
        live = null
        runCatching { engine.child.destroyForcibly() }
        runCatching { engine.writer.close() }
        runCatching { engine.child.waitFor(1500, TimeUnit.MILLISECONDS) }
    }

    fun resident(): Boolean = live?.child?.isAlive == true

    // Called with modelLock held. A call's prewarmed engine has no scope yet.
    fun reservedForChat(): Boolean = resident() && live?.scope?.startsWith("flow/") != true

    fun releaseIdle() {
        if (!OfflineQwen4Model.modelLock.tryLock()) return
        try { closeLocked() } finally { OfflineQwen4Model.modelLock.unlock() }
    }

    private fun expire(engine: Engine, id: Int, after: Long = TTL_SECONDS) {
        timer.schedule({
            if (OfflineQwen4Model.modelLock.tryLock()) {
                try { if (live === engine && engine.id == id) closeLocked() }
                finally { OfflineQwen4Model.modelLock.unlock() }
            } else expire(engine, id, 5)
        }, after, TimeUnit.SECONDS)
    }

    internal fun canContinue(sameScope: Boolean, past: Int, input: Int, output: Int, capacity: Int): Boolean =
        sameScope && past > 0 && past.toLong() + input + output + 128 <= capacity

    internal fun update(previous: String, delta: String, reset: Boolean) = if (reset) delta else previous + delta

    private fun obtain(app: Context, model: File, runtime: File, size: Int): Pair<Engine, Boolean> {
        val options = OfflineQwen4Model.runtimeOptions(app) + "--no-probe-io"
        val cached = live?.takeIf { it.child.isAlive && it.model == model.absolutePath && it.size == size && it.options == options }
        val engine = cached ?: run {
            closeLocked()
            val command = listOf(runtime.absolutePath, "--session", "--chatml", "-m", model.absolutePath,
                "-c", size.toString()) + options
            val child = ProcessBuilder(OfflineQwen4Model.runtimeCommand(app, command))
                .redirectError(File("/dev/null")).start()
            try { Engine(child, model.absolutePath, size, options).also { live = it } }
            catch (error: Throwable) { child.destroyForcibly(); throw error }
        }
        return engine to (cached != null)
    }

    /** Explicit selection in an active call starts loading, without generating a turn. */
    fun prepareLocked(app: Context) {
        val runtime = OfflineQwen4Model.runtime(app) ?: return
        val model = OfflineQwen4Model.installedModel(app) ?: return
        val (engine, cached) = obtain(app, model, runtime,
            minOf(Qwen4Chat.Depth.HARD.context, OfflineQwen4Model.contextCeiling(app)))
        if (!cached) {
            expire(engine, engine.id)
            System.err.println("MeowQwen preparingForCall=true")
        }
    }

    /** Caller holds modelLock. A fresh engine gets the last complete exchange if one is available. */
    suspend fun generate(
        app: Context, model: File, runtime: File, size: Int, scope: String, question: String,
        previous: List<Pair<String, String>>, tokens: Int, collector: FlowCollector<ModelResponse>,
        backgroundDetail: Boolean = false,
        authoritativeHistory: Boolean = false,
    ): String {
        val signal = currentCoroutineContext()[LocalInferenceCancellation]
        val started = System.nanoTime()
        val (engine, wasResident) = obtain(app, model, runtime, size)
        var completed = false
        try {
            val id = ++engine.id
            if (backgroundDetail) System.err.println("MeowParallel qwenProcess=true cached=$wasResident")
            // A reply by the other model, a deletion or a different retrieved exchange
            // invalidates the native KV prefix, even when the chat id has not changed.
            val matches = if (authoritativeHistory) engine.expectedHistory == previous else engine.expectedHistory == null
            val reuse = canContinue(engine.scope == scope && matches, engine.past, OfflineQwen4Model.promptTokens(question), tokens, size)
            val text = if (reuse) question else Qwen4Chat.restoreQuestion(question, previous, size - tokens - 160)
            val cmd = JSONObject().put("cmd", "generate").put("id", id).put("prompt", text)
                .put("think", false).put("clear_kv", !reuse).put("n_predict", tokens)
            engine.writer.write(cmd.toString())
            engine.writer.newLine()
            engine.writer.flush()
            var answer = ""
            var shown = ""
            var notice = started
            var nextCheck = started
            val power = if (backgroundDetail) app.getSystemService(PowerManager::class.java) else null
            val manager = if (backgroundDetail) app.getSystemService(android.app.ActivityManager::class.java) else null
            val memory = android.app.ActivityManager.MemoryInfo()
            var began = false
            var first = false
            val deadline = started + TimeUnit.SECONDS.toNanos(OfflineQwen4Model.limitSeconds(OfflineQwen4Model.promptTokens(text), tokens))
            fun seconds() = (System.nanoTime() - started) / 1_000_000L
            while (true) {
                currentCoroutineContext().ensureActive()
                signal?.ensureNotStopped()
                val now = System.nanoTime()
                if (backgroundDetail && now >= nextCheck) {
                    nextCheck = now + 500_000_000L
                    manager?.getMemoryInfo(memory)
                    if (manager == null || memory.lowMemory || memory.availMem < memory.threshold + 192L * 1024 * 1024 ||
                        (power?.currentThermalStatus ?: -1) !in 0..2) {
                        System.err.println("MeowParallel pausedForResources=true")
                        throw Qwen4Chat.Unavailable("background budget")
                    }
                }
                if (now > deadline) throw Qwen4Chat.Unavailable("timeout")
                if (!first && now - notice > TimeUnit.SECONDS.toNanos(15)) {
                    collector.emit(ModelResponse.Progress("Qwen 4 is reading your question on this phone."))
                    notice = now
                }
                val line = engine.events.poll(75, TimeUnit.MILLISECONDS) ?: continue
                if (line == "EXIT") throw Qwen4Chat.Unavailable("engine exited")
                val tag = line.substringBefore(' ')
                val body = JSONObject(line.substringAfter(' '))
                if (body.has("id") && body.optInt("id") != id) continue
                when (tag) {
                    "BMOE_READY" -> System.err.println("MeowQwen readyMs=${seconds()} loadS=${body.optDouble("load_s")}")
                    "BMOE_BEGIN" -> began = true
                    "BMOE_ERROR" -> throw Qwen4Chat.Unavailable("engine error")
                    "BMOE_PROGRESS" -> if (began) {
                        answer = update(answer, body.optString("delta_text"), body.optInt("reset") == 1)
                        val delta = Qwen4Chat.added(shown, answer.trimStart())
                        if (delta.isNotEmpty()) {
                            if (!first) System.err.println("MeowQwen firstMs=${seconds()} resident=$wasResident reuse=$reuse")
                            first = true
                            shown += delta
                            collector.emit(ModelResponse.Partial(delta))
                        }
                    }
                    "BMOE_DONE" -> {
                        val final = body.optString("text").trim()
                        if (!began || body.optBoolean("cancelled") || final.isBlank()) throw Qwen4Chat.Unavailable("no answer")
                        currentCoroutineContext().ensureActive()
                        signal?.ensureNotStopped()
                        engine.scope = scope
                        engine.expectedHistory = if (authoritativeHistory) (previous + (question to final)).takeLast(6) else null
                        engine.past = body.optInt("n_past")
                        System.err.println("MeowQwen doneMs=${seconds()} prompt=${body.optInt("n_prompt")} prefillS=${body.optDouble("prefill_s")} tokens=${body.optInt("tokens")} tps=${body.optDouble("tok_s")} computeS=${body.optDouble("compute_s_tok")} ioS=${body.optDouble("io_s_tok")} hitPct=${body.optDouble("cache_hit_pct")}")
                        if ((app.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: -1) in 0..2) expire(engine, id)
                        else closeLocked()
                        completed = true
                        return final
                    }
                }
            }
        } finally {
            // An interrupted turn can leave native history and pending deltas inconsistent.
            if (!completed) {
                closeLocked()
                if (backgroundDetail) System.err.println("MeowParallel qwenClosed=true")
            }
        }
    }
}
