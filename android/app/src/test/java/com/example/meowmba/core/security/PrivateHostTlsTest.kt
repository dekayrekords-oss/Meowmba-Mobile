package com.example.meowmba.core.security

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import com.example.meowmba.core.evidence.ExternalEvidenceProvider
import com.example.meowmba.core.evidence.EvidenceHost
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.Dispatcher
import mockwebserver3.RecordedRequest
import kotlinx.serialization.json.*
import com.example.meowmba.core.evidence.EvidenceEnvelope
import javax.net.ssl.SSLPeerUnverifiedException

class PrivateHostTlsTest {
    @Test fun matchingLeafPinAllowsSelfSignedHttps() {
        val cert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        withServer(cert) { server, pin ->
            val response = client(pin).newCall(Request.Builder().url(server.url("/health")).build()).execute()
            response.use { assertEquals(200, it.code) }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun blankPinKeepsPlatformTrustAndRejectsSelfSignedCertificate() {
        val cert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        withServer(cert) { server, _ ->
            assertThrows(Exception::class.java) {
                client("").newCall(Request.Builder().url(server.url("/health")).build()).execute().use { }
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun wrongPinFailsBeforeRequest() {
        val cert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        withServer(cert) { server, _ ->
            assertThrows(Exception::class.java) {
                client("0".repeat(64)).newCall(Request.Builder().url(server.url("/health")).build()).execute().use { }
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun matchingPinDoesNotBypassHostnameValidation() {
        val cert = HeldCertificate.Builder().commonName("wrong.example").addSubjectAlternativeName("wrong.example").build()
        withServer(cert) { server, pin ->
            assertThrows(SSLPeerUnverifiedException::class.java) {
                client(pin).newCall(Request.Builder().url(server.url("/health")).build()).execute().use { }
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun malformedPinIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { PrivateHostTls.validatePin("xyz") }
        assertThrows(IllegalArgumentException::class.java) { PrivateHostTls.validatePin("a".repeat(63)) }
    }

    @Test fun expiredCertificateIsRejectedEvenWhenPinned() {
        val cert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost")
            .validityInterval(Instant.parse("2020-01-01T00:00:00Z").toEpochMilli(), Instant.parse("2020-01-02T00:00:00Z").toEpochMilli()).build()
        withServer(cert) { server, pin ->
            assertThrows(Exception::class.java) {
                client(pin).newCall(Request.Builder().url(server.url("/health")).build()).execute().use { }
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun pinnedEvidenceHealthUsesRealEndpointAndPinBoundScope() = runBlocking {
        val cert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        withServer(cert, """{"schemaVersion":1,"ready":true,"adapters":["web"]}""") { server, pin ->
            val host = EvidenceHost(server.url("/").toString().trimEnd('/'), "t".repeat(32), pin)
            val otherCertificate = host.copy(certSha256 = "0".repeat(64))
            assertNotEquals(host.capabilityScope, otherCertificate.capabilityScope)
            val provider = ExternalEvidenceProvider { host }
            val health = runBlocking { provider.health() }
            assertTrue(health.ready)
            assertEquals("/v1/health", server.takeRequest().url.encodedPath)
            provider.cancelAll()
        }
    }

    @Test fun revokeDuringHostSnapshotPreventsAnyOutboundRequest() = runBlocking {
        val cert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        withServer(cert) { server, pin ->
            val host = EvidenceHost(server.url("/").toString().trimEnd('/'), "t".repeat(32), pin)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val provider = ExternalEvidenceProvider {
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                host
            }
            runBlocking {
                val read = async(Dispatchers.IO) { provider.read("web", "https://example.com", host.capabilityScope) }
                try {
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    provider.cancelAll()
                } finally { release.countDown() }
                val failure = runCatching { withTimeout(3_000) { read.await() } }.exceptionOrNull()
                assertTrue(failure is CancellationException)
                assertEquals(0, server.requestCount)
            }
        }
    }

    @Test fun readStartedAfterRevocationCannotUseHostDuringReconfiguration() = runBlocking {
        val cert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        withServer(cert) { server, pin ->
            val host = EvidenceHost(server.url("/").toString().trimEnd('/'), "t".repeat(32), pin)
            val provider = ExternalEvidenceProvider { host }
            provider.beginReconfiguration()
            try {
                provider.cancelAll()
                val failure = runCatching { runBlocking { provider.read("web", "https://example.com", host.capabilityScope) } }.exceptionOrNull()
                assertTrue(failure is CancellationException)
                assertEquals(0, server.requestCount)
            } finally { provider.endReconfiguration() }
        }
    }

    @Test fun taskDispatchedBeforeTokenOnlySaveCannotReadAfterSettingsFinish() = runBlocking {
        val cert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        withServer(cert) { server, pin ->
            var host = EvidenceHost(server.url("/").toString().trimEnd('/'), "t".repeat(32), pin, "first-grant")
            val dispatchedScope = host.capabilityScope
            val provider = ExternalEvidenceProvider { host }
            provider.beginReconfiguration()
            try {
                provider.cancelAll()
                host = host.copy(token = "n".repeat(32), accessEpoch = "after-revoke")
            } finally { provider.endReconfiguration() }
            // Even a new grant for the replacement configuration cannot resurrect
            // a delayed execution carrying the prior dispatch scope.
            val failure = runCatching { runBlocking { provider.read("web", "https://example.com", dispatchedScope) } }.exceptionOrNull()
            assertNotNull(failure)
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun evidenceReadSendsRequiredSchemaAndValidatesRealReply() = runBlocking {
        val cert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        withServer(cert) { server, pin ->
            val text = "Public example evidence"
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
            val seen = java.util.concurrent.atomic.AtomicReference<JsonObject>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
                    seen.set(body)
                    if (body["schemaVersion"]?.jsonPrimitive?.intOrNull != 1)
                        return MockResponse.Builder().code(400).body("Unsupported schema").build()
                    val now = System.currentTimeMillis()
                    val evidence = EvidenceEnvelope("https://example.com", "web", now, now + 60_000,
                        hash, "untrusted_public", false, text)
                    val reply = buildJsonObject {
                        put("schemaVersion", 1); put("requestId", body["requestId"]!!)
                        put("evidence", Json.encodeToJsonElement(EvidenceEnvelope.serializer(), evidence))
                    }
                    return MockResponse.Builder().code(200).body(reply.toString()).build()
                }
            }
            val host = EvidenceHost(server.url("/").toString().trimEnd('/'), "t".repeat(32), pin)
            val provider = ExternalEvidenceProvider { host }
            val result = runBlocking { withTimeout(3_000) { provider.read("web", "https://example.com", host.capabilityScope) } }
            assertEquals(text, result.text)
            assertEquals(1, seen.get()["schemaVersion"]!!.jsonPrimitive.int)
            assertEquals("web", seen.get()["kind"]!!.jsonPrimitive.content)
            assertEquals("https://example.com", seen.get()["url"]!!.jsonPrimitive.content)
            provider.cancelAll()
        }
    }

    private fun client(pin: String): OkHttpClient = PrivateHostTls.configure(
        OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false).dns { listOf(java.net.InetAddress.getByName("127.0.0.1")) }, pin).build()

    private fun withServer(cert: HeldCertificate, body: String = "ok", block: (MockWebServer, String) -> Unit) {
        val tls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        MockWebServer().use { server ->
            server.useHttps(tls.sslSocketFactory())
            server.enqueue(MockResponse.Builder().code(200).body(body).build())
            server.start()
            block(server, PrivateHostTls.fingerprint(cert.certificate))
        }
    }
}
