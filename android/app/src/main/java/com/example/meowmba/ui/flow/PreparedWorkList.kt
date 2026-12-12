package com.example.meowmba.ui.flow

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.meowmba.core.prepared.PreparedWork
import java.text.DateFormat
import java.util.Date

/** Drafts Meow prepared while the user was away. Rows open the review sheet; nothing here sends anything. */
@Composable
internal fun PreparedWorkList(items: List<PreparedWork>, maxRows: Int, onReview: (PreparedWork) -> Unit,
    onDismiss: (PreparedWork) -> Unit, onActivity: () -> Unit) {
    val c = LocalFlowColors.current
    val fresh = items.filter { it.status == PreparedWork.Status.NEW }
    Column(Modifier.fillMaxWidth().padding(top = 18.dp).testTag("flow_prepared")) {
        Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            BasicText("MEOW PREPARED", style = FlowType.label.copy(color = c.ink2))
            FlowLink("Activity", c.ink2, onActivity)
        }
        fresh.take(maxRows).forEach { work ->
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp).testTag("flow_prepared_" + work.id),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Column(Modifier.weight(1f)) {
                    BasicText(work.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = FlowType.itemDetail.copy(color = c.ink))
                    BasicText(work.summary + ". Not sent.", maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = FlowType.itemDetail.copy(color = c.ink2))
                }
                FlowLink("Review", c.ink) { onReview(work) }
                FlowLink("Dismiss", c.ink2) { onDismiss(work) }
            }
        }
        if (fresh.size > maxRows) BasicText("${fresh.size - maxRows} more in Activity", style = FlowType.itemDetail.copy(color = c.ink2))
    }
}

/** The draft in full. Copy and Share hand the text to the user; Meow sends nothing itself. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PreparedWorkReview(work: PreparedWork, onStopType: () -> Unit, onDone: () -> Unit, onDismiss: () -> Unit, onClose: () -> Unit) {
    val c = LocalFlowColors.current
    val context = androidx.compose.ui.platform.LocalContext.current
    Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 22.dp, vertical = 18.dp)
        .verticalScroll(rememberScrollState()).testTag("flow_prepared_review")) {
        BasicText(work.title, style = FlowType.itemTitle.copy(color = c.ink))
        BasicText("${work.summary}, prepared ${time(work.at)}. Meow has not sent or changed anything." +
            (work.writtenBy?.let { " Written with $it, which was sent the notification's text." } ?: ""),
            Modifier.padding(top = 4.dp), style = FlowType.itemDetail.copy(color = c.ink2))
        SelectionContainer { BasicText(work.draft, Modifier.padding(top = 14.dp), style = FlowType.itemDetail.copy(color = c.ink)) }
        FlowRow(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            FlowLink("Copy", c.ink) {
                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(work.title, work.draft))
            }
            FlowLink("Share", c.ink) { context.shareText(work.title, work.draft) }
            FlowLink("Mark done", c.ink) { onDone() }
            FlowLink("Dismiss", c.ink2) { onDismiss() }
            work.notice?.let { FlowLink(it.action, c.ink2, onStopType) }
            FlowLink("Close", c.ink2) { onClose() }
        }
    }
}

/** Everything Meow prepared on its own, newest first, with what became of it. */
@Composable
internal fun PreparedWorkActivity(items: List<PreparedWork>, onReview: (PreparedWork) -> Unit, onClear: () -> Unit, onClose: () -> Unit) {
    val c = LocalFlowColors.current
    Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 22.dp, vertical = 18.dp)
        .verticalScroll(rememberScrollState()).testTag("flow_prepared_activity")) {
        BasicText("What Meow did on its own", style = FlowType.itemTitle.copy(color = c.ink))
        BasicText("Meow reads notifications on this phone and prepares drafts. It has not sent, opened or changed anything.",
            Modifier.padding(top = 4.dp), style = FlowType.itemDetail.copy(color = c.ink2))
        if (items.isEmpty()) BasicText("Nothing prepared yet.", Modifier.padding(top = 14.dp), style = FlowType.itemDetail.copy(color = c.ink))
        items.sortedByDescending { it.at }.forEach { work ->
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Column(Modifier.weight(1f)) {
                    BasicText(work.title, style = FlowType.itemDetail.copy(color = c.ink))
                    BasicText("${time(work.at)} · ${work.summary} · ${statusLabel(work.status)}", style = FlowType.itemDetail.copy(color = c.ink2))
                }
                FlowLink("Open", c.ink) { onReview(work) }
            }
        }
        FlowRow(Modifier.padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            if (items.isNotEmpty()) FlowLink("Delete all drafts", c.ink2) { onClear() }
            FlowLink("Close", c.ink2) { onClose() }
        }
    }
}

private fun statusLabel(status: PreparedWork.Status) = when (status) {
    PreparedWork.Status.NEW -> "waiting for you"
    PreparedWork.Status.DONE -> "marked done"
    PreparedWork.Status.DISMISSED -> "dismissed"
}

private fun time(at: Long): String = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(at))

private fun Context.shareText(subject: String, text: String) {
    runCatching {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, subject).putExtra(Intent.EXTRA_TEXT, text), null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
