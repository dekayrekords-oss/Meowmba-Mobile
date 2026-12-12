package com.example.meowmba.core.audio

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** One callback pair for the shared platform recognizer. Owners/groups contain
 * no Context or consumer callback. A facade can retire its children without
 * retaining them or disturbing a newer facade's session. */
internal class SpeechSessionOwnership {
    class Group {
        @Volatile internal var retired = false
        @Volatile internal var focused = false
    }

    class Owner internal constructor(internal val group: Group) {
        @Volatile internal var retired = false
        internal val listening = MutableStateFlow(false)
        internal val partial = MutableStateFlow("")
        val isListening: StateFlow<Boolean> get() = listening
        val partialResults: StateFlow<String> get() = partial
        val isRetired: Boolean get() = retired || group.retired
    }
    data class Ticket internal constructor(val owner: Owner, internal val generation: Long)

    private var current: Owner? = null
    private var generation = 0L
    private val requestedStarts = java.util.concurrent.atomic.AtomicLong()
    private var result: ((String) -> Unit)? = null
    private var error: ((Int) -> Unit)? = null

    fun newOwner(group: Group): Owner = Owner(group)

    /** Issued before dispatch to Main. A newer inline Main request must not be
     * displaced when an older background request reaches that queue later. */
    @Synchronized fun requestStart(owner: Owner): Long =
        if (owner.isRetired) 0L else requestedStarts.incrementAndGet()

    fun isLatestRequest(request: Long): Boolean = request != 0L && requestedStarts.get() == request

    @Synchronized fun start(
        owner: Owner,
        onResult: (String) -> Unit,
        onError: (Int) -> Unit,
        request: Long = requestStart(owner),
    ): Ticket? {
        if (owner.isRetired || !isLatestRequest(request)) return null
        val ticket = Ticket(owner, generation + 1)
        val previous = current
        generation = ticket.generation
        current = owner
        result = onResult
        error = onError
        // Publish ownership before notifying collectors. A collector may
        // synchronously request a newer session; never overwrite it afterward.
        previous?.let { it.listening.value = false; it.partial.value = "" }
        owner.listening.value = false
        owner.partial.value = ""
        return ticket
    }

    @Synchronized fun owns(owner: Owner): Boolean = current === owner && !owner.isRetired
    @Synchronized fun ownsGroup(group: Group): Boolean = current?.group === group && !group.retired
    @Synchronized fun isCurrent(ticket: Ticket): Boolean = owns(ticket.owner) && generation == ticket.generation
    @Synchronized fun isCurrent(owner: Owner, expectedGeneration: Long): Boolean =
        owns(owner) && generation == expectedGeneration
    @Synchronized fun isCurrentGeneration(expectedGeneration: Long): Boolean =
        current?.isRetired == false && generation == expectedGeneration

    @Synchronized fun swap(owner: Owner, onResult: (String) -> Unit, onError: (Int) -> Unit): Boolean {
        if (!owns(owner)) return false
        result = onResult
        error = onError
        return true
    }

    @Synchronized fun setListening(value: Boolean) { current?.takeUnless { it.isRetired }?.listening?.value = value }
    @Synchronized fun setPartial(value: String) { current?.takeUnless { it.isRetired }?.partial?.value = value }

    /** Stop may still receive the platform's final result; detach is final. */
    @Synchronized fun stopped(owner: Owner): Long {
        if (!owns(owner)) return 0L
        val stoppedGeneration = ++generation
        owner.listening.value = false
        return stoppedGeneration
    }

    @Synchronized fun detach(owner: Owner): Boolean {
        owner.retired = true
        owner.listening.value = false
        owner.partial.value = ""
        if (current !== owner) return false
        resetCurrent()
        return true
    }

    @Synchronized fun detachGroup(group: Group): Boolean {
        group.retired = true
        if (current?.group !== group) return false
        resetCurrent()
        return true
    }

    @Synchronized fun clearCurrent() { resetCurrent() }

    /** Clear before invoking: a terminal callback may synchronously start the
     * next session, whose callback pair must survive this terminal delivery. */
    @Synchronized fun takeResult(): ((String) -> Unit)? {
        val owner = current
        val callback = if (owner?.isRetired == false) result else null
        resetCurrent()
        // Reset notifies collectors. They may synchronously finish this
        // facade's lifetime, in which case even this terminal is now stale.
        return callback?.takeUnless { owner?.isRetired != false }
    }

    @Synchronized fun takeError(): ((Int) -> Unit)? {
        val owner = current
        val callback = if (owner?.isRetired == false) error else null
        resetCurrent()
        return callback?.takeUnless { owner?.isRetired != false }
    }

    private fun resetCurrent() {
        val previous = current
        result = null
        error = null
        current = null
        previous?.let { it.listening.value = false; it.partial.value = "" }
    }

    @get:Synchronized internal val hasCurrent: Boolean
        get() = current?.isRetired == false

    @get:Synchronized internal val retainedCallbackCount: Int
        get() = (if (result == null) 0 else 1) + (if (error == null) 0 else 1)
}
