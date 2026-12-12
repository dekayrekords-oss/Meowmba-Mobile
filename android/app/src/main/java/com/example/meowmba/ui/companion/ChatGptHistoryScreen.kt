package com.example.meowmba.ui.companion

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.meowmba.core.history.ArchivedChat
import com.example.meowmba.core.history.ArchivedMessage
import com.example.meowmba.core.history.ChatGptExportException
import com.example.meowmba.core.history.ChatHistoryArchive
import com.example.meowmba.core.history.HistoryImportResult
import com.example.meowmba.ui.theme.AlertDialog
import com.example.meowmba.ui.theme.Button
import com.example.meowmba.ui.theme.Surface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.EOFException
import java.text.DateFormat
import java.util.Date
import java.util.zip.ZipException

private const val HISTORY_PAGE_SIZE = 50

@Composable
internal fun ChatGptHistoryScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val archive = remember(context.applicationContext) { ChatHistoryArchive.get(context) }
    val scope = rememberCoroutineScope()
    val dates = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    val listState = rememberSaveableStateHolder()
    var selectedChat by remember { mutableStateOf<ArchivedChat?>(null) }
    var selectedFile by remember { mutableStateOf<Uri?>(null) }
    var importJob by remember { mutableStateOf<Job?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> selectedFile = uri }
    var confirmDelete by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }

    val back = { if (selectedChat != null) selectedChat = null else onClose() }
    BackHandler(onBack = back)

    selectedFile?.let { uri ->
        val name by produceState("Selected file", uri) {
            value = withContext(Dispatchers.IO) { displayName(context, uri) }
        }
        AlertDialog(
            onDismissRequest = { selectedFile = null },
            title = { Text("Import ChatGPT history?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("Chat text and dates are saved in Meowmba's archive on this device.")
                }
            },
            dismissButton = { TextButton(onClick = { selectedFile = null }) { Text("Cancel") } },
            confirmButton = {
                TextButton(onClick = {
                    selectedFile = null
                    status = null
                    importJob = scope.launch {
                        try {
                            status = archive.importChatGpt(uri).description()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (invalid: ChatGptExportException) {
                            status = invalid.message
                        } catch (_: ZipException) {
                            status = "Couldn't open this ZIP. Download the export again or choose its conversations JSON file."
                        } catch (_: EOFException) {
                            status = "The export ended before all chats could be read. Download it again and retry."
                        } catch (_: Exception) {
                            status = "Couldn't import the file. Check that it opens and that your device has free space, then try again."
                        } finally {
                            importJob = null
                        }
                    }
                }) { Text("Import") }
            },
        )
    }

    val chat = selectedChat
    if (confirmDelete && chat != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Remove imported chat?") },
            text = { Text("Remove this chat from Meowmba's archive on this device.") },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    deleting = true
                    status = null
                    scope.launch {
                        try {
                            archive.delete(chat.id)
                            selectedChat = null
                            status = "Imported chat removed."
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            status = "Couldn't remove this chat. Try again."
                        } finally {
                            deleting = false
                        }
                    }
                }) { Text("Remove chat") }
            },
        )
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.safeDrawingPadding().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
                Text(
                    if (chat == null) "ChatGPT history" else chat.title,
                    style = MaterialTheme.typography.headlineSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (chat == null) {
                Text(
                    "Choose a ChatGPT export ZIP or conversations JSON file. Imported chat text stays on this device.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (importJob == null) {
                    Button(onClick = { picker.launch(arrayOf("*/*")) }) { Text("Choose export file") }
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Importing history…", Modifier.weight(1f))
                        TextButton(onClick = { importJob?.cancel() }) { Text("Cancel import") }
                    }
                }
            }
            status?.let {
                Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
            }
            if (chat == null) {
                listState.SaveableStateProvider("chatgpt-history-list") {
                    HistoryList(archive, dates, enabled = importJob == null) {
                        status = null
                        selectedChat = it
                    }
                }
            } else {
                HistoryTranscript(archive, chat, dates, deleting) { confirmDelete = true }
            }
        }
    }
}

@Composable
private fun HistoryList(
    archive: ChatHistoryArchive,
    dates: DateFormat,
    enabled: Boolean,
    onOpen: (ArchivedChat) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var limit by remember { mutableIntStateOf(HISTORY_PAGE_SIZE) }
    var results by remember { mutableStateOf<List<ArchivedChat>?>(null) }
    var searchFailed by remember { mutableStateOf(false) }
    LaunchedEffect(archive, query, limit) {
        searchFailed = false
        if (query.isNotBlank()) delay(200)
        archive.observeSearch(query, limit + 1)
            .catch { searchFailed = true }
            .collect { results = it }
    }

    OutlinedTextField(
        value = query,
        onValueChange = {
            query = it
            limit = HISTORY_PAGE_SIZE
        },
        label = { Text("Search imported chats") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        enabled = enabled,
    )
    val chats = results
    when {
        searchFailed -> Text("Couldn't read ChatGPT history. Reopen the archive to try again.")
        chats == null -> LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        chats.isEmpty() -> Text(if (query.isBlank()) "No imported chats yet." else "No chats match your search.")
        else -> LazyColumn(modifier = Modifier.fillMaxSize()) {
            items(chats.take(limit), key = { it.id }) { chat ->
                Column(Modifier.fillMaxWidth().clickable(enabled = enabled) { onOpen(chat) }.padding(vertical = 12.dp)) {
                    Text(chat.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val date = (chat.createdAt ?: chat.updatedAt)?.let { dates.format(Date(it)) }
                    val count = if (chat.messageCount == 1) "1 message" else "${chat.messageCount} messages"
                    Text(listOfNotNull(date, count).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider()
            }
            if (chats.size > limit) {
                item { TextButton(enabled = enabled, onClick = { limit += HISTORY_PAGE_SIZE }) { Text("Load more chats") } }
            }
        }
    }
}

@Composable
private fun HistoryTranscript(
    archive: ChatHistoryArchive,
    chat: ArchivedChat,
    dates: DateFormat,
    deleting: Boolean,
    onDelete: () -> Unit,
) {
    var failed by remember(chat.id) { mutableStateOf(false) }
    val messages by produceState<List<ArchivedMessage>?>(null, chat.id) {
        try {
            value = archive.messages(chat.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Imported from ChatGPT", style = MaterialTheme.typography.labelLarge)
            chat.createdAt?.let { Text("Created ${dates.format(Date(it))}", style = MaterialTheme.typography.bodySmall) }
            if (chat.updatedAt != null && chat.updatedAt != chat.createdAt) {
                Text("Updated ${dates.format(Date(chat.updatedAt))}", style = MaterialTheme.typography.bodySmall)
            }
        }
        TextButton(onClick = onDelete, enabled = !deleting) { Text("Remove chat") }
    }
    val transcript = messages
    when {
        failed -> Text("Couldn't open this transcript. Go back and try again.")
        transcript == null -> LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        else -> LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            items(transcript, key = { it.position }) { message ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val author = if (message.role == "user") "You" else "ChatGPT"
                    val time = message.sentAt?.let { dates.format(Date(it)) }
                    Text(listOfNotNull(author, time).joinToString(" · "), style = MaterialTheme.typography.labelMedium)
                    SelectionContainer { Text(message.text, style = MaterialTheme.typography.bodyMedium) }
                    HorizontalDivider(Modifier.padding(top = 8.dp))
                }
            }
        }
    }
}

private fun displayName(context: Context, uri: Uri): String = try {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
    } ?: "Selected file"
} catch (_: Exception) {
    "Selected file"
}

private fun HistoryImportResult.description(): String {
    if (added == 0 && updated == 0 && unchanged == 0) return "No chat transcripts were found in this export."
    return listOfNotNull(
        if (added > 0) "$added added" else null,
        if (updated > 0) "$updated updated" else null,
        if (unchanged > 0) "$unchanged already in the archive" else null,
        if (skipped > 0) "$skipped without importable text" else null,
    ).joinToString(" · ")
}
