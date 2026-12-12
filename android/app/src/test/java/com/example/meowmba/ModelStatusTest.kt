package com.example.meowmba

import android.content.Context
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.ui.companion.CompanionViewModel
import com.example.meowmba.ui.companion.ModelSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/**
 * Tests for the "Currently Loaded" snapshot shown on the Hardware page:
 * it must reflect the selected provider and the secure configuration that
 * actually builds the providers.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ModelStatusTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private val mockSecureStorage = mock(SecureStorageManager::class.java)
    private val mockContext = mock(Context::class.java)
    private val models = TestCompanionModels()
    private fun newVm(secureStorage: SecureStorageManager? = null,
                      modelsDir: java.io.File? = null) = CompanionViewModel(
        secureStorage = secureStorage,
        modelsDir = modelsDir, ioDispatcher = testDispatcher,
        // Metadata tests must not launch the first-run Needle download on
        // real IO and deliver its completion into a later test's Main scope.
        modelDownloader = modelsDir?.let { com.example.meowmba.core.agent.ModelDownloader(it,
            engine = { _, _, _, _ -> error("Network disabled in model-status fixture") },
            dispatcher = testDispatcher) },
    ).also(models::add)

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        `when`(mockSecureStorage.context).thenReturn(mockContext)
    }

    @After
    fun tearDown() {
        models.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `defaults show local model active without secure storage`() = runTest {
        val vm = newVm()
        val loaded = vm.uiState.value.loadedModels
        // No storage → legacy default path; name reflects the real file, not a label
        assertEquals("gemma.bin", loaded.localName)
        assertEquals("gpt-4o-mini", loaded.cloudModel)
        assertEquals(ModelSource.LOCAL, loaded.activeSource)
        assertFalse(loaded.cloudKeyConfigured)
    }

    @Test
    fun `selecting cloud model reflects configured cloud model and key`() = runTest {
        `when`(mockSecureStorage.getModelName("openai")).thenReturn("gpt-4o")
        `when`(mockSecureStorage.getApiKey("openai")).thenReturn("sk-test")
        val vm = newVm(secureStorage = mockSecureStorage)

        vm.onModelSelected("OpenAI (Cloud)")

        val loaded = vm.uiState.value.loadedModels
        assertEquals("gpt-4o", loaded.cloudModel)
        assertTrue(loaded.cloudKeyConfigured)
        assertEquals(ModelSource.CLOUD, loaded.activeSource)
        assertEquals("https://api.openai.com", loaded.cloudEndpoint)
    }

    @Test
    fun `cloud key not configured is reported honestly`() = runTest {
        val vm = newVm(secureStorage = mockSecureStorage)

        vm.onModelSelected("OpenAI (Cloud)")

        assertFalse(vm.uiState.value.loadedModels.cloudKeyConfigured)
        assertEquals(ModelSource.CLOUD, vm.uiState.value.loadedModels.activeSource)
    }

    @Test
    fun `selecting local model shows custom on-device path`() = runTest {
        `when`(mockSecureStorage.getEndpoint("local")).thenReturn("/sdcard/llm/gemma3.bin")
        val vm = newVm(secureStorage = mockSecureStorage)

        vm.onModelSelected("On-device (Local)")

        val loaded = vm.uiState.value.loadedModels
        assertEquals("/sdcard/llm/gemma3.bin", loaded.localPath)
        // Unknown (non-catalog) file → the honest file name, not "Gemma 2b"
        assertEquals("gemma3.bin", loaded.localName)
        assertEquals(ModelSource.LOCAL, loaded.activeSource)
    }

    @Test
    fun `catalog file resolves to its display name`() = runTest {
        `when`(mockSecureStorage.getEndpoint("local"))
            .thenReturn("/data/user/0/com.example.meowmba/files/models/qwen2.5-1.5b-instruct-q8.task")
        val vm = newVm(secureStorage = mockSecureStorage)

        vm.onModelSelected("On-device (Local)")

        assertEquals("Qwen 2.5 1.5B Instruct", vm.uiState.value.loadedModels.localName)
    }

    @Test
    fun `preferred chat route honors BigPickle when that is the default brain`() = runTest {
        `when`(mockSecureStorage.getPreference("default_brain")).thenReturn("bigpickle")
        `when`(mockSecureStorage.getApiKey("opencode")).thenReturn("zen-key")
        `when`(mockSecureStorage.getApiKey("openrouter")).thenReturn("or-key")
        val vm = newVm(secureStorage = mockSecureStorage)
        assertEquals("bigpickle", vm.preferredChatRouteId())
    }

    @Test
    fun `openrouter selection populates the network card`() = runTest {
        `when`(mockSecureStorage.getModelName("openrouter")).thenReturn("test-model:free")
        val vm = newVm(secureStorage = mockSecureStorage)

        vm.onModelSelected("OpenRouter (Cloud)")

        val loaded = vm.uiState.value.loadedModels
        assertEquals(ModelSource.NETWORK, loaded.activeSource)
        // Standalone app: the network card always points at openrouter.ai,
        // never at a home server.
        assertEquals("https://openrouter.ai/api", loaded.networkEndpoint)
        assertEquals("test-model:free", loaded.networkModel)
    }

    @Test
    fun `selecting openrouter marks network as the active source`() = runTest {
        val vm = newVm(secureStorage = mockSecureStorage)

        vm.onModelSelected("OpenRouter (Cloud)")

        assertEquals(ModelSource.NETWORK, vm.uiState.value.loadedModels.activeSource)
    }

    @Test
    fun `configured provider-picker entries build providers but missing local weights do not`() = runTest {
        `when`(mockSecureStorage.getApiKey("openrouter")).thenReturn("synthetic-key-not-used-for-network")
        `when`(mockSecureStorage.getApiKey("openai")).thenReturn("synthetic-key-not-used-for-network")
        for (id in listOf("anthropic", "custom", "opencode")) {
            `when`(mockSecureStorage.getApiKey(id)).thenReturn("synthetic-key-not-used-for-network")
            `when`(mockSecureStorage.getModelName(id)).thenReturn("test-model")
        }
        `when`(mockSecureStorage.getEndpoint("custom")).thenReturn("https://fixture.invalid")
        // Regression net: picker entries that build nothing trap users in
        // "No model is ready" (the removed Phi-3/Anthropic/Memba-Custom stubs).
        val vm = newVm(secureStorage = mockSecureStorage)
        // Only the entries this device actually OFFERS. Gemini Nano is filtered out
        // where AICore is absent (as in this JVM test), which is the point of
        // availableModelProviders — an offered entry must always build.
        com.example.meowmba.ui.companion
            .availableModelProviders(mockSecureStorage.context)
            // "On-device (Local)" is the one honest exception: with no model file
            // installed it builds nothing *and says so* — asserted below.
            .filter { it != "On-device (Local)" }
            .forEach { label ->
            vm.onModelSelected(label)
            org.junit.Assert.assertNotNull("picker entry '$label' builds no provider", vm.currentProvider)
        }

        // Selecting local with no model installed must not fake a provider;
        // it points the user at the fix instead of trapping them.
        vm.onModelSelected("On-device (Local)")
        org.junit.Assert.assertNull(vm.currentProvider)
        assertTrue(vm.uiState.value.captionText!!.contains("No on-device model installed"))
    }

    @Test
    fun `provider selection persists across restarts`() = runTest {
        `when`(mockSecureStorage.getPreference("selected_model")).thenReturn("OpenRouter (Cloud)")
        val vm = newVm(secureStorage = mockSecureStorage)

        assertEquals("OpenRouter (Cloud)", vm.uiState.value.selectedModel)
        assertEquals(ModelSource.NETWORK, vm.uiState.value.loadedModels.activeSource)
    }

    @Test
    fun `stale persisted provider falls back to default honestly`() = runTest {
        // A label removed in a later version must not resurrect the null-provider trap
        `when`(mockSecureStorage.getPreference("selected_model")).thenReturn("Phi-3 Mini (Local)")
        val vm = newVm(secureStorage = mockSecureStorage)

        // The current router label is restored, but no key or local weights
        // means no working provider. Do not resurrect a fake model wrapper.
        assertEquals(
            com.example.meowmba.ui.companion.MODEL_OMNIROUTE,
            vm.uiState.value.selectedModel,
        )
        org.junit.Assert.assertNull(vm.currentProvider)
    }

    @Test
    fun `deleted configured model file is re-pointed at an installed bundle`() = runTest {
        // The user's gemm4.task was deleted outside the app; qwen sits on disk.
        // Startup must adopt the installed bundle instead of showing
        // "no model installed" while the network provider keeps answering.
        val dir = java.nio.file.Files.createTempDirectory("models").toFile()
        val bundle = java.io.File(dir, "qwen2.5-1.5b-instruct-q8.task")
        bundle.writeText("fake bundle")
        `when`(mockSecureStorage.getEndpoint("local")).thenReturn("/gone/gemm4.task")

        val vm = newVm(
            secureStorage = mockSecureStorage,
            modelsDir = dir
        )

        // The repoint happened at startup…
        org.mockito.Mockito.verify(mockSecureStorage)
            .saveEndpoint("local", bundle.absolutePath)

        // …and once the stored value reflects it, the snapshot is honest
        `when`(mockSecureStorage.getEndpoint("local")).thenReturn(bundle.absolutePath)
        vm.onModelSelected("On-device (Local)")
        assertEquals(bundle.absolutePath, vm.uiState.value.loadedModels.localPath)
        assertEquals("Qwen 2.5 1.5B Instruct", vm.uiState.value.loadedModels.localName)
        dir.deleteRecursively()
    }
}
