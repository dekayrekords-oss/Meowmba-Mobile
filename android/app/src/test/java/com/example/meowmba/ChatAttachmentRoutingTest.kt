package com.example.meowmba

import com.example.meowmba.core.attach.Attachments
import com.example.meowmba.core.attach.ChatAttachmentRouting
import com.example.meowmba.core.attach.ChatImageHandoff
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatAttachmentRoutingTest {
    private val uri = "content://synthetic.fixture/images/1.png"

    private fun route(
        kind: Attachments.Kind = Attachments.Kind.IMAGE,
        reference: String? = uri,
        mime: Result<String?> = Result.success("image/png"),
        caption: String? = "What color is this square?",
        available: Boolean = true,
    ) = ChatAttachmentRouting.route(kind, reference, mime, caption, available)

    private fun request(caption: String? = null) =
        (route(caption = caption) as ChatAttachmentRouting.Route.LocalImage).request

    @Test fun imageAndCaptionAreTypedInputNotFilenameOrOcrPrompt() = runTest {
        val input = request("  Describe the synthetic square.  ")
        val rgb = byteArrayOf(255.toByte(), 0, 0)
        var reads = 0
        val result = ChatAttachmentRouting.load(input) { source ->
            reads++
            assertEquals(uri, source)
            rgb
        } as ChatAttachmentRouting.Loaded.Ready<ByteArray>
        assertEquals(1, reads)
        assertSame(rgb, result.image)
        assertEquals("Describe the synthetic square.", result.prompt)
        assertFalse(result.prompt.contains("content://"))
        assertFalse(result.prompt.contains("1.png"))
        assertFalse(result.prompt.contains("Text in it:"))
    }

    @Test fun blankCaptionUsesHonestDefaultImageInstruction() {
        assertEquals(ChatAttachmentRouting.DEFAULT_IMAGE_PROMPT, request("  ").prompt)
    }

    @Test fun pastedFileWithImageMimeOrExtensionNeverRoutesToDocumentText() {
        assertTrue(route(kind = Attachments.Kind.FILE) is ChatAttachmentRouting.Route.LocalImage)
        assertTrue(route(kind = Attachments.Kind.FILE, mime = Result.success(null)) is ChatAttachmentRouting.Route.LocalImage)
        assertTrue(route(kind = Attachments.Kind.FILE, reference = "content://synthetic.fixture/ONE.PNG?token=fixture", mime = Result.success("application/octet-stream")) is ChatAttachmentRouting.Route.LocalImage)
        assertTrue(route(kind = Attachments.Kind.FILE, reference = "content://synthetic.fixture/123", mime = Result.success("IMAGE/JPEG; charset=binary")) is ChatAttachmentRouting.Route.LocalImage)
    }

    @Test fun cameraAndImageKindsRemainImageDespiteIncorrectMime() {
        assertTrue(route(kind = Attachments.Kind.PHOTO, mime = Result.success("application/octet-stream")) is ChatAttachmentRouting.Route.LocalImage)
        assertTrue(route(mime = Result.success("text/plain")) is ChatAttachmentRouting.Route.LocalImage)
    }

    @Test fun realDocumentKeepsExistingDocumentRoute() {
        assertSame(ChatAttachmentRouting.Route.Document, route(kind = Attachments.Kind.FILE, reference = "content://synthetic.fixture/test.pdf", mime = Result.success("application/pdf")))
        assertSame(ChatAttachmentRouting.Route.Document, route(kind = Attachments.Kind.FILE, reference = "content://synthetic.fixture/test.pdf", mime = Result.success(null)))
    }

    @Test fun unknownPastedFileCannotMasqueradeAsAPlainTextImageDescription() {
        for (type in listOf(null, "", "application/octet-stream")) {
            assertTrue(route(kind = Attachments.Kind.FILE, reference = "content://synthetic.fixture/opaque", mime = Result.success(type)) is ChatAttachmentRouting.Route.Refused)
        }
    }

    @Test fun missingUriAndNonPickerSourcesRefuseWithoutTextOrCloudFallback() {
        listOf(null, "", "not a uri", "file:///tmp/fixture.png", "https://example.invalid/image.png", "data:image/png;base64,fixture", "content:///missing-authority.png").forEach { reference ->
            assertTrue("Expected image refusal for $reference", route(reference = reference) is ChatAttachmentRouting.Route.Refused)
        }
        assertTrue(route(available = false) is ChatAttachmentRouting.Route.Refused)
    }

    @Test fun revokedMetadataRefusesUnknownPastedFileRatherThanTextFallback() {
        assertTrue(route(kind = Attachments.Kind.FILE, reference = "content://synthetic.fixture/opaque", mime = Result.failure(SecurityException("fixture"))) is ChatAttachmentRouting.Route.Refused)
    }

    @Test fun oversizedCaptionRefusesWithoutSilentTruncation() {
        assertTrue(route(caption = "x".repeat(1401)) is ChatAttachmentRouting.Route.Refused)
        assertTrue(route(caption = "界".repeat(467)) is ChatAttachmentRouting.Route.Refused)
    }

    @Test fun corruptMissingAndRevokedImagesRemainTypedErrors() = runTest {
        val cases = listOf(
            FileNotFoundException("synthetic missing") to ChatAttachmentRouting.ReadFailure.MISSING,
            SecurityException("synthetic revoked") to ChatAttachmentRouting.ReadFailure.ACCESS_REVOKED,
            IllegalArgumentException("synthetic corrupt") to ChatAttachmentRouting.ReadFailure.UNSUPPORTED_OR_CORRUPT,
            IOException("synthetic provider unavailable") to ChatAttachmentRouting.ReadFailure.UNAVAILABLE,
        )
        for ((failure, expected) in cases) {
            var reads = 0
            val result = ChatAttachmentRouting.load<ByteArray>(request()) {
                reads++
                throw failure
            } as ChatAttachmentRouting.Loaded.Failed
            assertEquals(1, reads)
            assertEquals(expected, result.reason)
            assertFalse(result.message.contains(uri))
            assertFalse(result.message.contains(failure.message!!))
        }
    }

    @Test fun cancellationNeverBecomesAFileErrorOrTriggersFallback() = runTest {
        val entered = CompletableDeferred<Unit>()
        val wait = CompletableDeferred<ByteArray>()
        var releases = 0
        val job = async {
            ChatAttachmentRouting.load(request()) {
                try { entered.complete(Unit); wait.await() }
                finally { releases++ }
            }
        }
        entered.await()
        job.cancel()
        runCurrent()
        assertTrue(job.isCancelled)
        assertEquals(1, releases)
        assertTrue(wait.isActive)
    }

    @Test fun metadataCancellationPropagates() {
        try { route(mime = Result.failure(CancellationException("fixture"))); fail("Cancellation must propagate") }
        catch (_: CancellationException) { }
    }

    @Test fun doubleTapAndChangedImageCannotOpenAnotherDialogUntilCleanupDismisses() {
        val handoff = ChatImageHandoff()
        val first = handoff.offer(request()) as ChatImageHandoff.Offer.Open
        val duplicate = handoff.offer(request()) as ChatImageHandoff.Offer.Duplicate
        assertEquals(first.ticket, duplicate.ticket)
        assertSame(ChatImageHandoff.Offer.Busy, handoff.offer(request("Another caption")))
        assertEquals(first.ticket, handoff.current())
        assertFalse(handoff.dismiss(first.ticket.id + 1))
        assertEquals(first.ticket, handoff.current())
        assertTrue(handoff.dismiss(first.ticket.id))
        assertNull(handoff.current())
        val next = handoff.offer(request("Another caption")) as ChatImageHandoff.Offer.Open
        assertTrue(next.ticket.id > first.ticket.id)
        assertFalse(handoff.dismiss(first.ticket.id))
        assertEquals(next.ticket, handoff.current())
    }

    @Test fun imageRouteHasNoOrdinaryBasicOrCloudDispatch() = runTest {
        var ordinaryCalls = 0
        var visionInputCalls = 0
        for (kind in Attachments.Kind.entries) {
            when (val result = route(kind = kind)) {
                ChatAttachmentRouting.Route.Document -> ordinaryCalls++
                is ChatAttachmentRouting.Route.Refused -> fail(result.message)
                is ChatAttachmentRouting.Route.LocalImage -> {
                    // Fake pixel input preparation only, not inference/ack.
                    ChatAttachmentRouting.load(result.request) { visionInputCalls++; byteArrayOf(1, 2, 3) }
                }
            }
        }
        assertEquals(0, ordinaryCalls)
        assertEquals(3, visionInputCalls)
    }
}
