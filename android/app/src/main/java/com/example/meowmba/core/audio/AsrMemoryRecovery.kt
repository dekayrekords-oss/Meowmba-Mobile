package com.example.meowmba.core.audio

import kotlinx.coroutines.CancellationException

/** Reclaims idle speech recognizers for one local-model memory refusal. Each
 * owner rechecks its own ticket and lock, so a live microphone or decode stays
 * loaded and an idle recognizer reloads lazily on its next listen. There is no
 * timer, GC or threshold change here; the caller samples admission again. */
internal class AsrMemoryRecovery {
    fun interface Owner { suspend fun unloadIdle(): Boolean }

    private val lock = Any()
    private val owners = LinkedHashSet<Owner>()

    fun register(owner: Owner) { synchronized(lock) { owners.add(owner) } }
    fun unregister(owner: Owner) { synchronized(lock) { owners.remove(owner) } }

    /** Returns how many recognizers acknowledged release. A failed close stays
     * with its owner and must not hide the model's own recovery outcome. */
    suspend fun unloadIdle(): Int {
        val current = synchronized(lock) { owners.toList() }
        return current.count { owner ->
            try { owner.unloadIdle() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { false }
        }
    }

    companion object { val shared = AsrMemoryRecovery() }
}
