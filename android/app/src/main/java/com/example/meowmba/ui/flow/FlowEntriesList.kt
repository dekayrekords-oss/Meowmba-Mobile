package com.example.meowmba.ui.flow

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.meowmba.core.flow.Urgency
import com.example.meowmba.core.flow.watch.FlowEntry
import java.util.Locale

/**
 * Saved Flow updates, in the place the notification list used to be. Each row is a title that
 * says what changed, a short line on why it matters, and one tap target that unfolds its details
 * right under it.
 * These come from the database, so they are here on reopening whether or not the notification is.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FlowEntriesList(entries: List<FlowEntry>, maxRows: Int, others: Int, onOpen: (FlowEntry) -> Unit,
    onLater: (FlowEntry) -> Unit, onDismiss: (FlowEntry) -> Unit, onAll: (() -> Unit)? = null,
    /** The entry whose details are open, and what to draw under it. */
    expandedId: String? = null, detail: (@Composable (FlowEntry) -> Unit)? = null) {
    val c = LocalFlowColors.current
    Column(Modifier.fillMaxWidth().padding(top = 18.dp).testTag("flow_updates")) {
        BasicText("UPDATES", Modifier.fillMaxWidth().ruleBelow(c.rule, 1.dp).padding(bottom = 6.dp), style = FlowType.label.copy(color = c.ink2))
        // The open entry is always among the rows drawn, wherever it ranks.
        val rows = (listOfNotNull(entries.firstOrNull { it.id == expandedId }?.takeIf { entries.indexOf(it) >= maxRows }) + entries.take(maxRows))
        rows.forEach { entry ->
            val open = entry.id == expandedId
            Column(Modifier.fillMaxWidth().ruleBelow(c.rule, 1.dp)) {
              // One tap target for the row. The details sit outside it, so reading them never folds them away.
              Column(Modifier.fillMaxWidth().detailToggle(open) { onOpen(entry) }
                .padding(top = 10.dp).testTag("flow_entry_" + entry.id)) {
                BasicText("${entry.kind.label} · ${entry.topic.label}".uppercase(Locale.ROOT), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = FlowType.held.copy(color = if (entry.urgency == Urgency.URGENT) c.accent else c.ink2))
                // Nothing is cut short once the entry is open.
                BasicText(entry.title, Modifier.padding(top = 2.dp).testTag("flow_entry_title"), maxLines = if (open) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis, style = FlowType.itemTitle.copy(color = c.ink))
                if (entry.summary.isNotBlank() && !entry.summary.trim().equals(entry.title.trim(), true))
                    BasicText(entry.summary, Modifier.padding(top = 2.dp).testTag("flow_entry_summary"), maxLines = if (open) Int.MAX_VALUE else 2,
                        overflow = TextOverflow.Ellipsis, style = FlowType.itemDetail.copy(color = c.ink2))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    FlowLink(if (open) "Less" else "Details", c.ink) { onOpen(entry) }
                    FlowLink("Later", c.ink) { onLater(entry) }
                    FlowLink("Dismiss", c.ink2) { onDismiss(entry) }
                }
              }
              if (open) detail?.invoke(entry)
            }
        }
        val hidden = (entries.size - rows.size).coerceAtLeast(0)
        val uncounted = others + hidden
        if (uncounted > 0) BasicText(
            if (hidden > 0) "$hidden more update${if (hidden == 1) "" else "s"} saved" +
                (if (others > 0) ", and $others other notification${if (others == 1) "" else "s"}, nothing urgent" else "")
            else if (uncounted == 1) "1 other notification, nothing urgent" else "$uncounted other notifications, nothing urgent",
            Modifier.padding(top = 6.dp).testTag("flow_updates_others"), style = FlowType.itemDetail.copy(color = c.ink2))
        if (onAll != null && hidden > 0) FlowLink("All updates", c.ink, onAll)
    }
}
