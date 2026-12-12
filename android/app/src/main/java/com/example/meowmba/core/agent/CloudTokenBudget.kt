package com.example.meowmba.core.agent

import android.content.Context
import com.example.meowmba.core.backup.BackupPreferences
import com.example.meowmba.core.flow.FlowKeyValue
import com.example.meowmba.core.flow.SharedPreferencesKeyValue
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/** Cost & capability tier for hybrid local / economical / premium routing. */
enum class ModelCostTier { LOCAL, ECONOMICAL, PREMIUM }

/**
 * Local daily cloud token counter and budget guard. Keeps all accounting on-device
 * using real provider `usage` payloads when supplied or deterministic character-based
 * estimates when a stream omits usage.
 */
class CloudTokenBudget(
    private val kv: FlowKeyValue,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    data class Snapshot(
        val date: String,
        val inputTokens: Long,
        val outputTokens: Long,
        val requestsToday: Int,
        val dailyLimitTokens: Long,
    ) {
        val totalTokens: Long get() = inputTokens + outputTokens
        val remainingTokens: Long? get() = if (dailyLimitTokens > 0L) (dailyLimitTokens - totalTokens).coerceAtLeast(0L) else null
        val exceeded: Boolean get() = dailyLimitTokens > 0L && totalTokens >= dailyLimitTokens
        val nearLimit: Boolean get() = dailyLimitTokens > 0L && !exceeded && totalTokens * 10L >= dailyLimitTokens * 8L
    }

    @Synchronized
    fun snapshot(now: Long = clock()): Snapshot {
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString()
        val storedDate = kv.getString(K_DATE)
        val limit = kv.getString(K_LIMIT)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        if (storedDate != today) {
            return Snapshot(today, 0L, 0L, 0, limit)
        }
        return Snapshot(
            date = today,
            inputTokens = kv.getString(K_INPUT)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
            outputTokens = kv.getString(K_OUTPUT)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
            requestsToday = kv.getString(K_REQUESTS)?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            dailyLimitTokens = limit,
        )
    }

    @Synchronized
    fun recordUsage(inputTokens: Long, outputTokens: Long, now: Long = clock()) {
        val current = snapshot(now)
        val addIn = inputTokens.coerceAtLeast(0L)
        val addOut = outputTokens.coerceAtLeast(0L)
        kv.putAll(
            mapOf(
                K_DATE to current.date,
                K_INPUT to (current.inputTokens + addIn).toString(),
                K_OUTPUT to (current.outputTokens + addOut).toString(),
                K_REQUESTS to (current.requestsToday + 1).toString(),
            ),
        )
    }

    fun getDailyLimit(): Long = kv.getString(K_LIMIT)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L

    @Synchronized
    fun setDailyLimit(limitTokens: Long) {
        kv.putAll(mapOf(K_LIMIT to limitTokens.coerceAtLeast(0L).toString()))
    }

    @Synchronized
    fun resetToday(now: Long = clock()) {
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString()
        kv.putAll(mapOf(K_DATE to today, K_INPUT to "0", K_OUTPUT to "0", K_REQUESTS to "0"))
    }

    companion object {
        const val PREFS_NAME = "cloud_token_budget"
        const val LIMIT_OFF = 0L
        const val LIMIT_50K = 50_000L
        const val LIMIT_150K = 150_000L
        const val LIMIT_500K = 500_000L

        private const val K_DATE = "budget.date"
        private const val K_INPUT = "budget.input_tokens"
        private const val K_OUTPUT = "budget.output_tokens"
        private const val K_REQUESTS = "budget.requests"
        private const val K_LIMIT = "budget.daily_limit_tokens"

        fun forContext(context: Context): CloudTokenBudget =
            CloudTokenBudget(SharedPreferencesKeyValue(BackupPreferences.open(context, PREFS_NAME, Context.MODE_PRIVATE)))

        fun estimateTokens(text: String): Long = ((text.length + 3) / 4).toLong().coerceAtLeast(1L)

        private val ECONOMICAL_TOKEN = Regex("(^|[-_/:.\\s])(free|flash|mini|nano|lite|haiku|small|fast|0\\.5b|1b|3b|7b|8b)($|[-_/:.\\s])")

        fun classifyModel(modelId: String, offline: Boolean): ModelCostTier {
            if (offline) return ModelCostTier.LOCAL
            val s = modelId.trim().lowercase(Locale.ROOT)
            return if (s == "big-pickle" || s == "openrouter/free" || s.endsWith(":free") || ECONOMICAL_TOKEN.containsMatchIn(s)) {
                ModelCostTier.ECONOMICAL
            } else {
                ModelCostTier.PREMIUM
            }
        }

        fun formatCount(tokens: Long): String = when {
            tokens >= 1_000_000L -> String.format(Locale.US, "%.1fM", tokens / 1_000_000.0).removeSuffix(".0")
            tokens >= 10_000L -> "${tokens / 1_000L}K"
            tokens >= 1_000L -> String.format(Locale.US, "%.1fK", tokens / 1_000.0).replace(".0K", "K")
            else -> tokens.toString()
        }
    }
}
