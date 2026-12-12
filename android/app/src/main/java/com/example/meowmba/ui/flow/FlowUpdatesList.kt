package com.example.meowmba.ui.flow

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.meowmba.core.flow.sources.FlowUpdates
import java.util.Locale

/** Important notifications Meow picked out, with what is left counted in one quiet line. */
@Composable
internal fun FlowUpdatesList(result: FlowUpdates.Result, maxRows: Int, onOpen: (FlowUpdates.Update) -> Unit,
    onDismiss: (FlowUpdates.Update) -> Unit) {
    val c = LocalFlowColors.current
    var explained by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth().padding(top = 18.dp).testTag("flow_updates")) {
        BasicText("UPDATES", Modifier.padding(bottom = 4.dp), style = FlowType.label.copy(color = c.ink2))
        result.updates.take(maxRows).forEach { update ->
            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).testTag("flow_update_" + update.notificationKey)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Column(Modifier.weight(1f).clickable(onClickLabel = "Why am I seeing this?") {
                        explained = update.notificationKey.takeIf { it != explained }
                    }) {
                        BasicText("${update.reason.label} · ${update.appLabel}".uppercase(Locale.ROOT),
                            maxLines = 1, overflow = TextOverflow.Ellipsis, style = FlowType.held.copy(color = c.accent))
                        BasicText(listOf(update.sender, update.text).filter { it.isNotBlank() }.joinToString(": "),
                            maxLines = 1, overflow = TextOverflow.Ellipsis, style = FlowType.itemDetail.copy(color = c.ink))
                    }
                    FlowLink("Open", c.ink) { onOpen(update) }
                    FlowLink("Dismiss", c.ink2) { onDismiss(update) }
                }
                if (explained == update.notificationKey) {
                    BasicText(update.why + " Tap Dismiss to hide it here; the notification itself is untouched.",
                        Modifier.padding(top = 2.dp), style = FlowType.itemDetail.copy(color = c.ink2))
                }
            }
        }
        val uncounted = result.others + (result.updates.size - maxRows).coerceAtLeast(0)
        if (uncounted > 0) BasicText(
            if (uncounted == 1) "1 other notification, nothing urgent" else "$uncounted other notifications, nothing urgent",
            Modifier.padding(top = 2.dp).testTag("flow_updates_others"), style = FlowType.itemDetail.copy(color = c.ink2))
    }
}
