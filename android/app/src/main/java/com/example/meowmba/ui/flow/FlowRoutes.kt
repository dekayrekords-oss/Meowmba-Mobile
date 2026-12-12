package com.example.meowmba.ui.flow

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.first
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.example.meowmba.core.flow.*
import com.example.meowmba.core.flow.sources.AppIntentions
import com.example.meowmba.core.flow.watch.FlowWatchCenter
import com.example.meowmba.core.flow.watch.FlowEntry
import com.example.meowmba.core.flow.watch.AppNotice
import com.example.meowmba.core.flow.watch.appNotice
import com.example.meowmba.core.flow.watch.Mute
import com.example.meowmba.core.flow.watch.KeepInMind
import com.example.meowmba.core.flow.watch.SourceRef
import com.example.meowmba.ui.companion.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/** Collect only in Flow/Desk modes. Minute refresh is foreground-only; no model polling. */
@Composable
internal fun FlowLifecycle(vm: CompanionViewModel, driving: Boolean) {
    val flow = vm.flowRuntime ?: return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(flow) { flow.start(); onDispose { flow.stop() } }
    // Movement: the car assistant's GPS flag, or Android's activity transitions when Car mode is off.
    val live by com.example.meowmba.core.context.live.LiveContext.now.collectAsState()
    val activity = if (driving) Activity.DRIVING else live.activity.takeIf { it != Activity.UNKNOWN } ?: Activity.STILL
    LaunchedEffect(flow, activity) {
        val label = when (activity) { Activity.DRIVING -> "Driving"; Activity.WALKING -> "Walking"; else -> "Stopped" }
        flow.publish(Evidence(EvidenceType.MOVEMENT, System.currentTimeMillis(), "move", label, mapOf("activity" to activity.name)))
    }
    LaunchedEffect(flow, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                runCatching { vm.syncFlowAppData() }   // reminders, project, calendar, connect items
                flow.controller.schedule(immediate = true)
                delay(60_000)
            }
        }
    }
}

/**
 * What an item's primary button does. Items made from app data open the right place;
 * "connect" items open the exact system screen; everything else is marked done.
 */
internal suspend fun handleFlowPrimary(vm: CompanionViewModel, context: Context, flow: FlowRuntime, id: String,
                                      requestPermission: (String) -> Unit) {
    val item = flow.store.intentions.value.firstOrNull { it.id == id }
    when {
        id == AppIntentions.SETUP_NOTIFICATIONS -> context.startSafely(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        id == AppIntentions.SETUP_USAGE -> context.startSafely(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        id == AppIntentions.SETUP_CALENDAR -> requestPermission(android.Manifest.permission.READ_CALENDAR)
        id == AppIntentions.SETUP_ACTIVITY -> requestPermission(android.Manifest.permission.ACTIVITY_RECOGNITION)
        // Android asks for location while in use first; "all the time" is a second, separate step.
        id == AppIntentions.SETUP_LOCATION -> requestPermission(
            if (com.example.meowmba.BuildConfig.BACKGROUND_LOCATION_ENABLED &&
                com.example.meowmba.core.context.live.ContextSensing.canLocate(context)) android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
            // Android 12+ requires coarse and fine together for precise access.
            // Public context uses balanced accuracy, so approximate access is sufficient.
            else if (!com.example.meowmba.BuildConfig.BACKGROUND_LOCATION_ENABLED) android.Manifest.permission.ACCESS_COARSE_LOCATION
            else android.Manifest.permission.ACCESS_FINE_LOCATION)
        id.startsWith(AppIntentions.PROJECT) ->
            item?.facts?.get("project_id")?.toLongOrNull()?.let(vm::openProject) ?: vm.toggleProjectsScreen()
        id.startsWith(AppIntentions.MESSAGE) -> {
            val target = item?.facts?.get("notification_key")?.let(com.example.meowmba.core.flow.sources.FlowNotificationHub::target)
            val opened = target?.let {
                runCatching {
                    if (android.os.Build.VERSION.SDK_INT >= 36) {
                        val options = android.app.ActivityOptions.makeBasic().apply {
                            setPendingIntentBackgroundActivityStartMode(
                                android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE)
                        }
                        it.send(context, 0, null, null, null, null, options.toBundle())
                    } else if (android.os.Build.VERSION.SDK_INT >= 34) {
                        val options = android.app.ActivityOptions.makeBasic().apply {
                            @Suppress("DEPRECATION")
                            setPendingIntentBackgroundActivityStartMode(android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                        }
                        it.send(context, 0, null, null, null, null, options.toBundle())
                    } else it.send()
                    true
                }.getOrDefault(false)
            } == true
            // Opening a conversation is not proof that the user replied. The original
            // notification's removal closes its Flow row; sending is owned by that app.
            if (!opened) android.widget.Toast.makeText(context, "That conversation is no longer available. Open the messaging app to find it.", android.widget.Toast.LENGTH_LONG).show()
        }
        item?.facts?.get("url") != null -> {
            context.startSafely(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(item!!.facts.getValue("url"))))
        }
        id.startsWith(AppIntentions.CALENDAR) -> context.startSafely(Intent(Intent.ACTION_VIEW,
            android.provider.CalendarContract.CONTENT_URI.buildUpon().appendPath("time")
                .appendPath((item?.dueAt ?: System.currentTimeMillis()).toString()).build()))
        else -> flow.onPrimary(id)
    }
    flow.controller.schedule(immediate = true)
}

/** Opens a notification's own target, as tapping it in the shade would. */
private fun openNotification(context: Context, key: String): Boolean =
    com.example.meowmba.core.flow.sources.FlowNotificationHub.target(key)?.let {
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                val options = android.app.ActivityOptions.makeBasic().apply {
                    @Suppress("DEPRECATION")
                    setPendingIntentBackgroundActivityStartMode(
                        if (android.os.Build.VERSION.SDK_INT >= 36) android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE
                        else android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                }
                it.send(context, 0, null, null, null, null, options.toBundle())
            } else it.send()
            true
        }.getOrDefault(false)
    } == true

/** Opens what a saved source points at: its link, else the notification's own target, else the app that sent it. */
private fun openSource(context: Context, source: SourceRef) {
    val link = source.link?.takeIf { it.startsWith("https://") }
    val opened = when {
        link != null -> runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }.getOrDefault(false)
        source.notificationKey != null && openNotification(context, source.notificationKey!!) -> true
        source.packageName != null -> context.packageManager.getLaunchIntentForPackage(source.packageName!!)?.let { launch ->
            runCatching { context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }.getOrDefault(false) } == true
        else -> false
    }
    if (!opened) android.widget.Toast.makeText(context, "That source can't be opened from here any more. Open ${source.label} to find it.",
        android.widget.Toast.LENGTH_LONG).show()
}

private fun Context.startSafely(intent: Intent) {
    runCatching { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FlowHomeRoute(vm: CompanionViewModel, state: CompanionState, paused: Boolean) {
    val flow = vm.flowRuntime ?: return
    val rawSnapshot by flow.snapshot.collectAsState()
    val stars = vm.northStars
    val starViews = stars?.views?.collectAsState()?.value.orEmpty()
    val intentions by flow.store.intentions.collectAsState()
    // Decoration only depends on the runtime snapshot, current intentions, and linked stars.
    // Keeping it stable prevents every bottom-sheet, text-field, or scroll recomposition from
    // rebuilding all Flow rows and their leader-line anchors.
    val snapshot = remember(rawSnapshot, intentions, stars, starViews) {
        stars?.decorate(rawSnapshot, intentions) ?: rawSnapshot
    }
    val settings by flow.settings.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var adjust by remember { mutableStateOf(false) }
    var compose by remember { mutableStateOf(false) }
    var attach by remember { mutableStateOf(false) }
    var attachNote by remember { mutableStateOf<String?>(null) }
    var attention by remember { mutableStateOf(false) }
    var northStarOpen by remember { mutableStateOf(false) }
    var accessSetup by remember { mutableStateOf(false) }
    var commentItem by remember { mutableStateOf<Intention?>(null) }
    var commentBusy by remember { mutableStateOf(false) }
    var commentResult by remember { mutableStateOf<String?>(null) }
    val guidedSetupIds = setOf(AppIntentions.SETUP_CALENDAR, AppIntentions.SETUP_NOTIFICATIONS, AppIntentions.SETUP_USAGE)
    val openComment: (FlowItem) -> Unit = { card ->
        commentItem = intentions.firstOrNull { it.id == card.intentionId }
        commentResult = null
    }
    val requestedComment by vm.flowCommentRequest.collectAsState()
    LaunchedEffect(requestedComment, commentBusy) {
        val id = requestedComment ?: return@LaunchedEffect
        if (commentBusy) return@LaunchedEffect
        val item = flow.store.find(id)
        if (item != null && item.status in setOf(IntentionStatus.OPEN, IntentionStatus.SNOOZED)) {
            commentItem = item
            commentResult = null
        } else android.widget.Toast.makeText(context, "That Flow is no longer active. Nothing was changed.", android.widget.Toast.LENGTH_LONG).show()
        vm.consumeFlowCommentRequest(id)
    }
    var locationConsent by remember { mutableStateOf<String?>(null) }
    val refreshAccess: () -> Unit = {
        com.example.meowmba.core.context.live.ContextSensing.start(context)
        scope.launch { runCatching { vm.syncFlowAppData() }; flow.controller.schedule(immediate = true) }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refreshAccess() }
    val locationSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { refreshAccess() }
    val requestPermission: (String) -> Unit = { p ->
        if (p == android.Manifest.permission.ACCESS_FINE_LOCATION || p == android.Manifest.permission.ACCESS_COARSE_LOCATION ||
            p == android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) locationConsent = p
        else permission.launch(p)
    }
    // Important notifications Flow does not already carry, re-picked whenever one arrives or leaves.
    var dismissedUpdates by remember { mutableStateOf(emptySet<String>()) }
    var updates by remember { mutableStateOf(com.example.meowmba.core.flow.sources.FlowUpdates.Result.EMPTY) }
    LaunchedEffect(dismissedUpdates) {
        val hub = com.example.meowmba.core.flow.sources.FlowNotificationHub
        fun pick() { updates = com.example.meowmba.core.flow.sources.FlowUpdates.pick(
            hub.activePosted(), System.currentTimeMillis(), context.packageName, dismissedUpdates) }
        pick()
        hub.events.collect { pick() }
    }
    LaunchedEffect(Unit) { vm.learnDockFromHabits(context) }
    // Saved proactive updates, read from the database: made in the background, here before Flow opens.
    val savedEntries by remember { FlowWatchCenter.entries(context.applicationContext) }.collectAsState(emptyList())
    var watches by remember { mutableStateOf(emptyList<com.example.meowmba.core.flow.watch.Watch>()) }
    var entryClock by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(savedEntries, rawSnapshot.at) {
        watches = runCatching { FlowWatchCenter.watches(context.applicationContext) }.getOrDefault(emptyList())
        entryClock = System.currentTimeMillis()
    }
    val shownEntries = remember(savedEntries, watches, entryClock) { FlowWatchCenter.visible(savedEntries, watches, entryClock) }
    // Which entry has its details open, by the saved entry's key, so it survives rotation and process recreation.
    var detailKey by rememberSaveable { mutableStateOf<String?>(null) }
    val toggleDetail: (String) -> Unit = { key -> detailKey = if (detailKey == key) null else key }
    val expandedEntryId = detailKey?.takeIf { it.startsWith(FlowDetailModel.ENTRY) }?.removePrefix(FlowDetailModel.ENTRY)
    // Keep the first frame immediate. A changed candidate set, leaving Flow, or switching
    // the preference off cancels the native turn. Don't rearrange rows under an open detail.
    val pool by flow.controller.priorityCandidates.collectAsState()
    val plan = remember(pool, shownEntries) { QwenFlowPriority.plan(pool, shownEntries) }
    val flowLifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by flowLifecycle.currentStateFlow.collectAsState()
    val reviewEnabled = settings.qwen4Decisions && plan.hasChoice && !paused && !compose &&
        lifecycleState.isAtLeast(Lifecycle.State.RESUMED) && !state.callMode && !state.isChatExpanded &&
        (state.interactionState == InteractionState.IDLE || state.interactionState == InteractionState.MUTED)
    var pick by remember(plan, settings.qwen4Decisions) { mutableStateOf<QwenFlowPriority.Pick?>(null) }
    var reviewingPriority by remember(plan, reviewEnabled) { mutableStateOf(false) }
    LaunchedEffect(flow, plan, reviewEnabled) {
        if (reviewEnabled && pick == null) {
            reviewingPriority = true
            try {
                kotlinx.coroutines.delay(650) // collapse initial Room and notification replays
                val answer = flow.priority.review(plan) ?: return@LaunchedEffect
                snapshotFlow { detailKey == null }.first { it }
                flow.controller.acceptPriority(answer)
                pick = answer
            } finally {
                reviewingPriority = false
            }
        }
    }
    val rankedEntries = remember(pool, shownEntries, pick) {
        QwenFlowPriority.apply(pool, shownEntries, pick).entries
    }
    // An entry opened from its notification or from "Earlier and related" is drawn even if it would not otherwise rank.
    val feedEntries = remember(rankedEntries, savedEntries, expandedEntryId) {
        if (expandedEntryId != null && rankedEntries.none { it.id == expandedEntryId })
            listOfNotNull(savedEntries.firstOrNull { it.id == expandedEntryId }) + rankedEntries else rankedEntries
    }
    // Only keep an off-screen entry pinned while the user is reading it.
    // Leaving the key open used to reinsert a snoozed or dismissed entry.
    val laterEntry: (FlowEntry) -> Unit = { entry ->
        scope.launch {
            FlowWatchCenter.later(context.applicationContext, entry)
            if (detailKey == FlowDetailModel.ENTRY + entry.id) detailKey = null
            watches = FlowWatchCenter.watches(context.applicationContext)
            entryClock = System.currentTimeMillis()
        }
    }
    val dismissEntry: (FlowEntry) -> Unit = { entry ->
        scope.launch {
            FlowWatchCenter.dismiss(context.applicationContext, entry.id)
            if (detailKey == FlowDetailModel.ENTRY + entry.id) detailKey = null
        }
    }
    androidx.activity.compose.BackHandler(enabled = detailKey != null) { detailKey = null }
    /** The details of one entry, unfolded in place under it. Built from saved data only. */
    suspend fun stopNotice(notice: AppNotice) {
        FlowWatchCenter.muteApp(context.applicationContext, notice)
        val ids = flow.store.intentions.value.filter { it.appNotice()?.key == notice.key }.map { it.id }
        if (ids.isNotEmpty()) flow.store.closeSatisfied(ids)
        detailKey = null
        android.widget.Toast.makeText(context, "Stopped ${notice.label}. Undo in Adjust.", android.widget.Toast.LENGTH_SHORT).show()
    }

    val detailContent: @Composable (String) -> Unit = { key ->
        val app = context.applicationContext
        val items = remember(rawSnapshot) { listOfNotNull(rawSnapshot.interrupt?.item, rawSnapshot.main) + rawSnapshot.more }
        val loaded by produceState<Pair<Boolean, FlowDetailModel?>>(false to null, key, savedEntries, intentions, watches) {
            val now = System.currentTimeMillis()
            val id = key.substringAfter(':')
            value = true to runCatching {
                if (key.startsWith(FlowDetailModel.ENTRY)) FlowWatchCenter.bundleForEntry(app, id)?.let { FlowDetails.forEntry(it, now) }
                else flow.store.find(id)?.let { i ->
                    FlowDetails.forIntention(i, items.firstOrNull { it.intentionId == id },
                        FlowWatchCenter.bundleForIntention(app, id, i.facts[KeepInMind.FACT_OP]), now)
                }
            }.getOrNull()
        }
        LaunchedEffect(key) { if (key.startsWith(FlowDetailModel.ENTRY)) runCatching { FlowWatchCenter.seen(app, key.substringAfter(':')) } }
        val toast: (String) -> Unit = { android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_LONG).show() }
        val model = loaded.second ?: FlowDetailModel(key, "", "", null,
            if (loaded.first) listOf(FlowDetailModel.Section("Not found", listOf("This entry is no longer saved. Nothing else was changed."))) else emptyList(),
            emptyList(), emptyList(), emptyList())
        FlowDetailDropDown(model, ready = loaded.first, onCollapse = { detailKey = null },
            onSource = { source -> openSource(context, source) },
            onRelated = { related -> detailKey = related.key },
            onAction = { action ->
                scope.launch {
                    val id = key.substringAfter(':')
                    if (key.startsWith(FlowDetailModel.ENTRY)) {
                        val bundle = FlowWatchCenter.bundleForEntry(app, id) ?: return@launch
                        val entry = bundle.entry ?: return@launch
                        when (action.id) {
                            FlowDetailModel.A_OPEN_SOURCE -> entry.detail.sources.firstOrNull()?.let { openSource(context, it) }
                            FlowDetailModel.A_RESOLVED -> { bundle.watch?.let { FlowWatchCenter.resolved(app, it.id) }; toast("Marked resolved. I've stopped checking it."); detailKey = null }
                            FlowDetailModel.A_STOP -> { bundle.watch?.let { FlowWatchCenter.stopWatching(app, it.id) }
                                toast("Stopped. I won't check this again unless you ask."); detailKey = null }
                            FlowDetailModel.A_RESUME -> { bundle.watch?.let { FlowWatchCenter.resumeWatching(app, it.id) }
                                toast("Resumed watching. Your saved context is intact.") }
                            FlowDetailModel.A_MUTE_APP -> entry.appNotice()?.let { stopNotice(it) }
                            FlowDetailModel.A_MUTE_SENDER -> bundle.watch?.let { w ->
                                FlowWatchCenter.muteSender(app, w)
                                toast("No more updates from ${w.entityName}. Bring them back in Adjust."); detailKey = null }
                            FlowDetailModel.A_MUTE_TOPIC -> { FlowWatchCenter.muteTopic(app, entry.topic)
                                toast("No more ${entry.topic.label.lowercase()} updates. Bring them back in Adjust."); detailKey = null }
                            FlowDetailModel.A_SAME -> { val w = bundle.watch; val other = bundle.possibleSame
                                if (w != null && other != null) { FlowWatchCenter.sameThing(app, w.id, other.id); toast("Treated as the same thing as ${other.title}.") } }
                            FlowDetailModel.A_DIFFERENT -> { bundle.watch?.let { FlowWatchCenter.differentThing(app, it.id) }; toast("Kept as two separate things.") }
                        }
                    } else {
                        val intention = flow.store.find(id)
                        when (action.id) {
                            FlowDetailModel.A_MUTE_APP -> intention?.appNotice()?.let { stopNotice(it) }
                            FlowDetailModel.A_STOP -> { FlowWatchCenter.bundleForIntention(app, id, intention?.facts?.get(KeepInMind.FACT_OP)).watch
                                ?.let { FlowWatchCenter.stopWatching(app, it.id) }; toast("Stopped. I won't check this again unless you ask.") }
                            FlowDetailModel.A_RESUME -> { FlowWatchCenter.bundleForIntention(app, id, intention?.facts?.get(KeepInMind.FACT_OP)).watch
                                ?.let { FlowWatchCenter.resumeWatching(app, it.id) }; toast("Resumed watching. Your saved context is intact.") }
                            FlowDetailModel.A_MEMORY -> intention?.facts?.get(KeepInMind.FACT_OP)?.let { op ->
                                val saved = runCatching { FlowWatchCenter.parts(app).keep.addMemory(op) }.getOrNull()
                                toast(if (saved?.savedBoth == true) "Saved to memory too." else "Couldn't save to memory yet. Try again.")
                            }
                        }
                    }
                    watches = runCatching { FlowWatchCenter.watches(app) }.getOrDefault(watches)
                }
            })
    }
    var allUpdates by remember { mutableStateOf(false) }
    val requestedEntry by vm.flowEntryRequest.collectAsState()
    LaunchedEffect(requestedEntry) {
        requestedEntry?.let { detailKey = FlowDetailModel.ENTRY + it; vm.consumeFlowEntryRequest(it) }
    }
    LaunchedEffect(flowLifecycle) {
        flowLifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            FlowWatchCenter.flowOnScreen = true
            try {
                // Opening Flow refreshes what is drawn. Anything found earlier is already saved.
                runCatching { FlowWatchCenter.runCheck(context.applicationContext, "flow-open") }
                kotlinx.coroutines.awaitCancellation()
            } finally { FlowWatchCenter.flowOnScreen = false }
        }
    }
    val preparedStore = remember { com.example.meowmba.core.prepared.PreparedWorkCenter.store(context) }
    val prepared by preparedStore.items.collectAsState()
    val freshPrepared = if (settings.prepareDrafts) prepared.count { it.status == com.example.meowmba.core.prepared.PreparedWork.Status.NEW } else 0
    var reviewing by remember { mutableStateOf<String?>(null) }
    var preparedActivity by remember { mutableStateOf(false) }
    var ignoredCount by remember { mutableIntStateOf(0) }
    // The Settings sheet offers "Bring back" while anything is ignored; count when it opens.
    LaunchedEffect(adjust) { if (adjust) ignoredCount = runCatching { flow.ignoredCount() }.getOrDefault(0) }
    // Update types and senders switched off from an entry's details; Adjust offers to bring them back.
    var stoppedTypes by remember { mutableStateOf(emptyList<Mute>()) }
    LaunchedEffect(adjust) { if (adjust) stoppedTypes = runCatching { FlowWatchCenter.mutes(context.applicationContext) }.getOrDefault(emptyList()) }
    suspend fun ignoreItem(item: FlowItem) {
        flow.onIgnore(item.intentionId)
        android.widget.Toast.makeText(context, "Ignored. Bring it back from Settings.", android.widget.Toast.LENGTH_SHORT).show()
    }

    MeowFlowHome(snapshot, settings,
        DateTimeFormatter.ofPattern("EEE d MMM · h:mm a").format(
            Instant.ofEpochMilli(snapshot.at.takeIf { it > 0 } ?: System.currentTimeMillis()).atZone(ZoneId.systemDefault())),
        modifier = Modifier.fillMaxSize(), reduceMotion = paused || state.avatarFpsTarget <= 15,
        speaking = !paused && state.interactionState == InteractionState.SPEAKING,
        onPrimary = { if (it.intentionId in guidedSetupIds) accessSetup = true
            else scope.launch { handleFlowPrimary(vm, context, flow, it.intentionId, requestPermission) } },
        onLater = { scope.launch { flow.onLater(it.intentionId) } },
        onIgnore = { item -> scope.launch { ignoreItem(item) } },
        onComment = openComment,
        onInterruptAccept = { if (it.item.intentionId in guidedSetupIds) accessSetup = true
            else scope.launch { handleFlowPrimary(vm, context, flow, it.item.intentionId, requestPermission) } },
        onInterruptDecline = { scope.launch { flow.onLater(it.item.intentionId) } },
        onAdjust = { adjust = true }, onAsk = { compose = true }, onMic = vm::onFlowMicClick,
        onMenu = vm::openTiles, onDesk = { vm.setAppTheme(AppTheme.DESK) },
        voice = flowVoice(state),
        micOn = state.isMicEnabled, onMicToggle = { vm.setMicEnabled(!state.isMicEnabled) },
        onAttach = { attach = true },
        onTopBar = { attention = true },
        onOpen = { item -> toggleDetail(FlowDetailModel.ITEM + item.intentionId) },
        expandedId = detailKey?.takeIf { it.startsWith(FlowDetailModel.ITEM) }?.removePrefix(FlowDetailModel.ITEM),
        detail = { item -> detailContent(FlowDetailModel.ITEM + item.intentionId) },
        updates = if (feedEntries.isEmpty() && freshPrepared == 0) null else ({
            // The stream scrolls, so updates no longer have to be squeezed out; a busy Flow still leads with its own items.
            val crowded = snapshot.main != null && snapshot.more.size >= 2
            if (freshPrepared > 0) PreparedWorkList(prepared, maxRows = if (crowded) 1 else 2,
                onReview = { reviewing = it.id },
                onDismiss = { preparedStore.setStatus(it.id, com.example.meowmba.core.prepared.PreparedWork.Status.DISMISSED) },
                onActivity = { preparedActivity = true })
            if (feedEntries.isNotEmpty()) FlowEntriesList(feedEntries,
                maxRows = ((if (crowded) 3 else if (snapshot.main != null) 4 else 6) - if (freshPrepared > 0) 1 else 0).coerceAtLeast(1),
                others = updates.others,
                expandedId = expandedEntryId, detail = { e -> detailContent(FlowDetailModel.ENTRY + e.id) },
                onOpen = { e -> toggleDetail(FlowDetailModel.ENTRY + e.id) },
                onLater = laterEntry,
                onDismiss = dismissEntry,
                onAll = { allUpdates = true })
        }),
        guideHint = if (!com.example.meowmba.core.config.PublicBuildPolicy.integrationsEnabled) ({
            FlowRow(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                // "Chat" is the real conversation. The setup guide keeps its own link.
                val ink = LocalFlowColors.current
                FlowLink("Chat", ink.ink) { vm.openChat() }
                val active = state.activeTasks.count { !it.isTerminal }
                FlowLink(if (active > 0) "Work · $active active" else "Meow’s work", ink.ink,
                    modifier = Modifier.testTag("flow_work")) { vm.openTaskHistory() }
                if (state.guideHints) {
                    FlowLink("Guide", ink.ink2) { vm.openAppGuide() }
                    FlowLink("Hide hints", ink.ink2) { vm.pauseAppGuide() }
                } else FlowLink("Guide", ink.ink2) { vm.startAppGuide() }
            }
        }) else null,
        northStar = {
            Column {
                NorthStarLine(starViews.firstOrNull()) { northStarOpen = true }
                if (com.example.meowmba.core.config.PublicBuildPolicy.integrationsEnabled) {
                    val active = state.activeTasks.count { !it.isTerminal }
                    FlowLink(if (active > 0) "Meow’s work · $active active" else "Meow’s work",
                        LocalFlowColors.current.ink, modifier = Modifier.testTag("flow_work")) { vm.openTaskHistory() }
                }
            }
        })

    val flowColors = FlowColors.from(FlowThemes.palette(settings.theme, snapshot.evening, settings.accent))
    val paper = flowColors.paper
    locationConsent?.let { requested ->
        val background = requested == android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
        AlertDialog(
            onDismissRequest = { locationConsent = null },
            modifier = Modifier.testTag("flow_location_disclosure"),
            title = { Text(if (background) "Location while Meow is closed" else "Location for Flow") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Meow Assistant uses location to add location context to its on-device journal and your conversations. " +
                    if (com.example.meowmba.BuildConfig.BACKGROUND_LOCATION_ENABLED)
                        "If you choose Allow all the time, it collects location even when the app is closed or not in use."
                    else "This edition uses location only while Meow is visible. It stops receiving location when you leave the app.")
                Text("Location history is saved on this phone. If you use cloud AI, relevant location context may be " +
                    "included in requests to your selected provider. This is optional; you can skip it and revoke access in Android settings.")
                if (background) Text("In Android settings, open Permissions → Location → Allow all the time, then return to Meow. " +
                    "Keeping Only while using the app is also fine.")
            } },
            confirmButton = { TextButton(onClick = {
                locationConsent = null
                if (background) {
                    // Android 11+ does not grant background location through RequestPermission.
                    runCatching { locationSettings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.parse("package:${context.packageName}"))) }
                        .onFailure { android.widget.Toast.makeText(context, "Open Android Settings → Apps → Meow → Permissions → Location.", android.widget.Toast.LENGTH_LONG).show() }
                } else permission.launch(requested)
            }) { Text(if (background) "Open Android settings" else "Continue") } },
            dismissButton = { TextButton(onClick = { locationConsent = null }) { Text("Not now") } },
        )
    }
    // Six-app side dock, movable; drawn over the page.
    HomeDock(vm, DockStyle.flow(flowColors))
    if (allUpdates) ModalBottomSheet(onDismissRequest = { allUpdates = false }, dragHandle = null,
        containerColor = paper, shape = RoundedCornerShape(0.dp)) {
        CompositionLocalProvider(LocalFlowColors provides flowColors) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 28.dp, end = 26.dp, top = 8.dp, bottom = 28.dp).testTag("flow_all_updates")) {
                FlowEntriesList(feedEntries, maxRows = Int.MAX_VALUE, others = 0,
                    onOpen = { e -> toggleDetail(FlowDetailModel.ENTRY + e.id) },
                    onLater = laterEntry,
                    onDismiss = dismissEntry,
                    expandedId = expandedEntryId, detail = { e -> detailContent(FlowDetailModel.ENTRY + e.id) })
                FlowLink("Close", flowColors.ink2) { allUpdates = false }
            }
        }
    }
    prepared.firstOrNull { it.id == reviewing }?.let { work ->
        ModalBottomSheet(onDismissRequest = { reviewing = null }, dragHandle = null, containerColor = paper, shape = RoundedCornerShape(0.dp)) {
            CompositionLocalProvider(LocalFlowColors provides flowColors) {
                PreparedWorkReview(work,
                    onStopType = { work.notice?.let { n -> scope.launch { stopNotice(n); reviewing = null } } },
                    onDone = { preparedStore.setStatus(work.id, com.example.meowmba.core.prepared.PreparedWork.Status.DONE); reviewing = null },
                    onDismiss = { preparedStore.setStatus(work.id, com.example.meowmba.core.prepared.PreparedWork.Status.DISMISSED); reviewing = null },
                    onClose = { reviewing = null })
            }
        }
    }
    if (preparedActivity && reviewing == null) ModalBottomSheet(onDismissRequest = { preparedActivity = false }, dragHandle = null,
        containerColor = paper, shape = RoundedCornerShape(0.dp)) {
        CompositionLocalProvider(LocalFlowColors provides flowColors) {
            PreparedWorkActivity(prepared, onReview = { reviewing = it.id }, onClear = { preparedStore.clear() },
                onClose = { preparedActivity = false })
        }
    }
    if (adjust) ModalBottomSheet(onDismissRequest = { adjust = false }, dragHandle = null,
        containerColor = paper, shape = RoundedCornerShape(0.dp)) {
        FlowAdjustSheet(settings, "Not enough activity yet. Meow learns your hours as you use the phone.", snapshot.evening,
            onChange = flow::updateSettings, onDone = { adjust = false },
            onAppSettings = { adjust = false; vm.toggleSettings() },
            thinking = layaThinking(vm),
            priorityStatus = when {
                reviewingPriority -> "Qwen 4 is reviewing your priorities on this phone."
                pick != null -> "Qwen 4 reviewed this list on your phone."
                !plan.hasChoice -> "No competing items to rank right now."
                else -> "Using the initial order. Qwen 4 hasn’t ranked this list."
            },
            speechMode = state.features.speechMode, onSpeechMode = vm::setSpeechMode,
            idleAvatar = state.features.idleAvatar, idleMinutes = state.features.idleAvatarMinutes,
            onIdleAvatar = vm::setIdleAvatar,
            deskRoomTrips = state.features.deskRoomTrips, onDeskRoomTrips = vm::setDeskRoomTrips,
            deskScale = state.features.deskScale, onDeskScale = vm::setDeskScale,
            onNorthStars = { adjust = false; northStarOpen = true },
            onAccessSetup = { adjust = false; accessSetup = true },
            stoppedTypes = stoppedTypes,
            onRestoreApp = { key ->
                scope.launch {
                    FlowWatchCenter.restoreApp(context.applicationContext, key)
                    stoppedTypes = FlowWatchCenter.mutes(context.applicationContext)
                }
            },
            onRestoreStopped = {
                scope.launch {
                    val n = runCatching { FlowWatchCenter.unmuteAll(context.applicationContext) }.getOrDefault(0)
                    stoppedTypes = emptyList()
                    watches = runCatching { FlowWatchCenter.watches(context.applicationContext) }.getOrDefault(watches)
                    android.widget.Toast.makeText(context, if (n == 1) "Those updates are back on." else "All $n are back on.", android.widget.Toast.LENGTH_SHORT).show()
                }
            },
            ignoredCount = ignoredCount,
            onRestoreIgnored = {
                scope.launch {
                    val n = flow.restoreIgnored()
                    ignoredCount = 0
                    android.widget.Toast.makeText(context,
                        if (n == 1) "Brought back 1 item." else "Brought back $n items.", android.widget.Toast.LENGTH_SHORT).show()
                }
            })
    }
    if (northStarOpen && stars != null) ModalBottomSheet(onDismissRequest = { northStarOpen = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = paper, contentColor = flowColors.ink) {
        NorthStarSheet(stars, onClose = { northStarOpen = false }, onOpenSource = { id ->
            if (id.startsWith("task:")) { northStarOpen = false; vm.openTaskHistory(id.removePrefix("task:")) }
            else if (flow.store.intentions.value.any { it.id == id }) {
                northStarOpen = false
                if (id in guidedSetupIds) accessSetup = true
                else scope.launch { handleFlowPrimary(vm, context, flow, id, requestPermission) }
            } else android.widget.Toast.makeText(context, "That item is no longer active. Its saved evidence is shown here.", android.widget.Toast.LENGTH_LONG).show()
        })
    }
    if (attach) AttachSheet(vm, onDismiss = { attach = false; attachNote = null }, note = attachNote)
    if (attention) ModalBottomSheet(onDismissRequest = { attention = false }, dragHandle = null,
        containerColor = paper, shape = RoundedCornerShape(0.dp)) {
        AttentionSheet(needsAttention(snapshot), flowColors, recentSignals = snapshot.signals.filter { it.fresh },
            onPrimary = { item -> attention = false
                if (item.intentionId in guidedSetupIds) accessSetup = true
                else scope.launch { handleFlowPrimary(vm, context, flow, item.intentionId, requestPermission) } },
            onLater = { item -> scope.launch { flow.onLater(item.intentionId) } },
            onClose = { attention = false },
            onComment = { attention = false; openComment(it) },
            onIgnore = { item -> scope.launch { ignoreItem(item) } })
    }
    commentItem?.let { original ->
        ModalBottomSheet(onDismissRequest = { if (!commentBusy) commentItem = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true,
                confirmValueChange = { !commentBusy || it != SheetValue.Hidden })) {
            FlowCommentSheet(original, commentBusy, commentResult, onSubmit = { text ->
                if (!commentBusy) {
                    commentBusy = true
                    scope.launch {
                        try {
                            val current = flow.store.find(original.id)
                            val target = FlowComments.target(original)
                            if (current == null || current.status !in setOf(IntentionStatus.OPEN, IntentionStatus.SNOOZED)) {
                                commentResult = "This Flow is no longer active. Nothing was changed."
                            } else if (FlowComments.requestsCancellation(text)) {
                                if (target == null || FlowComments.target(current) != target) {
                                    commentResult = "This event changed. Refresh Flow and comment on the current event; nothing was changed."
                                } else {
                                    val result = com.example.meowmba.core.agent.tools.CalendarCancelTool(context) { title, at ->
                                        flow.cancelCalendarOccurrence(title, at, target.eventId)
                                    }.cancelOccurrence(target)
                                    commentResult = when (result) {
                                        is com.example.meowmba.core.agent.tools.ToolResult.Success -> result.output
                                        is com.example.meowmba.core.agent.tools.ToolResult.Failure -> result.error
                                    }
                                    if (result is com.example.meowmba.core.agent.tools.ToolResult.Success) vm.syncFlowAppData()
                                }
                            } else {
                                val saved = flow.saveComment(original.id, text)
                                commentResult = if (saved) "Comment saved on this Flow. No calendar change or message was sent."
                                    else "This Flow is no longer available. The comment was not saved."
                                if (saved) commentItem = flow.store.find(original.id)
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (_: Exception) { commentResult = "Could not finish. Check the event before relying on a change." }
                        finally { commentBusy = false }
                    }
                }
            }, onSetup = { accessSetup = true }, onClose = { commentItem = null })
        }
    }
    if (accessSetup) androidx.compose.ui.window.Dialog(onDismissRequest = { accessSetup = false },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth().fillMaxHeight(0.94f)) {
            AccessSetupGuide(onClose = { accessSetup = false }, onChanged = {
                scope.launch { runCatching { vm.syncFlowAppData() }; flow.controller.schedule(immediate = true) }
            })
        }
    }
    if (compose) ModalBottomSheet(onDismissRequest = { compose = false }, dragHandle = null,
        containerColor = paper, shape = RoundedCornerShape(0.dp)) {
        // One id for this composer: a double tap or a retry after a failure is the same save, not a second one.
        val keepOp = remember { UUID.randomUUID().toString().replace("-", "").take(16) }
        var keeping by remember { mutableStateOf(false) }
        FlowComposer(settings, snapshot.evening, saving = keeping,
            onKeep = { text ->
                if (!keeping) {
                    keeping = true
                    scope.launch {
                        // One intent, saved to Flow and to durable memory under the same operation id.
                        val result = runCatching { FlowWatchCenter.keepInMind(context.applicationContext, text, keepOp, vm.memorySavingAllowed) }
                        keeping = false
                        val saved = result.getOrNull()
                        if (saved == null) {
                            android.widget.Toast.makeText(context, "Couldn't save that yet. Tap Keep in mind again; it won't be saved twice.",
                                android.widget.Toast.LENGTH_LONG).show()
                        } else {
                            val kept = flow.store.find(saved.intentionId)
                            flow.publish(com.example.meowmba.core.flow.sources.EvidenceMappers.fromCapturedNeed(kept?.text ?: text, System.currentTimeMillis()))
                            flow.controller.schedule(immediate = true)
                            compose = false
                            // Success is said only once both records exist.
                            android.widget.Toast.makeText(context, when {
                                !saved.savedBoth -> "Kept in Flow. Memory saving is paused, so it wasn't added to memory."
                                saved.ongoing -> "Kept in Flow and memory. I'll watch for changes."
                                else -> "Kept in Flow and memory."
                            }, android.widget.Toast.LENGTH_LONG).show()
                        }
                    }
                }
            },
            // Chat: the text becomes the user's message in the real conversation and gets the normal reply.
            onAsk = { text -> compose = false; vm.onUserTextSubmitted(text); vm.openChat() },
            onCancel = { compose = false },
            onAttach = { note -> compose = false; attachNote = note.ifBlank { null }; attach = true },
            onPasteFile = { uri, note -> compose = false
                vm.onAttachment(uri, com.example.meowmba.core.attach.Attachments.Kind.FILE, note.ifBlank { null }) })
    }
}

/** Laya's line in Adjust › Thinking, with the one action that fits right now. */
@Composable
internal fun layaThinking(vm: CompanionViewModel): ThinkingStatus {
    val dl = vm.layaDownloader ?: return ThinkingStatus.RULES_ONLY
    LaunchedEffect(dl) { dl.refresh() }
    val st by dl.status.collectAsState()
    val mb = com.example.meowmba.core.flow.laya.LayaFiles.TOTAL_BYTES / 1_000_000
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var check by remember { mutableStateOf<String?>(null) }
    return when (val x = st) {
        com.example.meowmba.core.flow.laya.LayaDownloader.Status.Ready -> ThinkingStatus(
            "Laya decides on this phone" + (vm.layaEngine?.lastPassMs?.takeIf { it > 0 }?.let { " (last question took ${it} ms)" } ?: "") +
                ". It pauses when the phone is warm and local rules take over. Nothing leaves the phone." +
                (check?.let { "\n$it" } ?: ""),
            ("Check Laya" to {
                check = "Checking against the reference answers…"
                scope.launch {
                    val json = runCatching { context.assets.open("laya/parity.json").bufferedReader().readText() }.getOrNull()
                    val r = json?.let { vm.layaEngine?.check(it) }
                    check = r?.let { "Reference check: ${it.agree} of ${it.total} answers agree, largest shift ${"%.3f".format(it.maxDelta)}, ${it.avgMs} ms per question (loaded in ${it.loadMs / 1000.0} s)." }
                        ?: "Laya could not run on this phone right now (too warm, or its files could not be loaded)."
                }
                Unit
            }).takeIf { check == null || check?.startsWith("Checking") == false })
        com.example.meowmba.core.flow.laya.LayaDownloader.Status.Missing -> ThinkingStatus(
            "Local rules decide. Laya can judge timing better, on this phone only ($mb MB, Wi-Fi).", "Download Laya" to dl::start)
        com.example.meowmba.core.flow.laya.LayaDownloader.Status.NeedsWifi -> ThinkingStatus(
            "Laya downloads on Wi-Fi only ($mb MB). Connect to Wi-Fi and try again.", "Try again" to dl::start)
        is com.example.meowmba.core.flow.laya.LayaDownloader.Status.Downloading -> ThinkingStatus(
            "Downloading Laya: ${x.bytes / 1_000_000} of ${x.total / 1_000_000} MB.", "Cancel" to dl::cancel)
        com.example.meowmba.core.flow.laya.LayaDownloader.Status.Verifying -> ThinkingStatus("Checking Laya's files…")
        is com.example.meowmba.core.flow.laya.LayaDownloader.Status.Failed -> ThinkingStatus(
            "Laya didn't finish downloading: ${x.reason}. Local rules decide meanwhile.", "Retry" to dl::start)
    }
}

/** The ask line mirrors the voice pipeline so a mic tap always shows what is happening. */
internal fun flowVoice(state: CompanionState): FlowVoice = when (state.interactionState) {
    InteractionState.LISTENING -> FlowVoice.Listening(state.captionText?.takeUnless { it.startsWith("Listening") })
    InteractionState.THINKING -> FlowVoice.Thinking
    InteractionState.SPEAKING -> FlowVoice.Speaking(state.captionText)
    InteractionState.MUTED -> FlowVoice.Note("Microphone is off. Tap the mic to turn it on.")
    InteractionState.OFFLINE -> FlowVoice.Note(state.captionText ?: "Meow can't reach its voice right now.")
    InteractionState.IDLE -> FlowVoice.Idle
}

/** What the top bar opens: urgent and worth-it items (and held interruptions), most urgent first. */
internal fun needsAttention(s: FlowSnapshot): List<FlowItem> =
    (listOfNotNull(s.interrupt?.item, s.main) + s.more)
        .distinctBy { it.intentionId }
        .filter { it.urgency.atLeast(Urgency.WORTH_IT) || it.heldReason != null ||
            it.sources.any { source -> s.signals.any { signal -> signal.fresh && signal.key == source } } }
        .sortedByDescending { it.urgency.ordinal }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AttentionSheet(items: List<FlowItem>, c: FlowColors, onPrimary: (FlowItem) -> Unit,
                            onLater: (FlowItem) -> Unit, onClose: () -> Unit, onComment: (FlowItem) -> Unit = {},
                            onIgnore: ((FlowItem) -> Unit)? = null,
                            recentSignals: List<com.example.meowmba.core.flow.Signal> = emptyList()) {
    CompositionLocalProvider(LocalFlowColors provides c) {
        Column(Modifier.fillMaxWidth().background(c.paper).verticalScroll(rememberScrollState())
            .drawBehind { drawLine(c.ink, Offset(0f, 0f), Offset(size.width, 0f), 1.5.dp.toPx()) }
            .padding(start = 28.dp, end = 26.dp, top = 22.dp, bottom = 28.dp).testTag("flow_attention")) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                BasicText("Needs attention", Modifier.weight(1f), style = FlowType.headline.copy(fontSize = 26.sp, lineHeight = 32.sp, color = c.ink))
                FlowLink("Close", c.ink2, onClose)
            }
            if (recentSignals.isNotEmpty()) {
                BasicText("Recent updates", Modifier.padding(top = 14.dp), style = FlowType.itemTitle.copy(color = c.ink))
                recentSignals.distinctBy { it.key }.forEach { signal ->
                    BasicText(signal.label, Modifier.padding(top = 6.dp), style = FlowType.itemDetail.copy(color = c.ink2))
                }
            }
            if (items.isEmpty()) BasicText(if (recentSignals.isEmpty()) "Nothing needs your attention right now." else "These updates are new, but none needs an urgent action. You can ask Meow about them.",
                Modifier.padding(top = 10.dp), style = FlowType.because.copy(color = c.ink2))
            items.forEach { item ->
                Column(Modifier.fillMaxWidth().padding(top = 18.dp)
                    .drawBehind { drawLine(c.rule, Offset(0f, size.height + 9.dp.toPx()), Offset(size.width, size.height + 9.dp.toPx()), 1.dp.toPx()) }) {
                    BasicText((kindLabel(item) + " · " + item.urgency.label).uppercase(),
                        style = FlowType.label.copy(color = if (item.urgency == Urgency.URGENT) c.accent else c.ink2))
                    BasicText(item.headline, Modifier.padding(top = 4.dp), style = FlowType.itemTitle.copy(color = c.ink))
                    item.because.takeIf { it.isNotBlank() }?.let { BasicText(it, Modifier.padding(top = 3.dp), style = FlowType.itemDetail.copy(color = c.ink2)) }
                    item.heldReason?.let { BasicText(it, Modifier.padding(top = 3.dp), style = FlowType.itemDetail.copy(color = c.accent)) }
                    FlowRow(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(18.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FlowButton(item.primary.label, c.ink, c.paper) { onPrimary(item) }
                        FlowLink("Later", c.ink) { onLater(item) }
                        FlowLink("Comment", c.ink) { onComment(item) }
                        onIgnore?.let { ignore -> FlowLink("Ignore", c.ink2) { ignore(item) } }
                    }
                }
            }
        }
    }
}

/** Paper-style "tell Meow" sheet: keep something in mind (Flow and memory), or send it to Chat. */
@Composable
internal fun FlowComposer(settings: FlowSettings, night: Boolean, onKeep: (String) -> Unit, onAsk: (String) -> Unit, onCancel: () -> Unit,
                          onAttach: ((note: String) -> Unit)? = null, onPasteFile: ((android.net.Uri, String) -> Unit)? = null,
                          saving: Boolean = false) {
    val c = FlowColors.from(FlowThemes.palette(settings.theme, night, settings.accent))
    var text by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    CompositionLocalProvider(LocalFlowColors provides c) {
        Column(Modifier.fillMaxWidth().background(c.paper)
            .drawBehind { drawLine(c.ink, Offset(0f, 0f), Offset(size.width, 0f), 1.5.dp.toPx()) }
            .padding(start = 28.dp, end = 26.dp, top = 22.dp, bottom = 28.dp).imePadding().testTag("flow_composer")) {
            BasicText("Tell Meow", style = FlowType.headline.copy(fontSize = 26.sp, lineHeight = 32.sp, color = c.ink))
            BasicText("“The rear light is out”, “remind me to call Dana”, or anything you want kept in mind.",
                Modifier.padding(top = 8.dp), style = FlowType.because.copy(color = c.ink2))
            BasicTextField(text, { text = it.take(300) }, Modifier.fillMaxWidth().padding(top = 18.dp).focusRequester(focus)
                .drawBehind { drawLine(c.ink, Offset(0f, size.height + 8.dp.toPx()), Offset(size.width, size.height + 8.dp.toPx()), 1.5.dp.toPx()) }
                .then(if (onPasteFile != null) Modifier.acceptPastedFiles { onPasteFile(it, text.trim()) } else Modifier)
                .testTag("flow_composer_input"),
                textStyle = FlowType.itemTitle.copy(color = c.ink), cursorBrush = SolidColor(c.ink), minLines = 2)
            val looksOngoing = remember(text) { text.isNotBlank() && KeepInMind.isOngoing(text) }
            if (looksOngoing) {
                BasicText(
                    "Continuing task — Keep in mind will save this and watch for updates.",
                    Modifier.padding(top = 12.dp).testTag("flow_composer_ongoing_hint"),
                    style = FlowType.itemDetail.copy(color = c.accent),
                )
            }
            onAttach?.let { attach -> Box(Modifier.padding(top = 18.dp)) { FlowLink("+ Photo, camera or file", c.ink) { attach(text.trim()) } } }
            Row(Modifier.padding(top = 26.dp), horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Box(Modifier.testTag("flow_composer_keep")) {
                    FlowButton(if (saving) "Saving…" else "Keep in mind", c.ink, c.paper) { if (text.isNotBlank() && !saving) onKeep(text.trim()) }
                }
                Box(Modifier.testTag("flow_composer_chat")) { FlowLink("Chat", c.ink) { if (text.isNotBlank() && !saving) onAsk(text.trim()) } }
                Spacer(Modifier.weight(1f))
                FlowLink("Cancel", c.ink2, onCancel)
            }
        }
    }
}
