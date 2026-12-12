package com.example.meowmba

import com.example.meowmba.core.prepared.OfflineQwen4Model
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Qwen4AlternativeSetTest {
    private val single = "Qwen4-35B-A3B-abliterated-Q4_K_M.gguf"
    private fun parts(n: Int) = (1..n).map { "Qwen4-35B-A3B-OBLITERATED-Q4_K_M-%05d-of-%05d.gguf".format(it, n) }

    @Test fun aSingleFileOrACompleteSplitSetIsChosen() {
        assertEquals(listOf(single), OfflineQwen4Model.alternativeSet(listOf(single, "notes.txt")))
        assertEquals(parts(3), OfflineQwen4Model.alternativeSet(parts(3).shuffled()))
        // Other quantisations beside it: the Q4_K_M one is taken.
        assertEquals(listOf(single), OfflineQwen4Model.alternativeSet(
            listOf(single, "Qwen4-35B-A3B-abliterated-Q8_0.gguf", "Qwen4-35B-A3B-abliterated-Q5_K_M.gguf")))
    }

    @Test fun theRecommendedOrcarouterBuildIsChosen() {
        val mix33 = "Qwen4-35B-A3B-abliterated-Mix-33G.gguf"
        assertEquals(listOf(mix33), OfflineQwen4Model.alternativeSet(listOf(mix33)))
        assertEquals(listOf(mix33), OfflineQwen4Model.alternativeSet(listOf("Qwen4-35B-A3B-abliterated-Mix-31G.gguf", mix33)))
    }

    @Test fun anIncompleteOrUnrelatedFolderIsRefused() {
        assertNull(OfflineQwen4Model.alternativeSet(parts(3).drop(1)))
        assertNull(OfflineQwen4Model.alternativeSet(listOf("Llama-9-uncensored-Q4_K_M.gguf")))
        // The standard build is not an alternative; it has its own verified path.
        assertNull(OfflineQwen4Model.alternativeSet(listOf("Qwen4-35B-A3B-Q4_K_M-00001-of-00003.gguf")))
        assertNull(OfflineQwen4Model.alternativeSet(
            listOf("Qwen4-35B-A3B-abliterated-Q8_0.gguf", "Qwen4-35B-A3B-abliterated-Q5_K_M.gguf")))
        assertNull(OfflineQwen4Model.alternativeSet(emptyList()))
    }
}
