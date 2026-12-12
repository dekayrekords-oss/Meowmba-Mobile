package com.example.meowmba.ui.flow

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.meowmba.core.flow.EveningLook
import com.example.meowmba.core.flow.FlowSettings
import com.example.meowmba.core.flow.FlowThemes
import com.example.meowmba.core.flow.Urgency
import com.example.meowmba.core.prepared.OfflineQwen4Model
import java.util.Locale

/**
 * The in-mode "Adjust" sheet (docs/design/screens/flow-11 and flow-12). Stateless: every
 * change is reported through [onChange]; FlowController re-applies policy without a model call.
 * Place inside the app's bottom-sheet host; this draws the sheet body only.
 *
 * Owner decisions: no "Runs on" choice (Laya runs on the phone only); Jev is opt-in.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FlowAdjustSheet(
    settings: FlowSettings,
    learnedHours: String,
    night: Boolean,
    onChange: (FlowSettings) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    /** The rest of Meowmba's settings (the Flow screen has no button bar). */
    onAppSettings: (() -> Unit)? = null,
    /** Laya on this phone: what to say, and the one action that fits (Download / Cancel / Retry). */
    thinking: ThinkingStatus = ThinkingStatus.RULES_ONLY,
    priorityStatus: String = "",
    /** App-wide voice level; null hides the control (previews/tests). */
    speechMode: com.example.meowmba.ui.companion.SpeechMode? = null,
    onSpeechMode: (com.example.meowmba.ui.companion.SpeechMode) -> Unit = {},
    /** Idle view key ("flow"/"lumen"/"orb"/"off") and minutes; null hides the group. */
    idleAvatar: String? = null,
    idleMinutes: Int = com.example.meowmba.ui.companion.IdleAvatar.DEFAULT_MINUTES,
    onIdleAvatar: (key: String, minutes: Int) -> Unit = { _, _ -> },
    /** Desk cat room trips key; null hides the row. */
    deskRoomTrips: String? = null,
    onDeskRoomTrips: (String) -> Unit = {},
    deskScale: Int? = null,
    onDeskScale: (Int) -> Unit = {},
    onNorthStars: (() -> Unit)? = null,
    onAccessSetup: (() -> Unit)? = null,
    /** How many Flow items were ignored; 0 hides the row. */
    ignoredCount: Int = 0,
    onRestoreIgnored: () -> Unit = {},
    /** Update types and senders the user switched off from an entry's details; empty hides the row. */
    stoppedTypes: List<com.example.meowmba.core.flow.watch.Mute> = emptyList(),
    onRestoreApp: (String) -> Unit = {},
    onRestoreStopped: () -> Unit = {},
) {
    val colors = FlowColors.from(FlowThemes.palette(settings.theme, night, settings.accent))
    CompositionLocalProvider(LocalFlowColors provides colors) {
        val c = colors
        Column(
            modifier
                .fillMaxWidth()
                .background(c.paper)
                .drawBehind { drawLine(c.ink, Offset(0f, 0.75.dp.toPx()), Offset(size.width, 0.75.dp.toPx()), 1.5.dp.toPx()) }
                .verticalScroll(rememberScrollState())
                .padding(start = 28.dp, end = 28.dp, top = 18.dp, bottom = 30.dp)
                .testTag("flow_adjust_sheet"),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText("Settings", Modifier.weight(1f), style = FlowType.headline.copy(fontSize = 26.sp, lineHeight = 32.sp, color = c.ink))
                onAppSettings?.let { FlowLink("App settings", c.ink2, it); Spacer(Modifier.width(20.dp)) }
                FlowLink("Done", c.ink, onDone)
            }

            onNorthStars?.let { open ->
                Group("North Stars", "Your bigger goals, their connections, and one next step.") {
                    Box(Modifier.padding(top = 10.dp)) { FlowLink("Goals & progress", c.ink, open) }
                }
            }

            AskMeowSetup()
            onAccessSetup?.let { open ->
                Group("App & tool access", "Guided calendar changes, Gmail, notifications and on-screen tools.") {
                    FlowLink("Connect apps & tools", c.ink, open)
                }
            }

            if (stoppedTypes.isNotEmpty()) Group("Stopped updates",
                stoppedTypes.filterNot { it.key.startsWith("app:") }.joinToString(", ") { it.label }.ifBlank { "Choose which updates to bring back." }) {
                stoppedTypes.filter { it.key.startsWith("app:") }.forEach { rule ->
                    Box(Modifier.padding(top = 10.dp)) { FlowLink("Resume ${rule.label}", c.ink) { onRestoreApp(rule.key) } }
                }
                if (stoppedTypes.size > 1 || !stoppedTypes.first().key.startsWith("app:"))
                    Box(Modifier.padding(top = 10.dp).testTag("flow_adjust_restore_stopped")) { FlowLink("Bring them all back", c.ink, onRestoreStopped) }
            }

            if (ignoredCount > 0) Group("Ignored", "Items you told Meow to stop showing.") {
                Box(Modifier.padding(top = 10.dp)) {
                    FlowLink(if (ignoredCount == 1) "Bring back 1 ignored item" else "Bring back $ignoredCount ignored items",
                        c.ink, onRestoreIgnored)
                }
            }

            Group("Colour") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(top = 12.dp)) {
                    FlowThemes.all.forEach { t ->
                        val selected = t.key == settings.theme
                        Box(
                            Modifier
                                .size(52.dp)
                                .then(if (selected) Modifier.border(2.dp, c.ink, RoundedCornerShape(8.dp)).padding(4.dp) else Modifier)
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(t.day[0]))
                                .border(1.5.dp, c.rule, RoundedCornerShape(6.dp))
                                .clickable(role = Role.RadioButton) { onChange(settings.copy(theme = t.key, accent = null)) }
                                .semantics { contentDescription = t.label + " theme"; this.selected = selected }
                                .testTag("flow_theme_" + t.key),
                        ) {
                            Box(Modifier.align(Alignment.BottomEnd).offset((-6).dp, (-6).dp).size(12.dp).clip(CircleShape).background(Color(t.day[5])))
                        }
                    }
                }
                BasicText("Accent", Modifier.padding(top = 14.dp), style = FlowType.itemDetail.copy(color = c.ink2))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 8.dp)) {
                    val current = settings.accent
                    Swatch(null, current == null, c) { onChange(settings.copy(accent = null)) }
                    ACCENTS.forEach { a -> Swatch(a, current == a, c) { onChange(settings.copy(accent = a)) } }
                }
                SettingRow("After work look", null) {
                    Segmented(EveningLook.entries.map { it to it.key.replaceFirstChar { ch -> ch.uppercase() } }, settings.eveningLook) {
                        onChange(settings.copy(eveningLook = it))
                    }
                }
            }

            Group("Interruptions", "When something can't wait. Everything else waits quietly in the flow.") {
                SettingRow("How many a day", "Most interruptions per day") {
                    BasicText(settings.maxPerDay.toString(), style = FlowType.itemDetail.copy(fontSize = 15.sp, fontWeight = FontWeight.Bold, color = c.ink))
                }
                androidx.compose.material3.Slider(
                    value = settings.maxPerDay.toFloat(),
                    onValueChange = { onChange(settings.copy(maxPerDay = it.toInt())) },
                    valueRange = 0f..FlowSettings.MAX_PER_DAY_LIMIT.toFloat(),
                    steps = FlowSettings.MAX_PER_DAY_LIMIT - 1,
                    colors = androidx.compose.material3.SliderDefaults.colors(
                        thumbColor = c.ink, activeTrackColor = c.ink, inactiveTrackColor = c.rule,
                        activeTickColor = Color.Transparent, inactiveTickColor = Color.Transparent,
                    ),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Interruptions per day" }.testTag("flow_max_per_day"),
                )
                SettingRow("How often", "Minimum time between") {
                    Segmented(FlowSettings.GAP_CHOICES.map { it to gapLabel(it) }, settings.minGapMinutes) { onChange(settings.copy(minGapMinutes = it)) }
                }
                SettingRow("How urgent", "Least urgent that can interrupt") {
                    Segmented(listOf(Urgency.URGENT, Urgency.WORTH_IT, Urgency.USEFUL).map { it to it.label }, settings.minUrgency) {
                        onChange(settings.copy(minUrgency = it))
                    }
                }
            }

            Group("How it reaches you") {
                if (speechMode != null) SettingRow("Meow speaks", speechMode.detail) {
                    Segmented(com.example.meowmba.ui.companion.SpeechMode.entries.map { it to it.label }, speechMode, onSpeechMode)
                } else SettingRow("Speak out loud", "Say interruptions aloud, hands-free in the car") {
                    Toggle(settings.voice, "Speak out loud") { onChange(settings.copy(voice = it)) }
                }
                SettingRow("Notify in other apps", "Show as a notification when Meow isn't on screen") {
                    Toggle(settings.notifyOtherApps, "Notify in other apps") { onChange(settings.copy(notifyOtherApps = it)) }
                }
                SettingRow("Prepare drafts for me", "From bill, refund and security notifications, on this phone. Meow never sends them") {
                    Toggle(settings.prepareDrafts, "Prepare drafts for me") { onChange(settings.copy(prepareDrafts = it)) }
                }
                if (settings.prepareDrafts) {
                    OfflineQwen4Setting(settings, onChange)
                    SettingRow("Write drafts with my cloud model",
                        "Sends the triggering notification's text to the cloud model you connected") {
                        Toggle(settings.cloudDrafts, "Write drafts with my cloud model") {
                            onChange(settings.copy(cloudDrafts = it, offlineQwen4Drafts = settings.offlineQwen4Drafts && !it))
                        }
                    }
                }
            }

            Group("Thinking", if (settings.qwen4Decisions) "Flow shows updates immediately. Urgent alerts keep their priority." else thinking.text) {
                val context = LocalContext.current
                if (remember(context) { OfflineQwen4Model.isSupported(context) }) {
                    val setup by OfflineQwen4Model.setup.collectAsState()
                    val installed = remember(context, setup) { OfflineQwen4Model.isInstalled(context) }
                    val label = "Let Qwen 4 prioritize Flow"
                    SettingRow(label, when {
                        !installed -> "Requires the offline Qwen 4 model files."
                        settings.qwen4Decisions -> priorityStatus
                        else -> "Choose what comes first among tasks and updates on this phone."
                    }) {
                        Toggle(settings.qwen4Decisions, label) { onChange(settings.copy(qwen4Decisions = it)) }
                    }
                }
                thinking.action?.let { (label, act) ->
                    Box(Modifier.padding(top = 10.dp)) { FlowLink(label, c.ink, act) }
                }
            }

            if (idleAvatar != null) Group("When idle", "Flow is the default view after inactivity. Choose Lumen or Orb for an avatar, or Off to keep the current page.") {
                FlowRow(Modifier.fillMaxWidth().padding(top = 12.dp).testTag("idle_view_choices"),
                    horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    com.example.meowmba.ui.companion.IdleAvatar.MODES.forEach { option ->
                        Segmented(listOf(option), idleAvatar) { onIdleAvatar(it, idleMinutes) }
                    }
                }
                if (idleAvatar != "off") SettingRow("After", "Minutes without a touch") {
                    Segmented(com.example.meowmba.ui.companion.IdleAvatar.MINUTES.map { it to "${it}m" }, idleMinutes) { onIdleAvatar(idleAvatar, it) }
                }
                if (deskRoomTrips != null) SettingRow("Desk cat visits other rooms", "How often Meow wanders between rooms on the Desk") {
                    Segmented(com.example.meowmba.ui.desk.DeskRoomTrips.entries.map { it.key to it.label }, deskRoomTrips) { onDeskRoomTrips(it) }
                }
                if (deskScale != null) SettingRow("Desk room size", "$deskScale% · bigger zooms in and follows Meow") {
                    androidx.compose.material3.Slider(deskScale.toFloat(), { onDeskScale((it / 10f).toInt() * 10) },
                        valueRange = com.example.meowmba.ui.desk.DeskScale.MIN.toFloat()..com.example.meowmba.ui.desk.DeskScale.MAX.toFloat(),
                        steps = (com.example.meowmba.ui.desk.DeskScale.MAX - com.example.meowmba.ui.desk.DeskScale.MIN) / 10 - 1,
                        modifier = Modifier.width(180.dp).testTag("flow_desk_scale"))
                }
            }

            Group("Work hours") {
                BasicText("Learned so far: $learnedHours", Modifier.padding(top = 10.dp), style = FlowType.itemDetail.copy(color = c.ink2))
                SettingRow("Detect when work ends", "Use what you're doing, not just the clock") {
                    Toggle(settings.detectWorkEnd, "Detect when work ends") { onChange(settings.copy(detectWorkEnd = it)) }
                }
            }
        }
    }
}

private val ACCENTS = listOf(0xFFC23B16, 0xFF1F4FBF, 0xFF2F7A3E, 0xFF8A2E5C, 0xFFB54708, 0xFF1C1B19).map { it.toInt() }

private fun gapLabel(minutes: Int) = if (minutes >= 60) "${minutes / 60}h" else "${minutes}m"

@Composable
private fun Group(title: String, subtitle: String? = null, content: @Composable () -> Unit) {
    val c = LocalFlowColors.current
    Column(Modifier.padding(top = 20.dp).fillMaxWidth().drawBehind {
        drawLine(c.rule, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx())
    }.padding(top = 12.dp)) {
        BasicText(title.uppercase(Locale.ROOT), style = FlowType.label.copy(color = c.ink2))
        subtitle?.let { BasicText(it, Modifier.padding(top = 3.dp), style = FlowType.itemDetail.copy(fontSize = 13.sp, lineHeight = 18.sp, color = c.ink2)) }
        content()
    }
}

@Composable
private fun SettingRow(title: String, subtitle: String?, control: @Composable () -> Unit) {
    val c = LocalFlowColors.current
    Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            BasicText(title, style = FlowType.itemDetail.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = c.ink))
            subtitle?.let { BasicText(it, style = FlowType.itemDetail.copy(fontSize = 13.sp, lineHeight = 17.sp, color = c.ink2)) }
        }
        control()
    }
}

@Composable
private fun <T> Segmented(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    val c = LocalFlowColors.current
    Row(Modifier.clip(RoundedCornerShape(4.dp)).border(1.5.dp, c.ink, RoundedCornerShape(4.dp))) {
        options.forEachIndexed { i, (value, label) ->
            val on = value == selected
            Box(
                Modifier
                    .height(36.dp)
                    .background(if (on) c.ink else Color.Transparent)
                    .clickable(role = Role.RadioButton) { onSelect(value) }
                    .semantics { this.selected = on }
                    .drawBehind { if (i > 0) drawLine(c.rule, Offset(0f, 0f), Offset(0f, size.height), 1.dp.toPx()) }
                    .padding(horizontal = 9.dp),
                contentAlignment = Alignment.Center,
            ) { BasicText(label, style = FlowType.itemDetail.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = if (on) c.paper else c.ink)) }
        }
    }
}

@Composable
private fun Toggle(on: Boolean, label: String, onToggle: (Boolean) -> Unit) {
    val c = LocalFlowColors.current
    Box(
        Modifier
            .size(width = 46.dp, height = 26.dp)
            .clip(RoundedCornerShape(13.dp))
            .border(1.5.dp, c.ink, RoundedCornerShape(13.dp))
            .background(if (on) c.ink else Color.Transparent)
            .clickable(role = Role.Switch) { onToggle(!on) }
            .semantics { contentDescription = label; stateDescription = if (on) "On" else "Off" }
            .padding(3.dp),
        contentAlignment = if (on) Alignment.CenterEnd else Alignment.CenterStart,
    ) { Box(Modifier.size(17.dp).clip(CircleShape).background(if (on) c.paper else c.ink3)) }
}

@Composable
private fun Swatch(argb: Int?, selected: Boolean, c: FlowColors, onClick: () -> Unit) {
    Box(
        Modifier
            .size(30.dp)
            .then(if (selected) Modifier.border(2.dp, c.ink, CircleShape).padding(3.dp) else Modifier)
            .clip(CircleShape)
            .background(argb?.let { Color(it) } ?: c.paper)
            .border(1.5.dp, c.rule, CircleShape)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = if (argb == null) "Theme accent" else "Accent colour"; this.selected = selected },
        contentAlignment = Alignment.Center,
    ) { if (argb == null) BasicText("A", style = FlowType.itemAction.copy(fontSize = 12.sp, color = c.accent)) }
}

@Composable
private fun OfflineQwen4Setting(settings: FlowSettings, onChange: (FlowSettings) -> Unit) {
    val context = LocalContext.current
    if (!remember(context) { OfflineQwen4Model.isSupported(context) }) return

    val colors = LocalFlowColors.current
    val uriHandler = LocalUriHandler.current
    val setup by OfflineQwen4Model.setup.collectAsState()
    val installed = remember(context, setup) { OfflineQwen4Model.isInstalled(context) }
    val imported = remember(context, setup) { OfflineQwen4Model.alternativeFiles(context) }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { folder ->
        if (folder != null) OfflineQwen4Model.install(context, folder)
    }
    val label = "Write drafts with Qwen 4 offline"
    SettingRow(label, if (installed) {
        "Writes billing and refund drafts on this phone. Security alerts use Flow's checklist."
    } else {
        "Requires the three Qwen 4 Q4_K_M model files and about 33 GB free. Flow uses templates until the model is ready."
    }) {
        Toggle(settings.offlineQwen4Drafts, label) {
            onChange(settings.copy(offlineQwen4Drafts = it, cloudDrafts = settings.cloudDrafts && !it))
        }
    }
    if (installed) {
        val memoryLabel = "Use less memory for Qwen 4"
        SettingRow(memoryLabel, "Applies to Flow drafts and project coding. Large drafts may take longer.") {
            Toggle(settings.qwen4LowerMemory, memoryLabel) { onChange(settings.copy(qwen4LowerMemory = it)) }
        }
    }

    val status = when (val state = setup) {
        OfflineQwen4Model.SetupState.Idle -> null
        OfflineQwen4Model.SetupState.Preparing -> "Preparing Qwen 4…"
        is OfflineQwen4Model.SetupState.Copying -> "Importing Qwen 4 · ${state.percent}%"
        is OfflineQwen4Model.SetupState.Failed -> state.message
    }
    if (status != null) {
        BasicText(status, style = FlowType.itemDetail.copy(color = colors.ink3), modifier = Modifier.padding(top = 4.dp))
    }
    if (imported.isNotEmpty()) {
        // An imported build has no published hash to check against, so show what was read for the user to compare.
        BasicText("Using your imported build: " + imported.joinToString("; ") { "${it.name} (SHA-256 ${it.sha256.take(12)}…)" } +
            ". Meow could not verify these files; compare the hash with the page you downloaded from.",
            style = FlowType.itemDetail.copy(color = colors.ink3), modifier = Modifier.padding(top = 4.dp))
    }
    if (setup == OfflineQwen4Model.SetupState.Idle || setup is OfflineQwen4Model.SetupState.Failed) {
        FlowRow(Modifier.fillMaxWidth().padding(top = 5.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            if (installed) {
                FlowLink("Remove Qwen 4", colors.ink) { OfflineQwen4Model.remove(context) }
                if (imported.isEmpty()) FlowLink("Import an abliterated build", colors.ink) { pickFolder.launch(null) }
                else FlowLink("Remove the imported build", colors.ink) { OfflineQwen4Model.removeAlternative(context) }
            } else {
                FlowLink("Import Qwen 4 folder", colors.ink) { pickFolder.launch(null) }
                FlowLink("Get model files", colors.ink) { uriHandler.openUri(OfflineQwen4Model.DOWNLOAD_URL) }
            }
        }
    }
}

/** Status line for the Adjust sheet's "Thinking" group. */
data class ThinkingStatus(val text: String, val action: Pair<String, () -> Unit>? = null) {
    companion object {
        val RULES_ONLY = ThinkingStatus("Local rules decide. Nothing is sent to a decision service.")
    }
}
