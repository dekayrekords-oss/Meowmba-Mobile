package com.example.meowmba.core.integration

import android.Manifest
import android.content.pm.PackageManager
import com.example.meowmba.core.agent.capability.*
import com.example.meowmba.core.agent.tools.*
import com.example.meowmba.core.database.MeowmbaDatabase
import com.example.meowmba.core.database.MemoryType
import com.example.meowmba.core.evidence.*
import com.example.meowmba.core.live.*
import com.example.meowmba.core.memory.*
import com.example.meowmba.core.robot.*
import com.example.meowmba.core.security.SecureStorageManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class IntegrationStatus(val evidence: String = "Unconfigured", val live: LiveState = LiveState.UNCONFIGURED,
    val message: String = "", val result: EvidenceEnvelope? = null, val transcript: String = "",
    val simulation: RobotSimulation = RobotSimulation())

/** The existing agent registry and this UI share one persisted policy boundary. */
class IntegrationController(private val storage: SecureStorageManager, private val memory: MemoryRepository?,
    private val scope: CoroutineScope, registry: ToolRegistry) {
    private val _status = MutableStateFlow(IntegrationStatus())
    val status = _status.asStateFlow()
    private val evidenceAccessEpoch = java.util.concurrent.atomic.AtomicReference(
        storage.getPreference("evidence_access_epoch") ?: UUID.randomUUID().toString().also {
            storage.savePreference("evidence_access_epoch", it)
        })
    val evidence = ExternalEvidenceProvider(::evidenceHost)
    val capabilities: CapabilityRuntime
    val grants: StateFlow<List<CapabilityGrant>>
    val receipts: Flow<List<CapabilityReceipt>>
    private var coordinator: LiveSessionCoordinator? = null
    private var liveReceipt: CapabilityReceipt? = null
    private val liveMutex = Mutex()
    private val hostSettingsMutex = Mutex()
    private var liveCollectors: Job? = null
    private var liveGeneration = 0L
    private val stopVersion = java.util.concurrent.atomic.AtomicLong()
    var onTranscript: (String) -> Unit = {}
    private val liveAllowed = AtomicBoolean(false)
    private val simulator = RobotIntentSimulator()
    val visualContext = VisualWorkingContext { android.os.SystemClock.elapsedRealtime() }
    var onEnergy: (Float) -> Unit = {}
    var onLiveEnded: () -> Unit = {}

    init {
        registry.register(ExternalReadTool(evidence))
        registry.register(object : Tool {
            override val definition = ToolDefinition("live.session", "Duplex voice session",
                "Start a microphone session from Duplex controls", riskLevel = RiskLevel.MODERATE)
            override suspend fun execute(args: Map<String, String>) = ToolResult.Failure("Start duplex voice from its controls")
        })
        registry.register(object : Tool {
            override val definition = ToolDefinition("robot.simulate", "Simulate robot intent",
                "Test bounded robot movement in simulation; no motor command is sent", mapOf("forward" to "float", "turn" to "float"), riskLevel = RiskLevel.SAFE)
            override suspend fun execute(args: Map<String, String>): ToolResult = try {
                val result = simulator.accept(RobotIntent("simulation", args["forward"]?.toFloat() ?: 0f,
                    args["turn"]?.toFloat() ?: 0f, 500, System.currentTimeMillis() + 1000))
                ToolResult.Success("Simulation only: forward=${result.forward}, turn=${result.turn}; expires=${result.expiresAt}")
            } catch (e: Exception) { ToolResult.Failure(e.message ?: "Invalid simulation intent") }
        })
        capabilities = capabilityRuntime(MeowmbaDatabase.getDatabase(storage.context), registry)
        scope.launch { runCatching { capabilities.reconcileDangling() }.onFailure(::fail) }
        grants = capabilities.activeGrants().stateIn(scope, SharingStarted.Eagerly, emptyList())
        receipts = capabilities.recentReceipts(20)
        scope.launch {
            while (isActive) {
                delay(250)
                if (liveAllowed.get() && grants.value.none { it.subject == USER && it.toolId == "live.session" &&
                    it.scope == "${liveEndpoint()}#cert=${liveCertSha256()}" && it.revokedAt == null && (it.expiresAt ?: 0) > System.currentTimeMillis() }) stopLive()
            }
        }
    }

    fun evidenceHost() = EvidenceHost(storage.getEndpoint("evidence") ?: "", storage.getApiKey("evidence") ?: "", storage.getPreference("evidence_cert_sha256") ?: "", evidenceAccessEpoch.get())
    fun liveEndpoint() = storage.getEndpoint("live_duplex") ?: ""
    fun liveToken() = storage.getApiKey("live_duplex") ?: ""
    fun liveCertSha256() = storage.getPreference("live_duplex_cert_sha256") ?: ""
    fun trustedScope(tool: String, args: Map<String, String>, project: Long?): String = when {
        tool.startsWith("external.") -> evidenceHost().capabilityScope
        tool.startsWith("live.") -> "${liveEndpoint()}#cert=${liveCertSha256()}"
        tool == "robot.simulate" -> "simulation"
        tool.startsWith("desktop.") || tool.startsWith("logic.") -> {
            val paired = com.example.meowmba.core.bridge.DesktopBridgeManager(storage).pairedBridge()
            "desktop:${paired?.host ?: "unconfigured"}:${paired?.port ?: 0}:${paired?.certSha256 ?: ""}:project:${project ?: "local"}"
        }
        else -> project?.let { "project:$it" } ?: "local"
    }

    suspend fun saveHosts(evidenceUrl: String, evidenceToken: String, liveUrl: String, liveToken: String,
        evidenceCertSha256: String = evidenceHost().certSha256, liveCertSha256: String = liveCertSha256()) = hostSettingsMutex.withLock {
        val evidencePin = com.example.meowmba.core.security.PrivateHostTls.validatePin(evidenceCertSha256)
        val livePin = com.example.meowmba.core.security.PrivateHostTls.validatePin(liveCertSha256)
        val evidenceConfig = EvidenceHost(evidenceUrl.trim().trimEnd('/'), evidenceToken.trim(), evidencePin)
        require(evidenceConfig.endpoint.isEmpty() || evidenceConfig.configured) { "Evidence needs an HTTPS URL and token of at least 32 characters" }
        require(liveUrl.isBlank() || AuthenticatedWssProvider(AuthenticatedWssProvider.Config(liveUrl.trim(), liveToken, certSha256 = liveCertSha256.trim())).configured) { "Duplex needs a WSS URL, token, and valid certificate fingerprint" }
        evidence.beginReconfiguration()
        try {
            revokeAll()
            withContext(Dispatchers.IO) {
                storage.saveVerifiedConnection("evidence", evidenceConfig.token, evidenceConfig.endpoint)
                storage.saveVerifiedConnection("live_duplex", liveToken, liveUrl.trim())
                storage.savePreference("evidence_cert_sha256", evidencePin)
                storage.savePreference("live_duplex_cert_sha256", livePin)
            }
        } finally { evidence.endReconfiguration() }
        _status.update { it.copy(evidence = if (evidenceConfig.configured) "Not tested" else "Unconfigured", message = "Host settings saved; enable access for the selected destinations") }
    }

    suspend fun allowResearch() {
        val host = evidenceHost(); check(host.configured) { "Configure the evidence host first" }
        for (subject in listOf(USER, "research", "main")) issue(subject, "external.read", CapabilityIntent.EXTERNAL_READ, host.capabilityScope)
        _status.update { it.copy(message = "Public reads enabled for 30 minutes on ${host.scope}") }
    }
    suspend fun allowSimulation() {
        for (subject in listOf(USER, "main")) issue(subject, "robot.simulate", CapabilityIntent.ROBOT, "simulation")
        _status.update { it.copy(message = "Agent simulation enabled for 30 minutes") }
    }
    suspend fun allowLive() {
        val config = AuthenticatedWssProvider.Config(liveEndpoint(), liveToken(), certSha256 = liveCertSha256())
        check(AuthenticatedWssProvider(config).configured) { "Configure the duplex host first" }
        issue(USER, "live.session", CapabilityIntent.LIVE, "${config.endpoint}#cert=${config.certSha256}")
        grants.first { list -> list.any { it.subject == USER && it.toolId == "live.session" && it.scope == "${config.endpoint}#cert=${config.certSha256}" } }
        _status.update { it.copy(message = "Microphone streaming enabled for 30 minutes on ${liveEndpoint()}") }
    }
    private suspend fun issue(subject: String, tool: String, intent: CapabilityIntent, resource: String) {
        val now = System.currentTimeMillis()
        capabilities.issueGrant(CapabilityGrant(UUID.randomUUID().toString(), subject, tool, intent, resource,
            issuedAt = now, expiresAt = now + 30 * 60_000))
    }
    suspend fun revokeAll() {
        // A previously dispatched task cannot acquire a fresh scope after revocation,
        // including token-only settings changes and subsequent re-authorization.
        val nextEpoch = UUID.randomUUID().toString()
        evidenceAccessEpoch.set(nextEpoch)
        evidence.cancelAll()
        storage.savePreference("evidence_access_epoch", nextEpoch)
        liveAllowed.set(false)
        stopLive()
        capabilities.allStoredGrants().filter { it.revokedAt == null }.forEach { capabilities.revoke(it.grantId) }
        evidence.cancelAll(); evidence.clearCache()
        _status.update { it.copy(message = "Research and live access revoked") }
    }
    suspend fun testEvidence() { val health = evidence.health(); _status.update { it.copy(evidence = "Ready: ${health.adapters.joinToString()}", message = "Agent Reach doctor: ${health.agentReachDoctor}. Accounts: ${health.accounts}; captions: ${health.transcripts}") } }

    suspend fun read(kind: String, url: String) {
        val request = CapabilityRequest(subject = USER, toolId = "external.read", args = mapOf("kind" to kind, "url" to url),
            intent = CapabilityIntent.EXTERNAL_READ, scope = evidenceHost().capabilityScope)
        var receipt: CapabilityReceipt? = null
        try {
            receipt = capabilities.begin(request)
            check(capabilities.dispatch(request, receipt)) { "Research access ended before dispatch" }
            val result = evidence.read(kind, url, request.scope)
            val stillAllowed = capabilities.authorize(request) != null
            capabilities.complete(receipt, true)
            if (!stillAllowed) { _status.update { it.copy(result = null, message = "Read completed after access ended; the result was discarded") }; return }
            _status.update { it.copy(result = result, evidence = "Ready", message = "Retrieved public evidence; it has not been saved as memory") }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { runCatching { (receipt ?: capabilities.status(request.requestId))?.let { capabilities.cancel(it) } } }; throw e
        } catch (e: Exception) {
            withContext(NonCancellable) { runCatching { (receipt ?: capabilities.status(request.requestId))?.let { capabilities.complete(it, false, "Read did not complete") } } }; throw e
        }
    }

    /** Called only by the explicit Save confirmation button, never from host messages. */
    suspend fun saveResult() {
        val result = status.value.result ?: error("No evidence result to save")
        check(result.expiresAt > System.currentTimeMillis()) { "This evidence has expired; retrieve it again" }
        checkNotNull(memory) { "Memory is unavailable" }.addMemory(result.text.take(20_000), type = MemoryType.PROJECT,
            tags = listOf("external-evidence"), proposal = MemoryProposal(MemoryOrigin.EXTERNAL_EVIDENCE,
                result.url, "local", System.currentTimeMillis() + 7 * 86_400_000L, explicitUserApproval = true))
        _status.update { it.copy(message = "Cited evidence saved locally with seven-day retention") }
    }

    suspend fun startLive() = liveMutex.withLock {
        check(coordinator == null) { "A duplex session is already running" }
        val version = stopVersion.get()
        val config = AuthenticatedWssProvider.Config(liveEndpoint(), liveToken(), certSha256 = liveCertSha256())
        val scopeKey = "${config.endpoint}#cert=${config.certSha256}"
        val request = CapabilityRequest(subject = USER, toolId = "live.session", args = emptyMap(), intent = CapabilityIntent.LIVE, scope = scopeKey)
        val receipt = try { capabilities.begin(request) } catch (e: Throwable) {
            withContext(NonCancellable) { runCatching { capabilities.status(request.requestId)?.let { capabilities.cancel(it, "Session start cancelled") } } }; throw e
        }
        try { check(stopVersion.get() == version && capabilities.dispatch(request, receipt)) { "Microphone access ended before dispatch" } }
        catch (e: Throwable) { withContext(NonCancellable) { runCatching { capabilities.cancel(receipt, "Session authorization ended") } }; throw e }
        liveReceipt = receipt
        liveAllowed.set(true)
        val generation = ++liveGeneration
        val live = LiveSessionCoordinator(AuthenticatedWssProvider(config),
            AndroidPcmCapture(permissionGranted = ::microphoneAllowed), AndroidPcmPlayback(), scope,
            authorized = { stopVersion.get() == version && config.endpoint == liveEndpoint() && config.bearerToken == liveToken() && config.certSha256 == liveCertSha256() && liveAllowed.get() && microphoneAllowed() && grants.value.any { it.permits(request, System.currentTimeMillis()) } })
        coordinator = live
        liveCollectors = scope.launch {
            launch { live.events.collect { event ->
                if (generation != liveGeneration) return@collect
                when (event) {
                    is LiveEvent.Transcript -> {
                        _status.update { it.copy(transcript = event.text.take(4000)) }
                        onTranscript(event.text.take(4000))
                    }
                    is LiveEvent.ExpressionEnergy -> onEnergy(event.value.coerceIn(0f, 1f))
                    is LiveEvent.ModelAudio -> {
                        val energy = if (event.frame.samples.isEmpty()) 0f else event.frame.samples.sumOf { kotlin.math.abs(it.toInt()).toLong() }.toFloat() / (event.frame.samples.size * 32768f)
                        onEnergy(energy.coerceIn(0f, 1f))
                    }
                    is LiveEvent.Error -> _status.update { it.copy(message = event.message) }
                    else -> Unit
                }
            } }
            launch { live.state.collect { state ->
                if (generation != liveGeneration) return@collect
                _status.update { it.copy(live = state) }
                if (state in setOf(LiveState.STOPPED, LiveState.FAILED)) scope.launch { finishLive(generation, state == LiveState.FAILED) }
            } }
        }
        try {
            if (!live.start()) {
                liveAllowed.set(false)
                live.cancelNow()
                liveCollectors?.cancel(); liveCollectors = null
                coordinator = null; liveReceipt = null
                check(capabilities.safeComplete(receipt, false)) { "Duplex failed and its receipt could not be saved" }
                onEnergy(0f); onLiveEnded()
            }
        } catch (e: Throwable) {
            liveAllowed.set(false); live.cancelNow()
            withContext(NonCancellable) { runCatching { live.stop() }; runCatching { capabilities.cancel(receipt, "Start cancelled or failed") } }
            liveCollectors?.cancel(); liveCollectors = null; coordinator = null; liveReceipt = null
            onEnergy(0f); onLiveEnded()
            throw e
        }
    }
    private fun microphoneAllowed() = com.example.meowmba.core.audio.MicrophonePrivacy.isEnabled(storage) &&
        storage.context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
        com.example.meowmba.core.thermal.ThermalGovernor.allowAlwaysOnMic()
    /** Synchronous privacy/lifecycle stop; cleanup cannot depend on a cancelled UI scope. */
    fun cancelLiveNow() { stopVersion.incrementAndGet(); visualContext.clear(); liveAllowed.set(false); coordinator?.cancelNow(); onEnergy(0f) }
    private suspend fun finishLive(generation: Long, failed: Boolean) = liveMutex.withLock {
        if (generation != liveGeneration || coordinator == null) return@withLock
        stopLocked(failed)
    }
    private suspend fun stopLocked(failed: Boolean) {
        liveAllowed.set(false); ++liveGeneration
        liveCollectors?.cancel(); liveCollectors = null
        val live = coordinator; coordinator = null
        val receipt = liveReceipt; liveReceipt = null
        withContext(NonCancellable) {
            runCatching { live?.stop() }
            receipt?.let { if (!capabilities.safeComplete(it, !failed, if (failed) "Session failed" else "Session ended"))
                _status.update { it.copy(message = "Session ended; audit outcome could not be confirmed") } }
        }
        _status.update { it.copy(live = if (failed) LiveState.FAILED else LiveState.STOPPED) }
        onEnergy(0f); onLiveEnded()
    }
    suspend fun stopLive() { cancelLiveNow(); liveMutex.withLock { if (coordinator != null) stopLocked(false) } }
    suspend fun muteLive(value: Boolean) { coordinator?.mute(value) }
    suspend fun interruptLive() { coordinator?.interrupt() }
    fun fail(e: Throwable) { if (e !is CancellationException) _status.update { it.copy(message = e.message ?: "Integration operation failed") } }
    fun simulationFault() { _status.update { it.copy(simulation = simulator.fault("link lost")) } }
    fun restartSimulation() { _status.update { it.copy(simulation = simulator.restart()) } }
    fun simulate() {
        _status.update { it.copy(simulation = simulator.accept(RobotIntent("simulation", .2f, .1f, 500, System.currentTimeMillis() + 1000))) }
        scope.launch { delay(550); _status.update { it.copy(simulation = simulator.snapshot()) } }
    }
    companion object { const val USER = "interactive-user" }
}
