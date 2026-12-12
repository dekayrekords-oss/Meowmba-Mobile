package com.example.meowmba

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.example.meowmba.core.agent.capability.ReceiptState
import com.example.meowmba.core.live.LiveState
import com.example.meowmba.ui.companion.CompanionViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in private-host acceptance. The fixture is deliberately outside source control. */
class Integration207DeviceTest {
    private val marker = "Integration207"
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private data class Fixture(val evidenceUrl: String, val evidenceToken: String, val evidenceCert: String,
        val liveUrl: String, val liveToken: String, val liveCert: String)

    private fun fixture(): Fixture? = runCatching {
        val file = java.io.File(context.cacheDir, "integration207-hosts.json")
        if (!file.isFile) return null
        val j = JSONObject(file.readText())
        Fixture(j.getString("evidenceUrl"), j.getString("evidenceToken"), j.getString("evidenceCert"),
            j.optString("liveUrl"), j.optString("liveToken"), j.optString("liveCert"))
    }.getOrNull()

    private fun launch(): Pair<ActivityScenario<MainActivity>, CompanionViewModel> {
        val scenario = ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java))
        var vm: CompanionViewModel? = null
        await { scenario.onActivity { activity ->
            val field = MainActivity::class.java.getDeclaredField("companionViewModel").apply { isAccessible = true }
            vm = field.get(activity) as? CompanionViewModel
        }; vm?.integration != null }
        return scenario to checkNotNull(vm)
    }

    @Test
    fun privateEvidence_grantReceiptRevokeAndDeny() {
        val f = fixture()
        assumeTrue("integration207-hosts.json absent; opt-in acceptance skipped", f != null)
        val (scenario, vm) = launch()
        try {
            val c = checkNotNull(vm.integration)
            runBlocking(Dispatchers.IO) {
                c.saveHosts(f!!.evidenceUrl, f.evidenceToken, f.liveUrl, f.liveToken, f.evidenceCert, f.liveCert)
                c.testEvidence()
                c.allowResearch()
                c.read("web", "https://example.com")
                val result = c.status.first { it.result != null }.result
                assertEquals("untrusted_public", result!!.trustClass)
                assertNotNull(result.contentHash)
                val receipt = c.receipts.first { rows -> rows.any { it.toolId == "external.read" && it.state == ReceiptState.SUCCEEDED } }
                assertTrue(receipt.any { it.toolId == "external.read" && it.state == ReceiptState.SUCCEEDED })
                c.saveHosts(f.evidenceUrl, f.evidenceToken, f.liveUrl, f.liveToken, f.evidenceCert, f.liveCert)
                c.revokeAll()
                var denied = false
                try { c.read("web", "https://example.com") } catch (_: Throwable) { denied = true }
                assertTrue(denied)
                assertEquals("Denied read must not replace the previously retrieved result", result.contentHash, c.status.value.result?.contentHash)
            }
            Log.i(marker, "evidence acceptance complete; receipt and revocation observed")
        } finally {
            runBlocking(Dispatchers.IO) { vm.integration?.revokeAll() }
            scenario.close()
        }
    }

    @Test
    fun privateDuplex_realAudioLifecycle() {
        val f = fixture()
        assumeTrue("integration207-hosts.json absent; opt-in acceptance skipped", f != null)
        val (scenario, vm) = launch()
        try {
            val c = checkNotNull(vm.integration)
            runBlocking(Dispatchers.IO) {
                c.saveHosts(f!!.evidenceUrl, f.evidenceToken, f.liveUrl, f.liveToken, f.evidenceCert, f.liveCert)
                assumeTrue("duplex host not supplied", f.liveUrl.isNotBlank())
                c.allowLive()
            }
            enableMicForPrivateCheck(scenario, vm)
            scenario.onActivity { vm.startDuplexSession() }
            try { await { c.status.value.live == LiveState.ACTIVE } }
            catch (e: AssertionError) {
                throw AssertionError("Duplex start: ${c.status.value.live}; ${c.status.value.message}; mic owner=${com.example.meowmba.core.audio.MicOwner.current}", e)
            }
            await { vm.mouthEnergy.value > 0.001f || c.status.value.transcript.isNotBlank() }
            runBlocking(Dispatchers.Main) { c.muteLive(true) }
            await { c.status.value.live == LiveState.MUTED }
            runBlocking(Dispatchers.Main) { c.muteLive(false) }
            await { c.status.value.live == LiveState.ACTIVE }
            runBlocking(Dispatchers.Main) { c.interruptLive() }
            Thread.sleep(1_500)
            assertEquals(LiveState.ACTIVE, c.status.value.live)
            // Match the dispatcher used by the visible session controls.
            runBlocking(Dispatchers.Main) { c.stopLive() }
            await { c.status.value.live == LiveState.STOPPED }
            runBlocking(Dispatchers.IO) { c.allowLive() }
            scenario.onActivity { vm.startDuplexSession() }
            awaitActive(c, vm, "restart")
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            await { c.status.value.live == LiveState.STOPPED }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            runBlocking(Dispatchers.Main) { c.revokeAll() }
            await { c.status.value.live == LiveState.STOPPED }
            Log.i(marker, "duplex lifecycle complete; native capture/playback and revocation observed")
        } finally {
            scenario.onActivity { vm.setMicEnabled(false) }
            runBlocking(Dispatchers.Main) { vm.integration?.revokeAll() }
            scenario.close()
        }
    }

    /** Separates restart/lifecycle acceptance from the externally supplied speech turn. */
    @Test
    fun privateDuplex_stopRestartLifecycle() {
        val f = fixture()
        assumeTrue("private host fixture absent", f != null)
        val (scenario, vm) = launch()
        try {
            val c = checkNotNull(vm.integration)
            runBlocking(Dispatchers.IO) {
                c.saveHosts(f!!.evidenceUrl, f.evidenceToken, f.liveUrl, f.liveToken, f.evidenceCert, f.liveCert)
                c.allowLive()
            }
            enableMicForPrivateCheck(scenario, vm)
            scenario.onActivity { vm.startDuplexSession() }
            awaitActive(c, vm, "first start")
            runBlocking(Dispatchers.Main) { c.stopLive() }
            await { c.status.value.live == LiveState.STOPPED }
            runBlocking(Dispatchers.IO) { c.allowLive() }
            scenario.onActivity { vm.startDuplexSession() }
            awaitActive(c, vm, "restart")
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            await { c.status.value.live == LiveState.STOPPED }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            runBlocking(Dispatchers.IO) { c.revokeAll() }
            assertEquals(LiveState.STOPPED, c.status.value.live)
        } finally {
            scenario.onActivity { vm.setMicEnabled(false) }
            runBlocking(Dispatchers.Main) { vm.integration?.revokeAll() }
            scenario.close()
        }
    }

    private fun enableMicForPrivateCheck(scenario: ActivityScenario<MainActivity>, vm: CompanionViewModel) {
        assumeTrue("runtime microphone permission unavailable", context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED)
        // The owner authorized temporary capture for these opt-in private-host checks.
        // The original owner privacy setting is OFF and is restored in finally.
        scenario.onActivity { vm.setMicEnabled(true) }
    }

    private fun awaitActive(c: com.example.meowmba.core.integration.IntegrationController, vm: CompanionViewModel, stage: String) {
        try { await { c.status.value.live == LiveState.ACTIVE } }
        catch (e: AssertionError) {
            throw AssertionError("Duplex $stage: ${c.status.value.live}; ${c.status.value.message}; mic enabled=${vm.uiState.value.isMicEnabled}; mic owner=${com.example.meowmba.core.audio.MicOwner.current}", e)
        }
    }

    private fun await(timeoutMs: Long = 20_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (condition()) return
            Thread.sleep(100)
        }
        throw AssertionError("$marker condition timed out")
    }

    private fun assertTrue(value: Boolean) { org.junit.Assert.assertTrue(value) }
}
