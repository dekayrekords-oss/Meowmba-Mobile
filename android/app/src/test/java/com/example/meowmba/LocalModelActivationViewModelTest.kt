package com.example.meowmba

import android.content.Context
import androidx.lifecycle.viewModelScope
import com.example.meowmba.core.agent.BasicChatPolicy
import com.example.meowmba.core.agent.BasicChatProvider
import com.example.meowmba.core.agent.LocalModelOption
import com.example.meowmba.core.agent.MediaPipeProvider
import com.example.meowmba.core.agent.ModelDownloader
import com.example.meowmba.core.agent.ModelTransferConstraints
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.ui.companion.CompanionViewModel
import com.example.meowmba.ui.companion.LocalModelIntegrityMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.*
import java.io.File
import java.security.MessageDigest

/** Real VM activation/reconstruction with only storage and byte IO boundaries
 * faked. Provider wrappers remain lazy: no generate/warmUp, JNI or HTTP executes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalModelActivationViewModelTest {
    @get:Rule val temporary = TemporaryFolder()
    private val dispatcher = UnconfinedTestDispatcher()
    private val verificationDispatcher = StandardTestDispatcher(dispatcher.scheduler)
    private val models = TestCompanionModels()
    private val created = mutableListOf<CompanionViewModel>()
    private lateinit var androidMocks: ScopedCompanionAndroidMocks
    private var priorIdle: String? = null
    private val good = byteArrayOf(1, 2, 3, 4)
    private val bad = byteArrayOf(9, 8, 7, 6)

    @Before fun setup() {
        Dispatchers.setMain(dispatcher)
        androidMocks = ScopedCompanionAndroidMocks { dispatcher.scheduler.currentTime }
        priorIdle = System.getProperty("meowmba.idleAnimations")
        System.setProperty("meowmba.idleAnimations", "false")
    }

    @After fun cleanup() {
        models.close()
        androidMocks.close()
        Dispatchers.resetMain()
        if (priorIdle == null) System.clearProperty("meowmba.idleAnimations")
        else System.setProperty("meowmba.idleAnimations", priorIdle!!)
    }

    private class MockSecureStorageMap(context: Context) {
        val preferences = mutableMapOf("selected_model" to "On-device (Local)", "default_brain" to "local")
        val endpoints = mutableMapOf<String, String>()
        val storage = mock(SecureStorageManager::class.java).also { store ->
            `when`(store.context).thenReturn(context)
            `when`(store.getPreference(anyString())).thenAnswer { preferences[it.getArgument<String>(0)] }
            doAnswer { preferences[it.getArgument(0)] = it.getArgument(1); null }
                .`when`(store).savePreference(anyString(), anyString())
            `when`(store.getBooleanPreference(anyString(), anyBoolean())).thenAnswer {
                preferences[it.getArgument<String>(0)]?.toBooleanStrictOrNull() ?: it.getArgument<Boolean>(1)
            }
            doAnswer { preferences[it.getArgument(0)] = it.getArgument<Boolean>(1).toString(); null }
                .`when`(store).saveBooleanPreference(anyString(), anyBoolean())
            `when`(store.getEndpoint(anyString())).thenAnswer { endpoints[it.getArgument<String>(0)] }
            doAnswer { endpoints[it.getArgument(0)] = it.getArgument(1); null }
                .`when`(store).saveEndpoint(anyString(), anyString())
            doAnswer { endpoints[it.getArgument(0)] = it.getArgument(1); null }
                .`when`(store).saveVerifiedEndpoint(anyString(), anyString())
        }
    }

    private inner class Fixture {
        val directory = temporary.newFolder("models-${System.nanoTime()}")
        private val files = temporary.newFolder("files-${System.nanoTime()}")
        private val context = mock(Context::class.java).also {
            `when`(it.filesDir).thenReturn(files)
            `when`(it.packageName).thenReturn("com.example.meowmba.test229fix")
        }
        val saved = MockSecureStorageMap(context)
        val downloadAttempts = mutableListOf<String>()
        val downloader = ModelDownloader(directory, dispatcher = verificationDispatcher,
            availableSpace = { Long.MAX_VALUE }, engine = { url, _, _, _ ->
                downloadAttempts += url
                // Construction's unrelated default Needle attempt ends as an
                // honest error before any file/native load, never real HTTP.
                throw IllegalStateException("Synthetic fixture disables byte transfer")
            })
        fun model() = CompanionViewModel(secureStorage = saved.storage, modelsDir = directory,
            modelDownloader = downloader, ioDispatcher = dispatcher,
            elapsedRealtimeMs = { dispatcher.scheduler.currentTime }).also {
            created += it; models.add(it)
        }
        fun option(name: String) = LocalModelOption("fixture-$name", "Synthetic $name", "Test-only bytes", "4 bytes",
            "https://example.com/$name", name, 1, false, expectedBytes = 4, expectedSha256 = sha(good))
        fun assertNoRequestedModelDownload() {
            assertTrue(downloadAttempts.all { it.endsWith("/needle3.cact") })
        }
    }

    private fun activationTest(block: suspend TestScope.() -> Unit) = runTest(dispatcher) {
        try { block() }
        finally {
            created.forEach { it.viewModelScope.cancel() }
            runCurrent() // Drain queued verification cancellation before joining VM scopes.
            models.close()
            created.clear()
        }
    }

    @Test fun failedKnownHashPersistsUnavailableSelectionAcrossViewModelReconstruction() = activationTest {
        val fixture = Fixture()
        val first = fixture.model()
        runCurrent()
        val file = File(fixture.directory, "bad-b.task").apply { writeBytes(bad) }

        first.useDownloadedModel(fixture.option(file.name))
        assertNull("Unchecked file must not become eligible while verification is queued", first.currentProvider)
        assertEquals("true", fixture.saved.preferences["local_model_requires_selection"])
        runCurrent()
        assertNull(first.currentProvider)
        assertTrue(first.uiState.value.modelScanMessage.orEmpty().contains("SHA-256"))
        assertEquals("true", fixture.saved.preferences["local_model_requires_selection"])
        assertNotEquals(file.absolutePath, fixture.saved.endpoints["local"])
        assertArrayEquals(bad, file.readBytes())

        first.viewModelScope.cancel(); runCurrent()
        val recreated = fixture.model()
        runCurrent()
        assertNull("Restart must not adopt the rejected file", recreated.currentProvider)
        assertEquals("", recreated.uiState.value.loadedModels.localPath)
        assertFalse(recreated.uiState.value.loadedModels.localInstalled)
        assertNotEquals("Startup must not overwrite the unavailable choice with rejected B", file.absolutePath, fixture.saved.endpoints["local"])
        assertEquals("true", fixture.saved.preferences["local_model_requires_selection"])
        fixture.assertNoRequestedModelDownload()
    }

    @Test fun verifiedExplicitUseClearsPersistedUnavailableStateAndSelectsTheCheckedFile() = activationTest {
        val fixture = Fixture()
        fixture.saved.preferences["local_model_requires_selection"] = "true"
        val vm = fixture.model()
        runCurrent()
        val file = File(fixture.directory, "good-a.task").apply { writeBytes(good) }
        fixture.saved.preferences["model_integrity:${file.name}"] =
            LocalModelIntegrityMetadata.encode(ModelTransferConstraints(good.size.toLong(), sha(good)))
        assertNull(vm.currentProvider)

        vm.useInstalledModelFile(file.name)
        assertNull(vm.currentProvider)
        runCurrent()
        assertEquals("false", fixture.saved.preferences["local_model_requires_selection"])
        assertEquals(file.absolutePath, fixture.saved.endpoints["local"])
        assertEquals("On-device (Local)", vm.uiState.value.selectedModel)
        assertTrue("Only the lazy wrapper is created; inference is not run", vm.currentProvider is MediaPipeProvider)
        assertEquals(file.absolutePath, vm.uiState.value.loadedModels.localPath)
        assertTrue(vm.uiState.value.modelScanMessage.orEmpty().contains("Publisher SHA-256 checked"))
        fixture.assertNoRequestedModelDownload()
    }

    @Test fun explicitProviderChangeDuringQueuedVerificationWinsOverTheStaleUseRequest() = activationTest {
        val fixture = Fixture()
        fixture.saved.preferences["local_model_requires_selection"] = "true"
        val vm = fixture.model()
        runCurrent()
        val file = File(fixture.directory, "checked-b.task").apply { writeBytes(good) }

        vm.useDownloadedModel(fixture.option(file.name))
        assertNull(vm.currentProvider)
        // Main is immediate while verification has its own queued dispatcher.
        // This creates a real stale-choice window without a production seam.
        vm.onModelSelected(BasicChatPolicy.LABEL)
        runCurrent()
        assertEquals(BasicChatPolicy.LABEL, vm.uiState.value.selectedModel)
        assertTrue(vm.currentProvider is BasicChatProvider)
        assertNotEquals(file.absolutePath, fixture.saved.endpoints["local"])
        assertEquals("true", fixture.saved.preferences["local_model_requires_selection"])
        assertTrue(vm.uiState.value.modelScanMessage.orEmpty().contains("selection changed"))
        fixture.assertNoRequestedModelDownload()
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}
