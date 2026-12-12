package com.example.meowmba

import android.content.Context
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.meowmba.core.agent.BasicChatProvider
import com.example.meowmba.core.agent.Lfm3QaChat
import com.example.meowmba.core.agent.ModelResponse
import com.example.meowmba.core.agent.bundles.Lfm3BundleRegistry
import com.example.meowmba.core.flow.sources.FlowNotificationHub
import com.example.meowmba.core.prepared.CloudDrafts
import com.example.meowmba.core.prepared.OfflineQwen4Drafts
import com.example.meowmba.core.prepared.OfflineQwen4Model
import com.example.meowmba.core.prepared.PreparedWork
import com.example.meowmba.core.prepared.PreparedWorkCenter
import com.example.meowmba.core.prepared.PreparedWorkStore
import com.example.meowmba.core.prepared.Preparers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OfflineChatAndFlowDeviceTest {
    @Test fun directChatRepliesWhileQwenPreparesAFlowDraft() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("offlineChatFlowAcceptance") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = instrumentation.targetContext
        assertEquals("com.example.meowmba.qwen4test", ctx.packageName)
        assertTrue(BuildConfig.QA_QWEN4_LFM3_CHAT)
        assertEquals(Lfm3BundleRegistry.DIRECT_TEXT.id, Lfm3BundleRegistry.TEXT.id)
        assertOffline(ctx)
        assertTrue(OfflineQwen4Model.isInstalled(ctx))
        assertTrue(PreparedWorkCenter.enabled(ctx) && OfflineQwen4Drafts.enabled(ctx))
        assertFalse(CloudDrafts.enabled(ctx))

        val chat = BasicChatProvider(ctx)
        val cold = reply(chat, "What is the capital of Japan? Reply in one word.", Regex("tokyo", RegexOption.IGNORE_CASE))

        // Exercise Flow's real preparer and Qwen writer with a disposable draft store.
        val drafts = PreparedWorkStore(read = { null }, write = {})
        val now = System.currentTimeMillis()
        val refund = FlowNotificationHub.Posted(
            "qa.harbor", "Harbor Internet", null, "Harbor Internet", "qa-refund", now,
            text = "We believe we charged you twice. A duplicate charge of $27.50 posted on June 4.",
        )
        val work = checkNotNull(Preparers.prepare(refund, now))
        assertTrue(drafts.add(work))
        val draftStarted = SystemClock.elapsedRealtime()
        OfflineQwen4Drafts.improve(ctx, work, refund, drafts)
        withTimeout(10_000L) { while (!OfflineQwen4Model.modelLock.isLocked) delay(10L) }
        val warm = reply(chat, "How many days are in a week? Reply with a number.", Regex("\\b(?:7|seven)\\b", RegexOption.IGNORE_CASE))
        assertTrue("The answer must finish while Qwen is still drafting", OfflineQwen4Model.modelLock.isLocked)
        val draft = withTimeout(190_000L) {
            drafts.items.first { items -> items.single().writtenBy == OfflineQwen4Drafts.LABEL }.single()
        }
        val draftMs = SystemClock.elapsedRealtime() - draftStarted
        val body = draft.draft.substringBefore("\n\nWhat I saw:")
        assertTrue(body.startsWith("Hello,") && body.contains("$27.50") && body.contains("June 4"))
        assertTrue(body.contains("refund", ignoreCase = true) && body.length <= 850)
        assertEquals(PreparedWork.Status.NEW, draft.status)
        assertOffline(ctx)
        instrumentation.addResults(Bundle().apply {
            putString("offline_chat_flow_result",
                "OFFLINE_CHAT_FLOW_PASS cold_first_ms=${cold.firstMs} cold_total_ms=${cold.totalMs} " +
                    "cold_preparation_ms=${cold.preparationMs} warm_first_ms=${warm.firstMs} " +
                    "warm_total_ms=${warm.totalMs} flow_ms=$draftMs thinking=off overlap=true")
        })
    }

    private data class ReplyTiming(val firstMs: Long, val totalMs: Long, val preparationMs: Long)

    private suspend fun reply(provider: BasicChatProvider, prompt: String, expected: Regex): ReplyTiming {
        val started = SystemClock.elapsedRealtime()
        var firstMs: Long? = null
        var answer: String? = null
        withTimeout(120_000L) {
            provider.generateStreaming(prompt).collect { response ->
                when (response) {
                    is ModelResponse.Partial -> if (response.text.isNotBlank() && firstMs == null) {
                        firstMs = SystemClock.elapsedRealtime() - started
                    }
                    is ModelResponse.Complete -> answer = response.text
                    is ModelResponse.Error -> error(response.message)
                    is ModelResponse.Progress -> Unit
                }
            }
        }
        val elapsed = SystemClock.elapsedRealtime() - started
        val text = checkNotNull(answer)
        assertTrue("Unexpected reply to the synthetic prompt: $text", expected.containsMatchIn(text))
        assertFalse(text.contains("<think>"))
        val metrics = JSONObject(checkNotNull(Lfm3QaChat.lastMetrics))
        assertEquals(Lfm3BundleRegistry.DIRECT_TEXT.id, metrics.getString("managed_bundle_id"))
        assertFalse(metrics.getBoolean("reasoning_prefix_open"))
        assertFalse(metrics.getBoolean("private_channel_open"))
        assertEquals(0, metrics.getInt("reasoning_blocks"))
        return ReplyTiming(checkNotNull(firstMs), elapsed, metrics.getLong("bundle_preparation_ms"))
    }

    private fun assertOffline(ctx: Context) {
        assertEquals(1, Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0))
        assertNull(ctx.getSystemService(ConnectivityManager::class.java).activeNetwork)
    }
}
