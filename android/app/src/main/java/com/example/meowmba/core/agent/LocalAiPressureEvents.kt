package com.example.meowmba.core.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/** Numeric, ephemeral admission status only. No prompts, media or app catalog.
 * Publishing a refusal never starts cleanup, polling, download or a provider. */
internal object LocalAiPressureEvents {
    data class Block(val id: Long, val label: String, val availableBytes: Long,
                     val requiredBytes: Long, val capability: String, val atNanos: Long, val owner: Any? = null)
    private val sequence = AtomicLong()
    private val mutable = MutableStateFlow<Block?>(null)
    val latest = mutable.asStateFlow()
    fun record(label: String, availableBytes: Long, requiredBytes: Long, capability: String, owner: Any? = null) {
        if (label.isBlank() || requiredBytes <= 0 || availableBytes < 0) return
        mutable.value = Block(sequence.incrementAndGet(), label.take(80), availableBytes,
            requiredBytes, capability.take(24), System.nanoTime(), owner)
    }
    fun dismiss(id: Long) {
        val current = mutable.value
        if (current?.id == id) mutable.compareAndSet(current, null)
    }
    fun dismissOwner(owner: Any) {
        val current = mutable.value
        if (current?.owner === owner) mutable.compareAndSet(current, null)
    }
    fun dismissCapability(capability: String) {
        val current = mutable.value
        if (current?.capability == capability) mutable.compareAndSet(current, null)
    }
}

/** Presentation state, separate from the request's error receipt. A recovered,
 * expired, backgrounded or distinct superseding refusal must not keep a stale
 * dialog. Equivalent fresh refusals refresh an already visible warning without
 * opening it again. Native owner identity still fences event dismissal, but a
 * new provider wrapper is not a different presentation episode by itself. */
internal class LocalAiPressurePresenter(private val policy: MemoryPressurePromptPolicy = MemoryPressurePromptPolicy()) {
    private var shown: LocalAiPressureEvents.Block? = null
    fun sample(nowMillis: Long, nowNanos: Long, foreground: Boolean, initialCheckDone: Boolean,
               memory: LocalSystemRam?, latest: LocalAiPressureEvents.Block?): LocalAiPressureEvents.Block? {
        val recent = latest != null && latest.label.isNotBlank() && latest.requiredBytes > 0 &&
            latest.availableBytes >= 0 && nowNanos - latest.atNanos in 0..120_000_000_000L
        val measured = memory?.takeIf { it.totalBytes > 0 && it.availableBytes >= 0 && it.thresholdBytes >= 0 }
        val blocked = recent && measured != null && (measured.lowMemory || measured.availableBytes <= measured.thresholdBytes ||
            measured.availableBytes < checkNotNull(latest).requiredBytes)
        if (!foreground || !initialCheckDone || !blocked) shown = null
        else if (shown?.id != latest?.id) {
            val previous = shown
            shown = if (previous != null && latest != null &&
                previous.capability == latest.capability && previous.requiredBytes == latest.requiredBytes) latest else null
        }
        if (policy.observe(nowMillis, foreground && initialCheckDone, blocked) != null) shown = latest
        return shown
    }
    /** Acknowledging the hardware notice is not dismissing a pressure prompt. */
    fun dismiss(nowMillis: Long): Long? {
        val current = shown ?: return null
        policy.dismiss(nowMillis); shown = null
        return current.id
    }
}

/** Explicit idle-only reclamation. Neither this API nor its result promises
 * a number of free bytes: kernel caching and other processes vary independently.
 * A newer/native-active use is excluded by the existing resource tickets. */
internal object LocalAiIdleCleanup {
    suspend fun release(): Boolean {
        val voice = com.example.meowmba.core.audio.LocalVoiceRuntime.memoryTicket()
        val modelReleased = LocalInferenceRuntime.releaseIdle(minIdleMs = 5_000)
        val voiceReleased = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.example.meowmba.core.audio.LocalVoiceRuntime.tryUnloadIdle(voice)
        }
        return modelReleased || voiceReleased
    }
}
