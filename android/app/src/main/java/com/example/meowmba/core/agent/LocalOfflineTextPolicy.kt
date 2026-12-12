package com.example.meowmba.core.agent

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Memory-only selection for the included Basic provider. Explicitly selected
 * user providers are outside this policy. It never loads/downloads a model,
 * cleans memory, changes providers, or authorizes a cloud request.
 *
 * The caller must supply a fresh Android memory sample and retain its existing
 * thermal and native-ownership guards. Passing a reviewed budget is not itself
 * Android validation; an unvalidated small profile remains unavailable.
 */
internal object LocalOfflineTextPolicy {
    const val MINIMUM_TOTAL_BYTES = 3L * 1024 * 1024 * 1024
    const val DEFAULT_PRIMARY_COLD_BYTES = 3072L * 1024 * 1024
    const val RESIDENT_RESERVE_BYTES = 900L * 1024 * 1024

    enum class Choice { LFM, SMALL, REFUSE }

    data class Memory(
        val totalBytes: Long,
        val availableBytes: Long,
        val thresholdBytes: Long,
        val lowMemory: Boolean,
    )

    data class Decision(
        val memory: Memory?,
        val readyResident: Choice?,
        val choice: Choice,
        /** A fenced callback ran once; no quantity of freed RAM is promised. */
        val recoveryAttempted: Boolean,
    )

    /** One admission-only recovery before any output or native allocation.
     * [releaseIdleOwned] must be fenced by the caller's captured ownership
     * tickets and await release acknowledgement. This helper never chooses the
     * resources to close, retries cleanup, or converts a failed close/cancel
     * into another admission attempt. The second decision uses fresh state.
     */
    suspend fun chooseWithIdleRecovery(
        sample: () -> Memory?,
        ready: () -> Choice?,
        primaryColdBytes: Long = DEFAULT_PRIMARY_COLD_BYTES,
        smallColdBytes: Long,
        smallPackaged: Boolean,
        smallAndroidValidated: Boolean,
        releaseIdleOwned: suspend () -> Unit,
    ): Decision {
        fun freshDecision(recovered: Boolean): Decision {
            val memory = sample()
            val resident = ready()
            return Decision(memory, resident, choose(memory, primaryColdBytes, smallColdBytes,
                smallPackaged, smallAndroidValidated, resident), recovered)
        }
        currentCoroutineContext().ensureActive()
        val first = freshDecision(recovered = false)
        currentCoroutineContext().ensureActive()
        if (first.choice != Choice.REFUSE) return first
        releaseIdleOwned()
        currentCoroutineContext().ensureActive()
        val afterRelease = freshDecision(recovered = true)
        currentCoroutineContext().ensureActive()
        return afterRelease
    }

    /** Minimum profile headroom for a truthful refusal notice. This is not a
     * replacement for Android's separate lowMemory/threshold state: a caller
     * must explain that condition when it is the authoritative refusal.
     * Null means configuration/validation provides no eligible memory quantity.
     */
    fun requiredAvailableBytes(
        primaryColdBytes: Long = DEFAULT_PRIMARY_COLD_BYTES,
        smallColdBytes: Long,
        smallPackaged: Boolean,
        smallAndroidValidated: Boolean,
        readyResident: Choice? = null,
    ): Long? {
        if (readyResident != null) return when (readyResident) {
            Choice.LFM -> RESIDENT_RESERVE_BYTES
            Choice.SMALL -> if (smallPackaged && smallAndroidValidated) RESIDENT_RESERVE_BYTES else null
            Choice.REFUSE -> null
        }
        if (primaryColdBytes <= RESIDENT_RESERVE_BYTES) return null
        val eligibleSmall = smallPackaged && smallAndroidValidated && smallColdBytes > RESIDENT_RESERVE_BYTES
        return if (eligibleSmall) minOf(primaryColdBytes, smallColdBytes) else primaryColdBytes
    }

    /** [readyResident] is present only when the caller's matching engine is
     * Engine.ready. Merely initialized/isLoaded engines must pass null and
     * satisfy cold admission. A ready engine stays selected as free RAM changes;
     * the policy never upgrades it or demands its own weights' cold budget twice.
     */
    fun choose(
        memory: Memory?,
        primaryColdBytes: Long = DEFAULT_PRIMARY_COLD_BYTES,
        smallColdBytes: Long,
        smallPackaged: Boolean,
        smallAndroidValidated: Boolean,
        readyResident: Choice? = null,
    ): Choice {
        val fresh = memory ?: return Choice.REFUSE
        if (fresh.totalBytes < MINIMUM_TOTAL_BYTES || fresh.availableBytes < 0 ||
            fresh.availableBytes > fresh.totalBytes || fresh.thresholdBytes < 0 ||
            fresh.lowMemory || fresh.availableBytes <= fresh.thresholdBytes) return Choice.REFUSE

        if (readyResident != null) {
            if (fresh.availableBytes < RESIDENT_RESERVE_BYTES) return Choice.REFUSE
            return when (readyResident) {
                Choice.LFM -> Choice.LFM
                Choice.SMALL -> if (smallPackaged && smallAndroidValidated) Choice.SMALL else Choice.REFUSE
                Choice.REFUSE -> Choice.REFUSE
            }
        }

        // Invalid primary configuration is not permission to route elsewhere.
        if (primaryColdBytes <= RESIDENT_RESERVE_BYTES) return Choice.REFUSE
        if (fresh.availableBytes >= primaryColdBytes) return Choice.LFM
        if (smallPackaged && smallAndroidValidated && smallColdBytes > RESIDENT_RESERVE_BYTES &&
            fresh.availableBytes >= smallColdBytes) return Choice.SMALL
        return Choice.REFUSE
    }
}
