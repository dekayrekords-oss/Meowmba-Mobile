package com.example.meowmba.ui.flow

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.example.meowmba.core.flow.FlowComments
import com.example.meowmba.core.flow.FlowItem
import com.example.meowmba.core.flow.Intention
import com.example.meowmba.core.flow.IntentionStatus
import com.example.meowmba.core.flow.watch.EntryCopy
import com.example.meowmba.core.flow.watch.EntryKind
import com.example.meowmba.core.flow.watch.FlowEntry
import com.example.meowmba.core.flow.watch.appNotice
import com.example.meowmba.core.flow.watch.FlowWatchCenter
import com.example.meowmba.core.flow.watch.KeepInMind
import com.example.meowmba.core.flow.watch.SourceRef
import com.example.meowmba.core.flow.watch.Topic
import com.example.meowmba.core.flow.watch.WatchOrigin
import com.example.meowmba.core.flow.watch.Watch
import com.example.meowmba.core.flow.watch.WatchStatus
import java.time.ZoneId
import java.util.Locale

/**
 * Everything an entry's details show, built only from what is already saved. No source is read
 * to draw it, so it opens the same after a restart or while a source is unreachable.
 */
data class FlowDetailModel(
    val key: String,
    val label: String,
    val title: String,
    val summary: String?,
    val sections: List<Section>,
    val sources: List<SourceRef>,
    val related: List<Related>,
    val actions: List<Action>,
) {
    data class Section(val heading: String, val lines: List<String>, val bullets: Boolean = false)
    data class Related(val key: String, val title: String, val meta: String)
    data class Action(val id: String, val label: String, val primary: Boolean = false)

    companion object {
        const val ENTRY = "entry:"
        const val ITEM = "item:"
        const val A_OPEN_SOURCE = "open_source"
        const val A_RESOLVED = "resolved"
        const val A_LATER = "later"
        const val A_STOP = "stop"
        const val A_RESUME = "resume"
        const val A_DISMISS = "dismiss"
        const val A_SAME = "same"
        const val A_DIFFERENT = "different"
        const val A_PRIMARY = "primary"
        const val A_COMMENT = "comment"
        const val A_IGNORE = "ignore"
        const val A_MEMORY = "memory"
        const val A_MUTE_APP = "mute_app_type"
        const val A_MUTE_SENDER = "mute_sender"
        const val A_MUTE_TOPIC = "mute_topic"
    }
}

object FlowDetails {
    private val GENERIC_REASONS = setOf(
        "It affects who can get into one of your accounts.",
        "It affects money you owe or expect.",
        "It is about money coming to you.",
        "It is about money you may need to pay.",
        "It can change a trip you have planned.",
        "It is about your health.",
        "It has a date attached.",
        "It looked worth knowing.",
    )

    /** A saved proactive update. Sections with nothing in them are left out. */
    fun forEntry(bundle: FlowWatchCenter.Bundle, now: Long, zone: ZoneId = ZoneId.systemDefault()): FlowDetailModel? {
        val e = bundle.entry ?: return null
        val copy = EntryCopy(e.detail.zone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: zone)
        val d = e.detail
        val w = bundle.watch
        val sections = buildList {
            val changeLines = buildList {
                if (d.whatChanged.isNotBlank()) add(d.whatChanged)
                d.priorState?.takeIf { it.isNotBlank() }?.let(::add)
            }
            if (changeLines.isNotEmpty()) add(FlowDetailModel.Section("What changed", changeLines))
            d.whyItMatters?.takeIf { it.isNotBlank() && it !in GENERIC_REASONS }?.let {
                add(FlowDetailModel.Section("Why it matters", listOf(it)))
            }
            val showVerified = d.verified.size > 1 || d.verified.any {
                it.contains("disregard", ignoreCase = true) ||
                    it.contains("reported the same", ignoreCase = true) ||
                    it.contains("last verified", ignoreCase = true)
            }
            if (showVerified) add(FlowDetailModel.Section("Verified", d.verified, bullets = true))
            val meaningfulUnverified = d.unverified.filterNot { it == "Anything beyond what the notice itself says." }
            if (meaningfulUnverified.isNotEmpty()) add(FlowDetailModel.Section("Not verified", meaningfulUnverified, bullets = true))
            val meaningfulDates = d.dates.filterNot { it.label == "Notice issued" || it.label == "Checked" }
            if (meaningfulDates.isNotEmpty()) {
                val dateLines = meaningfulDates.map { f ->
                    "${f.label}: ${copy.dateText(f.at, f.hasTime, now)}" + (f.note?.let { " ($it)" } ?: "")
                } + listOfNotNull(d.zone?.takeIf { it != zone.id }?.let { "Times are in $it." })
                add(FlowDetailModel.Section("Dates", dateLines, bullets = true))
            }
            val nextLines = listOfNotNull(d.question?.takeIf { it.isNotBlank() }, d.nextStep?.takeIf { it.isNotBlank() })
            if (nextLines.isNotEmpty()) add(FlowDetailModel.Section("Next step", nextLines))
            watchSection(w, copy, now, e.kind)?.let(::add)
            e.heldReason?.takeIf {
                !e.notify &&
                    it != com.example.meowmba.core.flow.watch.FlowNotifyGate.ON_SCREEN &&
                    !it.contains("already in your notifications")
            }?.let { add(FlowDetailModel.Section("Notification", listOf(it.removePrefix("Held: ").replaceFirstChar(Char::uppercase)))) }
        }
        val active = w?.status == WatchStatus.ACTIVE
        val canResume = w?.status == WatchStatus.STOPPED && w.stoppedBy == null
        val actions = buildList {
            if (d.sources.any { it.link != null || it.notificationKey != null || it.packageName != null })
                add(FlowDetailModel.Action(FlowDetailModel.A_OPEN_SOURCE, "Open the source", primary = true))
            if (bundle.possibleSame != null && w?.possibleSameAs != null) {
                add(FlowDetailModel.Action(FlowDetailModel.A_SAME, "Same thing")); add(FlowDetailModel.Action(FlowDetailModel.A_DIFFERENT, "Different"))
            }
            if (canResume) add(FlowDetailModel.Action(FlowDetailModel.A_RESUME, "Resume watching", primary = true))
            if (active) add(FlowDetailModel.Action(FlowDetailModel.A_RESOLVED, "Resolved"))
            if (active) add(FlowDetailModel.Action(FlowDetailModel.A_STOP, "Stop watching"))
            e.appNotice()?.let { add(FlowDetailModel.Action(FlowDetailModel.A_MUTE_APP, it.action)) }
            if (w != null && w.origin == WatchOrigin.INFERRED && w.stoppedBy == null) {
                if (w.entityName.isNotBlank()) add(FlowDetailModel.Action(FlowDetailModel.A_MUTE_SENDER, "Stop updates from ${w.entityName}"))
                if (e.topic != Topic.OTHER && e.topic != Topic.WATCHED)
                    add(FlowDetailModel.Action(FlowDetailModel.A_MUTE_TOPIC, "Stop all ${e.topic.label.lowercase(Locale.ROOT)} updates"))
            }
            // Later and Dismiss stay on the entry's own row, just above.
        }
        return FlowDetailModel(
            key = FlowDetailModel.ENTRY + e.id,
            label = (e.kind.label + " · " + e.topic.label + " · " + e.urgency.label).uppercase(Locale.ROOT),
            title = e.title, summary = e.summary, sections = sections, sources = d.sources,
            related = bundle.related.map { related(it, copy) }, actions = actions,
        )
    }

    /**
     * An existing Flow item (goal, intention, reminder, message…), including ones saved before
     * this page existed: it shows whatever was stored for it.
     */
    fun forIntention(i: Intention, item: FlowItem?, bundle: FlowWatchCenter.Bundle?, now: Long,
                     zone: ZoneId = ZoneId.systemDefault()): FlowDetailModel {
        val copy = EntryCopy(zone)
        val words = i.facts[KeepInMind.FACT_TEXT]?.takeIf { it.isNotBlank() && it != i.text }
        val kept = i.facts[KeepInMind.FACT_OP] != null
        val sections = buildList {
            words?.let { add(FlowDetailModel.Section("Your words", listOf("“$it”"))) }
            val why = item?.because?.takeIf { it.isNotBlank() } ?: i.source.takeIf { it.isNotBlank() }?.let { "You ${it.removePrefix("you ").removePrefix("You ")}." }
            if (why != null && (item == null || why != item.because)) {
                add(FlowDetailModel.Section("Why it's here", listOf(why)))
            }
            add(FlowDetailModel.Section("Dates", buildList {
                add("Saved: ${copy.stamp(i.createdAt)}")
                i.dueAt?.let { add("Due: ${copy.dateText(it, true, now)}") }
                i.snoozedUntil?.takeIf { i.status == IntentionStatus.SNOOZED && it > now }?.let { add("Set aside until ${copy.dateText(it, true, now)}") }
            }, bullets = true))
            i.placeHint?.takeIf { it.isNotBlank() }?.let { add(FlowDetailModel.Section("Where", listOf(it))) }
            if (i.waitingPeople.isNotEmpty()) add(FlowDetailModel.Section("Waiting on this", listOf(i.waitingPeople.joinToString(", "))))
            i.facts[FlowComments.TEXT]?.takeIf { it.isNotBlank() }?.let { add(FlowDetailModel.Section("Your comment", listOf(it))) }
            item?.heldReason?.let { add(FlowDetailModel.Section("Notification", listOf(it.removePrefix("Held: ").replaceFirstChar(Char::uppercase)))) }
            if (kept) add(FlowDetailModel.Section("Saved in", listOf(when (bundle?.keep?.state) {
                KeepInMind.OpState.DONE, null -> "Flow & Memory — Meow can recall this in later conversations."
                KeepInMind.OpState.FLOW_ONLY -> "Flow only — memory saving was paused when you kept this."
                KeepInMind.OpState.PENDING -> "Flow (finishing memory save on the next check)."
            })))
            watchSection(bundle?.watch, copy, now)?.let(::add)
            if (i.status != IntentionStatus.OPEN) add(FlowDetailModel.Section("Status", listOf(when (i.status) {
                IntentionStatus.SNOOZED -> "Set aside for later."
                IntentionStatus.DONE -> "Done."
                IntentionStatus.DROPPED -> "Dropped."
                IntentionStatus.IGNORED -> "Ignored. Bring it back from Adjust."
                IntentionStatus.OPEN -> ""
            })))
        }
        // The entry's own row keeps its existing actions (primary, Later, Comment, Ignore); only the new ones go here.
        val actions = buildList {
            i.appNotice()?.let { add(FlowDetailModel.Action(FlowDetailModel.A_MUTE_APP, it.action)) }
            if (bundle?.keep?.state == KeepInMind.OpState.FLOW_ONLY) add(FlowDetailModel.Action(FlowDetailModel.A_MEMORY, "Save to memory too"))
            if (bundle?.watch?.status == WatchStatus.ACTIVE) add(FlowDetailModel.Action(FlowDetailModel.A_STOP, "Stop watching"))
            if (bundle?.watch?.status == WatchStatus.STOPPED && bundle.watch.stoppedBy == null)
                add(FlowDetailModel.Action(FlowDetailModel.A_RESUME, "Resume watching", primary = true))
        }
        return FlowDetailModel(
            key = FlowDetailModel.ITEM + i.id,
            label = ((item?.let { kindLabel(it) } ?: i.kind.name.lowercase(Locale.ROOT).replaceFirstChar(Char::uppercase)) +
                (item?.let { " · " + it.urgency.label } ?: "")).uppercase(Locale.ROOT),
            title = i.text, summary = item?.because?.takeIf { it.isNotBlank() },
            sections = sections, sources = emptyList(),
            related = bundle?.related.orEmpty().map { related(it, copy) }, actions = actions,
        )
    }

    private fun related(e: FlowEntry, copy: EntryCopy) =
        FlowDetailModel.Related(FlowDetailModel.ENTRY + e.id, e.title, e.kind.label + " · " + copy.stamp(e.createdAt))

    private fun watchSection(w: Watch?, copy: EntryCopy, now: Long, entryKind: EntryKind? = null): FlowDetailModel.Section? {
        w ?: return null
        val lines = when (w.status) {
            WatchStatus.ACTIVE -> buildList {
                w.nextCheckAt?.let { add("Watching · next check ${copy.dateText(it, true, now)}.") }
                    ?: if (w.keywords.isNotEmpty() || w.openQuestion != null) add("Watching for changes.") else Unit
                if (w.keywords.isNotEmpty()) add("Looking for: ${w.keywords.joinToString(", ")}.")
                w.staleSince?.let { add("Sources unreadable since ${copy.stamp(it)}.") }
            }
            WatchStatus.RESOLVED -> if (entryKind == EntryKind.RESOLUTION) emptyList() else listOf("Resolved.")
            WatchStatus.STOPPED -> listOf(
                if (w.stoppedBy == null) "Paused · won't check until you resume." else "Stopped."
            )
        }
        if (lines.isEmpty()) return null
        return FlowDetailModel.Section("Follow-up", lines, bullets = lines.size > 1)
    }
}

/**
 * An entry's full details, opened in place under the entry like a thread that unfolds: a line runs
 * down the left (Flow's own "bus line"), each section is a stop on it, and tapping the line folds
 * the details away again. The feed around it stays where it was.
 *
 * Text scales with the system font size and can be selected; every source is a real tap target.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FlowDetailDropDown(
    model: FlowDetailModel, onCollapse: () -> Unit, onAction: (FlowDetailModel.Action) -> Unit,
    onSource: (SourceRef) -> Unit, onRelated: (FlowDetailModel.Related) -> Unit,
    /** False while the saved details are still being read. */
    ready: Boolean = true,
) {
    val c = LocalFlowColors.current
    val bringIntoView = remember { BringIntoViewRequester() }
    var placed by remember(ready) { mutableStateOf<Rect?>(null) }
    val streamHeight = LocalFlowStreamHeight.current?.let { with(androidx.compose.ui.platform.LocalDensity.current) { it.toPx() } }
    // Once the details are in, scroll so the entry's own title leads and its details follow: the entry
    // sits just above this panel in the same column, so the area to show starts that far above it. Asking
    // for exactly one screen of it lines the title up with the top, wherever the stream was.
    LaunchedEffect(model.key, ready, placed != null) {
        val area = placed
        if (ready && area != null) runCatching {
            bringIntoView.bringIntoView(if (streamHeight != null) area.copy(bottom = area.top + streamHeight) else area)
        }
    }
    Box(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp).bringIntoViewRequester(bringIntoView)
        .onGloballyPositioned { c -> if (placed == null && c.size.height > 0) placed = Rect(0f, -c.positionInParent().y, c.size.width.toFloat(), c.size.height.toFloat()) }
        .testTag("flow_detail").semantics { paneTitle = "Details" }) {
        Column(Modifier.fillMaxWidth()
            .drawBehind {
                // The line: from just under the entry to the last stop, then a short turn in, as the spine does.
                val x = BUS_X.toPx(); val bottom = size.height - 14.dp.toPx()
                drawLine(c.ink, Offset(x, 0f), Offset(x, bottom), 1.5.dp.toPx())
                drawLine(c.ink, Offset(x, bottom), Offset(x + 9.dp.toPx(), bottom), 1.5.dp.toPx())
            }
            .padding(start = BUS_INDENT)) {
            SelectionContainer {
                Column(Modifier.fillMaxWidth()) {
                    val copy = remember { EntryCopy() }
                    model.sections.forEach { section ->
                        Stop(section.heading)
                        section.lines.filter { it.isNotBlank() }.forEach { line ->
                            BasicText(if (section.bullets) "·  $line" else line, Modifier.padding(top = 3.dp),
                                style = FlowType.itemDetail.copy(color = c.ink))
                        }
                    }
                    if (model.sources.isNotEmpty()) {
                        Stop("Sources")
                        model.sources.forEachIndexed { index, source ->
                            Column(Modifier.fillMaxWidth().padding(top = 4.dp).testTag("flow_detail_source_$index")) {
                                val header = source.issuedAt?.let { "${source.label} · ${copy.stamp(it)}" } ?: source.label
                                BasicText(header, style = FlowType.itemTitle.copy(color = c.ink))
                                source.quote?.takeIf { it.isNotBlank() }?.let { quote ->
                                    Box(Modifier.padding(top = 4.dp).drawBehind {
                                        drawLine(c.rule, Offset(0f, 2.dp.toPx()), Offset(0f, size.height - 2.dp.toPx()), 2.dp.toPx())
                                    }.padding(start = 10.dp)) {
                                        BasicText("“$quote”", style = FlowType.itemDetail.copy(color = c.ink2))
                                    }
                                }
                                source.link?.let { BasicText(it, Modifier.padding(top = 3.dp), style = FlowType.itemDetail.copy(color = c.ink2)) }
                                if (source.link != null) {
                                    FlowLink("Open link", c.ink) { onSource(source) }
                                } else if (model.sources.size > 1 && (source.notificationKey != null || source.packageName != null)) {
                                    FlowLink("Open in the app", c.ink) { onSource(source) }
                                }
                            }
                        }
                    }
                }
            }
            if (model.related.isNotEmpty()) {
                Stop("Earlier and related")
                model.related.forEach { r ->
                    Column(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .clickable(role = Role.Button, onClickLabel = "Show this update") { onRelated(r) }
                        .ruleBelow(c.rule, 1.dp).padding(vertical = 8.dp).testTag("flow_detail_related_" + r.key)) {
                        BasicText(r.title, style = FlowType.itemTitle.copy(color = c.ink))
                        BasicText(r.meta, style = FlowType.itemDetail.copy(color = c.ink2))
                    }
                }
            }
            if (!ready) BasicText("Opening…", Modifier.padding(top = 10.dp), style = FlowType.itemDetail.copy(color = c.ink2))
            val primaryActions = model.actions.filter {
                it.id != FlowDetailModel.A_MUTE_APP && it.id != FlowDetailModel.A_MUTE_SENDER && it.id != FlowDetailModel.A_MUTE_TOPIC
            }
            val muteActions = model.actions.filter {
                it.id == FlowDetailModel.A_MUTE_APP || it.id == FlowDetailModel.A_MUTE_SENDER || it.id == FlowDetailModel.A_MUTE_TOPIC
            }
            FlowRow(Modifier.fillMaxWidth().padding(top = 8.dp).testTag("flow_detail_actions"),
                horizontalArrangement = Arrangement.spacedBy(18.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                primaryActions.forEach { action ->
                    Box(Modifier.testTag("flow_detail_action_" + action.id).align(Alignment.CenterVertically)) {
                        if (action.primary) FlowButton(action.label, c.ink, c.paper) { onAction(action) }
                        else FlowLink(action.label, c.ink) { onAction(action) }
                    }
                }
                Box(Modifier.testTag("flow_detail_hide").align(Alignment.CenterVertically)) { FlowLink("Hide details", c.ink2, onCollapse) }
            }
            if (muteActions.isNotEmpty()) {
                Column(Modifier.fillMaxWidth().padding(top = 8.dp).drawBehind {
                    drawLine(c.rule, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx())
                }.padding(top = 8.dp).testTag("flow_detail_mute_actions")) {
                    BasicText("LESS LIKE THIS", style = FlowType.held.copy(color = c.ink2))
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(18.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        muteActions.forEach { action ->
                            Box(Modifier.testTag("flow_detail_action_" + action.id).align(Alignment.CenterVertically)) {
                                FlowLink(action.label, c.ink2) { onAction(action) }
                            }
                        }
                    }
                }
            }
        }
        // The line itself folds the details away, as a thread line does.
        Box(Modifier.matchParentSize()) {
            Box(Modifier.fillMaxHeight().width(BUS_INDENT - 2.dp)
                .clickable(role = Role.Button, onClickLabel = "Hide details", onClick = onCollapse)
                .semantics { contentDescription = "Hide details" }.testTag("flow_detail_line"))
        }
    }
}

/** A section heading as a stop on the line. */
@Composable
private fun Stop(heading: String) {
    val c = LocalFlowColors.current
    Box(Modifier.padding(top = 12.dp, bottom = 2.dp)) {
        Box(Modifier.offset(x = BUS_X - BUS_INDENT - FlowDims.dotSize / 2, y = 3.5.dp).size(FlowDims.dotSize).clip(CircleShape).background(c.ink))
        BasicText(heading.uppercase(Locale.ROOT), Modifier.semantics { heading() }, style = FlowType.label.copy(color = c.ink2))
    }
}

private val BUS_X = 5.dp
private val BUS_INDENT = 22.dp
