package com.example.meowmba.core.live

import android.os.SystemClock
import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.websocket.*
import io.ktor.http.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import java.net.URI
import java.util.UUID
import okhttp3.OkHttpClient
import com.example.meowmba.core.security.PrivateHostTls

internal fun liveHttpClient(configureEngine: OkHttpClient.Builder.() -> Unit = {}): HttpClient = HttpClient(OkHttp) {
    followRedirects = false
    engine {
        config {
            configureEngine()
            // WebSocket handshakes use OkHttp's own redirect handling.
            followRedirects(false)
            followSslRedirects(false)
        }
    }
    // OkHttp rejects Ktor's maxFrameSize setter after a successful upgrade.
    // LiveWire and text parsing enforce our message limits once delivered;
    // the authenticated host also bounds messages before sending them.
    install(WebSockets)
}

/** Meow gateway protocol. Model text has no tool or permission authority. */
class AuthenticatedWssProvider(private val config: Config) : LiveSessionProvider {
    data class Config(val endpoint: String, val bearerToken: String, val protocol: String = "meow-live-v1", val certSha256: String = "") {
        override fun toString() = "LiveConfig(endpoint=$endpoint, token=redacted, protocol=$protocol)"
    }
    override val configured get() = runCatching {
        val u = URI(config.endpoint)
        u.scheme == "wss" && !u.host.isNullOrBlank() && u.userInfo == null && u.query == null && u.fragment == null &&
            config.protocol == "meow-live-v1" && config.bearerToken.length >= 32 && config.bearerToken.all { it.code in 33..126 } &&
            PrivateHostTls.validatePin(config.certSha256).let { true }
    }.getOrDefault(false)
    override suspend fun connect(format: PcmFormat): LiveTransport {
        com.example.meowmba.core.config.PublicBuildPolicy.requireIntegrations()
        check(configured) { "Configure a WSS host and a valid token first" }
        require(format == PcmFormat()) { "Duplex requires mono 24 kHz PCM16" }
        val client = liveHttpClient { PrivateHostTls.configure(this, config.certSha256) }
        var opened: DefaultClientWebSocketSession? = null
        try {
            val socket = withTimeout(10_000) { client.webSocketSession {
                url { takeFrom(config.endpoint) }
                headers.append(HttpHeaders.Authorization, "Bearer ${config.bearerToken}")
                headers.append(HttpHeaders.SecWebSocketProtocol, config.protocol)
            } }
            opened = socket
            socket.send(Frame.Text("{\"type\":\"configure\",\"sampleRate\":24000,\"channels\":1,\"encoding\":\"pcm_s16le\"}"))
            val ready = withTimeout(10_000) { socket.incoming.receive() }
            require(ready is Frame.Text && ready.data.size <= 8192) { "Missing duplex format acknowledgement" }
            var sessionId = LiveWire.ready(ready.readText())
            val start = SystemClock.elapsedRealtime()
            return object : LiveTransport {
                private var lastSequence = -1L
                @Volatile private var awaitingReset = false
                override val events = flow {
                    for (frame in socket.incoming) when (frame) {
                        is Frame.Binary -> {
                            val pcm = LiveWire.pcm(frame.data, lastSequence, SystemClock.elapsedRealtime() - start, format)
                            lastSequence = pcm.sequence
                            if (!awaitingReset) emit(LiveEvent.ModelAudio(pcm.copy(timestampMs = start + pcm.timestampMs)))
                        }
                        is Frame.Text -> {
                            require(frame.data.size <= 8192) { "Duplex control exceeds buffer bound" }
                            val obj = Json.parseToJsonElement(frame.readText()).jsonObject
                            when (obj["type"]?.jsonPrimitive?.content) {
                                "ready" -> {
                                    require(awaitingReset && obj["contextReset"]?.jsonPrimitive?.booleanOrNull == true) { "Unexpected duplex reset acknowledgement" }
                                    val next = LiveWire.ready(frame.readText())
                                    require(next != sessionId) { "Duplex host did not reset the session" }
                                    sessionId = next; awaitingReset = false
                                }
                                "transcript" -> if (!awaitingReset) emit(LiveEvent.Transcript(
                                    obj["text"]?.jsonPrimitive?.content?.take(4000) ?: error("Missing transcript"),
                                    obj["final"]?.jsonPrimitive?.booleanOrNull ?: false, SystemClock.elapsedRealtime()))
                                "unsupported" -> emit(LiveEvent.Error("Duplex host does not support this feature", SystemClock.elapsedRealtime()))
                                "error" -> emit(LiveEvent.Error(obj["message"]?.jsonPrimitive?.content?.take(240) ?: "Duplex host failed", SystemClock.elapsedRealtime()))
                                else -> error("Unknown duplex control")
                            }
                        }
                        is Frame.Close -> error("Duplex host disconnected")
                        else -> Unit
                    }
                }
                override suspend fun sendAudio(frame: PcmFrame) {
                    require(frame.samples.size in 1..4800 && frame.sequence >= 0 && frame.timestampMs >= 0 && frame.format == format)
                    withTimeout(3000) { socket.send(Frame.Binary(true, LiveWire.bytes(frame))) }
                }
                override suspend fun setMuted(muted: Boolean) { withTimeout(3000) { socket.send(Frame.Text("{\"type\":\"mute\",\"muted\":$muted}")) } }
                override suspend fun sendVisual(event: LiveEvent.VisualAttention) { error("This speech host has no visual input API") }
                override suspend fun interrupt() {
                    awaitingReset = true
                    withTimeout(3000) { socket.send(Frame.Text("{\"type\":\"interrupt\"}")) }
                }
                override suspend fun close() { try { withTimeoutOrNull(1000) { socket.close() } } finally { client.close() } }
            }
        } catch (e: Throwable) {
            withContext(NonCancellable) { withTimeoutOrNull(1000) { runCatching { opened?.close() } }; client.close() }
            throw e
        }
    }
}

internal object LiveWire {
    fun ready(text: String): String {
        val o = Json.parseToJsonElement(text).jsonObject
        require(o["type"]?.jsonPrimitive?.content == "ready" && o["sampleRate"]?.jsonPrimitive?.intOrNull == 24000 &&
            o["channels"]?.jsonPrimitive?.intOrNull == 1 && o["encoding"]?.jsonPrimitive?.content == "pcm_s16le" &&
            o["supportsVisual"]?.jsonPrimitive?.booleanOrNull == false) { "Duplex format is unsupported" }
        val id = o["sessionId"]?.jsonPrimitive?.content ?: error("Missing duplex session ID")
        require(id.length == 36 && UUID.fromString(id).toString() == id.lowercase()) { "Invalid duplex session ID" }
        return id
    }
    fun pcm(data: ByteArray, previous: Long, elapsed: Long, format: PcmFormat): PcmFrame {
        require(data.size in 18..9616 && (data.size - 16) % 2 == 0) { "Invalid bounded PCM frame" }
        val seq = readLong(data, 0); val stamp = readLong(data, 8)
        require(seq > previous && seq >= 0 && stamp >= 0 && stamp <= elapsed + 1000 && stamp >= elapsed - 2000) { "Replayed or stale duplex audio" }
        return PcmFrame(seq, stamp, ShortArray((data.size - 16) / 2) { i ->
            ((data[16 + i * 2].toInt() and 255) or (data[17 + i * 2].toInt() shl 8)).toShort()
        }, format)
    }
    fun bytes(frame: PcmFrame) = ByteArray(16 + frame.samples.size * 2).also { data ->
        for (i in 0..7) { data[i] = (frame.sequence shr (8 * i)).toByte(); data[8 + i] = (frame.timestampMs shr (8 * i)).toByte() }
        frame.samples.forEachIndexed { i, s -> data[16 + i * 2] = s.toByte(); data[17 + i * 2] = (s.toInt() shr 8).toByte() }
    }
    private fun readLong(data: ByteArray, offset: Int) = (0..7).fold(0L) { a, i -> a or ((data[offset + i].toLong() and 255) shl (8 * i)) }
}
