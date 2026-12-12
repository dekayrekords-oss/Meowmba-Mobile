package com.example.meowmba.core.agent.bundles

import android.content.Context
import com.example.meowmba.BuildConfig
import com.example.meowmba.core.agent.*
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.collect

/** A verified download cannot acknowledge activation. This bounded local
 * self-check uses fresh ephemeral provider contexts and synthetic RGB only;
 * nothing enters Room, a tool planner, cloud, speech or the user's conversation.
 * It is an activation check for already-reviewed profiles, not a quality or
 * memory-validation mechanism. ASR/TTS require their own independent fixtures. */
internal object LocalAiNativeActivation {
    suspend fun run(context: Context, request: ManagedModelSelection.ActivationRequest): ManagedModelSelection.ActivationReceipt {
        check(BuildConfig.QA_LFM3_CHAT && context.packageName == Lfm3QaChat.QA_PACKAGE)
        val supported = setOf(Lfm3Capability.TEXT, Lfm3Capability.VISION_INPUT)
        require(supported.containsAll(request.selection.requiredCapabilities)) {
            "This activation check cannot validate audio capabilities"
        }
        val actual = linkedSetOf<Lfm3Capability>()
        val media = Lfm3MediaQa(context)
        try {
            withTimeout(120_000) {
                for (bundle in request.bundles) {
                    val spec = bundle.spec
                    if (spec.id == Lfm3BundleRegistry.TEXT.id && Lfm3Capability.TEXT in request.selection.requiredCapabilities) {
                        var completions = 0
                        BasicChatProvider(context).generateStreaming("Give a short greeting.").collect { response ->
                            when (response) {
                                is ModelResponse.Complete -> { check(response.text.isNotBlank()); completions++ }
                                is ModelResponse.Error -> error("Local text activation did not complete")
                                else -> Unit
                            }
                        }
                        check(completions == 1); actual += Lfm3Capability.TEXT
                    }
                    if (Lfm3Capability.VISION_INPUT in spec.capabilities && Lfm3Capability.VISION_INPUT in request.selection.requiredCapabilities) {
                        var completions = 0
                        val rgb = ByteArray(256 * 256 * 3) { if (it % 3 == 0) 255.toByte() else 0 }
                        media.caption(spec.id, rgb, 256, 256, "Name the main color briefly.", true).collect { event ->
                            if (event is Lfm3MediaQa.Event.CompletedText) {
                                check(event.metrics.complete && event.text.isNotBlank()); completions++
                            }
                        }
                        check(completions == 1); actual += Lfm3Capability.VISION_INPUT
                    }
                }
            }
            return request.acknowledgeSuccessful(actual)
        } finally { withContext(NonCancellable) { media.cancelOwned(); media.unloadOwned() } }
    }
}
