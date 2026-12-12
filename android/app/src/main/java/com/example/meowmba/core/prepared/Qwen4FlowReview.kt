package com.example.meowmba.core.prepared

import android.content.Context
import android.os.PowerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Foreground Flow only. Share the native runtime but never a conversation or a coding job. */
internal object Qwen4FlowReview {
    suspend fun generate(app: Context, prompt: String): String? = withContext(Dispatchers.IO) {
        val runtime = OfflineQwen4Model.runtime(app) ?: return@withContext null
        val model = OfflineQwen4Model.installedModel(app) ?: return@withContext null
        val size = minOf(Qwen4Chat.Depth.HARD.context, OfflineQwen4Model.contextCeiling(app))
        if (!Qwen4Session.supported(app) || OfflineQwen4Model.promptTokens(prompt) + 176 > size ||
            (app.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: -1) !in 0..2 ||
            !OfflineQwen4Model.modelLock.tryLock()) return@withContext null
        try {
            if (Qwen4Session.hasLiveJob() || Qwen4Conversation.reservedForChat()) return@withContext null
            withTimeoutOrNull(50_000L) {
                Qwen4Conversation.generate(app, model, runtime, size, "flow/" + java.util.UUID.randomUUID(),
                    prompt, emptyList(), tokens = 12, collector = FlowCollector { }, backgroundDetail = true)
            }
        } finally {
            OfflineQwen4Model.modelLock.unlock()
        }
    }
}
