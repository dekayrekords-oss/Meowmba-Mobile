package com.example.meowmba.core.audio

/** A completed 16kHz mono PCM16 utterance. Null keeps the live recognizer's text;
 * an empty result discards speech that the final decoder considers silence. */
fun interface FinalTranscriptRefiner {
    suspend fun transcribe(pcm: ShortArray): String?
}
