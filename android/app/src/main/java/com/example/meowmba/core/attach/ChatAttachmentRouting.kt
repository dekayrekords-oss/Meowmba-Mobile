package com.example.meowmba.core.attach

import com.example.meowmba.core.agent.BasicChatPolicy
import com.example.meowmba.core.agent.Lfm3MediaInputs
import java.io.FileNotFoundException
import java.net.URI
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Ordinary image attachments must never enter the text/agent/cloud pipeline.
 *
 * A LocalImage route is only a handoff to the local vision input screen. It is
 * not permission to load a model or acknowledgement of experimental inference.
 * The destination must start unacknowledged and retain its existing per-request
 * Run locally action, file verification, memory and thermal protections.
 */
internal object ChatAttachmentRouting {
    const val DEFAULT_IMAGE_PROMPT = "Describe this image briefly. Do not invent details."

    /** Ephemeral picker reference, never a provider prompt, saved chat message,
     * backup, SavedStateHandle entry or reason to acquire a persistent grant. */
    data class ImageRequest internal constructor(val uri: String, val prompt: String)

    sealed interface Route {
        data object Document : Route
        data class LocalImage(val request: ImageRequest) : Route
        data class Refused(val message: String) : Route
    }

    fun route(
        kind: Attachments.Kind,
        uri: String?,
        mime: Result<String?>,
        caption: String?,
        localVisionAvailable: Boolean,
    ): Route {
        // Revoked/unavailable provider metadata must not turn an unknown image
        // into an ordinary text attachment. Cancellation is never a file error.
        if (mime.isFailure) {
            val failure = mime.exceptionOrNull()
            if (failure is CancellationException) throw failure
            return Route.Refused("The selected file is no longer readable. Choose it again from the system picker.")
        }
        val parsed = uri?.let { runCatching { URI(it) }.getOrNull() }
        val type = mime.getOrNull()?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        val path = parsed?.path.orEmpty().lowercase(Locale.ROOT)
        val image = kind == Attachments.Kind.PHOTO || kind == Attachments.Kind.IMAGE ||
            type?.startsWith("image/") == true || IMAGE_EXTENSIONS.any { path.endsWith(it) }
        if (!image) {
            // A pasted image can arrive as Kind.FILE with an opaque URI and no
            // trustworthy type. Guessing "document" here recreates the defect.
            if ((type.isNullOrBlank() || type == "application/octet-stream") &&
                DOCUMENT_EXTENSIONS.none { path.endsWith(it) }) {
                return Route.Refused("The selected file's type is unavailable. Choose an image through Photos or choose a readable document again.")
            }
            return Route.Document
        }
        if (parsed == null || parsed.scheme != "content" || parsed.rawAuthority.isNullOrBlank() || parsed.rawPath.isNullOrBlank()) {
            return Route.Refused("The image reference is missing or unavailable. Choose the image again from the system picker.")
        }
        if (!localVisionAvailable) {
            return Route.Refused("Image understanding is unavailable in this chat. Open a compatible local vision model. The image and caption were not sent to a text or cloud model.")
        }
        val prompt = caption?.trim()?.takeIf(String::isNotEmpty) ?: DEFAULT_IMAGE_PROMPT
        if (prompt.length > BasicChatPolicy.INPUT_CHARS ||
            prompt.toByteArray(Charsets.UTF_8).size > Lfm3MediaInputs.MAX_PROMPT_BYTES) {
            return Route.Refused("Shorten the image caption before opening local vision.")
        }
        return Route.LocalImage(ImageRequest(uri!!, prompt))
    }

    sealed interface Loaded<out Image> {
        data class Ready<Image>(val image: Image, val prompt: String) : Loaded<Image>
        data class Failed(val reason: ReadFailure, val message: String) : Loaded<Nothing>
    }

    enum class ReadFailure { MISSING, ACCESS_REVOKED, UNSUPPORTED_OR_CORRUPT, UNAVAILABLE }

    /** The Android destination supplies its bounded, cancellable pixel decoder.
     * This function has deliberately no text/cloud fallback or inference call.
     * Invalid images remain image errors; they cannot become a filename prompt.
     * A successful value must contain actual decoded pixels, not OCR text.
     */
    suspend fun <Image> load(
        request: ImageRequest,
        readPixels: suspend (uri: String) -> Image,
    ): Loaded<Image> {
        currentCoroutineContext().ensureActive()
        return try {
            val pixels = readPixels(request.uri)
            currentCoroutineContext().ensureActive()
            Loaded.Ready(pixels, request.prompt)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: FileNotFoundException) {
            currentCoroutineContext().ensureActive()
            Loaded.Failed(ReadFailure.MISSING, "The image is no longer available. Choose it again.")
        } catch (_: SecurityException) {
            currentCoroutineContext().ensureActive()
            Loaded.Failed(ReadFailure.ACCESS_REVOKED, "Image access expired or was revoked. Choose it again from the system picker.")
        } catch (_: IllegalArgumentException) {
            currentCoroutineContext().ensureActive()
            Loaded.Failed(ReadFailure.UNSUPPORTED_OR_CORRUPT, "This image could not be decoded within the local limits. Choose a still JPEG or PNG up to 8 MiB and 16 megapixels.")
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            Loaded.Failed(ReadFailure.UNAVAILABLE, "The image could not be opened. Choose it again or try a smaller still JPEG or PNG.")
        }
    }

    private val IMAGE_EXTENSIONS = listOf(".jpg", ".jpeg", ".png", ".webp", ".heic", ".heif", ".gif", ".bmp", ".avif")
    private val DOCUMENT_EXTENSIONS = listOf(".pdf", ".txt", ".md", ".csv", ".json", ".xml", ".docx")
}

/** One ephemeral dialog handoff at a time. Double taps cannot create duplicate
 * decoder/model work; a stale dismissal cannot cancel a more recent request.
 * The UI must call dismiss only after its owned decoder/inference cleanup has
 * completed, not merely when a stop request was sent.
 */
internal class ChatImageHandoff {
    data class Ticket internal constructor(val id: Long, val request: ChatAttachmentRouting.ImageRequest)
    sealed interface Offer {
        data class Open(val ticket: Ticket) : Offer
        data class Duplicate(val ticket: Ticket) : Offer
        data object Busy : Offer
    }

    private var sequence = 0L
    private var active: Ticket? = null

    @Synchronized fun offer(request: ChatAttachmentRouting.ImageRequest): Offer {
        active?.let { return if (it.request == request) Offer.Duplicate(it) else Offer.Busy }
        val ticket = Ticket(++sequence, request)
        active = ticket
        return Offer.Open(ticket)
    }

    @Synchronized fun dismiss(id: Long): Boolean {
        if (active?.id != id) return false
        active = null
        return true
    }

    @Synchronized fun current(): Ticket? = active
}
