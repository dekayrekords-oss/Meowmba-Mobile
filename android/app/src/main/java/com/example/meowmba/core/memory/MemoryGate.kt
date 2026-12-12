package com.example.meowmba.core.memory

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI

@Serializable enum class MemoryOrigin { LOCAL_WORKFLOW, EXTERNAL_EVIDENCE }
@Serializable data class MemoryProposal(val origin: MemoryOrigin = MemoryOrigin.LOCAL_WORKFLOW,
    val sourceUrl: String? = null, val scope: String = "local", val expiresAt: Long? = null,
    val explicitUserApproval: Boolean = false)

/** Approval is supplied by trusted UI/executor code, never by parsed tool arguments. */
object MemoryGate {
    private const val PREFIX = "provenance:v1:"
    private const val MAX_RETENTION = 86_400_000L * 30
    private val json = Json { ignoreUnknownKeys = true }
    private fun validSource(source: String?) = runCatching {
        source != null && URI(source).let { it.scheme == "https" && !it.host.isNullOrBlank() && it.userInfo == null }
    }.getOrDefault(false)
    fun validate(content: String, proposal: MemoryProposal, now: Long = System.currentTimeMillis()) {
        require(content.isNotBlank() && (proposal.origin == MemoryOrigin.LOCAL_WORKFLOW || content.length <= 20_000)) { "Memory must contain text; external evidence is limited to 20,000 characters" }
        require(proposal.scope.isNotBlank() && proposal.scope.length <= 256) { "Memory scope is missing" }
        proposal.expiresAt?.let { require(it > now) { "Memory proposal has expired" } }
        if (proposal.origin == MemoryOrigin.EXTERNAL_EVIDENCE) {
            require(proposal.explicitUserApproval) { "Saving external evidence requires your explicit decision" }
            require(validSource(proposal.sourceUrl)) { "External memory requires an HTTPS source link without credentials" }
            require(proposal.expiresAt != null && proposal.expiresAt <= now + MAX_RETENTION) { "Set external evidence retention to at most 30 days" }
        }
    }
    fun tags(proposal: MemoryProposal) = if (proposal.origin == MemoryOrigin.LOCAL_WORKFLOW) emptyList()
        else listOf(PREFIX + json.encodeToString(MemoryProposal.serializer(), proposal.copy(explicitUserApproval = false)))
    fun available(tags: List<String>, now: Long = System.currentTimeMillis()): Boolean = tags.filter { it.startsWith(PREFIX) }.all {
        runCatching {
            val proposal = json.decodeFromString<MemoryProposal>(it.removePrefix(PREFIX))
            proposal.origin == MemoryOrigin.EXTERNAL_EVIDENCE && validSource(proposal.sourceUrl) &&
                proposal.scope.isNotBlank() && proposal.scope.length <= 256 &&
                proposal.expiresAt?.let { expiry -> expiry > now && expiry <= now + MAX_RETENTION } == true
        }.getOrDefault(false)
    }
}
