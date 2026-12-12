package com.example.meowmba.ui.companion

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.meowmba.core.agentic.*
import com.example.meowmba.core.computer.ComputerSetupStatus
import com.example.meowmba.core.config.ComputerPowerState
import com.example.meowmba.ui.theme.Button
import com.example.meowmba.ui.theme.OutlinedButton
import com.example.meowmba.ui.theme.Card
import com.example.meowmba.ui.theme.Surface
import com.example.meowmba.ui.theme.FilterChip

internal object IconsForComputer {
    val phone get()=Icons.Default.PhoneAndroid
    val server get()=Icons.Default.Computer
}

/** Dedicated destination; the hub never expands forms into its own scrolling list. */
@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun ComputerToolsScreen(
    onClose: () -> Unit,
    agenticRuntimeV1: Boolean,
    onAgenticRuntimeV1Change: (Boolean) -> Unit,
    connectionProfiles: List<ConnectionProfile>,
    onSaveConnectionProfile: (ConnectionProfile) -> Unit,
    onDeleteConnectionProfile: (String) -> Unit,
    onSaveAgenticCredential: (String,String) -> Unit,
    agenticGoals: List<AgenticGoal>,
    agenticModelConfig: AgenticModelConfig.Snapshot,
    sshCapabilitySummary: String,
    onCreateAgenticGoal: (String) -> Unit,
    onTickAgenticGoal: (String) -> Unit,
    onTickOpenAgenticGoals: () -> Unit,
    onApproveAgenticGoal: (String) -> Unit,
    onRejectAgenticGoal: (String) -> Unit,
    onRefreshAgenticTasks: () -> Unit,
    onSaveAgenticModelConfig: (String,String,String,String) -> Unit,
    computerPhoneProbeSummary: String,
    computerPhoneReady: Boolean,
    computerSetupStatus: ComputerSetupStatus,
    computerStatusDetail: String,
    computerInstallLog: String,
    computerVncUrl: String?,
    computerSavedProfile: ConnectionProfile?,
    computerVerifiedProfile: ConnectionProfile?,
    onComputerSaveProfile: (ConnectionProfile,String) -> Unit,
    onComputerTestConnection: (ConnectionProfile,String) -> Unit,
    onComputerInstall: (ConnectionProfile,String) -> Unit,
    onComputerOpenTerminal: () -> Unit,
    onComputerOpenServerTerminal: (ConnectionProfile) -> Unit,
    onComputerOpenDesktop: (String) -> Unit,
    onRefreshComputerPhone: () -> Unit,
    computerPower: ComputerPowerState,
    onComputerPowerChange: (ComputerPowerState) -> Unit,
    computerIdleMinutes: Int,
    onComputerIdleMinutesChange: (Int) -> Unit,
    onOpenComputerFiles: () -> Unit = {},
) {
    if (!com.example.meowmba.core.config.PublicBuildPolicy.integrationsEnabled) {
        Column(Modifier.fillMaxSize().padding(24.dp)) { Text(com.example.meowmba.core.config.PublicBuildPolicy.UNAVAILABLE); Button(onClick = onClose) { Text("Close") } }
        return
    }
    val uriHandler=LocalUriHandler.current
    var linkError by remember { mutableStateOf<String?>(null) }
    var history by rememberSaveable { mutableStateOf(listOfNotNull(ComputerToolsPage.HOME.name, ComputerToolsLaunch.consume()?.takeIf { it != ComputerToolsPage.HOME }?.name)) }
    val page=ComputerToolsPage.valueOf(history.last())
    fun navigate(next:ComputerToolsPage) { if(next!=page) history=history+next.name }
    val back:()->Unit={ if(history.size>1)history=history.dropLast(1) else onClose() }
    BackHandler(onBack=back)
    val scroll=rememberScrollState()
    val drafts=rememberSaveableStateHolder()
    LaunchedEffect(page) { scroll.scrollTo(0) }
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val latestRefresh by rememberUpdatedState(onRefreshComputerPhone)
    DisposableEffect(lifecycle) {
        val observer=LifecycleEventObserver { _,event->if(event==Lifecycle.Event.ON_RESUME)latestRefresh() }
        lifecycle.addObserver(observer)
        latestRefresh()
        onDispose { lifecycle.removeObserver(observer) }
    }
    Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically) {
                IconButton(onClick=back) { Icon(Icons.Default.ArrowBack,contentDescription=if(page==ComputerToolsPage.HOME)"Back to settings" else "Back in Computer") }
                Text(page.title,style=MaterialTheme.typography.headlineSmall,modifier=Modifier.weight(1f))
            }
            Column(Modifier.weight(1f).verticalScroll(scroll).padding(horizontal=20.dp,vertical=12.dp),verticalArrangement=Arrangement.spacedBy(14.dp)) {
                if(page.setup) drafts.SaveableStateProvider("setup") {
                    YourComputerSettingsSection(page,::navigate,computerPhoneProbeSummary,computerPhoneReady,
                        computerSetupStatus,computerStatusDetail,computerSavedProfile,computerVerifiedProfile,
                        onComputerSaveProfile,onComputerTestConnection,onComputerInstall,onComputerOpenTerminal,
                        onComputerOpenServerTerminal,onRefreshComputerPhone)
                } else when(page) {
                    ComputerToolsPage.HOME -> {
                        Text("Your workspace, connections and tasks—one place to get started.",style=MaterialTheme.typography.bodyMedium)
                        ComputerDestinationCard("HUB mode", "Paired desktop screen, USB device check and confirmed controls.", Icons.Default.Computer) { navigate(ComputerToolsPage.HUB) }
                        ComputerDestinationCard("Personal companion", "Optional local reactions and private get-to-know-me questions.", Icons.Default.Psychology) { navigate(ComputerToolsPage.PERSONAL) }
                        ComputerDestinationCard("Set up Computer",if(computerSavedProfile==null) "Choose this phone or a Linux server." else "Manage ${computerSavedProfile.displayName} or set up this phone.",Icons.Default.Computer) { navigate(ComputerToolsPage.SETUP) }
                        if(computerPhoneReady) Button(onClick=onComputerOpenTerminal,modifier=Modifier.fillMaxWidth()) { Text("Open phone Terminal") }
                        computerSavedProfile?.takeIf { it.type==ConnectionProfileType.SSH }?.let { p ->
                            OutlinedButton(onClick={onComputerOpenServerTerminal(p)},modifier=Modifier.fillMaxWidth()) { Text("Open ${p.displayName}") }
                        }
                        ComputerDestinationCard("Tasks & approvals","Computer · OpenCode tasks, live progress, results and permission requests.",Icons.Default.TaskAlt) { navigate(ComputerToolsPage.TASKS) }
                        ComputerDestinationCard("Development Studio", "Claude Code, website preview, source review/Undo and Android project builds.", Icons.Default.Code) { navigate(ComputerToolsPage.DEVELOPMENT) }
                        Text("Default agent: Computer · powered by OpenCode", style=MaterialTheme.typography.bodyMedium)
                        ComputerDestinationCard("Advanced legacy planner","Optional older task planner settings; Computer uses OpenCode's model.",Icons.Default.Psychology) { navigate(ComputerToolsPage.MODEL) }
                        ComputerDestinationCard("Saved connections",if(agenticRuntimeV1) "${connectionProfiles.size} saved · add or edit SSH targets." else "Set up the connections used by task automation.",Icons.Default.Link) { navigate(ComputerToolsPage.PROFILES) }
                        ComputerDestinationCard("Power & sleep","${computerPower.name} · terminal connection and server guidance.",Icons.Default.PowerSettingsNew) { navigate(ComputerToolsPage.POWER) }
                        TextButton(onClick={navigate(ComputerToolsPage.DETAILS)}) { Text("Connection details & logs") }
                        TextButton(onClick={navigate(ComputerToolsPage.LEGACY_TASKS)}) { Text("Legacy tasks") }
                    }
                    ComputerToolsPage.TASKS -> { OpenCodeComputerPanel(onOpenFiles = onOpenComputerFiles) }
                    ComputerToolsPage.DEVELOPMENT -> { DevelopmentStudioPanel() }
                    ComputerToolsPage.HUB -> { ComputerHubPanel() }
                    ComputerToolsPage.PERSONAL -> { PersonalCompanionPanel() }
                    ComputerToolsPage.LEGACY_TASKS -> {
                        Row(Modifier.fillMaxWidth(), verticalAlignment=Alignment.CenterVertically) {
                            Text("Legacy task automation", modifier=Modifier.weight(1f))
                            Switch(agenticRuntimeV1,onAgenticRuntimeV1Change)
                        }
                        if (agenticRuntimeV1) AgenticTasksSection(agenticGoals,agenticModelConfig,sshCapabilitySummary,onCreateAgenticGoal,
                            onTickAgenticGoal,onTickOpenAgenticGoals,onApproveAgenticGoal,onRejectAgenticGoal,
                            onRefreshAgenticTasks,onSaveAgenticModelConfig,modelOnly=false)
                    }
                    ComputerToolsPage.MODEL -> {
                        Text("Advanced legacy planner. Computer uses OpenCode's configured model by default.")
                        AgenticTasksSection(agenticGoals,agenticModelConfig,sshCapabilitySummary,onCreateAgenticGoal,
                            onTickAgenticGoal,onTickOpenAgenticGoals,onApproveAgenticGoal,onRejectAgenticGoal,
                            onRefreshAgenticTasks,onSaveAgenticModelConfig,modelOnly=true)
                    }
                    ComputerToolsPage.PROFILES -> {
                        if (agenticRuntimeV1) AgenticProfilesSection(connectionProfiles,onSaveConnectionProfile,onDeleteConnectionProfile,onSaveAgenticCredential)
                        else {
                            Text("Task connections are available when task automation is enabled.")
                            Button(onClick={onAgenticRuntimeV1Change(true)},modifier=Modifier.fillMaxWidth()) { Text("Enable task automation") }
                        }
                    }
                    ComputerToolsPage.POWER -> {
                        Text("Terminal connection", style=MaterialTheme.typography.titleMedium)
                        Text("These controls affect Meow's terminal only. OpenCode can still run in Termux after the terminal disconnects; Idle does not mean the server is asleep.")
                        FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            ComputerPowerState.entries.forEach { state ->
                                FilterChip(state==computerPower,{onComputerPowerChange(state)},label={Text(state.name)})
                            }
                        }
                        Text(when(computerPower) {
                            ComputerPowerState.On -> "Connect Meow's legacy local terminal. Use Open phone Terminal for the configured Ubuntu connection."
                            ComputerPowerState.Idle -> "Disconnect Meow's terminal. OpenCode remains available."
                            ComputerPowerState.Off -> "Disconnect Meow's terminal. Other Termux sessions and OpenCode tasks are not stopped."
                        },style=MaterialTheme.typography.bodyMedium)
                        Text("Disconnect legacy terminal after ${computerIdleMinutes.coerceIn(1,30)} minutes unused",style=MaterialTheme.typography.titleSmall)
                        Slider(computerIdleMinutes.coerceIn(1,30).toFloat(),{onComputerIdleMinutesChange(it.toInt().coerceIn(1,30))},valueRange=1f..30f,steps=28)
                        Text("The timer does not close Ubuntu terminals: a quiet command may still be working. Choosing Idle or Off yourself can stop manual terminal commands and active legacy agent steps; separately submitted OpenCode tasks continue.", style=MaterialTheme.typography.bodySmall)
                        Text("If Termux stays warm without a task", style=MaterialTheme.typography.titleMedium)
                        Text("New Computer setups select OpenCode's ripgrep search backend instead of its native index. It lists workspace filenames once, then searches when requested. An already-running server must be restarted to use the new launch settings; heat improvement still needs measurement. Do not stop Termux during a task. Disconnecting here does not apply the change.")
                    }
                    ComputerToolsPage.DETAILS -> {
                        Text("Phone",style=MaterialTheme.typography.titleMedium)
                        Text(computerPhoneProbeSummary,style=MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick=onRefreshComputerPhone) { Text("Refresh phone status") }
                        Text("Connection",style=MaterialTheme.typography.titleMedium)
                        Text(computerStatusDetail.ifBlank { "No connection check yet." },style=MaterialTheme.typography.bodySmall)
                        Text(sshCapabilitySummary,style=MaterialTheme.typography.bodySmall)
                        if(!computerVncUrl.isNullOrBlank()) OutlinedButton(onClick={onComputerOpenDesktop(computerVncUrl);runCatching { uriHandler.openUri(computerVncUrl) }.onFailure { linkError="Could not open the remote desktop link." }}) { Text("Open remote desktop") }
                        linkError?.let { Text(it,color=MaterialTheme.colorScheme.error) }
                        Text("Installation log",style=MaterialTheme.typography.titleMedium)
                        androidx.compose.foundation.text.selection.SelectionContainer {
                            Text(computerInstallLog.ifBlank { "No installation log yet." },style=MaterialTheme.typography.bodySmall.copy(fontFamily=FontFamily.Monospace))
                        }
                    }
                    else -> Unit
                }
            }
        }
    }
}

@Composable
internal fun ComputerDestinationCard(title:String,description:String,icon:ImageVector,onClick:()->Unit) {
    Card(onClick=onClick,modifier=Modifier.fillMaxWidth(),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surfaceContainerLow)) {
        Row(Modifier.fillMaxWidth().padding(16.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            Icon(icon,null,tint=MaterialTheme.colorScheme.primary,modifier=Modifier.size(28.dp))
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                Text(title,style=MaterialTheme.typography.titleMedium)
                Text(description,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.Default.ChevronRight,null,tint=MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
