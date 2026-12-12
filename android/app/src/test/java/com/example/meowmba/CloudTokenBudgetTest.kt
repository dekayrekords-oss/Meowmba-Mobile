package com.example.meowmba

import com.example.meowmba.core.agent.CloudTokenBudget
import com.example.meowmba.core.agent.ModelCostTier
import com.example.meowmba.core.agent.StreamParsers
import com.example.meowmba.core.agent.TokenUsage
import com.example.meowmba.core.flow.FlowKeyValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime

class CloudTokenBudgetTest {
    private class MemoryKv : FlowKeyValue {
        private val map = LinkedHashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putAll(values: Map<String, String?>) {
            values.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
        }
    }

    @Test
    fun tracksUsageEnforcesLimitAndRollsOverByDay() {
        var now = ZonedDateTime.of(2026, 11, 30, 10, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
        val budget = CloudTokenBudget(MemoryKv(), clock = { now }, zone = ZoneOffset.UTC)
        budget.setDailyLimit(1_000L)

        assertFalse(budget.snapshot().exceeded)
        assertFalse(budget.snapshot().nearLimit)

        budget.recordUsage(600L, 250L)
        val near = budget.snapshot()
        assertEquals(850L, near.totalTokens)
        assertEquals(150L, near.remainingTokens)
        assertTrue(near.nearLimit)
        assertFalse(near.exceeded)

        budget.recordUsage(100L, 100L)
        val full = budget.snapshot()
        assertEquals(1_050L, full.totalTokens)
        assertEquals(2, full.requestsToday)
        assertEquals(0L, full.remainingTokens)
        assertTrue(full.exceeded)

        // Next day resets counters automatically while keeping the limit.
        now += 24 * 60 * 60 * 1000L
        val rolled = budget.snapshot()
        assertEquals(0L, rolled.totalTokens)
        assertEquals(0, rolled.requestsToday)
        assertEquals(1_000L, rolled.dailyLimitTokens)
        assertFalse(rolled.exceeded)

        budget.recordUsage(300L, 200L)
        budget.resetToday()
        assertEquals(0L, budget.snapshot().totalTokens)
    }

    @Test
    fun classifiesLocalEconomicalAndPremiumModels() {
        assertEquals(ModelCostTier.LOCAL, CloudTokenBudget.classifyModel("lfm3", offline = true))
        assertEquals(ModelCostTier.ECONOMICAL, CloudTokenBudget.classifyModel("openrouter/free", offline = false))
        assertEquals(ModelCostTier.ECONOMICAL, CloudTokenBudget.classifyModel("google/gemini-2.5-flash", offline = false))
        assertEquals(ModelCostTier.ECONOMICAL, CloudTokenBudget.classifyModel("gpt-4o-mini", offline = false))
        assertEquals(ModelCostTier.ECONOMICAL, CloudTokenBudget.classifyModel("big-pickle", offline = false))
        assertEquals(ModelCostTier.PREMIUM, CloudTokenBudget.classifyModel("anthropic/claude-sonnet-4", offline = false))
        assertEquals(ModelCostTier.PREMIUM, CloudTokenBudget.classifyModel("google/gemini-4-argon", offline = false))
    }

    @Test
    fun parsesOpenAiSseUsageWhenPresent() {
        assertEquals(
            TokenUsage(120L, 45L),
            StreamParsers.extractOpenAIUsage("""data: {"choices":[],"usage":{"prompt_tokens":120,"completion_tokens":45}}"""),
        )
        assertNull(StreamParsers.extractOpenAIUsage("data: [DONE]"))
        assertNull(StreamParsers.extractOpenAIUsage("""data: {"choices":[{"delta":{"content":"hi"}}]}"""))
    }
}
