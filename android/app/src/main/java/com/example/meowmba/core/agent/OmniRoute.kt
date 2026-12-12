package com.example.meowmba.core.agent

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Omniroute, running inside the app.
 *
 * The routing decision — which model should answer this — does not need a server to make
 * it. Doing it here means the companion keeps choosing sensibly with no network at all,
 * and it means the phone is not required to call out to a box on the network to find out
 * which box to call. That is the point: **no request leaves the device to decide where a
 * request should go.**
 *
 * A route is a provider plus what it is good for. Selection is:
 *
 *  1. classify the prompt into one [RouteTag];
 *  2. take the routes carrying that tag, best first;
 *  3. try them in order, falling through on failure to the next.
 *
 * Fallback is the part that matters in practice. A phone moves between networks all day;
 * a router that picks the LAN model and then reports failure when you leave the house is
 * worse than no router. The on-device provider is always last in the chain, so the answer
 * degrades in quality rather than disappearing.
 */
class OmniRoute(
    private val routes: List<Route>,
    /**
     * Where the routing decision is written.
     *
     * Injectable because android.util.Log is not mocked in JVM unit tests, and a bare
     * Log call in here fails every test that lets a route win — the same trap
     * WakeWordEngineFactory documents. Tests pass a no-op.
     */
    private val log: (String) -> Unit = { message ->
        // Routing must never die because of its own trace line — android.util.Log is
        // unmocked in JVM tests, and a throw here aborts the whole answer stream.
        runCatching { Log.i(TAG, message) }
    },
    /**
     * A route that accepts the request and then never emits is worse than a
     * refused one: THINKING sits on the yellow mic until the 45s watchdog.
     * Skip it and try the next.
     */
    private val firstTokenTimeoutMs: Long = DEFAULT_FIRST_TOKEN_MS,
    /** Only remote clients created for this router; local/native providers remain borrowed. */
    ownedRemoteClients: List<Closeable> = emptyList(),
    private val preferCostAwareRouting: Boolean = false,
    private val cloudBudgetExceeded: () -> Boolean = { false },
) : ModelProvider, Closeable {

    private val ownedClients = run {
        val seen = Collections.newSetFromMap(IdentityHashMap<Closeable, Boolean>())
        ownedRemoteClients.filter { seen.add(it) }
    }
    private val calls = ProviderCallOwnership("Omniroute", release = { closeClients(ownedClients) },
        reportFailure = { error -> runCatching { log("router retirement failed: ${error.javaClass.simpleName}") }; Unit })

    /**
     * Fence all new work, cancel only router-owned child calls, and release clients
     * after every child and its cleanup acknowledge completion. A native provider
     * may wait NonCancellable for its callback; that keeps this router's clients
     * alive rather than destroying borrowed native state under an active request.
     * This does not block the UI or cancel the caller's ViewModel scope.
     */
    override fun close() = calls.close()

    /**
     * [plan] only selects: it deliberately returns original provider instances so
     * callers retain native structured-generation and remote controller protocols.
     * Consumers that select a provider directly must keep their entire use inside
     * this lease, including retries and provider-dependent helper callbacks.
     */
    suspend fun <T> withProviderLease(provider: ModelProvider, block: suspend (ModelProvider) -> T): T =
        withRouterLease {
            require(routes.any { it.provider === provider }) { "Provider does not belong to this router" }
            block(provider)
        }

    private suspend fun <T> withRouterLease(block: suspend () -> T): T = calls.withCall(block)

    private fun closeClients(clients: List<Closeable>) {
        clients.forEach { client -> runCatching { client.close() }.onFailure { error ->
            runCatching { log("owned remote client close failed: ${error.javaClass.simpleName}") }
        } }
    }

    private fun ensureOpen() = calls.ensureOpen()

    /** What a prompt needs, coarse enough to decide with no model in the loop. */
    enum class RouteTag { FAST, CHAT, CODING, REASONING, VISION }

    /**
     * One backend the router may choose.
     *
     * [offline] is not a preference, it is a fact about the route, and it is what makes
     * the last-resort ordering correct when the network is gone.
     */
    data class Route(
        val id: String,
        val label: String,
        val provider: ModelProvider,
        val tags: Set<RouteTag>,
        /** Lower goes first within a tag. */
        val priority: Int = 50,
        val offline: Boolean = false,
        val costTier: ModelCostTier = if (offline) ModelCostTier.LOCAL else ModelCostTier.PREMIUM,
    )

    /**
     * The user's actual words for the next call, when the caller knows them.
     *
     * What reaches [generateStreaming] is an assembled prompt: persona, recalled
     * memories, the tool list, recent turns, and only then the question. Classifying that
     * is meaningless — the boilerplate alone contains braces and newlines, so measured on
     * device "what time is it" came out as CODING. The caller sets this to the raw turn
     * and the routing decision is made on the thing the user actually said.
     */
    @Volatile
    private var userTextHint: String? = null

    /** When set, the next [plan] uses this tag instead of classifying. */
    @Volatile
    private var forcedTag: RouteTag? = null

    /** Tell the router what the user actually asked, before generating. */
    fun hintUserText(text: String?) {
        userTextHint = text?.takeIf { it.isNotBlank() }
    }

    /**
     * Pin the next routing decision to a tag (voice call → [RouteTag.FAST]).
     * Consumed by the following [plan] so it cannot leak onto later turns.
     */
    fun hintTag(tag: RouteTag?) {
        forcedTag = tag
    }

    private val _lastRoute = MutableStateFlow<String?>(null)

    /** Label of the route that most recently answered — shown on the LLM Manager. */
    val lastRoute: StateFlow<String?> = _lastRoute.asStateFlow()

    override val name: String
        get() = "Omniroute (${routes.size} routes)"

    /**
     * Which kind of model this prompt wants.
     *
     * Deliberately keyword-and-shape based rather than model-assisted: asking a model
     * which model to ask costs a round trip before any work starts, and gets it wrong in
     * exactly the cases where latency matters most.
     */
    fun classify(prompt: String): RouteTag {
        val text = (userTextHint ?: lastUserTurnOf(prompt)).trim()
        val lower = text.lowercase()

        if (CODE_MARKERS.containsMatchIn(text) ||
            CODING_PHRASES.any { lower.contains(it) }
        ) return RouteTag.CODING

        if (VISION_PHRASES.any { lower.contains(it) }) return RouteTag.VISION

        if (REASONING_PHRASES.any { lower.contains(it) } || text.length > LONG_PROMPT) {
            return RouteTag.REASONING
        }

        val words = lower.split(Regex("\\s+")).count { it.isNotBlank() }
        if (words <= SHORT_PROMPT_WORDS) return RouteTag.FAST

        return RouteTag.CHAT
    }

    /**
     * Best-effort recovery of the last user turn from an assembled prompt.
     *
     * Used when no hint was set. Falls back to the whole prompt rather than guessing
     * wrongly — a bad guess routes badly, and routing on everything at least routes
     * consistently.
     */
    private fun lastUserTurnOf(prompt: String): String {
        for (marker in USER_MARKERS) {
            val idx = prompt.lastIndexOf(marker, ignoreCase = true)
            if (idx >= 0) {
                val tail = prompt.substring(idx + marker.length)
                    .substringBefore("<|im_end|>")
                    .substringBefore("<end_of_turn>")
                    .trim()
                if (tail.isNotEmpty()) return tail
            }
        }
        return prompt
    }

    /**
     * The order this prompt should be attempted in, best first, fallbacks after.
     *
     * [preferRouteId] pins one route to the front regardless of classification —
     * used for direct question answering, where word-count routing kept handing
     * short questions to the small on-device model and it answered with another
     * question.
     */
    fun plan(prompt: String, preferRouteId: String? = null, forceTag: RouteTag? = null): List<Route> {
        val tag = forceTag ?: run {
            val hinted = forcedTag
            forcedTag = null
            hinted
        } ?: classify(prompt)
        val budgetExceeded = cloudBudgetExceeded()
        val eligible = if (budgetExceeded) {
            val nonPremium = routes.filter { it.costTier != ModelCostTier.PREMIUM }
            if (nonPremium.isEmpty()) emptyList() else nonPremium
        } else {
            routes
        }
        val tagged = eligible.filter { tag in it.tags }.let { list ->
            if (budgetExceeded) {
                list.sortedWith(compareBy({ tierRank(tag, it.costTier, budgetExceeded = true) }, { it.priority }))
            } else if (preferCostAwareRouting && preferRouteId == null) {
                list.sortedWith(compareBy({ tierRank(tag, it.costTier, budgetExceeded = false) }, { it.priority }))
            } else {
                list.sortedBy { it.priority }
            }
        }
        val rest = eligible.filterNot { it in tagged }
            // Offline last: it is the safety net, not the preference.
            .sortedWith(compareBy({ it.offline }, { it.priority }))
        val planned = tagged + rest
        val pinned = preferRouteId?.let { id -> planned.firstOrNull { it.id == id } }
        return if (pinned != null) listOf(pinned) + (planned - pinned) else planned
    }

    private fun tierRank(tag: RouteTag, tier: ModelCostTier, budgetExceeded: Boolean): Int {
        if (budgetExceeded) return when (tier) {
            ModelCostTier.LOCAL -> 0
            ModelCostTier.ECONOMICAL -> 1
            ModelCostTier.PREMIUM -> 2
        }
        return when (tag) {
            RouteTag.FAST -> when (tier) {
                ModelCostTier.LOCAL -> 0
                ModelCostTier.ECONOMICAL -> 1
                ModelCostTier.PREMIUM -> 2
            }
            RouteTag.CHAT -> when (tier) {
                ModelCostTier.ECONOMICAL -> 0
                ModelCostTier.LOCAL -> 1
                ModelCostTier.PREMIUM -> 2
            }
            RouteTag.CODING, RouteTag.REASONING, RouteTag.VISION -> when (tier) {
                ModelCostTier.PREMIUM -> 0
                ModelCostTier.ECONOMICAL -> 1
                ModelCostTier.LOCAL -> 2
            }
        }
    }

    override suspend fun generate(prompt: String): ModelResponse = withRouterLease { generateLeased(prompt) }

    private suspend fun generateLeased(prompt: String): ModelResponse {
        ensureOpen()
        if (routes.isEmpty()) {
            return ModelResponse.Error("No models are configured for Omniroute to route to.")
        }
        val plan = plan(prompt)
        if (plan.isEmpty()) {
            return ModelResponse.Error(BUDGET_EXCEEDED_ERROR)
        }
        var lastError: String? = null
        for (route in plan) {
            ensureOpen()
            val response = try { route.provider.generate(prompt) }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (error: Exception) { ModelResponse.Error(error.message ?: error.javaClass.simpleName) }
            ensureOpen()
            val text = when (response) {
                // A preparation status is not a winning answer or permission
                // to send the same request to another configured provider.
                is ModelResponse.Progress -> return response
                is ModelResponse.Partial -> response.text
                is ModelResponse.Complete -> response.text
                is ModelResponse.Error -> null
            }
            if (response is ModelResponse.Error) lastError = "${route.label}: ${response.message}"
            else if (text.isNullOrBlank()) lastError = "${route.label}: returned no text"
            else {
                win(route, prompt)
                return response
            }
        }
        log("every route failed; last error: ${lastError ?: "unknown"}")
        return ModelResponse.Error(
            "Every route failed. Last was ${lastError ?: "unknown"}."
        )
    }

    /**
     * Streaming with fallback.
     *
     * A route only counts as failed if it fails *before producing anything*. Once text has
     * been emitted the user is reading it, and silently restarting on a different model
     * mid-sentence would rewrite what they are looking at.
     */
    override fun generateStreaming(prompt: String): Flow<ModelResponse> =
        generateStreaming(prompt, preferRouteId = null)

    /** Streaming variant with a pinned first-choice route. See [plan]. */
    fun generateStreaming(
        prompt: String,
        preferRouteId: String?,
        forceTag: RouteTag? = null,
    ): Flow<ModelResponse> = flow {
        withRouterLease { emitAll(generateLeasedStreaming(prompt, preferRouteId, forceTag)) }
    }

    private fun generateLeasedStreaming(
        prompt: String,
        preferRouteId: String?,
        forceTag: RouteTag?,
    ): Flow<ModelResponse> = flow {
        ensureOpen()
        if (routes.isEmpty()) {
            emit(ModelResponse.Error("No models are configured for Omniroute to route to."))
            return@flow
        }
        val plan = plan(prompt, preferRouteId, forceTag)
        if (plan.isEmpty()) {
            emit(ModelResponse.Error(BUDGET_EXCEEDED_ERROR))
            return@flow
        }
        var lastError: String? = null
        for (route in plan) {
            ensureOpen()
            var produced = false
            var appProgressSeen = false
            var progressDeliveryFailure: Throwable? = null
            log("trying ${route.id} (${route.label})")
            val failure = try {
                coroutineScope {
                    // Backpressure bounds queued chunks while the UI collects them.
                    val inbox = Channel<ModelResponse>(Channel.BUFFERED)
                    val pump = launch {
                        try {
                            ensureOpen()
                            route.provider.generateStreaming(prompt).collect { inbox.send(it) }
                        } catch (cancelled: CancellationException) {
                            inbox.close(cancelled)
                            throw cancelled
                        } catch (error: Exception) {
                            // Deliver prior queued text before reporting the failure.
                            // Letting a child launch throw cancels its parent first.
                            inbox.close(error)
                        } finally {
                            inbox.close()
                        }
                    }
                    try {
                        val leadingWhitespace = StringBuilder()
                        var terminal = false
                        suspend fun handle(response: ModelResponse): Boolean {
                            ensureOpen()
                            when (response) {
                                is ModelResponse.Progress -> {
                                    appProgressSeen = true
                                    try { emit(response) }
                                    catch (error: Throwable) {
                                        progressDeliveryFailure = error
                                        throw error
                                    }
                                    return false
                                }
                                is ModelResponse.Error -> {
                                    if (produced || appProgressSeen) emit(response) else {
                                        lastError = "${route.label}: ${response.message}"
                                    }
                                    terminal = true
                                    return true
                                }
                                is ModelResponse.Partial -> {
                                    if (response.text.isEmpty()) return false
                                    val first = !produced
                                    if (first) win(route, prompt)
                                    produced = true
                                    emit(if (first && leadingWhitespace.isNotEmpty())
                                        ModelResponse.Partial(leadingWhitespace.toString() + response.text)
                                    else response)
                                    return false
                                }
                                is ModelResponse.Complete -> {
                                    if (!produced && response.text.isBlank()) {
                                        lastError = "${route.label}: returned no text"
                                        if (appProgressSeen) emit(ModelResponse.Error(checkNotNull(lastError)))
                                    } else {
                                        val first = !produced
                                        if (first) win(route, prompt)
                                        produced = true
                                        emit(if (first && leadingWhitespace.isNotEmpty())
                                            ModelResponse.Complete(leadingWhitespace.toString() + response.text)
                                        else response)
                                    }
                                    terminal = true
                                    return true
                                }
                            }
                        }
                        var endedBeforeText = false
                        suspend fun firstMeaningfulResponse(): ModelResponse? {
                            while (true) {
                                val received = inbox.receiveCatching()
                                received.exceptionOrNull()?.let { throw it }
                                val response = received.getOrNull() ?: run {
                                    endedBeforeText = true
                                    return null
                                }
                                if (response is ModelResponse.Progress) {
                                    // Deliver status without counting it as the
                                    // first token or resetting the text deadline.
                                    handle(response)
                                    continue
                                }
                                if (response is ModelResponse.Partial && response.text.isBlank()) {
                                    check(response.text.length <= MAX_LEADING_WHITESPACE_CHARS - leadingWhitespace.length) {
                                        "Response exceeded the leading whitespace limit"
                                    }
                                    leadingWhitespace.append(response.text)
                                    continue
                                }
                                return response
                            }
                        }
                        // Empty chunks are not progress and do not restart this deadline.
                        val first = withTimeoutOrNull(firstTokenTimeoutMs.coerceAtLeast(1L)) {
                            firstMeaningfulResponse()
                        }
                        // The deadline may cancel a suspended status collector.
                        // withTimeoutOrNull must not turn that failed emit into
                        // permission to emit an error or start another route.
                        progressDeliveryFailure?.let { throw it }
                        if (first == null) {
                            lastError = if (endedBeforeText) "${route.label}: connection ended without text"
                                else "${route.label}: no text in ${firstTokenTimeoutMs}ms"
                            log(lastError!!)
                            if (appProgressSeen) emit(ModelResponse.Error(checkNotNull(lastError)))
                            return@coroutineScope
                        }
                        if (handle(first)) return@coroutineScope
                        for (next in inbox) if (handle(next)) break
                        if (produced && !terminal) {
                            emit(ModelResponse.Error("${route.label}: connection ended before the reply completed."))
                        }
                    } finally {
                        pump.cancel()
                        inbox.cancel()
                    }
                }
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // A collector failure while showing app status belongs to the
                // caller; it cannot authorize a route change or error emission.
                progressDeliveryFailure?.let { throw it }
                error
            }

            ensureOpen()
            if (produced || appProgressSeen) {
                if (failure != null) emit(ModelResponse.Error("${route.label}: ${failure.message ?: failure.javaClass.simpleName}"))
                return@flow
            }
            if (failure != null) {
                lastError = "${route.label}: ${failure.message ?: failure.javaClass.simpleName}"
            }
        }
        log("every route failed; last error: ${lastError ?: "unknown"}")
        emit(ModelResponse.Error("Every route failed. Last was ${lastError ?: "unknown"}."))
    }

    /**
     * Records which route answered.
     *
     * Logged because "why did that answer come from there" is otherwise unanswerable
     * from outside: the routing decision leaves no other trace.
     */
    private fun win(route: Route, prompt: String) {
        _lastRoute.value = route.label
        log("routed ${classify(prompt)} -> ${route.id} (${route.label})")
    }

    companion object {
        private const val TAG = "OmniRoute"
        // Keep normal leading formatting without retaining endless blank keepalives.
        private const val MAX_LEADING_WHITESPACE_CHARS = 4096

        /** How the prompt builders and chat templates in this app mark a user turn. */
        private val USER_MARKERS = listOf(
            "<|im_start|>user\n", "<start_of_turn>user\n", "\nUser:", "\nuser:",
        )

        /** Backticks, braces, obvious declarations — anything that reads as source. */
        private val CODE_MARKERS = Regex("```|\\bfun \\w|\\bdef \\w|\\bclass \\w|#include|=>|\\{\\s*\\n")

        private val CODING_PHRASES = listOf(
            "write a function", "write code", "refactor", "debug", "stack trace",
            "compile", "unit test", "regex", "sql query", "kotlin", "python",
            "javascript", "typescript", "why does this code", "fix this code",
        )

        private val VISION_PHRASES = listOf(
            "what do you see", "look at this", "describe this photo",
            "describe the picture", "read this label", "what is in this image",
        )

        private val REASONING_PHRASES = listOf(
            "explain why", "compare", "trade-off", "tradeoff", "step by step",
            "plan for", "strategy", "pros and cons", "analyse", "analyze",
            "work out", "figure out why",
        )

        /** Past this, treat it as thinking work regardless of wording. */
        private const val LONG_PROMPT = 320

        /** "what time is it", "turn the lights off" — no need to wake a big model. */
        private const val SHORT_PROMPT_WORDS = 6

        /** Skip a silent route before the THINKING watchdog gives up. */
        private const val DEFAULT_FIRST_TOKEN_MS = 20_000L

        const val BUDGET_EXCEEDED_ERROR = "Daily cloud token budget reached. Switch to on-device chat or raise your budget in AI Settings."
    }
}
