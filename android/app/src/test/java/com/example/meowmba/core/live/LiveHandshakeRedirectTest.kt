package com.example.meowmba.core.live

import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.http.HttpHeaders
import io.ktor.http.takeFrom
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.After
import android.os.SystemClock
import org.mockito.MockedStatic
import org.mockito.Mockito

class LiveHandshakeRedirectTest {
    private open class ClosingWebSocketListener : WebSocketListener() {
        override fun onClosing(socket: WebSocket, code: Int, reason: String) {
            socket.close(code, reason)
        }
    }
    private lateinit var clock: MockedStatic<SystemClock>
    @Before fun sessionClock() {
        clock = Mockito.mockStatic(SystemClock::class.java)
        clock.`when`<Long> { SystemClock.elapsedRealtime() }.thenReturn(0L)
    }
    @After fun closeClock() { clock.close() }
    @Test fun actualWebSocketUpgradeAcceptsConfiguredPcmEvent() = runBlocking {
        val certificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        val tls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val pin = java.security.MessageDigest.getInstance("SHA-256").digest(certificate.certificate.encoded).joinToString("") { "%02x".format(it) }
        MockWebServer().use { server ->
            server.useHttps(tls.sslSocketFactory())
            server.enqueue(MockResponse.Builder().webSocketUpgrade(object : ClosingWebSocketListener() {
                override fun onMessage(socket: WebSocket, text: String) {
                    if (text.startsWith("{\"type\":\"configure\"")) {
                        socket.send("{\"type\":\"ready\",\"sessionId\":\"123e4567-e89b-12d3-a456-426614174000\",\"sampleRate\":24000,\"channels\":1,\"encoding\":\"pcm_s16le\",\"supportsVisual\":false}")
                        val pcm = ByteArray(18).apply { this[0] = 1 }
                        socket.send(ByteString.of(*pcm))
                    }
                }
            }).build())
            server.start()
            val provider = AuthenticatedWssProvider(AuthenticatedWssProvider.Config(server.url("/v1/live").toString().replaceFirst("https:", "wss:"), "t".repeat(32), certSha256 = pin))
            val transport = withTimeout(3_000) { provider.connect(PcmFormat()) }
            try {
                assertEquals(1L, withTimeout(3_000) { transport.events.first { it is LiveEvent.ModelAudio }.let { (it as LiveEvent.ModelAudio).frame.sequence } })
                val request = server.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS)!!
                assertEquals("Bearer ${"t".repeat(32)}", request.headers[HttpHeaders.Authorization])
                assertEquals("meow-live-v1", request.headers[HttpHeaders.SecWebSocketProtocol])
            } finally { transport.close() }
        }
    }

    @Test fun actualWebSocketUpgradeRejectsOversizedPcmEvent() = runBlocking {
        val certificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        val tls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val pin = java.security.MessageDigest.getInstance("SHA-256").digest(certificate.certificate.encoded).joinToString("") { "%02x".format(it) }
        MockWebServer().use { server ->
            server.useHttps(tls.sslSocketFactory())
            server.enqueue(MockResponse.Builder().webSocketUpgrade(object : ClosingWebSocketListener() {
                override fun onMessage(socket: WebSocket, text: String) {
                    if (text.startsWith("{\"type\":\"configure\"")) {
                        socket.send("{\"type\":\"ready\",\"sessionId\":\"123e4567-e89b-12d3-a456-426614174000\",\"sampleRate\":24000,\"channels\":1,\"encoding\":\"pcm_s16le\",\"supportsVisual\":false}")
                        socket.send(ByteString.of(*ByteArray(9617)))
                    }
                }
            }).build())
            server.start()
            val provider = AuthenticatedWssProvider(AuthenticatedWssProvider.Config(server.url("/v1/live").toString().replaceFirst("https:", "wss:"), "t".repeat(32), certSha256 = pin))
            val transport = withTimeout(3_000) { provider.connect(PcmFormat()) }
            try {
                val failure = runCatching { withTimeout(3_000) { transport.events.first() } }.exceptionOrNull()
                assertTrue("Oversized PCM must fail parsing, not time out: $failure", failure is IllegalArgumentException)
                assertEquals("Invalid bounded PCM frame", failure?.message)
            } finally { transport.close() }
        }
    }

    @Test fun actualWebSocketUpgradeRejectsOversizedControlEvent() = runBlocking {
        val certificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        val tls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val pin = java.security.MessageDigest.getInstance("SHA-256").digest(certificate.certificate.encoded).joinToString("") { "%02x".format(it) }
        MockWebServer().use { server ->
            server.useHttps(tls.sslSocketFactory())
            server.enqueue(MockResponse.Builder().webSocketUpgrade(object : ClosingWebSocketListener() {
                override fun onMessage(socket: WebSocket, text: String) {
                    if (text.startsWith("{\"type\":\"configure\"")) {
                        socket.send("{\"type\":\"ready\",\"sessionId\":\"123e4567-e89b-12d3-a456-426614174000\",\"sampleRate\":24000,\"channels\":1,\"encoding\":\"pcm_s16le\",\"supportsVisual\":false}")
                        socket.send("x".repeat(8193))
                    }
                }
            }).build())
            server.start()
            val provider = AuthenticatedWssProvider(AuthenticatedWssProvider.Config(server.url("/v1/live").toString().replaceFirst("https:", "wss:"), "t".repeat(32), certSha256 = pin))
            val transport = withTimeout(3_000) { provider.connect(PcmFormat()) }
            try {
                val failure = runCatching { withTimeout(3_000) { transport.events.first() } }.exceptionOrNull()
                assertTrue("Oversized control must fail parsing, not time out: $failure", failure is IllegalArgumentException)
                assertEquals("Duplex control exceeds buffer bound", failure?.message)
            } finally { transport.close() }
        }
    }
    @Test fun configuredProviderSendsAuthenticationAndProtocolOnActualHandshake() = runBlocking {
        val certificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val pin = java.security.MessageDigest.getInstance("SHA-256").digest(certificate.certificate.encoded)
            .joinToString("") { "%02x".format(it) }
        MockWebServer().use { origin ->
            origin.useHttps(serverTls.sslSocketFactory())
            origin.enqueue(MockResponse.Builder().code(401).build())
            origin.start()
            val token = "t".repeat(32)
            val provider = AuthenticatedWssProvider(AuthenticatedWssProvider.Config(
                origin.url("/v1/live").toString().replaceFirst("https:", "wss:"), token, certSha256 = pin))
            assertNotNull(runCatching { withTimeout(3_000) { provider.connect(PcmFormat()) } }.exceptionOrNull())
            val request = origin.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS)
            assertNotNull("Actual handshake must reach the configured host", request)
            assertEquals("Bearer $token", request!!.headers[HttpHeaders.Authorization])
            assertEquals("meow-live-v1", request.headers[HttpHeaders.SecWebSocketProtocol])
        }
    }

    @Test fun wssHandshakeRejectsPlaintextRedirects() = redirectsCannotReachTarget(secureTarget = false)
    @Test fun wssHandshakeRejectsAnotherSecureEndpoint() = redirectsCannotReachTarget(secureTarget = true)

    private fun redirectsCannotReachTarget(secureTarget: Boolean) = runBlocking {
        val certificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        MockWebServer().use { target ->
            if (secureTarget) target.useHttps(serverTls.sslSocketFactory())
            target.start()
            for (status in listOf(300, 301, 302, 303, 307, 308)) {
                MockWebServer().use { origin ->
                    origin.useHttps(serverTls.sslSocketFactory())
                    origin.enqueue(MockResponse.Builder().code(status).addHeader("Location", target.url("/redirected")).build())
                    origin.start()
                    target.enqueue(MockResponse.Builder().code(200).build())
                    val client = liveHttpClient { sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager) }
                    try {
                        val failure = runCatching {
                            withTimeout(3_000) {
                                client.webSocketSession {
                                    url { takeFrom(origin.url("/v1/live").toString().replaceFirst("https:", "wss:")) }
                                    headers.append(HttpHeaders.Authorization, "Bearer ${"t".repeat(32)}")
                                }
                            }
                        }.exceptionOrNull()
                        assertNotNull("Handshake $status must fail", failure)
                        assertEquals("Origin handshake $status must be exercised", 1, origin.requestCount)
                        assertEquals("Handshake $status must not contact its redirect destination", 0, target.requestCount)
                    } finally { client.close() }
                }
            }
        }
    }
}
