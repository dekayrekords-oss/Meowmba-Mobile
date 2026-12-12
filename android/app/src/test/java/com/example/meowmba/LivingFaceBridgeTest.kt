package com.example.meowmba

import com.example.meowmba.ui.companion.AvatarStyle
import com.example.meowmba.ui.companion.CompanionEmotion
import com.example.meowmba.ui.companion.InteractionState
import com.example.meowmba.ui.companion.LivingFaceBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LivingFaceBridgeTest {
    private val faceFeelings = setOf("curious", "love", "angry", "excited", "scared", "happy", "sad", "tired", "zoomies")

    @Test fun everyEmotionMapsToARealFaceFeelingOrDrifts() {
        CompanionEmotion.entries.forEach { e ->
            val f = LivingFaceBridge.feelingFor(e, InteractionState.IDLE)
            if (e == CompanionEmotion.IDLE) assertNull(f) else {
                assertTrue("$e -> ${f?.name}", f!!.name in faceFeelings)
                assertTrue(f.amount in 0f..1f)
            }
        }
    }

    @Test fun idleListeningNudgesCurious() {
        assertEquals("curious", LivingFaceBridge.feelingFor(CompanionEmotion.IDLE, InteractionState.LISTENING)?.name)
    }

    @Test fun previewPinsAndIdleReturnsToAuto() {
        assertEquals("LivingFace.pin('happy');",
            LivingFaceBridge.moodScript(CompanionEmotion.IDLE, CompanionEmotion.HAPPY, InteractionState.IDLE))
        assertEquals("LivingFace.pin('auto');",
            LivingFaceBridge.moodScript(CompanionEmotion.IDLE, null, InteractionState.IDLE))
        assertTrue(LivingFaceBridge.moodScript(CompanionEmotion.AFFECTIONATE, null, InteractionState.IDLE)
            .contains("LivingFace.feel('love',"))
    }

    @Test fun scriptsNeverCallAnythingButTheFaceApi() {
        val scripts = CompanionEmotion.entries.flatMap { e ->
            InteractionState.entries.map { LivingFaceBridge.moodScript(e, null, it) }
        } + LivingFaceBridge.characterScript("toto") + LivingFaceBridge.characterScript("x")
        scripts.forEach { s ->
            s.split(';').filter { it.isNotBlank() }.forEach { assertTrue(s, it.startsWith("LivingFace.")) }
        }
        assertEquals("LivingFace.character('meow');LivingFace.cycle(0);", LivingFaceBridge.characterScript("anything"))
    }

    @Test fun everyFaceIdIsAcceptedAndCyclingIsClamped() {
        assertEquals(listOf("meow", "toto", "pip", "clover", "hoot", "cinder", "zib"), LivingFaceBridge.CHARACTERS)
        LivingFaceBridge.CHARACTERS.forEach {
            assertEquals("LivingFace.character('$it');LivingFace.cycle(0);", LivingFaceBridge.characterScript(it))
        }
        assertEquals("LivingFace.character('meow');LivingFace.cycle(40);", LivingFaceBridge.characterScript("meow", 40))
        assertTrue(LivingFaceBridge.characterScript("pip", 2).endsWith("LivingFace.cycle(5);"))
        assertTrue(LivingFaceBridge.characterScript("pip", 99999).endsWith("LivingFace.cycle(3600);"))
        assertTrue(LivingFaceBridge.characterScript("pip", -3).endsWith("LivingFace.cycle(0);"))
    }

    @Test fun everyLivingStyleMapsToARealFaceAndOnlyTheTurnsStyleCycles() {
        val living = AvatarStyle.entries.filter { it.isLivingFace }
        assertEquals(8, living.size)
        living.forEach { assertTrue(it.livingFaceCharacter in LivingFaceBridge.CHARACTERS) }
        assertEquals(LivingFaceBridge.CHARACTERS.toSet(), living.mapNotNull { it.livingFaceCharacter }.toSet())
        assertEquals(listOf(AvatarStyle.LIVING_CYCLE), living.filter { it.livingFaceCycleSeconds > 0 })
        assertEquals(40, AvatarStyle.LIVING_CYCLE.livingFaceCycleSeconds)
        assertEquals(AvatarStyle.LIVING_CYCLE, AvatarStyle.resolveRequest("living faces, taking turns"))
        assertEquals(AvatarStyle.LIVING_HOOT, AvatarStyle.fromKey("living_hoot"))
    }

    @Test fun jsStringsAreEscaped() {
        assertEquals("'a\\'b\\\\c\\u003c/script>\\n'", LivingFaceBridge.js("a'b\\c</script>\n"))
    }

    @Test fun livingStylesAreSelectableButNotTheDefault() {
        assertEquals(AvatarStyle.LUMEN, AvatarStyle.DEFAULT)
        assertEquals(AvatarStyle.LIVING_TOTO, AvatarStyle.fromKey("living_toto"))
        assertEquals("meow", AvatarStyle.LIVING_MEOW.livingFaceCharacter)
        assertEquals("toto", AvatarStyle.LIVING_TOTO.livingFaceCharacter)
        assertFalse(AvatarStyle.LIVING_MEOW.isLumen)
        assertFalse(AvatarStyle.LUMEN.isLivingFace)
        assertNull(AvatarStyle.LUMEN.livingFaceCharacter)
        assertEquals(AvatarStyle.LIVING_MEOW, AvatarStyle.resolveRequest("living face"))
    }
}
