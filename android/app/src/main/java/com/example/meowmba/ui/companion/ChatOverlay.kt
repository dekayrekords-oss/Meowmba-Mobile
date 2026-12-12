package com.example.meowmba.ui.companion

import android.view.WindowInsetsController
import com.example.meowmba.BuildConfig
import com.example.meowmba.ui.theme.Surface

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp

private enum class CompanionChatPane(val label: String) { Chat("Chat"), Projects("Projects"), Terminal("Terminal") }

/** Reply first; full history only when requested. Draft lives outside visibility. */
@Composable
fun ChatOverlay(
    isExpanded: Boolean,
    onClose: () -> Unit,
    onSend: (String) -> Unit = {},
    onDeleteMessage: (Long) -> Unit = {},
    messages: List<ChatUiMessage> = emptyList(),
    title: String = "Conversation",
    onLeaveProject: (() -> Unit)? = null,
    onProjectOverview: (() -> Unit)? = null,
    listening: Boolean = false,
    listenPartial: String? = null,
    onMicClick: () -> Unit = {},
    /** The + button (camera / photo / file); null hides it. */
    onAttach: ((note: String) -> Unit)? = null,
    /** A picture or file pasted into the message box. */
    onPasteFile: ((android.net.Uri, note: String) -> Unit)? = null,
    callActive: Boolean = false,
    speaking: Boolean = false,
    voiceInterruption: Boolean = false,
    onCallClick: () -> Unit = {},
    qwenForCall: Boolean = false,
    onSwitchCallModel: (() -> Unit)? = null,
    detailPending: Boolean = false,
    onHearDetail: (() -> Unit)? = null,
    liveReply: String? = null,
    thinking: Boolean = false,
    recognitionIssue: String? = null,
    conversationKey: String = "inbox",
    /** Optional catalog for deterministic previews; normal UI uses PackageManager. */
    installedApps: List<DrawerApp>? = null,
    terminalTargets: List<CompanionTerminalTarget> = listOf(CompanionTerminalTarget.Local()),
    terminalStatus: CompanionTerminalStatus = CompanionTerminalStatus.Disconnected,
    terminalStatusDetail: String? = null,
    terminalScrollback: String = "",
    terminalConnectedTargetId: String? = null,
    onTerminalConnect: ((String) -> Unit)? = null,
    onTerminalDisconnect: (() -> Unit)? = null,
    onTerminalSendLine: ((String) -> Unit)? = null,
    onTerminalInterrupt: (() -> Unit)? = null,
    onTerminalClear: (() -> Unit)? = null,
    onTerminalResize: ((Int, Int) -> Unit)? = null,
    /** Kept for one-shot fallbacks / tests; interactive session preferred. */
    onRunTerminalCommand: (suspend (String, String) -> String)? = null,
    computerPower: com.example.meowmba.core.config.ComputerPowerState =
        com.example.meowmba.core.config.ComputerPowerState.Idle,
    onComputerPower: (com.example.meowmba.core.config.ComputerPowerState) -> Unit = {},
    /** Non-zero bumps switch the overlay to the Terminal tab (setup / onboarding). */
    terminalPaneRequest: Long = 0L,
    modifier: Modifier = Modifier,
    /** App-controlled guidance; null hides it for other selected providers. */
    onGetBetterAnswers: (() -> Unit)? = null,
    statusBanner: (@Composable () -> Unit)? = null,
) {
    // Retain separate drafts for projects as well as across panel collapse.
    val drafts = rememberSaveable(saver = androidx.compose.runtime.saveable.mapSaver<androidx.compose.runtime.snapshots.SnapshotStateMap<String, TextFieldValue>>(
        save = { it.mapValues { (_, value) -> value.text } },
        restore = { saved -> saved.map { (key, value) ->
            val text = value as String
            key to TextFieldValue(text, TextRange(text.length))
        }.toMutableStateMap() }
    )) { mutableStateMapOf<String, TextFieldValue>() }
    val draftField = drafts[conversationKey] ?: TextFieldValue()
    val draft = draftField.text
    fun setDraft(text: String) {
        drafts[conversationKey] = TextFieldValue(text, TextRange(text.length))
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    val preferences = remember(context) { context.getSharedPreferences("meow_chat_appearance", 0) }
    val defaultStyle = if (BuildConfig.QA_CHAT_CODING) ChatAppearance.Gpt else ChatAppearance.Meow
    var styleKey by rememberSaveable { mutableStateOf(preferences.getString("theme", null) ?: defaultStyle.key) }
    val appearance = ChatAppearance.fromKey(styleKey)
    var styleMenu by remember { mutableStateOf(false) }
    var completionApps by remember { mutableStateOf(installedApps ?: DrawerApps.snapshot(context)) }
    LaunchedEffect(isExpanded, installedApps) {
        if (installedApps != null) completionApps = installedApps
        else if (isExpanded) completionApps = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            DrawerApps.loadFast(context)
        }
    }
    var history by rememberSaveable { mutableStateOf(false) }
    var pane by rememberSaveable { mutableStateOf(CompanionChatPane.Chat.name) }
    var fullScreenOverride by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val panes = buildList {
        add(CompanionChatPane.Chat)
        if (BuildConfig.QA_CHAT_CODING) add(CompanionChatPane.Projects)
        if (com.example.meowmba.core.config.PublicBuildPolicy.integrationsEnabled) add(CompanionChatPane.Terminal)
    }
    val currentPane = panes.firstOrNull { it.name == pane } ?: CompanionChatPane.Chat
    val fullScreen = BuildConfig.QA_CHAT_CODING &&
        (fullScreenOverride ?: (currentPane == CompanionChatPane.Projects))
    LaunchedEffect(terminalPaneRequest) {
        if (com.example.meowmba.core.config.PublicBuildPolicy.integrationsEnabled && terminalPaneRequest > 0L) pane = CompanionChatPane.Terminal.name
    }
    val historyState = rememberLazyListState()
    val replyState = rememberLazyListState()
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    fun collapse() { keyboard?.hide(); focus.clearFocus(); history = false; onClose() }
    BackHandler(isExpanded) {
        when {
            imeVisible -> { keyboard?.hide(); focus.clearFocus() }
            history -> history = false
            currentPane != CompanionChatPane.Chat -> pane = CompanionChatPane.Chat.name
            fullScreen -> fullScreenOverride = false
            else -> collapse()
        }
    }
    val following by remember { derivedStateOf { historyState.firstVisibleItemIndex == 0 } }
    LaunchedEffect(conversationKey) { historyState.scrollToItem(0); replyState.scrollToItem(0) }
    LaunchedEffect(messages.lastOrNull { !it.isCompanion }?.id) { replyState.scrollToItem(0) }
    LaunchedEffect(messages.lastOrNull()?.id, messages.lastOrNull()?.text) {
        if (following && !historyState.isScrollInProgress) historyState.scrollToItem(0)
    }
    AnimatedVisibility(isExpanded, enter = slideInVertically { it } + fadeIn(),
        exit = slideOutVertically { it } + fadeOut(), modifier = modifier) {
        val chatColors = appearance.colors(MaterialTheme.colorScheme)
        val baseType = MaterialTheme.typography
        if (isExpanded && fullScreen) {
            val controller = LocalView.current.windowInsetsController
            val darkStatusBarIcons = chatColors.surface.luminance() > 0.5f
            DisposableEffect(controller, darkStatusBarIcons) {
                val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                val previous = controller?.systemBarsAppearance?.and(mask) ?: 0
                controller?.setSystemBarsAppearance(if (darkStatusBarIcons) mask else 0, mask)
                onDispose { controller?.setSystemBarsAppearance(previous, mask) }
            }
        }
        MaterialTheme(
            colorScheme = chatColors,
            typography = appearance.typography(baseType),
        ) {
        // Subtract keyboard/navigation space before sizing the panel.
        BoxWithConstraints(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().then(
            if (fullScreen) Modifier.background(chatColors.surface).statusBarsPadding() else Modifier,
        )) {
            val limit = when {
                fullScreen -> maxHeight
                currentPane != CompanionChatPane.Chat -> maxHeight * .78f
                history -> maxHeight * .82f
                else -> minOf(maxHeight, 340.dp)
            }
            Surface(shape = if (fullScreen) RectangleShape else RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                color = chatColors.surface, tonalElevation = if (fullScreen) 0.dp else 4.dp) {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = limit)
                        .then(if (fullScreen) Modifier.fillMaxHeight() else Modifier)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val heading = when {
                            callActive && onSwitchCallModel != null -> if (qwenForCall) "Fast + Qwen 4" else "Fast"
                            callActive -> "Voice call"
                            currentPane == CompanionChatPane.Projects -> "Meow Chat"
                            title == "Conversation" -> "Meow"
                            else -> title
                        }
                        Text(heading, Modifier.weight(1f), maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleMedium)
                        if (!callActive) Box {
                            TextButton(onClick = { styleMenu = true },
                                modifier = Modifier.semantics { stateDescription = appearance.label }) { Text("Theme") }
                            DropdownMenu(expanded = styleMenu, onDismissRequest = { styleMenu = false },
                                containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                                ChatAppearance.entries.forEach { style ->
                                    DropdownMenuItem(
                                        text = { Text(style.label) },
                                        onClick = {
                                            styleKey = style.key
                                            preferences.edit().putString("theme", style.key).apply()
                                            styleMenu = false
                                        },
                                        modifier = Modifier.semantics { selected = appearance == style },
                                        trailingIcon = { if (appearance == style) Icon(Icons.Default.Check, null) },
                                    )
                                }
                            }
                        }
                        if (callActive && onSwitchCallModel != null) {
                            TextButton(onClick = onSwitchCallModel, enabled = !thinking && !speaking) {
                                Text(if (qwenForCall) "Fast only" else "Add Qwen 4")
                            }
                        } else if (BuildConfig.QA_CHAT_CODING) {
                            TextButton(onClick = {
                                if (currentPane == CompanionChatPane.Chat && !fullScreen) history = true
                                fullScreenOverride = !fullScreen
                            }) { Text(if (fullScreen) "Exit full screen" else "Full screen") }
                        }
                        if (currentPane == CompanionChatPane.Chat) {
                            IconButton(onClick = { history = !history }) {
                                Icon(if (history) Icons.Default.UnfoldLess else Icons.Default.History,
                                    if (history) "Show compact reply" else "Show full conversation")
                            }
                        }
                        if (currentPane == CompanionChatPane.Chat || callActive) {
                            IconButton(onClick = onCallClick) {
                                Icon(if (callActive) Icons.Default.CallEnd else Icons.Default.Call,
                                    if (callActive) "End voice call" else "Start voice call",
                                    tint = if (callActive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                            }
                        }
                        IconButton(onClick = { collapse() }) { Icon(Icons.Default.KeyboardArrowDown, "Collapse chat") }
                    }
                    TabRow(
                        selectedTabIndex = panes.indexOf(currentPane),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                    ) {
                        panes.forEach { option ->
                            Tab(selected = currentPane == option, onClick = { pane = option.name }, text = { Text(option.label) })
                        }
                    }
                    statusBanner?.invoke()
                    if (callActive && onHearDetail != null) {
                        TextButton(onClick = onHearDetail, enabled = !thinking && !speaking) {
                            Text("Hear more from Qwen 4")
                        }
                    } else if (callActive && detailPending) {
                        Text("Qwen 4 is thinking…", style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(vertical = 4.dp))
                    }
                    if (!callActive && currentPane == CompanionChatPane.Chat && onGetBetterAnswers != null) {
                        TextButton(onClick = onGetBetterAnswers, modifier = Modifier.align(Alignment.End)) {
                            Text("Get better answers")
                        }
                    }
                    if (currentPane == CompanionChatPane.Projects) {
                        CodingProjectChat(appearance, Modifier.weight(1f).fillMaxWidth())
                    } else if (currentPane == CompanionChatPane.Terminal && onTerminalConnect != null) {
                        CompanionTerminalPanel(
                            targets = targetsOrLocal(terminalTargets),
                            status = terminalStatus,
                            statusDetail = terminalStatusDetail,
                            scrollback = terminalScrollback,
                            connectedTargetId = terminalConnectedTargetId,
                            onConnect = onTerminalConnect,
                            onDisconnect = onTerminalDisconnect ?: {},
                            onSendLine = onTerminalSendLine ?: {},
                            onInterrupt = onTerminalInterrupt ?: {},
                            onClear = onTerminalClear ?: {},
                            onResize = onTerminalResize ?: { _, _ -> },
                            computerPower = computerPower,
                            onComputerPower = onComputerPower,
                            modifier = Modifier.weight(1f, fill = true).fillMaxWidth(),
                        )
                    } else {
                    if (onLeaveProject != null) Row(Modifier.fillMaxWidth()) {
                        onProjectOverview?.let { open -> TextButton(onClick = open, modifier = Modifier.weight(1f)) { Text("Plan & files") } }
                        TextButton(onClick = onLeaveProject) { Text("Back to inbox") }
                    }
                    if (history) {
                        LazyColumn(Modifier.weight(1f, fill = fullScreen).fillMaxWidth(), state = historyState, reverseLayout = true) {
                            if (!liveReply.isNullOrBlank() && messages.lastOrNull()?.text != liveReply) item("live") {
                                ChatMessage("Meow · responding", liveReply, true)
                            }
                            items(messages.asReversed(), key = { it.id }) { entry ->
                                ChatMessage(entry.sender, entry.text, entry.isCompanion) { onDeleteMessage(entry.id) }
                            }
                        }
                    } else {
                        val reply = liveReply?.takeIf { it.isNotBlank() } ?: messages.lastOrNull { it.isAssistantReply }?.text
                        if (!reply.isNullOrBlank()) {
                            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth(), state = replyState) {
                                item { SelectionContainer { Text(chatSourceLinks(reply), Modifier.padding(vertical = 8.dp),
                                    style = MaterialTheme.typography.bodyLarge) } }
                            }
                        }
                        if (thinking && !callActive) Text("Meow is thinking…", style = MaterialTheme.typography.labelMedium)
                    }
                    if (callActive) Text(when {
                        speaking && voiceInterruption -> "Speaking · Talk to interrupt"
                        speaking -> "Speaking · Tap the mic to interrupt"
                        thinking -> "Thinking · Tap the mic to interrupt"
                        listening -> "Listening · Tap the mic to finish"
                        else -> "Call active · Go ahead"
                    }, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    recognitionIssue?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error, maxLines = 3) }
                    val shownReply = liveReply?.takeIf { it.isNotBlank() } ?: messages.lastOrNull { it.isAssistantReply }?.text
                    if ((!callActive || !listenPartial.isNullOrBlank() && listenPartial != "Listening…") &&
                        showListenLine(listening, listenPartial, shownReply)) Text(
                        listenPartial?.takeIf { it.isNotBlank() } ?: "Listening… Tap the mic to finish.",
                        maxLines = 2, style = MaterialTheme.typography.bodySmall)
                    val settledReply = messages.lastOrNull()?.takeIf { it.isAssistantReply }?.text
                    val replyInProgress = callActive || listening || thinking || !liveReply.isNullOrBlank()
                    val suggestions = remember(draft, settledReply, replyInProgress, completionApps) {
                        if (replyInProgress) emptyList()
                        else OpenAppCompletion.suggest(draft, completionApps)
                            .filterNot { it.equals(draft.trim(), ignoreCase = true) }
                            .ifEmpty { ChatComposerSuggestions.suggest(draft, settledReply) }
                    }
                    if (suggestions.isNotEmpty()) {
                        androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(suggestions, key = { it }) { suggestion ->
                                SuggestionChip(onClick = { setDraft(suggestion) },
                                    label = { Text(suggestion) })
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (onAttach != null) IconButton(onClick = { onAttach(draft.trim()); setDraft("") }) {
                            Icon(Icons.Default.Add, "Add a photo or file")
                        }
                        OutlinedTextField(value = draftField, onValueChange = { drafts[conversationKey] = it },
                            modifier = Modifier.weight(1f).heightIn(max = 112.dp).onPreviewKeyEvent { event ->
                                val first = suggestions.firstOrNull()
                                if (first != null && draft.isNotBlank() && draftField.selection == TextRange(draft.length) &&
                                    draftField.composition == null && event.key == Key.Tab && event.type == KeyEventType.KeyDown &&
                                    !event.isShiftPressed && !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) {
                                    setDraft(first)
                                    true
                                } else false
                            }.then(
                                if (onPasteFile != null) with(com.example.meowmba.ui.flow.PasteFiles) {
                                    Modifier.accept { uri -> onPasteFile(uri, draft.trim()); setDraft("") }
                                } else Modifier),
                            placeholder = { Text("Message Meow") }, minLines = 1, maxLines = 4,
                            shape = RoundedCornerShape(22.dp))
                        IconButton(onClick = onMicClick) {
                            Icon(Icons.Default.Mic, when {
                                listening -> "Stop listening"
                                callActive && (speaking || thinking) -> "Interrupt and speak"
                                else -> "Speak"
                            },
                                tint = if (listening) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(enabled = draft.isNotBlank(), onClick = {
                            val text = draft.trim()
                            if (text.isNotEmpty()) {
                                onSend(text); setDraft("")
                                keyboard?.hide(); focus.clearFocus()
                            }
                        }) { Icon(Icons.AutoMirrored.Filled.Send, "Send") }
                    }
                    }
                }
            }
        }
        }
    }
}

private fun targetsOrLocal(targets: List<CompanionTerminalTarget>): List<CompanionTerminalTarget> =
    if (targets.isEmpty()) listOf(CompanionTerminalTarget.Local()) else targets

@Composable
fun ChatMessage(sender: String, message: String, isCompanion: Boolean, onDelete: (() -> Unit)? = null) {
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(sender, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (onDelete != null) IconButton(onClick = onDelete, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Default.Close, "Delete message", modifier = Modifier.size(16.dp))
            }
        }
        Surface(shape = RoundedCornerShape(16.dp), color = if (isCompanion)
            MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.primaryContainer) {
            SelectionContainer { Text(chatSourceLinks(message), Modifier.fillMaxWidth().padding(12.dp),
                color = if (isCompanion) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onPrimaryContainer) }
        }
    }
}

/** Sources stay readable/selectable; a browser is opened only when the user taps a HTTPS link. */
/**
 * The small line under the reply: the live transcript while listening, or what you said while
 * Meow thinks. Never the reply itself again (the caption carries the reply once it's spoken).
 */
internal fun showListenLine(listening: Boolean, partial: String?, reply: String?): Boolean =
    listening || (!partial.isNullOrBlank() && partial.trim() != reply?.trim())

internal fun chatSourceLinks(raw: String): androidx.compose.ui.text.AnnotatedString =
    androidx.compose.ui.text.buildAnnotatedString {
        // Replies often carry Markdown; show it formatted, and find links in the shown text.
        val formatted = ReplyMarkdown.annotated(raw)
        val text = formatted.text
        append(formatted)
        Regex("https://[^\\s<>]+", RegexOption.IGNORE_CASE).findAll(text).forEach { match ->
            val url = match.value.trimEnd('.', ',', ';', '!', '?', ')', ']')
            if (com.example.meowmba.core.shopping.DealEvidence.safeHost(url) != null) {
                addLink(androidx.compose.ui.text.LinkAnnotation.Url(url,
                    androidx.compose.ui.text.TextLinkStyles(style = androidx.compose.ui.text.SpanStyle(
                        textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline))),
                    match.range.first, match.range.first + url.length)
            }
        }
    }
