package com.example.meowmba

import android.content.Context
import com.example.meowmba.core.agent.BasicChatPolicy
import com.example.meowmba.core.audio.MicOwner
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.ui.companion.CompanionViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.*

@OptIn(ExperimentalCoroutinesApi::class)
class BasicChatUpgradeNavigationTest {
    private val models = TestCompanionModels()
    private val storage = mock(SecureStorageManager::class.java)
    private val context = mock(Context::class.java)
    @Before fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        System.setProperty("meowmba.idleAnimations", "false")
        `when`(storage.context).thenReturn(context)
        MicOwner.resetForTest()
    }
    @After fun cleanup() {
        models.close(); MicOwner.resetForTest(); Dispatchers.resetMain()
    }

    @Test fun repeatedLocalNavigationStaysOpenAndPreservesModelAndConsent() {
        val vm = CompanionViewModel(secureStorage = storage, elapsedRealtimeMs = { 0L }).also(models::add)
        vm.onModelSelected(BasicChatPolicy.LABEL)
        vm.openChat()
        val selected = vm.uiState.value.selectedModel
        clearInvocations(storage)
        repeat(2) { vm.openLocalModelUpgrade() }
        assertEquals(selected, vm.uiState.value.selectedModel)
        assertTrue(vm.uiState.value.showModelManager)
        assertTrue(vm.uiState.value.modelManagerStartLocal)
        assertFalse(vm.uiState.value.isChatExpanded)
        verify(storage, never()).savePreference(anyString(), anyString())
        verify(storage, never()).configureOptionalChat(anyString(), anyString(), anyString(), anyString())
        verify(storage, never()).saveApiKey(anyString(), anyString())
    }
}
