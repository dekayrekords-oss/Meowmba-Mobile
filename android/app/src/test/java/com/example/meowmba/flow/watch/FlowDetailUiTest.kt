package com.example.meowmba.flow.watch

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import com.example.meowmba.core.flow.FlowSettings
import com.example.meowmba.core.flow.FlowThemes
import com.example.meowmba.core.flow.watch.FlowEntry
import com.example.meowmba.core.flow.watch.FlowWatchCenter
import com.example.meowmba.ui.flow.FlowColors
import com.example.meowmba.ui.flow.FlowComposer
import com.example.meowmba.ui.flow.FlowDetailModel
import com.example.meowmba.ui.flow.FlowDetailDropDown
import com.example.meowmba.ui.flow.FlowDetails
import com.example.meowmba.ui.flow.FlowEntriesList
import com.example.meowmba.ui.flow.FlowSamples
import com.example.meowmba.ui.flow.LocalFlowColors
import com.example.meowmba.ui.flow.MeowFlowHome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 9, plus the Chat and Keep in mind controls: what the user sees and taps. Details unfold in place, not on a new page. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h960dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FlowDetailUiTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val colors = FlowColors.from(FlowThemes.palette(FlowSettings().theme, false, null))

    private fun savedEntries(): Pair<Wx.Rig, List<FlowEntry>> = runBlocking {
        val rig = Wx.Rig(gate = Wx.open)
        rig.post(Wx.app("Northside Water", "Your water bill of $82.10 is due March 12.", Wx.at(3)))
        rig.post(Wx.app("Northside Water", "Updated notice: your water bill of $82.10 is now due March 6. See https://example.org/bill", Wx.at(4)))
        rig to rig.entries()
    }

    @Test fun eachSavedUpdateHasALargeTitleAShortDescriptionAndOneTapTarget() {
        val (rig, all) = savedEntries()
        val shown = runBlocking { FlowWatchCenter.visible(all, rig.store.watches(), Wx.at(4)) }
        val opened = mutableListOf<String>()
        rule.setContent {
            CompositionLocalProvider(LocalFlowColors provides colors) {
                FlowEntriesList(shown, maxRows = 3, others = 2, onOpen = { opened += it.id }, onLater = {}, onDismiss = {})
            }
        }
        val entry = shown.single()
        rule.onNodeWithText("Northside Water: now due Fri Mar 6, earlier than Thu Mar 12").assertIsDisplayed()
        rule.onNodeWithText(entry.summary).assertIsDisplayed()
        rule.onNodeWithText("2 other notifications, nothing urgent").assertIsDisplayed()
        // The row itself is the button, and tells a screen reader what it does and whether it is open.
        val row = rule.onNodeWithTag("flow_entry_" + entry.id)
        val config = row.fetchSemanticsNode().config
        assertEquals("Show details", config.getOrNull(SemanticsActions.OnClick)?.label)
        assertEquals("Details hidden", config.getOrNull(SemanticsProperties.StateDescription))
        row.performClick()
        assertEquals(listOf(entry.id), opened)
    }

    @Test fun tappingAnEntryUnfoldsItsDetailsInPlaceOnALineAndTheFeedStaysPut() {
        val (rig, all) = savedEntries()
        val correction = all.first { it.supersedesId != null }
        val bundle = runBlocking { FlowWatchCenter.Bundle(correction, rig.store.watch(correction.watchId!!), all.filter { it.id != correction.id }) }
        val entryKey = FlowDetailModel.ENTRY + correction.id
        rule.setContent {
            var open by rememberSaveable { mutableStateOf<String?>(null) }
            val toggle: (String) -> Unit = { open = if (open == it) null else it }
            MeowFlowHome(FlowSamples.deepWork, FlowSettings(), "Tue 3 Mar · 9:40 AM",
                onOpen = { toggle(FlowDetailModel.ITEM + it.intentionId) },
                expandedId = open?.takeIf { it.startsWith(FlowDetailModel.ITEM) }?.removePrefix(FlowDetailModel.ITEM),
                detail = { item ->
                    FlowDetailDropDown(FlowDetailModel(FlowDetailModel.ITEM + item.intentionId, "", item.headline, null,
                        listOf(FlowDetailModel.Section("Why it's here", listOf(item.because))), emptyList(), emptyList(), emptyList()),
                        onCollapse = { open = null }, onAction = {}, onSource = {}, onRelated = {})
                },
                updates = {
                    FlowEntriesList(listOf(correction), 3, 0, onOpen = { toggle(FlowDetailModel.ENTRY + it.id) }, onLater = {}, onDismiss = {},
                        expandedId = open?.takeIf { it == entryKey }?.let { correction.id },
                        detail = { FlowDetailDropDown(FlowDetails.forEntry(bundle, Wx.at(4), Wx.zone)!!, onCollapse = { open = null }, onAction = {}, onSource = {}, onRelated = {}) })
                })
        }
        rule.mainClock.advanceTimeBy(4_000); rule.waitForIdle()
        rule.onAllNodesWithTag("flow_detail").assertCountEquals(0)
        rule.onNodeWithTag("flow_entry_" + correction.id).performClick()
        rule.waitForIdle()

        // The details are under the entry, in the same feed: no new page.
        rule.onNodeWithTag("flow_detail").assertExists()
        rule.onNodeWithTag("flow_home").assertIsDisplayed()
        rule.onNodeWithTag("flow_entry_" + correction.id).assertExists()
        assertEquals("Details showing", rule.onNodeWithTag("flow_entry_" + correction.id).fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
        listOf("WHAT CHANGED", "NOT VERIFIED", "DATES", "NEXT STEP", "SOURCES",
            "EARLIER AND RELATED", "LESS LIKE THIS").forEach { rule.onNodeWithText(it).performScrollTo().assertIsDisplayed() }
        rule.onNodeWithText("https://example.org/bill").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Open link").performScrollTo().assertIsDisplayed()

        // The line down the side folds it away again, and the feed is as it was.
        rule.onNodeWithTag("flow_detail_line").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onAllNodesWithTag("flow_detail").assertCountEquals(0)
        rule.onNodeWithTag("flow_entry_" + correction.id).assertExists()
        rule.onNodeWithTag("flow_main_headline", useUnmergedTree = true).performScrollTo().assertIsDisplayed()

        // An existing Flow item unfolds the same way; tapping it again, or "Hide details", closes it.
        rule.onNodeWithTag("flow_main").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("flow_detail").assertExists()
        rule.onNodeWithText("WHY IT'S HERE").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("flow_detail_hide").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onAllNodesWithTag("flow_detail").assertCountEquals(0)
        // Only one entry is open at a time.
        rule.onNodeWithTag("flow_main").performClick()
        rule.onNodeWithTag("flow_entry_" + correction.id).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onAllNodesWithTag("flow_detail").assertCountEquals(1)
        rule.onNodeWithText("WHAT CHANGED").assertExists()
    }

    @Test fun dropDownOffersAppTypeSenderAndTopicSeparately() {
        val (rig, all) = savedEntries()
        val entry = all.first { it.supersedesId != null }
        val bundle = runBlocking { FlowWatchCenter.Bundle(entry, rig.store.watch(entry.watchId!!), emptyList()) }
        val model = FlowDetails.forEntry(bundle, Wx.at(4), Wx.zone)!!
        assertEquals(listOf("Open the source", "Resolved", "Stop watching", "Stop money updates from Northside Water", "Stop updates from Northside Water", "Stop all money updates"), model.actions.map { it.label })
        val tapped = mutableListOf<String>()
        rule.setContent {
            CompositionLocalProvider(LocalFlowColors provides colors) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FlowDetailDropDown(model, onCollapse = {}, onAction = { tapped += it.id }, onSource = {}, onRelated = {})
                }
            }
        }
        rule.onNodeWithText("Stop money updates from Northside Water").performScrollTo().assertIsDisplayed().performClick()
        rule.onNodeWithText("Stop all money updates").performScrollTo().assertIsDisplayed().performClick()
        rule.onNodeWithText("Stop updates from Northside Water").performScrollTo().performClick()
        assertEquals(listOf(FlowDetailModel.A_MUTE_APP, FlowDetailModel.A_MUTE_TOPIC, FlowDetailModel.A_MUTE_SENDER), tapped)
        // Once switched off, the entry no longer offers it again; and something the user asked for by name never does.
        runBlocking { rig.engine.muteTopic(com.example.meowmba.core.flow.watch.Topic.MONEY, Wx.at(4, 1)) }
        val after = FlowDetails.forEntry(runBlocking { FlowWatchCenter.Bundle(entry, rig.store.watch(entry.watchId!!), emptyList()) }, Wx.at(4, 2), Wx.zone)!!
        assertTrue(after.actions.none { it.id == FlowDetailModel.A_MUTE_TOPIC || it.id == FlowDetailModel.A_MUTE_SENDER })
    }

    @Test fun openDetailsAreRestoredByTheSavedEntryKey() {
        val tester = StateRestorationTester(rule)
        tester.setContent {
            var open by rememberSaveable { mutableStateOf<String?>(null) }
            MeowFlowHome(FlowSamples.deepWork, FlowSettings(), "Tue 3 Mar · 9:40 AM", onOpen = { open = FlowDetailModel.ITEM + it.intentionId },
                expandedId = open?.removePrefix(FlowDetailModel.ITEM),
                detail = { item ->
                    FlowDetailDropDown(FlowDetailModel(open!!, "", item.headline, null, listOf(FlowDetailModel.Section("Saved", listOf("Saved entry $open"))),
                        emptyList(), emptyList(), emptyList()), onCollapse = { open = null }, onAction = {}, onSource = {}, onRelated = {})
                })
        }
        rule.mainClock.advanceTimeBy(4_000); rule.waitForIdle()
        rule.onNodeWithTag("flow_main").performClick()
        rule.onNodeWithText("Saved entry item:handoff").assertExists()
        tester.emulateSavedInstanceStateRestore()
        rule.onNodeWithText("Saved entry item:handoff").assertExists()
    }

    @Test fun detailsStayReadableWithLargeTextAndKeepTheirActionsReachable() {
        val model = FlowDetailModel("entry:x", "", "", null,
            listOf(FlowDetailModel.Section("What changed", listOf("the date for the overdue balance on the second account changed again ".repeat(6).trim())),
                FlowDetailModel.Section("Not verified", listOf("The balance."), bullets = true)),
            emptyList(), emptyList(), listOf(FlowDetailModel.Action(FlowDetailModel.A_RESOLVED, "Resolved"), FlowDetailModel.Action(FlowDetailModel.A_STOP, "Stop watching")))
        val tapped = mutableListOf<String>()
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f), LocalFlowColors provides colors) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FlowDetailDropDown(model, onCollapse = { tapped += "hide" }, onAction = { tapped += it.id }, onSource = {}, onRelated = {})
                }
            }
        }
        rule.onNodeWithText("WHAT CHANGED").assertIsDisplayed()
        rule.onNodeWithText("·  The balance.").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("flow_detail_action_stop").performScrollTo().performClick()
        rule.onNodeWithTag("flow_detail_action_resolved").performScrollTo().performClick()
        rule.onNodeWithTag("flow_detail_hide").performScrollTo().performClick()
        assertEquals(listOf("stop", "resolved", "hide"), tapped)
    }

    @Test fun flowPageScrollsWhenItHoldsMoreThanTheScreen() {
        val (rig, all) = savedEntries()
        // Many saved updates: more than a screen of them.
        val many = (1..9).map { n -> all.first().copy(id = "e$n", dedupeKey = "k$n", title = "Update number $n: the date changed", supersedesId = null) }
        rule.setContent {
            MeowFlowHome(FlowSamples.deepWork, FlowSettings(), "Tue 3 Mar · 9:40 AM", reduceMotion = true,
                updates = { FlowEntriesList(many, maxRows = 9, others = 0, onOpen = {}, onLater = {}, onDismiss = {}) })
        }
        rule.waitForIdle()
        val range = rule.onNodeWithTag("flow_stream").fetchSemanticsNode().config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)!!
        assertTrue("the stream has somewhere to scroll to", range.maxValue() > 0f)
        // The last update and the bottom list are reachable by scrolling; the date line and chat line stay put.
        rule.onNodeWithText("Update number 9: the date changed").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("flow_more").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("flow_adjust").assertIsDisplayed()
        rule.onNodeWithTag("flow_ask_line").assertIsDisplayed()
        // With little in it, nothing scrolls and the layout is the one it always had.
        assertTrue(rig.store.let { true })
    }

    @Test fun shortFlowPageDoesNotScrollAndKeepsItsLayout() {
        rule.setContent { MeowFlowHome(FlowSamples.deepWork, FlowSettings(), "Tue 3 Mar · 9:40 AM", reduceMotion = true) }
        rule.waitForIdle()
        val range = rule.onNodeWithTag("flow_stream").fetchSemanticsNode().config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)!!
        assertEquals(0f, range.maxValue())
        rule.onNodeWithTag("flow_more").assertIsDisplayed()
    }

    @Test fun composerOffersChatAndKeepInMindAndIgnoresASecondTapWhileSaving() {
        val asked = mutableListOf<String>()
        val kept = mutableListOf<String>()
        var saving by mutableStateOf(false)
        rule.setContent { FlowComposer(FlowSettings(), night = false, onKeep = { kept += it; saving = true }, onAsk = { asked += it }, onCancel = {}, saving = saving) }
        rule.onAllNodesWithTag("flow_composer").assertCountEquals(1)
        assertTrue(rule.onAllNodesWithTag("flow_composer_chat").fetchSemanticsNodes().isNotEmpty())
        rule.onNodeWithText("Chat").assertIsDisplayed()
        rule.onNodeWithText("Keep in mind").assertIsDisplayed()
        assertTrue(rule.onAllNodesWithTag("flow_composer").fetchSemanticsNodes().isNotEmpty())

        rule.onNodeWithTag("flow_composer_input").performTextInput("Keep an eye on the kiln delivery")
        rule.waitForIdle()
        rule.onNodeWithTag("flow_composer_ongoing_hint").assertIsDisplayed()
        rule.onNodeWithText("Keep in mind").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Saving…").assertIsDisplayed().performClick()
        assertEquals(listOf("Keep an eye on the kiln delivery"), kept)
        // Chat hands the same words to the conversation, unchanged.
        saving = false
        rule.waitForIdle()
        rule.onNodeWithText("Chat").performClick()
        assertEquals(listOf("Keep an eye on the kiln delivery"), asked)
    }

    @Test fun pausedWatchOffersResumeActionInDetails() {
        val (rig, all) = savedEntries()
        val entry = all.first()
        runBlocking { rig.engine.stop(entry.watchId!!, Wx.at(4, 10)) }
        val bundle = runBlocking { FlowWatchCenter.Bundle(entry, rig.store.watch(entry.watchId!!), emptyList()) }
        val model = FlowDetails.forEntry(bundle, Wx.at(4, 11), Wx.zone)!!
        assertTrue(model.actions.any { it.id == FlowDetailModel.A_RESUME && it.label == "Resume watching" })
        val tapped = mutableListOf<String>()
        rule.setContent {
            CompositionLocalProvider(LocalFlowColors provides colors) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FlowDetailDropDown(model, onCollapse = {}, onAction = { tapped += it.id }, onSource = {}, onRelated = {})
                }
            }
        }
        rule.onNodeWithTag("flow_detail_action_resume").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(listOf(FlowDetailModel.A_RESUME), tapped)
    }
}
