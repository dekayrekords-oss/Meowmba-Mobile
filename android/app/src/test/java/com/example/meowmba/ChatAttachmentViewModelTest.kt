package com.example.meowmba

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.example.meowmba.core.agent.Lfm3QaChat
import com.example.meowmba.core.agent.ModelDownloader
import com.example.meowmba.core.agent.ModelProvider
import com.example.meowmba.core.agent.ModelResponse
import com.example.meowmba.core.attach.Attachments
import com.example.meowmba.core.attach.ChatAttachmentRouting
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.ui.companion.CompanionViewModel
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.*

/** Tests the real public attachment entry point, with only Android metadata,
 * storage and unrelated downloads faked. No bitmap/OCR/model/JNI/HTTP executes.
 * This is an input handoff test, not vision quality or memory acceptance.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatAttachmentViewModelTest {
    @get:Rule val temporary = TemporaryFolder()
    private val dispatcher = UnconfinedTestDispatcher()
    private val models = TestCompanionModels()
    private val created = mutableListOf<CompanionViewModel>()
    private lateinit var androidMocks: ScopedCompanionAndroidMocks
    private var priorIdle: String? = null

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

    private class TextProviderSentinel : ModelProvider {
        override val name = "Synthetic configured text/cloud provider"
        var streamingCalls = 0
        var oneShotCalls = 0
        override fun generateStreaming(prompt: String): Flow<ModelResponse> {
            streamingCalls++
            error("An image attachment must not reach a string provider")
        }
        override suspend fun generate(prompt: String): ModelResponse {
            oneShotCalls++
            error("An image attachment must not reach a string provider")
        }
    }

    private inner class Fixture(packageName: String = BuildConfig.APPLICATION_ID) {
        val resolver = mock(ContentResolver::class.java)
        val context = mock(Context::class.java).also {
            `when`(it.filesDir).thenReturn(temporary.newFolder("files-${System.nanoTime()}"))
            `when`(it.packageName).thenReturn(packageName)
            `when`(it.contentResolver).thenReturn(resolver)
        }
        val storage = mock(SecureStorageManager::class.java).also {
            `when`(it.context).thenReturn(context)
        }
        private val directory = temporary.newFolder("models-${System.nanoTime()}")
        private val downloader = ModelDownloader(directory, dispatcher = dispatcher,
            availableSpace = { Long.MAX_VALUE }, engine = { _, _, _, _ ->
                throw IOException("Synthetic fixture disables unrelated byte transfer")
            })
        val textProvider = TextProviderSentinel()
        val model = CompanionViewModel(secureStorage = storage, modelsDir = directory,
            modelDownloader = downloader, ioDispatcher = dispatcher,
            elapsedRealtimeMs = { dispatcher.scheduler.currentTime }).also {
            created += it
            models.add(it)
            // Constructor bootstrap is covered elsewhere. Expose the app
            // context only for this public attachment call, so unrelated
            // Android drawer/database initialization stays out of the fixture.
            `when`(context.applicationContext).thenReturn(context)
            it.currentProvider = textProvider
        }

        fun image(reference: String = "content://synthetic.fixture/images/1.png", mime: String? = "image/png"): Uri =
            mock(Uri::class.java).also {
                `when`(it.toString()).thenReturn(reference)
                `when`(resolver.getType(it)).thenReturn(mime)
            }

        fun assertMetadataOnly(vararg requested: Uri) {
            requested.forEach { verify(resolver, atLeastOnce()).getType(it) }
            // Any pixel stream, saved-copy reader, metadata filename query,
            // OCR input or persistent grant would be an unexpected interaction.
            verifyNoMoreInteractions(resolver)
            assertEquals(0, textProvider.streamingCalls)
            assertEquals(0, textProvider.oneShotCalls)
            assertSame(textProvider, model.currentProvider)
        }
    }

    private fun attachmentTest(block: suspend TestScope.() -> Unit) = runTest(dispatcher) {
        try { block() }
        finally {
            created.forEach { it.viewModelScope.cancel() }
            runCurrent()
            models.close()
            created.clear()
        }
    }

    private fun requireQaHandoff() = assumeTrue("Local image handoff requires the compiled local backend", BuildConfig.LOCAL_LFM_CHAT)

    @Test fun publicImageAttachmentPreservesCaptionAndNeverReadsOrGeneratesText() = attachmentTest {
        requireQaHandoff()
        val fixture = Fixture()
        val image = fixture.image()
        fixture.model.onAttachment(image, Attachments.Kind.IMAGE, "  Describe the synthetic red square.  ")
        runCurrent()

        val pending = fixture.model.pendingChatImage.value
        assertNotNull(pending)
        assertEquals(image.toString(), pending!!.request.uri)
        assertEquals("Describe the synthetic red square.", pending.request.prompt)
        assertFalse(pending.request.prompt.contains("content://"))
        assertFalse(pending.request.prompt.contains("Text in it:"))
        fixture.assertMetadataOnly(image)
    }

    @Test fun pastedImageFileUsesVisionHandoffEvenWithAnOpaqueUri() = attachmentTest {
        requireQaHandoff()
        val fixture = Fixture()
        val image = fixture.image("content://synthetic.fixture/opaque/123", "image/jpeg")
        fixture.model.onAttachment(image, Attachments.Kind.FILE, "Find the synthetic square.")
        runCurrent()

        assertEquals("Find the synthetic square.", fixture.model.pendingChatImage.value!!.request.prompt)
        fixture.assertMetadataOnly(image)
    }

    @Test fun cameraImageWithoutCaptionUsesHonestDefaultInstruction() = attachmentTest {
        requireQaHandoff()
        val fixture = Fixture()
        val image = fixture.image()
        fixture.model.onAttachment(image, Attachments.Kind.PHOTO, null)
        runCurrent()

        assertEquals(ChatAttachmentRouting.DEFAULT_IMAGE_PROMPT, fixture.model.pendingChatImage.value!!.request.prompt)
        fixture.assertMetadataOnly(image)
    }

    @Test fun duplicateBusyAndStaleDismissCannotReplaceTheActiveImageRequest() = attachmentTest {
        requireQaHandoff()
        val fixture = Fixture()
        val first = fixture.image()
        val second = fixture.image("content://synthetic.fixture/images/2.png")
        fixture.model.onAttachment(first, Attachments.Kind.IMAGE, "First caption")
        val initial = fixture.model.pendingChatImage.value!!
        fixture.model.onAttachment(first, Attachments.Kind.IMAGE, "First caption")
        assertEquals(initial, fixture.model.pendingChatImage.value)
        fixture.model.onAttachment(second, Attachments.Kind.IMAGE, "Second caption")
        assertEquals(initial, fixture.model.pendingChatImage.value)
        fixture.model.dismissChatImage(initial.id + 1)
        assertEquals(initial, fixture.model.pendingChatImage.value)

        // The real dialog owns cleanup before invoking this acknowledgement.
        fixture.model.dismissChatImage(initial.id)
        assertNull(fixture.model.pendingChatImage.value)
        fixture.model.onAttachment(second, Attachments.Kind.IMAGE, "Second caption")
        val next = fixture.model.pendingChatImage.value!!
        assertTrue(next.id > initial.id)
        fixture.model.dismissChatImage(initial.id)
        assertEquals(next, fixture.model.pendingChatImage.value)
        runCurrent()
        fixture.assertMetadataOnly(first, second)
    }

    @Test fun revokedMetadataCannotBecomeFilenameOcrOrCloudText() = attachmentTest {
        val fixture = Fixture()
        val image = fixture.image("content://synthetic.fixture/opaque/123", null)
        `when`(fixture.resolver.getType(image)).thenThrow(SecurityException("Synthetic revoked grant"))
        fixture.model.onAttachment(image, Attachments.Kind.FILE, "Private image caption fixture")
        runCurrent()

        assertNull(fixture.model.pendingChatImage.value)
        assertTrue(fixture.model.uiState.value.captionText.orEmpty().contains("Choose it again"))
        assertFalse(fixture.model.uiState.value.captionText.orEmpty().contains("Private image caption fixture"))
        fixture.assertMetadataOnly(image)
    }

    @Test fun unknownPastedFileTypeFailsClosedBeforeOrdinaryTextSubmission() = attachmentTest {
        val fixture = Fixture()
        val image = fixture.image("content://synthetic.fixture/opaque/123", null)
        fixture.model.onAttachment(image, Attachments.Kind.FILE, "Caption fixture")
        runCurrent()

        assertNull(fixture.model.pendingChatImage.value)
        assertTrue(fixture.model.uiState.value.captionText.orEmpty().contains("type is unavailable"))
        fixture.assertMetadataOnly(image)
    }

    @Test fun invalidImageReferenceIsActionableWithoutAnyPixelRead() = attachmentTest {
        val fixture = Fixture()
        val image = fixture.image("file:///synthetic/image.png")
        fixture.model.onAttachment(image, Attachments.Kind.IMAGE, "Caption fixture")
        runCurrent()

        assertNull(fixture.model.pendingChatImage.value)
        assertTrue(fixture.model.uiState.value.captionText.orEmpty().contains("Choose the image again"))
        fixture.assertMetadataOnly(image)
    }

    @Test fun foreignPackageRefusesVisionRatherThanUsingSelectedTextProvider() = attachmentTest {
        val fixture = Fixture(packageName = "com.example.meowmba.unapproved")
        val image = fixture.image()
        fixture.model.onAttachment(image, Attachments.Kind.IMAGE, "Caption fixture")
        runCurrent()

        assertNull(fixture.model.pendingChatImage.value)
        assertTrue(fixture.model.uiState.value.captionText.orEmpty().contains("Image understanding is unavailable"))
        fixture.assertMetadataOnly(image)
    }

    @Test fun compiledFeatureFlagMatchesThePublicEntryPointGate() = attachmentTest {
        val fixture = Fixture()
        val image = fixture.image()
        fixture.model.onAttachment(image, Attachments.Kind.IMAGE, "Caption fixture")
        runCurrent()

        if (BuildConfig.LOCAL_LFM_CHAT) {
            assertNotNull(fixture.model.pendingChatImage.value)
        } else {
            assertNull(fixture.model.pendingChatImage.value)
            assertTrue(fixture.model.uiState.value.captionText.orEmpty().contains("Image understanding is unavailable"))
        }
        fixture.assertMetadataOnly(image)
    }
}
