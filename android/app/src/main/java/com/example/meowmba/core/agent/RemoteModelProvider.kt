package com.example.meowmba.core.agent

import android.util.Log
import io.ktor.client.*
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.utils.io.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

/**
 * [ModelProvider] for remote streaming APIs.
 *
 * Two wire protocols are supported:
 *  - Ollama (POST /api/generate, newline-delimited JSON)
 *  - OpenAI-compatible (POST /v1/chat/completions, Server-Sent Events) —
 *    also covers llama.cpp, vLLM, and other OpenAI-compatible servers.
 *
 * Rules enforced here (per the project's code quality contract):
 *  - HTTP status is checked before parsing — errors are reported honestly
 *  - A missing API key fails fast instead of sending "Bearer null"
 *  - Generation timeouts are generous, connect timeouts are short
 */
class RemoteModelProvider(
    override val name: String,
    private val baseUrl: String,
    private val apiKey: String?,
    private val model: String,
    private val style: ApiStyle = if (name.contains("ollama", ignoreCase = true)) {
        ApiStyle.OLLAMA
    } else {
        ApiStyle.OPENAI_COMPATIBLE
    },
    clientOverride: HttpClient? = null,
    private val onUsage: ((inputTokens: Long, outputTokens: Long) -> Unit)? = null,
    private val budgetExceeded: (() -> Boolean)? = null,
) : ModelProvider, java.io.Closeable {

    init {
        com.example.meowmba.core.config.PublicBuildPolicy.requireChatProvider(name, baseUrl, apiKey)
        check(com.example.meowmba.core.config.PublicBuildPolicy.integrationsEnabled || style != ApiStyle.OLLAMA) {
            com.example.meowmba.core.config.PublicBuildPolicy.UNAVAILABLE
        }
    }
    enum class ApiStyle { OLLAMA, OPENAI_COMPATIBLE, ANTHROPIC }

    /**
     * Defense in depth: if a base url is ever stored with a trailing "/v1"
     * (e.g. "https://openrouter.ai/api/v1"), appending "/v1/chat/completions"
     * would hit "/v1/v1/chat/completions" — a guaranteed 404, which is exactly
     * what shipped to the field. Stripping the suffix here makes the provider
     * immune to that. Ollama-style base urls (no /v1) pass through unchanged.
     */
    private val normalizedBase: String = baseUrl.trimEnd('/').removeSuffix("/v1")

    // Build122 crashed in Android's URLConnection/AsyncTimeout while a timed-out
    // stream was being closed by Ktor's cancellation handler. Select the bundled
    // OkHttp engine explicitly so cancellation uses Call.cancel(), not that path.
    private val client = clientOverride ?: HttpClient(OkHttp) {
        followRedirects = false
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            requestTimeoutMillis = 300_000   // local models can be slow
            socketTimeoutMillis = 300_000
        }
    }
    private val calls = ProviderCallOwnership("$name provider", release = { client.close() },
        reportFailure = { error -> runCatching { Log.w(TAG, "$name client retirement failed", error) }; Unit })

    private suspend fun <T> withRemoteCall(block: suspend (RemoteRequestOwnership) -> T): T = calls.withCall {
        val requests = RemoteRequestOwnership(
            forbiddenJobs = listOfNotNull(client.coroutineContext[Job], currentCoroutineContext()[Job]),
            reportPending = { runCatching { Log.w(TAG, "$name request cleanup is still pending; client retained") }; Unit },
        )
        try { block(requests) }
        finally { requests.awaitCompletion() }
    }

    override fun generateStreaming(prompt: String): Flow<ModelResponse> = flow {
        withRemoteCall { requests -> emitAll(generateLeasedStreaming(prompt, requests)) }
    }

    private fun generateLeasedStreaming(prompt: String, requests: RemoteRequestOwnership): Flow<ModelResponse> = flow {
        if (!ChatModelSuitability.isChatModel(model)) {
            emit(ModelResponse.Error(ChatModelSuitability.ERROR))
            return@flow
        }
        if (style != ApiStyle.OLLAMA && apiKey.isNullOrBlank()) {
            emit(ModelResponse.Error("No API key configured for $name — add it in Settings"))
            return@flow
        }
        if (style != ApiStyle.OLLAMA && budgetExceeded?.invoke() == true) {
            emit(ModelResponse.Error(OmniRoute.BUDGET_EXCEEDED_ERROR))
            return@flow
        }
        try {
            when (style) {
                ApiStyle.OLLAMA -> streamOllama(prompt, requests)
                ApiStyle.OPENAI_COMPATIBLE -> streamOpenAI(prompt, requests)
                ApiStyle.ANTHROPIC -> streamAnthropic(prompt, requests)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            Log.w(TAG, "$name unreachable: ${e.message ?: "network error"}")
            emit(ModelResponse.Error("$name unreachable: ${e.message ?: "network error"}"))
        }
    }

    private suspend fun kotlinx.coroutines.flow.FlowCollector<ModelResponse>.streamOllama(prompt: String, requests: RemoteRequestOwnership) {
        client.preparePost("$normalizedBase/api/generate") {
            requests.capture(this)
            contentType(ContentType.Application.Json)
            setBody(OllamaRequest(model, prompt, stream = true))
        }.execute { response ->
            if (!response.status.isSuccess()) {
                val detail = StreamParsers.extractApiErrorMessage(response.bodyAsText())
                Log.w(TAG, "$name request failed: HTTP ${response.status.value}: $detail")
                emit(ModelResponse.Error("$name HTTP ${response.status.value}: $detail"))
                return@execute
            }
            val channel = response.bodyAsChannel()
            while (!channel.isClosedForRead) {
                val line = channel.readLine() ?: break
                StreamParsers.parseOllamaLine(line)?.let {
                    emit(it)
                    if (it is ModelResponse.Complete || it is ModelResponse.Error) return@execute
                }
            }
            emit(ModelResponse.Error("$name connection ended before the reply completed."))
        }
    }

    private suspend fun kotlinx.coroutines.flow.FlowCollector<ModelResponse>.streamOpenAI(prompt: String, requests: RemoteRequestOwnership) {
        client.preparePost("$normalizedBase/v1/chat/completions") {
            requests.capture(this)
            header(HttpHeaders.Authorization, "Bearer $apiKey")
            // OpenRouter attribution headers: harmless elsewhere, expected there.
            header("HTTP-Referer", "https://meowmba.local")
            header("X-Title", "MEOWMBA")
            contentType(ContentType.Application.Json)
            setBody(OpenAIRequest(model, listOf(OpenAIMessage("user", prompt)), stream = true))
        }.execute { response ->
            if (!response.status.isSuccess()) {
                val detail = StreamParsers.extractApiErrorMessage(response.bodyAsText())
                Log.w(TAG, "$name request failed: HTTP ${response.status.value} for model $model: $detail")
                emit(ModelResponse.Error("$name HTTP ${response.status.value}: $detail"))
                return@execute
            }
            val channel = response.bodyAsChannel()
            val outText = StringBuilder()
            var reportedUsage: TokenUsage? = null
            var usageRecorded = false
            fun flushUsage() {
                if (usageRecorded || onUsage == null) return
                usageRecorded = true
                val usage = reportedUsage ?: TokenUsage(
                    CloudTokenBudget.estimateTokens(prompt),
                    if (outText.isEmpty()) 0L else CloudTokenBudget.estimateTokens(outText.toString()),
                )
                runCatching { onUsage.invoke(usage.inputTokens, usage.outputTokens) }
            }
            while (!channel.isClosedForRead) {
                val line = channel.readLine() ?: break
                StreamParsers.extractOpenAIUsage(line)?.let { reportedUsage = it }
                StreamParsers.parseOpenAISseLine(line)?.let {
                    if (it is ModelResponse.Partial) outText.append(it.text)
                    else if (it is ModelResponse.Complete) {
                        outText.append(it.text)
                        flushUsage()
                    }
                    emit(it)
                    // SSE completion/error is terminal even when a proxy leaves
                    // the body open. Waiting for EOF can strand chat and invent.
                    if (it is ModelResponse.Complete || it is ModelResponse.Error) return@execute
                }
            }
            if (outText.isNotEmpty()) flushUsage()
            emit(ModelResponse.Error("$name connection ended before the reply completed."))
        }
    }

    private suspend fun kotlinx.coroutines.flow.FlowCollector<ModelResponse>.streamAnthropic(prompt: String, requests: RemoteRequestOwnership) {
        client.preparePost("$normalizedBase/v1/messages") {
            requests.capture(this)
            header("x-api-key", apiKey)
            header("anthropic-version", "2023-06-01")
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject {
                put("model", model); put("max_tokens", 4096); put("stream", true)
                putJsonArray("messages") { add(buildJsonObject { put("role", "user"); put("content", prompt) }) }
            }.toString())
        }.execute { response ->
            if (!response.status.isSuccess()) {
                emit(ModelResponse.Error("$name HTTP ${response.status.value}. Check API key, model and account access."))
                return@execute
            }
            val channel = response.bodyAsChannel()
            var hasText = false
            val outText = StringBuilder()
            var inputTokens = 0L
            var outputTokens = 0L
            var usageRecorded = false
            fun flushUsage() {
                if (usageRecorded || onUsage == null) return
                usageRecorded = true
                val inTok = if (inputTokens > 0L) inputTokens else CloudTokenBudget.estimateTokens(prompt)
                val outTok = if (outputTokens > 0L) outputTokens else if (outText.isEmpty()) 0L else CloudTokenBudget.estimateTokens(outText.toString())
                runCatching { onUsage.invoke(inTok, outTok) }
            }
            while (!channel.isClosedForRead) {
                val line = channel.readLine() ?: break
                if (!line.startsWith("data:")) continue
                val event = Json.parseToJsonElement(line.removePrefix("data:").trim()).jsonObject
                when (event["type"]?.jsonPrimitive?.content) {
                    "message_start" -> {
                        val inTok = event["message"]?.jsonObject?.get("usage")?.jsonObject?.get("input_tokens")?.jsonPrimitive?.longOrNull
                        if (inTok != null && inTok > 0L) inputTokens = inTok
                    }
                    "content_block_delta" -> {
                        val delta = event["delta"]?.jsonObject
                        if (delta?.get("type")?.jsonPrimitive?.content == "text_delta") {
                            val text = delta["text"]?.jsonPrimitive?.content.orEmpty()
                            hasText = hasText || text.isNotBlank()
                            if (text.isNotEmpty()) {
                                outText.append(text)
                                emit(ModelResponse.Partial(text))
                            }
                        }
                    }
                    "error" -> { emit(ModelResponse.Error("$name streaming error. Please retry.")); return@execute }
                    "message_delta" -> {
                        val outTok = event["usage"]?.jsonObject?.get("output_tokens")?.jsonPrimitive?.longOrNull
                        if (outTok != null && outTok > 0L) outputTokens = outTok
                        if (event["delta"]?.jsonObject?.get("stop_reason")?.jsonPrimitive?.content == "max_tokens") {
                            flushUsage()
                            emit(ModelResponse.Error("$name response reached its output limit. Ask to continue.")); return@execute
                        }
                    }
                    "message_stop" -> {
                        flushUsage()
                        emit(if (hasText) ModelResponse.Complete("") else ModelResponse.Error("$name returned no text."))
                        return@execute
                    }
                }
            }
            if (hasText) flushUsage()
            emit(ModelResponse.Error("$name connection ended before the reply completed."))
        }
    }

    override suspend fun generate(prompt: String): ModelResponse = calls.withCall { generateLeased(prompt) }

    private suspend fun generateLeased(prompt: String): ModelResponse {
        val full = StringBuilder()
        var result: ModelResponse = ModelResponse.Error("No response")
        try {
            generateStreaming(prompt).collect { response ->
                when (response) {
                    is ModelResponse.Progress -> Unit
                    is ModelResponse.Partial -> {
                        // Bound aggregation so a runaway invent/stream cannot OOM the process.
                        if (full.length + response.text.length > MAX_GENERATE_CHARS) {
                            result = ModelResponse.Error("$name response exceeded $MAX_GENERATE_CHARS characters")
                            throw CancellationException("response too large")
                        }
                        full.append(response.text)
                    }
                    is ModelResponse.Complete -> {
                        // Ollama may carry its final characters on the done line.
                        result = if (full.length + response.text.length > MAX_GENERATE_CHARS)
                            ModelResponse.Error("$name response exceeded $MAX_GENERATE_CHARS characters")
                        else ModelResponse.Complete(full.toString() + response.text)
                    }
                    is ModelResponse.Error -> result = response
                }
            }
        } catch (cancelled: CancellationException) {
            if (result is ModelResponse.Error && (result as ModelResponse.Error).message.contains("exceeded")) {
                return result
            }
            throw cancelled
        }
        return result
    }

    /** Use the model's real tool-calling protocol for controller decisions.
     * One proposed action is returned as JSON; this never executes a tool. */
    suspend fun generateToolDecision(prompt: String, schema: String,
                                    validate: (String) -> Boolean = { PhoneAgentLoop.parseAction(it) != null }): ModelResponse =
        withRemoteCall { requests -> generateLeasedToolDecision(prompt, schema, validate, requests) }

    private suspend fun generateLeasedToolDecision(prompt: String, schema: String,
                                                  validate: (String) -> Boolean, requests: RemoteRequestOwnership): ModelResponse {
        if (style != ApiStyle.OLLAMA && budgetExceeded?.invoke() == true) {
            return ModelResponse.Error(OmniRoute.BUDGET_EXCEEDED_ERROR)
        }
        if (style == ApiStyle.ANTHROPIC) return anthropicDecision(prompt, schema, validate, requests)
        if (style != ApiStyle.OPENAI_COMPATIBLE) return generate(prompt)
        if (apiKey.isNullOrBlank()) return ModelResponse.Error("No API key configured for $name — complete Your AI setup")
        return try {
            var instruction=prompt
            var parsed: ModelResponse = ModelResponse.Error("No controller decision")
            repeat(2) {
                val response = client.post("$normalizedBase/v1/chat/completions") {
                    requests.capture(this)
                    header(HttpHeaders.Authorization, "Bearer $apiKey")
                    header("HTTP-Referer", "https://meowmba.local")
                    header("X-Title", "MEOWMBA")
                    contentType(ContentType.Application.Json)
                    setBody(toolDecisionBody(model, instruction, schema).toString())
                    timeout { requestTimeoutMillis = 60_000; socketTimeoutMillis = 60_000 }
                }
                val body = response.bodyAsText()
                if (!response.status.isSuccess()) return ModelResponse.Error("$name HTTP ${response.status.value}: ${StreamParsers.extractApiErrorMessage(body)}")
                parsed = parseToolDecision(body, validate)
                if (parsed is ModelResponse.Complete) return parsed
                // No controller action has run. Repair a malformed proposal
                // once; never replay an executed tool or retry a network error.
                instruction=prompt + "\nYour previous proposal was rejected: " +
                    (parsed as ModelResponse.Error).message.take(200) +
                    ". No action was executed. Return EXACTLY ONE next_phone_action function call matching the supplied schema. Do not batch steps or return prose."
            }
            parsed
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { ModelResponse.Error("$name planning failed: ${e.message ?: "network error"}") }
    }

    private suspend fun anthropicDecision(prompt: String, schema: String, validate: (String) -> Boolean, requests: RemoteRequestOwnership): ModelResponse {
        if (apiKey.isNullOrBlank()) return ModelResponse.Error("No API key configured for $name")
        return try {
            val response = client.post("$normalizedBase/v1/messages") {
                requests.capture(this)
                header("x-api-key", apiKey); header("anthropic-version", "2023-06-01")
                contentType(ContentType.Application.Json)
                timeout { requestTimeoutMillis = 60_000; socketTimeoutMillis = 60_000 }
                setBody(buildJsonObject {
                    put("model", model); put("max_tokens", 2048)
                    putJsonArray("messages") { add(buildJsonObject {
                        put("role", "user"); put("content", prompt + "\nPropose exactly one next_phone_action tool call. Execution and approval are handled by the phone.")
                    }) }
                    putJsonArray("tools") { add(buildJsonObject {
                        put("name", "next_phone_action"); put("description", "Propose one validated controller action; never execute it.")
                        put("input_schema", Json.parseToJsonElement(schema))
                    }) }
                    putJsonObject("tool_choice") { put("type", "tool"); put("name", "next_phone_action"); put("disable_parallel_tool_use", true) }
                }.toString())
            }
            if (!response.status.isSuccess()) ModelResponse.Error("$name HTTP ${response.status.value}. Check key, model and account access.")
            else parseAnthropicDecision(response.bodyAsText(), validate)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { ModelResponse.Error("$name controller request failed. No action executed.") }
    }

    override fun close() = calls.close()

    /**
     * Health check used by the LLM page's "Test connection" button.
     * Returns a human-readable status for failures; cancellation still propagates.
     */
    suspend fun ping(): String = withRemoteCall { requests -> pingLeased(requests) }

    private suspend fun pingLeased(requests: RemoteRequestOwnership): String = try {
        when (style) {
            ApiStyle.OLLAMA -> {
                val response = client.get("$normalizedBase/api/tags") { requests.capture(this) }
                if (response.status.isSuccess()) {
                    val count = StreamParsers.countOllamaModels(response.bodyAsText())
                    "Ollama reachable · $count model(s) installed"
                } else {
                    "Ollama HTTP ${response.status.value}"
                }
            }
            ApiStyle.OPENAI_COMPATIBLE, ApiStyle.ANTHROPIC -> {
                if (apiKey.isNullOrBlank()) {
                    "No API key configured — add it in Settings"
                } else {
                    val response = client.get("$normalizedBase/v1/models") {
                        requests.capture(this)
                        if (style == ApiStyle.ANTHROPIC) {
                            header("x-api-key", apiKey); header("anthropic-version", "2023-06-01")
                        } else header(HttpHeaders.Authorization, "Bearer $apiKey")
                    }
                    if (response.status.isSuccess()) {
                        val count = StreamParsers.countOpenAIModels(response.bodyAsText())
                        "Connected · $count model(s) visible"
                    } else {
                        "HTTP ${response.status.value} — check API key"
                    }
                }
            }
        }
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) {
        "Unreachable: ${e.message ?: "network error"}"
    }
    companion object {
        private const val MAX_GENERATE_CHARS = 48_000
        const val TAG = "RemoteModel"
        internal fun parseAnthropicDecision(body: String, validate: (String) -> Boolean): ModelResponse = runCatching {
            val obj = Json.parseToJsonElement(body).jsonObject
            check(obj["stop_reason"]?.jsonPrimitive?.content == "tool_use") { "No completed controller tool call" }
            val calls = obj["content"]!!.jsonArray.filter { it.jsonObject["type"]?.jsonPrimitive?.content == "tool_use" }
            check(calls.size == 1) { "Expected exactly one controller action" }
            val call = calls.single().jsonObject
            check(call["name"]?.jsonPrimitive?.content == "next_phone_action") { "Unexpected controller tool" }
            val input = call["input"] as? JsonObject ?: error("Invalid controller input")
            val args = input.toString()
            check(args.length <= 16_000 && validate(args)) { "Invalid controller action" }
            ModelResponse.Complete(args)
        }.getOrElse { ModelResponse.Error("${it.message}. No action executed.") }

        internal fun toolDecisionBody(model: String, prompt: String, schema: String): JsonObject = buildJsonObject {
            // Reasoning providers count internal reasoning in this ceiling too.
            // 900 tokens could expire before a valid tool proposal was emitted.
            // Keep requests bounded while leaving room for the final arguments.
            put("model", model); put("stream", false); put("max_tokens", 4096)
            putJsonArray("messages") { add(buildJsonObject { put("role", "user"); put("content", prompt) }) }
            putJsonArray("tools") { add(buildJsonObject {
                put("type", "function")
                putJsonObject("function") { put("name", "next_phone_action"); put("description", "Propose one controller action from this schema; execution is handled by the phone after validation."); put("parameters", Json.parseToJsonElement(schema)) }
            }) }
            putJsonObject("tool_choice") { put("type", "function"); putJsonObject("function") { put("name", "next_phone_action") } }
            put("parallel_tool_calls", false)
        }
        internal fun parseToolDecision(body: String, validate: (String) -> Boolean = { PhoneAgentLoop.parseAction(it) != null }): ModelResponse = runCatching {
            val choice = Json.parseToJsonElement(body).jsonObject["choices"]!!.jsonArray.first().jsonObject
            check(choice["finish_reason"]?.jsonPrimitive?.contentOrNull != "length") { "Model exhausted the decision token budget. No action executed" }
            val message = choice["message"]!!.jsonObject
            val rawCalls=message["tool_calls"]
            check(rawCalls==null || rawCalls==JsonNull || rawCalls is JsonArray) { "Invalid tool-call envelope" }
            val calls = rawCalls as? JsonArray
            if (calls.isNullOrEmpty()) {
                // Some compatible providers ignore forced tool choice and
                // return the requested JSON in content. Accept one exact,
                // validated proposal; never infer an action from prose.
                val content=message["content"]?.jsonPrimitive?.content ?: error("Model did not return an action")
                check(content.length<=16_000) { "Action was too large" }
                val clean=content.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
                val proposal=Json.parseToJsonElement(clean) as? JsonObject ?: error("Expected one controller action object")
                val args=proposal.toString()
                check(validate(args)) { "Invalid controller action" }
                return@runCatching ModelResponse.Complete(args)
            }
            check(calls.size == 1) { "Model returned multiple actions; nothing executed" }
            val function = calls.single().jsonObject["function"]!!.jsonObject
            check(function["name"]?.jsonPrimitive?.content == "next_phone_action") { "Unexpected tool name; nothing executed" }
            val args = function["arguments"]!!.jsonPrimitive.content
            check(args.length <= 16_000) { "Action was too large" }
            check(validate(args)) { "Invalid controller action" }
            ModelResponse.Complete(args)
        }.getOrElse { ModelResponse.Error(it.message ?: "Invalid planning reply") }
    }
}

@Serializable
data class OllamaRequest(val model: String, val prompt: String, val stream: Boolean = true)

@Serializable
data class OpenAIRequest(val model: String, val messages: List<OpenAIMessage>, val stream: Boolean, val max_tokens: Int? = 2600)

@Serializable
data class OpenAIMessage(val role: String, val content: String)
