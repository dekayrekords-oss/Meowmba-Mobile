package com.example.meowmba.core.audio

import android.content.Context
import com.example.meowmba.core.agent.runtime.WhistleNative
import com.example.meowmba.core.agent.runtime.defaultWhistleNative
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/** Offline final transcripts. Capture and live captions remain with Sherpa. */
class WhistleAsrEngine internal constructor(
    private val model: suspend () -> File?,
    private val nativeFactory: () -> WhistleNative,
    private val keywordHints: () -> String? = { null },
    private val onIssue: (String) -> Unit = {},
) : FinalTranscriptRefiner {
    constructor(
        context: Context,
        keywordHints: () -> String? = { "Meowmba\nMeow\nLOOI" },
        onIssue: (String) -> Unit = {},
    ) : this(
        model = { WhistleModelStore(context.applicationContext).validatedModelFile() },
        nativeFactory = { defaultWhistleNative() },
        keywordHints = keywordHints,
        onIssue = onIssue,
    )

    private val mutex = Mutex()
    private var native: WhistleNative? = null

    override suspend fun transcribe(pcm: ShortArray): String? = mutex.withLock {
        coroutineContext.ensureActive()
        if (pcm.isEmpty() || pcm.all { it == 0.toShort() }) return@withLock ""
        if (pcm.size > MAX_SAMPLES) {
            onIssue("Whistle supports turns up to 30 seconds. Using live-listening text for this turn.")
            return@withLock null
        }
        var samples: FloatArray? = null
        try {
            val file = model() ?: run {
                onIssue("Whistle model needs verification or repair. Using live-listening text.")
                return@withLock null
            }
            val text = withContext(Dispatchers.Default) {
                coroutineContext.ensureActive()
                val frame = FloatArray(pcm.size) { pcm[it] / 32768f }.also { samples = it }
                val decoder = native ?: nativeFactory().also { native = it }
                val hints = keywordHints()?.lineSequence()?.map { it.trim().take(64) }
                    ?.filter { it.isNotEmpty() }?.take(16)?.joinToString("\n")
                // Auto-detect turned room talk into French and Meow kept answering in French
                // (Fold, 2026-12-10). Decode in the phone's language, English when unknown.
                decoder.transcribe(file, frame, language = spokenLanguage(), keywords = hints)
            }
            coroutineContext.ensureActive()
            if (text == null || text.length > MAX_TEXT_LENGTH) {
                onIssue("Whistle could not decode this turn. Using live-listening text.")
                null
            } else SpokenText.normalize(text).replace(Regex("\\s+"), " ").trim()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LinkageError) {
            onIssue("Whistle runtime is unavailable on this phone. Using live-listening text.")
            null
        } catch (_: Exception) {
            onIssue("Whistle could not decode this turn. Using live-listening text.")
            null
        } finally {
            samples?.fill(0f)
        }
    }

    companion object {
        internal fun spokenLanguage(locale: java.util.Locale = java.util.Locale.getDefault()): String =
            locale.language.lowercase().takeIf { it.length == 2 } ?: "en"

        const val SAMPLE_RATE = 16_000
        const val MAX_SAMPLES = SAMPLE_RATE * 30
        internal const val MAX_TEXT_LENGTH = 8192
    }
}
