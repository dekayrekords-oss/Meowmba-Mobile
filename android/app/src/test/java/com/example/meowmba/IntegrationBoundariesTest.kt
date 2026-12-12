package com.example.meowmba

import com.example.meowmba.core.agent.capability.CapabilityGrant
import com.example.meowmba.core.agent.capability.CapabilityIntent
import com.example.meowmba.core.agent.capability.CapabilityRequest
import com.example.meowmba.core.agent.capability.canonicalArgsHash
import com.example.meowmba.core.evidence.EvidenceEnvelope
import com.example.meowmba.core.memory.MemoryGate
import com.example.meowmba.core.memory.MemoryOrigin
import com.example.meowmba.core.memory.MemoryProposal
import com.example.meowmba.core.robot.RobotIntent
import com.example.meowmba.core.robot.RobotIntentSimulator
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest

class IntegrationBoundariesTest {
    @Test fun externalMemoryRequiresExplicitApproval() {
        val proposal = MemoryProposal(MemoryOrigin.EXTERNAL_EVIDENCE, "https://example.test/source", expiresAt = 2_000)
        assertThrows(IllegalArgumentException::class.java) { MemoryGate.validate("fact", proposal, 1_000) }
    }

    @Test fun approvedExternalMemoryGetsCitedRetentionTag() {
        val proposal = MemoryProposal(MemoryOrigin.EXTERNAL_EVIDENCE, "https://example.test/source", "project", 2_000, true)
        MemoryGate.validate("fact", proposal, 1_000)
        assertTrue(MemoryGate.tags(proposal).single().startsWith("provenance:v1:"))
    }

    @Test fun expiredMetadataIsUnavailable() {
        val proposal = MemoryProposal(MemoryOrigin.EXTERNAL_EVIDENCE, "https://example.test/source", expiresAt = 1_000, explicitUserApproval = true)
        val tag = MemoryGate.tags(proposal).single()
        assertFalse(MemoryGate.available(listOf(tag), 1_000))
    }

    @Test fun incompleteOrInvalidCitationMetadataIsUnavailable() {
        val valid = MemoryProposal(MemoryOrigin.EXTERNAL_EVIDENCE, "https://example.test/source", "project", 2_000, true)
        assertTrue(MemoryGate.available(MemoryGate.tags(valid), 1_000))
        for (invalid in listOf(valid.copy(expiresAt = null), valid.copy(sourceUrl = null),
            valid.copy(sourceUrl = "https:/missing-host"), valid.copy(sourceUrl = "https://user:secret@example.test"),
            valid.copy(scope = ""), valid.copy(expiresAt = 1_000 + 86_400_000L * 31))) {
            assertFalse(MemoryGate.available(MemoryGate.tags(invalid), 1_000))
        }
        assertFalse(MemoryGate.available(listOf("provenance:v1:{}"), 1_000))
        assertFalse(MemoryGate.available(listOf("provenance:v1:{broken"), 1_000))
        assertTrue(MemoryGate.available(listOf("agent"), 1_000))
    }

    @Test fun externalMemoryRejectsHostlessAndCredentialSourceLinks() {
        val proposal = MemoryProposal(MemoryOrigin.EXTERNAL_EVIDENCE, "https://example.test/source", expiresAt = 2_000, explicitUserApproval = true)
        for (url in listOf("https:/missing-host", "https://user:secret@example.test", "not a URL")) {
            assertThrows(IllegalArgumentException::class.java) { MemoryGate.validate("fact", proposal.copy(sourceUrl = url), 1_000) }
        }
    }

    @Test fun robotPhysicalDeviceIsDenied() {
        val simulator = RobotIntentSimulator { 1_000 }
        assertThrows(IllegalArgumentException::class.java) {
            simulator.accept(RobotIntent("physical", 0f, 0f, 10, 2_000))
        }
    }

    @Test fun robotWatchdogStopsAtZeroExpiry() {
        var now = 1_000L
        val simulator = RobotIntentSimulator { now }
        simulator.accept(RobotIntent("simulation", .5f, 0f, 100, 2_000))
        now = 1_100
        assertEquals("Simulation watchdog expired", simulator.snapshot().reason)
    }

    @Test fun robotRejectsNaNAndLongDuration() {
        val simulator = RobotIntentSimulator { 1_000 }
        assertThrows(IllegalArgumentException::class.java) { simulator.accept(RobotIntent("simulation", Float.NaN, 0f, 10, 2_000)) }
        assertThrows(IllegalArgumentException::class.java) { simulator.accept(RobotIntent("simulation", 0f, 0f, 1_001, 2_000)) }
    }

    @Test fun evidenceRejectsStaleFutureAndHashMismatch() {
        val hash = sha256("evidence")
        val stale = envelope(0, 2_000, hash)
        val future = envelope(1_061_000, 1_062_000, hash)
        val mismatch = envelope(1_000, 2_000, sha256("other"))
        assertThrows(IllegalArgumentException::class.java) { stale.validate(1_000_000) }
        assertThrows(IllegalArgumentException::class.java) { future.validate(1_000_000) }
        assertThrows(IllegalArgumentException::class.java) { mismatch.validate(1_000) }
    }

    @Test fun canonicalHashIsIndependentOfMapOrder() {
        assertEquals(canonicalArgsHash(mapOf("a" to "1", "b" to "2")), canonicalArgsHash(linkedMapOf("b" to "2", "a" to "1")))
    }

    @Test fun canonicalHashLengthPrefixesResistSeparatorCollision() {
        assertNotEquals(canonicalArgsHash(mapOf("a" to "bc")), canonicalArgsHash(mapOf("ab" to "c")))
    }

    @Test fun capabilityGrantRequiresExactSubjectScopeAndExpiry() {
        val grant = grant()
        assertTrue(grant.permits(request(), 1_500))
        assertFalse(grant.permits(request(subject = "other"), 1_500))
        assertFalse(grant.permits(request(scope = "other"), 1_500))
        assertFalse(grant.permits(request(), 2_000))
    }

    @Test fun capabilityGrantRevokedAndOneShotConsumedAreDenied() {
        assertFalse(grant(revokedAt = 1_200).permits(request(), 1_500))
        assertFalse(grant(oneShot = true, consumedAt = 1_200).permits(request(), 1_500))
    }

    @Test fun visualContextExpiresAndCameraOffClearsIt() {
        var now = 1000L
        val context = com.example.meowmba.core.integration.VisualWorkingContext { now }
        context.observe(.2f, -.1f, .9f, now, true); assertNotNull(context.current())
        now += 500; assertNull(context.current())
        context.observe(.1f, .2f, .9f, now, false); assertNull(context.current())
        context.observe(Float.NaN, 0f, 1f, now, true); assertNull(context.current())
        context.observe(0f, 0f, 1f, now + 1, true); assertNull(context.current())
    }
    @Test fun simulationFaultAndRestartClearMovement() {
        val simulator = RobotIntentSimulator { 1000L }
        simulator.accept(RobotIntent("simulation", .5f, .1f, 100, 2000))
        assertEquals(0f, simulator.fault("link lost").forward)
        simulator.accept(RobotIntent("simulation", .5f, .1f, 100, 2000))
        assertEquals(0f, simulator.restart().forward)
        assertThrows(IllegalArgumentException::class.java) { simulator.accept(RobotIntent("simulation", .5f, 0f, 100, 2000, sensorObservedAtMs = 499)) }
    }

    @Test fun hostConfigurationRejectsHeaderInjectionAndRedactsCredentials() {
        val token = "s".repeat(32)
        assertFalse(com.example.meowmba.core.evidence.EvidenceHost("https://example.com", token + "\n").configured)
        assertFalse(com.example.meowmba.core.live.AuthenticatedWssProvider(com.example.meowmba.core.live.AuthenticatedWssProvider.Config("wss://user:password@example.com/v1/live", token)).configured)
        assertFalse(com.example.meowmba.core.evidence.EvidenceHost("https://example.com", token).toString().contains(token))
        assertFalse(com.example.meowmba.core.live.AuthenticatedWssProvider.Config("wss://example.com/v1/live", token).toString().contains(token))
    }

    @Test fun deniedMicrophoneNeverStartsCapture() = runTest {
        val capture = com.example.meowmba.core.live.AndroidPcmCapture(permissionGranted = { false })
        val failure = runCatching { capture.frames().first() }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals("Microphone permission is required", failure?.message)
        capture.stop()
    }

    private fun request(subject: String = "user", scope: String = "scope") = CapabilityRequest("r1", subject, "tool", mapOf("x" to "1"), CapabilityIntent.LIVE, scope)
    private fun grant(revokedAt: Long? = null, oneShot: Boolean = false, consumedAt: Long? = null) = CapabilityGrant("g1", "user", "tool", CapabilityIntent.LIVE, "scope", request().argsHash, 1_000, 2_000, revokedAt, oneShot, consumedAt)
    private fun envelope(retrieved: Long, expires: Long, hash: String) = EvidenceEnvelope("https://example.test", "test", retrieved, expires, hash, "untrusted_public", false, "evidence")
    private fun sha256(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
}
