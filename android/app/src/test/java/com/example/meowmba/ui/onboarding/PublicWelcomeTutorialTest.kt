package com.example.meowmba.ui.onboarding

import android.app.role.RoleManager
import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.example.meowmba.core.background.BackgroundAnimation
import com.example.meowmba.core.background.BackgroundSelection
import com.example.meowmba.ui.theme.MeowmbaTheme
import com.example.meowmba.ui.companion.AvatarStyle
import com.example.meowmba.ui.companion.AvatarAnimal
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PublicWelcomeTutorialTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    @Before fun reset() {
        rule.activity.getSharedPreferences("public_welcome", Context.MODE_PRIVATE).edit().clear().commit()
    }
    @Test fun homeIsFirstAndPracticeNeverPretendsToSaveARealFlowItem() {
        var finished = false
        var background: BackgroundSelection? = null
        rule.setContent { MeowmbaTheme {
            PublicWelcomeTutorial({ finished = true }, {}, {}, {}, {}, {}, { background = it })
        } }
        rule.onNodeWithText("Make Meow your home screen?").assertExists()
        rule.onNodeWithText("Not now").performScrollTo().performClick()
        assertNull(shadowOf(rule.activity).nextStartedActivity)
        rule.onNodeWithText("Start with included AI").performScrollTo().performClick()
        rule.onNodeWithText("Starfield").performScrollTo().performClick()
        assertEquals(BackgroundAnimation.STARFIELD.id, background?.value)
        rule.onNodeWithText("This feels like me").performScrollTo().performClick()
        rule.onNodeWithText("Continue without permissions").performScrollTo().performClick()
        rule.onNodeWithText("PRACTICE · nothing is saved yet").assertExists()
        rule.onNodeWithText("I want a calmer morning").performScrollTo().performClick()
        rule.onNodeWithText("Keep a small next step").performScrollTo().performClick()
        rule.onNodeWithText("✓ You tried it. Your real Flow is next.").assertExists()
        assertFalse(finished)
        rule.onNodeWithText("Let’s meet Meow").performScrollTo().performClick()
        assertTrue(finished)
    }
    @Test fun connectionChoicesOpenTheirOwnSetupWithoutFinishingTheTour() {
        val opened = mutableListOf<Int>()
        var finished = false
        rule.activity.getSharedPreferences("public_welcome", Context.MODE_PRIVATE).edit().putInt("chapter", 3).commit()
        rule.setContent { MeowmbaTheme {
            PublicWelcomeTutorial({ finished = true }, {}, {}, {}, {}, {}, {}, onOpenWelcomeConnection = { opened += it })
        } }
        rule.onNodeWithText("Open notification access").performScrollTo().performClick()
        rule.onNodeWithText("Your R08 smart ring").performScrollTo().performClick()
        rule.onNodeWithText("Open Smart Ring settings").performScrollTo().performClick()
        rule.onNodeWithText("Voice & camera").performScrollTo().performClick()
        rule.onNodeWithText("Open voice settings").performScrollTo().performClick()
        assertEquals(listOf(0, 1, 2), opened)
        assertFalse(finished)
    }
    @Test fun systemHomeChooserRequiresAnActualAndroidChoice() {
        val role = rule.activity.getSystemService(RoleManager::class.java)
        shadowOf(role).addAvailableRole(RoleManager.ROLE_HOME)
        var finished = false
        rule.setContent { MeowmbaTheme { PublicWelcomeTutorial({ finished = true }, {}, {}, {}, {}, {}, {}) } }
        rule.onNodeWithText("Choose Meow as home screen").performScrollTo().performClick()
        assertEquals("android.app.role.action.REQUEST_ROLE", shadowOf(rule.activity).nextStartedActivity.action)
        assertFalse(finished)
        rule.onNodeWithText("Not now").assertExists()
    }
    @Test fun optionalAiExplainsAccountsAndOpensOnlyAfterTheUserChooses() {
        var modelsOpened = 0
        var included = 0
        rule.setContent { MeowmbaTheme { PublicWelcomeTutorial({}, { modelsOpened++ }, {}, {}, {}, {}, {}, onUseIncludedAi = { included++ }) } }
        rule.onNodeWithText("Not now").performScrollTo().performClick()
        rule.onNodeWithText("OpenRouter free router").performScrollTo().performClick()
        rule.onNodeWithText("OpenRouter’s free router uses online models. You need an OpenRouter account, an API key and internet. Availability and limits can change.").assertExists()
        assertEquals(0, modelsOpened)
        rule.onNodeWithText("Open AI & models").performScrollTo().performClick()
        assertEquals(1, modelsOpened)
        rule.onNodeWithText("Keep exploring first").performScrollTo().performClick()
        rule.onNodeWithText("This feels like me").assertExists()
        assertEquals("Continuing after model setup must preserve the chosen provider", 0, included)
    }
    @Test fun confirmingThePreviewSavesItsDefaultsInTheCorrectOrder() {
        var savedStyle = AvatarStyle.SIGNAL
        var savedAnimal = AvatarAnimal.NONE
        var background: BackgroundSelection? = null
        var included = 0
        rule.setContent { MeowmbaTheme { PublicWelcomeTutorial({}, {}, {}, {},
            { savedStyle = it }, { savedAnimal = it; savedStyle = AvatarStyle.LUMEN }, { background = it }, { included++ }) } }
        rule.onNodeWithText("Not now").performScrollTo().performClick()
        rule.onNodeWithText("Start with included AI").performScrollTo().performClick()
        assertEquals(1, included)
        rule.onNodeWithText("This feels like me").performScrollTo().performClick()
        assertEquals(AvatarStyle.LUMEN_CAT, savedStyle)
        assertEquals(AvatarAnimal.CAT, savedAnimal)
        assertEquals(BackgroundAnimation.AURORA.id, background?.value)
    }
    @Test fun animalChoiceKeepsPreviewAndPersistedAvatarInAgreement() {
        var savedStyle = AvatarStyle.LUMEN_CAT
        rule.setContent { MeowmbaTheme { PublicWelcomeTutorial({}, {}, {}, {},
            { savedStyle = it }, { savedStyle = AvatarStyle.LUMEN }, {}) } }
        rule.onNodeWithText("Not now").performScrollTo().performClick()
        rule.onNodeWithText("Start with included AI").performScrollTo().performClick()
        rule.onNodeWithText("Jarvis Orb").performScrollTo().performClick()
        rule.onNodeWithText("Owl").performScrollTo().performClick()
        assertEquals(AvatarStyle.LUMEN, savedStyle)
        rule.onNodeWithText("This feels like me").performScrollTo().performClick()
        assertEquals(AvatarStyle.LUMEN, savedStyle)
    }
}
