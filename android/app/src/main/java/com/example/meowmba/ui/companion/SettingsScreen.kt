package com.example.meowmba.ui.companion

import com.example.meowmba.ui.theme.Button
import com.example.meowmba.ui.theme.OutlinedButton
import com.example.meowmba.ui.theme.Card
import com.example.meowmba.ui.theme.Surface

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.graphics.vector.ImageVector
import com.example.meowmba.core.media.ImageService
import com.example.meowmba.core.media.ImageServiceSettings
import com.example.meowmba.core.agentic.ConnectionProfile
import com.example.meowmba.ui.onboarding.ImageGenerationSetup
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import com.example.meowmba.ui.theme.DropdownMenu
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.meowmba.core.agent.OpenRouterModel
import com.example.meowmba.core.audio.SpokenInterruptionSensitivity
import com.example.meowmba.core.bridge.DesktopBridgeManager
import com.example.meowmba.core.security.SecureStorageManager
import kotlinx.coroutines.launch

/**
 * Settings screen: companion voice (name, wake phrase, conversation mode)
 * and Model Provider configuration.
 */
@Composable
fun SettingsScreen(
    secureStorage: SecureStorageManager,
    integration: com.example.meowmba.core.integration.IntegrationController? = null,
    onStartDuplex: () -> Unit = {},
    onOpenComputerFiles: () -> Unit = {},
    companionName: String = "Meow",
    maleCnsServer: MaleCnsServerUiState = MaleCnsServerUiState(),
    onPairMaleCnsServer: (String) -> Unit = {},
    onUsePairedComputerForMaleCns: () -> Unit = {},
    onTestMaleCnsServer: () -> Unit = {},
    onPairComputerForMaleCns: () -> Unit = {},
    coverAvatarEnabled: Boolean = false,
    onCoverAvatarChange: (Boolean) -> Unit = {},
    wakeWordEnabled: Boolean = false,
    requireWakeWordInFace: Boolean = false,
    conversationMode: Boolean = false,
    bargeInEnabled: Boolean = false,
    interruptionSensitivity: SpokenInterruptionSensitivity = SpokenInterruptionSensitivity.BALANCED,
    routines: List<RoutineUi> = emptyList(),
    keepScreenOnInFaceMode: Boolean = false,
    watchModeEnabled: Boolean = false,
    commentaryEnabled: Boolean = false,
    roadAlertsEnabled: Boolean = false,
    roadAlertStatus: String? = null,
    idleScenesEnabled: Boolean = true,
    onIdleScenesChange: (Boolean) -> Unit = {},
    agentBrainEnabled: Boolean = true,
    hermesAgentUrl: String = "",
    imageServerUrl: String = "",
    mem0ServerUrl: String = "",
    preferServerImageGen: Boolean = false,
    videoServerUrl: String = "",
    imageModelInstalled: () -> Boolean = { false },
    imageModelDownload: com.example.meowmba.core.agent.ModelDownloader.DownloadProgress? = null,
    musicServerUrl: String = "",
    backgroundListeningEnabled: Boolean = false,
    usbAutoBridgeEnabled: Boolean = false,
    robotBodyEnabled: Boolean = false,
    robotHost: String = "",
    robotPort: String = "",
    robotStatus: String = "simulated (no body)",
    robotUseBluetooth: Boolean = false,
    robotBtAddress: String = "",
    robotScanning: Boolean = false,
    robotScanResults: List<Pair<String, String>> = emptyList(),
    carModeEnabled: Boolean = false,
    idleMorphEnabled: Boolean = true,
    idleMorphIntervalSec: Int = 55,
    idleMorphIncludeGenerated: Boolean = true,
    driveEmotionBoost: Boolean = true,
    driveDriverCameraEnabled: Boolean = true,
    obdEnabled: Boolean = false,
    obdAdapterAddress: String = "",
    carDashcamRtspUrl: String = "",
    avatarStyle: AvatarStyle = AvatarStyle.DEFAULT,
    onAvatarStyleChange: (AvatarStyle) -> Unit = {},
    emergencyContact: String = "",
    onCarModeChange: (Boolean) -> Unit = {},
    onEmergencyContactChange: (String) -> Unit = {},
    onIdleMorphChange: (Boolean) -> Unit = {},
    onIdleMorphIntervalChange: (Int) -> Unit = {},
    onIdleMorphGeneratedChange: (Boolean) -> Unit = {},
    onDriveEmotionBoostChange: (Boolean) -> Unit = {},
    onDriveDriverCameraChange: (Boolean) -> Unit = {},
    onObdEnabledChange: (Boolean) -> Unit = {},
    onObdAdapterChange: (String) -> Unit = {},
    onCarDashcamRtspChange: (String) -> Unit = {},
    onRobotScan: () -> Unit = {},
    onRobotBodyChange: (Boolean) -> Unit = {},
    onRobotHostChange: (String) -> Unit = {},
    onRobotPortChange: (String) -> Unit = {},
    onRobotUseBluetoothChange: (Boolean) -> Unit = {},
    onRobotBtAddressChange: (String) -> Unit = {},
    onCompanionNameChange: (String) -> Unit = {},
    onWakeWordChange: (Boolean) -> Unit = {},
    onRequireWakeInFaceChange: (Boolean) -> Unit = {},
    onConversationModeChange: (Boolean) -> Unit = {},

    onBargeInChange: (Boolean) -> Unit = {},
    onInterruptionSensitivityChange: (SpokenInterruptionSensitivity) -> Unit = {},
    onOpenAccessibility: () -> Unit = {},
    onShareDiagnostics: () -> Unit = {},
    onOpenSetup: () -> Unit = {},
    onOpenVoiceModels: () -> Unit = {},
    onOpenModels: () -> Unit = {},
    appTheme: AppTheme = AppTheme.COMPANION,
    appearanceMode: AppearanceMode = AppearanceMode.DARK,
    onAppThemeChange: (AppTheme) -> Unit = {},
    onAppearanceModeChange: (AppearanceMode) -> Unit = {},
    idleChatterEnabled: Boolean = true,
    onIdleChatterChange: (Boolean) -> Unit = {},

    onOpenRoutineTools: () -> Unit = {},
    onRoutineToggle: (Long, Boolean) -> Unit = { _, _ -> },
    onRoutineAlarmAccess: () -> Unit = {},
    onKeepScreenOnChange: (Boolean) -> Unit = {},
    onWatchModeChange: (Boolean) -> Unit = {},
    onCommentaryChange: (Boolean) -> Unit = {},
    onRoadAlertsChange: (Boolean) -> Unit = {},
    onAgentBrainChange: (Boolean) -> Unit = {},
    onHermesUrlChange: (String) -> Unit = {},
    onDownloadImageModel: () -> Unit = {},
    onCancelImageModelDownload: () -> String? = { null },
    onDeleteImageModel: () -> Unit = {},
    onImageServerUrlChange: (String) -> Unit = {},
    onMem0ServerUrlChange: (String) -> Unit = {},
    onPreferServerImageGenChange: (Boolean) -> Unit = {},
    onMusicServerUrlChange: (String) -> Unit = {},
    onVideoServerUrlChange: (String) -> Unit = {},
    onBackgroundListeningChange: (Boolean) -> Unit = {},
    onUsbAutoBridgeChange: ((Boolean) -> Unit)? = null,
    neuralMode: com.example.meowmba.core.neural.NeuralMode = com.example.meowmba.core.neural.NeuralMode.SHADOW,
    neuralSubstrate: com.example.meowmba.core.neural.NeuralSubstrate = com.example.meowmba.core.neural.NeuralSubstrate.RATE,
    neuralTraceConsent: Boolean = false,
    neuralDiagnostics: com.example.meowmba.core.neural.NeuralDiagnostics? = null,
    onNeuralMode: (com.example.meowmba.core.neural.NeuralMode) -> Unit = {},
    onNeuralSubstrate: (com.example.meowmba.core.neural.NeuralSubstrate) -> Unit = {},
    onNeuralTrace: (Boolean) -> Unit = {},
    onNeuralReset: () -> Unit = {},
    onOpenBrain: () -> Unit = {},
    initialPage: String? = null,
    lumenReflexV2: Boolean = false,
    onLumenReflexV2Change: (Boolean) -> Unit = {},
    agenticRuntimeV1: Boolean = false,
    onAgenticRuntimeV1Change: (Boolean) -> Unit = {},
    connectionProfiles: List<ConnectionProfile> = emptyList(),
    onSaveConnectionProfile: (ConnectionProfile) -> Unit = {},
    onDeleteConnectionProfile: (String) -> Unit = {},
        onSaveAgenticCredential: (String, String) -> Unit = { _, _ -> },
    agenticGoals: List<com.example.meowmba.core.agentic.AgenticGoal> = emptyList(),
    agenticModelConfig: com.example.meowmba.core.agentic.AgenticModelConfig.Snapshot =
        com.example.meowmba.core.agentic.AgenticModelConfig.Snapshot(
            baseUrl = "",
            apiKeyRef = "",
            modelName = com.example.meowmba.core.agentic.AgenticModelConfig.DEFAULT_MODEL,
            configured = false,
        ),
    sshCapabilitySummary: String = "not probed",
    onCreateAgenticGoal: (String) -> Unit = {},
    onTickAgenticGoal: (String) -> Unit = {},
    onTickOpenAgenticGoals: () -> Unit = {},
    onApproveAgenticGoal: (String) -> Unit = {},
    onRejectAgenticGoal: (String) -> Unit = {},
    onRefreshAgenticTasks: () -> Unit = {},
    onSaveAgenticModelConfig: (String, String, String, String) -> Unit = { _, _, _, _ -> },
    lumenReflexGain: Float = 1f,
    onLumenReflexGainChange: (Float) -> Unit = {},
    avatarFpsTarget: Int = 30,
    onAvatarFpsTargetChange: (Int) -> Unit = {},
    computerPower: com.example.meowmba.core.config.ComputerPowerState =
        com.example.meowmba.core.config.ComputerPowerState.Idle,
    onComputerPowerChange: (com.example.meowmba.core.config.ComputerPowerState) -> Unit = {},
    computerIdleMinutes: Int = 5,
    onComputerIdleMinutesChange: (Int) -> Unit = {},

    computerPhoneProbeSummary: String = "Checking this phone…",
    computerPhoneReady: Boolean = false,
    computerSetupStatus: com.example.meowmba.core.computer.ComputerSetupStatus =
        com.example.meowmba.core.computer.ComputerSetupStatus.NotSetUp,
    computerStatusDetail: String = "",
    computerInstallLog: String = "",
    computerPowerState: com.example.meowmba.core.config.ComputerPowerState =
        com.example.meowmba.core.config.ComputerPowerState.Idle,
    computerVncUrl: String? = null,
    computerSavedProfile: ConnectionProfile? = null,
    computerShowInstallPrompt: Boolean = false,
    onComputerSaveProfile: (ConnectionProfile, String) -> Unit = { _, _ -> },
    onComputerTestConnection: (ConnectionProfile, String) -> Unit = { _, _ -> },
    onComputerInstall: (ConnectionProfile, String) -> Unit = { _, _ -> },
    onComputerOpenTerminal: () -> Unit = {},
    onComputerOpenServerTerminal: (ConnectionProfile) -> Unit = {},
    onRefreshComputerPhone: () -> Unit = {},
    computerVerifiedProfile: ConnectionProfile? = null,
    onComputerOpenDesktop: (String) -> Unit = {},
    onComputerConfirmInstallPrompt: () -> Unit = {},
    onOpenAuto: () -> Unit = {},
    onSaved: () -> Unit = {},
    onClose: () -> Unit
) {
    var page by rememberSaveable(initialPage) {
        mutableStateOf(initialPage?.takeIf { requested -> SETTINGS_CATEGORIES.any { it.title == requested } })
    }
    if (!com.example.meowmba.core.config.PublicBuildPolicy.integrationsEnabled &&
        page in setOf(COMPUTER_TOOLS_TITLE, "Music & video", "Connections & memory")) {
        BackHandler { page = null }
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(com.example.meowmba.core.config.PublicBuildPolicy.UNAVAILABLE)
            Button(onClick = { page = null }) { Text("Back to settings") }
        }
        return
    }
    if (page == "Smart Ring") {
        val context = androidx.compose.ui.platform.LocalContext.current
        LaunchedEffect(Unit) {
            context.startActivity(android.content.Intent(context, com.example.meowmba.core.ring.SmartRingActivity::class.java))
            page = null
        }
        return
    }
    var accessSetup by rememberSaveable { mutableStateOf(false) }
    if (accessSetup) androidx.compose.ui.window.Dialog(onDismissRequest = { accessSetup = false },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth().fillMaxHeight(0.94f)) {
            com.example.meowmba.ui.flow.AccessSetupGuide(onClose = { accessSetup = false })
        }
    }
    var opencodeKey by remember { mutableStateOf(secureStorage.getApiKey("opencode") ?: "") }
    var defaultBrain by remember { mutableStateOf(secureStorage.getPreference("default_brain") ?: "openrouter") }
    var brainMenuOpen by remember { mutableStateOf(false) }
    val sshRegistry = remember { com.example.meowmba.core.ssh.SshHostRegistry(secureStorage) }
    var sshName by remember { mutableStateOf("meow-nb") }
    var sshHost by remember { mutableStateOf("") }
    var sshPort by remember { mutableStateOf("22") }
    var sshUser by remember { mutableStateOf("") }
    var sshPassword by remember { mutableStateOf("") }
    var savedServers by remember { mutableStateOf(sshRegistry.list().map { it.name }) }
    var showKey by remember { mutableStateOf(false) }
    var opencodeEndpoint by remember { mutableStateOf(secureStorage.getEndpoint("opencode") ?: "") }
    var imageService by remember { mutableStateOf(ImageServiceSettings.selected(secureStorage)) }
    val scroll = rememberScrollState()
    LaunchedEffect(page) { scroll.scrollTo(0) }
    val saveProviders: () -> Unit = {
        if (page == "AI & models" && com.example.meowmba.core.config.PublicBuildPolicy.integrationsEnabled) {
        secureStorage.saveApiKey("opencode", opencodeKey.trim())
        secureStorage.savePreference("default_brain", defaultBrain)
        secureStorage.saveEndpoint("opencode", opencodeEndpoint)
        onSaved()
        }
    }
    val back = {
        saveProviders()
        if (page != null) page = null else onClose()
    }
    BackHandler(onBack = back)

    if (page == COMPUTER_TOOLS_TITLE) {
        ComputerToolsScreen(
            onClose = { page = null },
            onOpenComputerFiles = onOpenComputerFiles,
            agenticRuntimeV1 = agenticRuntimeV1,
            onAgenticRuntimeV1Change = onAgenticRuntimeV1Change,
            connectionProfiles = connectionProfiles,
            onSaveConnectionProfile = onSaveConnectionProfile,
            onDeleteConnectionProfile = onDeleteConnectionProfile,
            onSaveAgenticCredential = onSaveAgenticCredential,
            agenticGoals = agenticGoals,
            agenticModelConfig = agenticModelConfig,
            sshCapabilitySummary = sshCapabilitySummary,
            onCreateAgenticGoal = onCreateAgenticGoal,
            onTickAgenticGoal = onTickAgenticGoal,
            onTickOpenAgenticGoals = onTickOpenAgenticGoals,
            onApproveAgenticGoal = onApproveAgenticGoal,
            onRejectAgenticGoal = onRejectAgenticGoal,
            onRefreshAgenticTasks = onRefreshAgenticTasks,
            onSaveAgenticModelConfig = onSaveAgenticModelConfig,
            computerPhoneProbeSummary = computerPhoneProbeSummary,
            computerPhoneReady = computerPhoneReady,
            computerSetupStatus = computerSetupStatus,
            computerStatusDetail = computerStatusDetail,
            computerInstallLog = computerInstallLog,
            computerVncUrl = computerVncUrl,
            computerSavedProfile = computerSavedProfile,
            onComputerSaveProfile = onComputerSaveProfile,
            onComputerTestConnection = onComputerTestConnection,
            onComputerInstall = onComputerInstall,
            onComputerOpenTerminal = onComputerOpenTerminal,
            onComputerOpenDesktop = onComputerOpenDesktop,
            computerPower = computerPower,
            onComputerPowerChange = onComputerPowerChange,
            computerIdleMinutes = computerIdleMinutes,
            onComputerIdleMinutesChange = onComputerIdleMinutesChange,
            onComputerOpenServerTerminal = onComputerOpenServerTerminal,
            onRefreshComputerPhone = onRefreshComputerPhone,
            computerVerifiedProfile = computerVerifiedProfile,
        )
        return
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = back) {
                    Icon(Icons.Default.ArrowBack, contentDescription = if (page == null) "Close settings" else "Back to settings")
                }
                Text(page ?: "Settings", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            }
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(scroll)
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            if (page == null) {
            Text(
                text = "Everything in its place. Tap a category to open its options.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(10.dp))
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Finish setup", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text("AI, voice, images and connections.", style = MaterialTheme.typography.bodySmall)
                    }
                    Button(onClick = { saveProviders(); onOpenSetup() }) { Text("Start setup") }
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
            OutlinedButton(onClick = { accessSetup = true }, modifier = Modifier.fillMaxWidth()) {
                Text("Connect apps & tools — guided access")
            }
            SETTINGS_CATEGORIES.filter { com.example.meowmba.core.config.PublicBuildPolicy.integrationsEnabled || it.title !in setOf(COMPUTER_TOOLS_TITLE, "Music & video", "Connections & memory") }.forEach { category ->
                SettingsCategoryCard(category) { page = category.title }
                Spacer(Modifier.height(10.dp))
            }
            }
            if (page == "Neural / Lumen") {
                OutlinedButton(onClick = onOpenBrain, modifier = Modifier.fillMaxWidth()) {
                    Text("Open Brain activity")
                }
                Text("Advanced parameters", style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface)
                Text("Watch the avatar and send Pet or Feed inputs. The computer brain pauses while settings cover the avatar.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                NeuralSettingsSection(
                    maleCnsServer = maleCnsServer,
                    onPairMaleCnsServer = onPairMaleCnsServer,
                    onUsePairedComputerForMaleCns = onUsePairedComputerForMaleCns,
                    onTestMaleCnsServer = onTestMaleCnsServer,
                    onPairComputer = onPairComputerForMaleCns,
                    mode = neuralMode, substrate = neuralSubstrate, traceConsent = neuralTraceConsent,
                    diagnostics = neuralDiagnostics, showNeuralCoreControls = true,
                    onModeChanged = onNeuralMode, onSubstrateChanged = onNeuralSubstrate,
                    onTraceConsentChanged = onNeuralTrace, onReset = onNeuralReset,
                    lumenReflexV2 = lumenReflexV2,
                    onLumenReflexV2Change = onLumenReflexV2Change,
                    reflexGain = lumenReflexGain,
                    onReflexGainChange = onLumenReflexGainChange,
                    avatarFpsTarget = avatarFpsTarget,
                    onAvatarFpsTargetChange = onAvatarFpsTargetChange,
                    onOpenComputerTools = { page = COMPUTER_TOOLS_TITLE },
                )
            }
            if (page == "Backup & updates") {
                BackupUpdatesPanel()
            }
            if (page == "Help & feedback") {
                BetaHelpCard()
            Text("Support", style = MaterialTheme.typography.titleMedium)
            Text("Share a small report with the app version, runtime health, microphone/camera modes and recent exit codes. Chats, recordings, credentials and raw logs are excluded.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = onShareDiagnostics) { Text("Share diagnostics") }

            }
            if (page == "Voice & behavior") {
            integration?.let { IntegrationPanel(it, onStartDuplex) }
            Text("Recognition", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            OutlinedButton(onClick = onOpenVoiceModels, modifier = Modifier.fillMaxWidth()) { Text("Voice recognition & voice models") }

            Spacer(modifier = Modifier.height(24.dp))

            Text("Listening and wake", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Spacer(modifier = Modifier.height(8.dp))
            SettingsTextField(
                value = companionName,
                onValueChange = onCompanionNameChange,
                label = { Text("Companion name (wake phrase: \"Hey $companionName\")") },
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = "Also always answers to \"Hey Memba\" and \"Hey Meow\".",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(8.dp))

            VoiceToggle(
                label = "Wake phrase",
                description = "Always-on listening for the wake phrase while the app is open. Runs on-device.",
                checked = wakeWordEnabled,
                onCheckedChange = onWakeWordChange
            )
            VoiceToggle(
                label = "Always-on mic in face mode",
                description = "Keeps the mic live while the companion face is up: just talk, " +
                    "no wake phrase needed. When Meow sees you, the mic stays on either way " +
                    "and listens a bit longer so mid-sentence pauses are not cut off.",
                checked = !requireWakeWordInFace,
                onCheckedChange = { onRequireWakeInFaceChange(!it) }
            )
            VoiceToggle(
                label = "Background wake phrase",
                description = "Keeps listening with the screen off via a persistent " +
                    "notification (foreground service). Uses more battery. Requires " +
                    "the wake phrase to be enabled.",
                checked = backgroundListeningEnabled,
                onCheckedChange = onBackgroundListeningChange
            )
            VoiceToggle(
                label = "Keep screen on in face mode",
                description = "Prevents the display from sleeping while the face is up. " +
                    "Uses a lot of battery — leave off unless this is a plugged-in desk pet.",
                checked = keepScreenOnInFaceMode,
                onCheckedChange = onKeepScreenOnChange
            )
            VoiceToggle(
                label = "Watch mode (screen awareness)",
                description = "Meow glances at your screen every few seconds so it can react and comment on what you're doing.",
                checked = watchModeEnabled,
                onCheckedChange = onWatchModeChange
            )

            Text("Voice replies and TTS", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)

            VoiceToggle(
                label = "Commentary mode",
                description = "While watching, Meow may speak a short helpful comment now and then (max once every 5 minutes).",
                checked = commentaryEnabled,
                onCheckedChange = onCommentaryChange
            )
            VoiceToggle(
                label = "Road alerts",
                description = "Official AZ511 road work in Arizona, community reports elsewhere, and OpenStreetMap cameras. Coverage is incomplete; mobile police reports are not guaranteed. Requires location.",
                checked = roadAlertsEnabled,
                onCheckedChange = onRoadAlertsChange
            )
            if (roadAlertsEnabled) roadAlertStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            VoiceToggle(
                label = "Random idle scenes",
                description = "Mix chases, reading and occasional hats with quiet gestures while the avatar is resting.",
                checked = idleScenesEnabled,
                onCheckedChange = onIdleScenesChange,
            )

            VoiceToggle(
                label = "Conversation mode",
                description = "Keep listening for your next question after a completed reply.",
                checked = conversationMode,
                onCheckedChange = onConversationModeChange
            )

            VoiceToggle(
                label = "Idle chatter",
                description = "Occasional unprompted one-liners while idle — at most once per hour.",
                checked = idleChatterEnabled,
                onCheckedChange = onIdleChatterChange
            )

            SpokenInterruptionControls(
                enabled = bargeInEnabled,
                sensitivity = interruptionSensitivity,
                onEnabledChange = onBargeInChange,
                onSensitivityChange = onInterruptionSensitivityChange,
            )
            Text("Advanced tuning", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text("Conversation, commentary, idle behavior and interruption controls are kept together here.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            Spacer(modifier = Modifier.height(12.dp))
            if (page == "Phone & device") {
            OutlinedButton(onClick = { accessSetup = true }) { Text("Calendar, Gmail & tool access guide") }

            VoiceToggle(
                label = "Cover-screen avatar",
                description = "Use your selected avatar in a compact layout when Meow is opened on a supported foldable cover display. Requires your phone's cover-app setup; does not replace its lock screen or launch automatically when folded.",
                checked = coverAvatarEnabled,
                onCheckedChange = onCoverAvatarChange,
            )
            FlipCoverSetupCard(showOnAllDevices = true)
            WirelessAvatarSettings()

            if (com.example.meowmba.BuildConfig.PHONE_AUTOMATION_ENABLED) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "UI automation",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Meow can find, tap, type and scroll on-screen when you ask. " +
                        "It uses the system accessibility service and stays OFF until you enable it. " +
                        "Phone tasks require approval; consequential actions keep their separate confirmation or manual handoff.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(onClick = onOpenAccessibility) {
                    Text("Open accessibility settings")
                }

                PhoneRecipeSettings()
            }


            // ── Home screen ────────────────────────────────────────────────
            val context = LocalContext.current
            fun homeIsMeow(): Boolean {
                val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                val resolved = context.packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                return resolved?.activityInfo?.packageName == context.packageName
            }
            // Re-checked every time the screen resumes (e.g. back from Android's chooser).
            var isDefaultHome by remember { mutableStateOf(homeIsMeow()) }
            val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
            DisposableEffect(lifecycle) {
                val observer = androidx.lifecycle.LifecycleEventObserver { _, e ->
                    if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) isDefaultHome = homeIsMeow()
                }
                lifecycle.addObserver(observer)
                onDispose { lifecycle.removeObserver(observer) }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Home screen",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = if (isDefaultHome) {
                    "MEOWMBA is your default home screen."
                } else {
                    "MEOWMBA can be your home screen so the cat is always there. " +
                        "Set it as the default home app; it is fully reversible from " +
                        "the same screen."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            // Owner: always open Android's default-home chooser, whether or not Meow is the home app now
            // (Android can drop the choice, e.g. after crashes, and the owner wants one tap to fix it).
            OutlinedButton(onClick = {
                val tries = listOf(
                    Intent(Settings.ACTION_HOME_SETTINGS),
                    Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
                )
                tries.firstOrNull { runCatching { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess }
            }, modifier = Modifier.testTag("settings_set_home")) {
                Text(if (isDefaultHome) "Choose home screen" else "Set as home screen")
            }

            // Base controls appear only after a real body link exists. Setup
            // belongs in the guided wizard; an unattached phone should not be
            // confronted with hardware-specific controls.
            val physicalBaseAttached = com.example.meowmba.core.robot.RobotBaseControlPolicy.CONTROL_AVAILABLE &&
                robotStatus.contains("body", ignoreCase = true) &&
                !robotStatus.contains("simulated", ignoreCase = true) &&
                !robotStatus.contains("offline", ignoreCase = true)
            if (physicalBaseAttached) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "LOOI base",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "LOOI is attached. Current: $robotStatus.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Enable LOOI body", style = MaterialTheme.typography.bodyLarge)
                }
                Switch(checked = robotBodyEnabled, onCheckedChange = onRobotBodyChange)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Connect over Bluetooth", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Uses the attached base over Bluetooth. Turn off to use Wi-Fi/TCP instead.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = robotUseBluetooth, onCheckedChange = onRobotUseBluetoothChange)
            }
            if (robotUseBluetooth) {
                OutlinedTextField(
                    value = robotBtAddress,
                    onValueChange = onRobotBtAddressChange,
                    label = { Text("Paired device MAC (e.g. 02:00:00:00:00:54)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(onClick = onRobotScan, enabled = !robotScanning) {
                    Text(if (robotScanning) "Scanning for bases…" else "Find base (scan)")
                }
                if (robotScanResults.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        "Tap your LOOI base to use its address:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    robotScanResults.forEach { (name, address) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onRobotBtAddressChange(address) }
                                .padding(vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(name, style = MaterialTheme.typography.bodyMedium)
                                Text(address, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (address == robotBtAddress) {
                                Text("in use", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                } else if (!robotScanning && robotScanResults.isEmpty()) {
                    // Shown only after a scan ran and saw nothing.
                }
            } else {
                OutlinedTextField(
                    value = robotHost,
                    onValueChange = onRobotHostChange,
                    label = { Text("Base host (IP)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedTextField(
                    value = robotPort,
                    onValueChange = onRobotPortChange,
                    label = { Text("Base port") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            }

            if (routines.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Routines",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Scheduled moments when Meow speaks up on its own.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(onClick = onOpenRoutineTools) { Text("Open Tools") }
                routines.forEach { routine ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(routine.name, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                routine.whenLabel,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (routine.detail.isNotBlank()) Text(
                                routine.detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = routine.enabled,
                            onCheckedChange = { onRoutineToggle(routine.id, it) }
                        )
                    }
                }
                if (routines.any { it.enabled && it.needsAlarmAccess }) {
                    TextButton(onClick = onRoutineAlarmAccess) { Text("Open Alarms & reminders") }
                }
            }
            }
            if (page == "Images") {
            ImageGenerationSetup(secureStorage, onSelected = {
                imageService = it
                if (it == ImageService.CUSTOM) onImageServerUrlChange(secureStorage.getPreference("image_server_url").orEmpty())
            })
            if (imageService == ImageService.LOCAL || imageService == ImageService.LEGACY) {
            HorizontalDivider(Modifier.padding(vertical = 20.dp))
            // On-device image generation (stable-diffusion.cpp, native GGUF weights)
            Text("Image generation", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            val imageOption = com.example.meowmba.core.agent.ImageModelCatalog.options.first()
            Text(imageOption.displayName, color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold)
            Text(imageOption.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                "${imageOption.approxSize} · ${imageOption.minRamGb}GB+ RAM. Runs fully on-device; " +
                    "generation can take several minutes and needs substantial free memory.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            // imageModelInstalled() is a disk stat — check it once per composition and
            // whenever a download's state changes, not on every recomposition (this
            // composable body also re-runs on unrelated keystrokes elsewhere on this
            // screen, e.g. the companion name / Hermes URL fields).
            var imageModelInstalledNow by remember { mutableStateOf(imageModelInstalled()) }
            var imageCancelWarning by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(imageModelDownload) { imageModelInstalledNow = imageModelInstalled() }
            when {
                imageModelInstalledNow -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Installed", color = MaterialTheme.colorScheme.primary, fontSize = 12.sp)
                        Spacer(modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            onDeleteImageModel()
                            imageModelInstalledNow = false
                        }) {
                            Text("Delete", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                        }
                    }
                }
                imageModelDownload != null && !imageModelDownload.done && imageModelDownload.error == null -> {
                    if (imageModelDownload.fraction != null) {
                        LinearProgressIndicator(
                            progress = { imageModelDownload.fraction!! },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            "${(imageModelDownload.fraction!! * 100).toInt()}% · " +
                                "${imageModelDownload.received / 1_048_576} MB",
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(
                            "${imageModelDownload.received / 1_048_576} MB…",
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp
                        )
                    }
                    TextButton(onClick = { imageCancelWarning = onCancelImageModelDownload() }) { Text("Cancel download") }
                    imageCancelWarning?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
                }
                imageModelDownload?.error != null -> {
                    Text(imageModelDownload.error, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                    TextButton(onClick = onDownloadImageModel) {
                        Text("Retry", color = MaterialTheme.colorScheme.primary, fontSize = 12.sp)
                    }
                }
                else -> {
                    OutlinedButton(onClick = onDownloadImageModel) {
                        Text("Download (${imageOption.approxSize})", fontSize = 12.sp)
                    }
                }
            }
            Text(
                text = "A downloaded model is required for local images. If generation fails, Meow reports the error; it does not substitute a drawing.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            }
            if (imageService == ImageService.LEGACY) {
            Spacer(modifier = Modifier.height(16.dp))
            SettingsTextField(
                value = imageServerUrl,
                onValueChange = onImageServerUrlChange,
                label = { Text("Image server URL (optional)") },
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = "Your own image-generation server, e.g. " +
                    "http://192.0.2.15:9100. Leave blank to always use " +
                    "on-device generation.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            VoiceToggle(
                label = "Prefer server for images",
                description = "Try the server above before on-device generation. " +
                    "Falls back to on-device if the server is unreachable.",
                checked = preferServerImageGen,
                onCheckedChange = onPreferServerImageGenChange
            )
            }
            }
            if (page == "Music & video") {
            Spacer(modifier = Modifier.height(24.dp))

            // Music generation (opt-in remote server only — no on-device generator)
            Text("Music generation", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Spacer(modifier = Modifier.height(8.dp))
            SettingsTextField(
                value = musicServerUrl,
                onValueChange = onMusicServerUrlChange,
                label = { Text("Music server URL (optional)") },
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = "Your own music-generation server, e.g. " +
                    "http://192.0.2.15:9200. A working server is required; leaving this blank disables music generation.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(24.dp))

            // Video generation (opt-in remote server — no on-device path exists)
            Text("Video generation", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            SettingsTextField(
                value = videoServerUrl,
                onValueChange = onVideoServerUrlChange,
                label = { Text("Video server URL (optional)") },
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = "Your own video-generation server, e.g. " +
                    "http://192.0.2.15:9300. A working server is required. Generation can take several minutes per clip.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(24.dp))

            }
            if (page == "Connections & memory" && com.example.meowmba.core.config.PublicBuildPolicy.integrationsEnabled) {
            Text(
                "Bridge, servers, shared memory and hosted avatar brains.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            SettingsSectionCard(
                title = "Semantic memory",
                summary = "Optional meow-mem0 service. Leave blank to keep memory on-device only.",
            ) {
                SettingsTextField(
                    value = mem0ServerUrl,
                    onValueChange = onMem0ServerUrlChange,
                    label = { Text("Semantic memory server URL") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "Example: http://192.0.2.10:11438 — new conversation facts sync so a server-side brain can recall them.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(12.dp))
            }

            Spacer(modifier = Modifier.height(24.dp))

            if (page == "Appearance") {
            Text("Color mode", style = MaterialTheme.typography.titleMedium)
            AppearanceMode.entries.forEach { mode ->
                Row(Modifier.fillMaxWidth().clickable { onAppearanceModeChange(mode) }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = appearanceMode == mode, onClick = { onAppearanceModeChange(mode) })
                    Text(mode.name.lowercase().replaceFirstChar { it.titlecase() })
                }
            }
            Text("App theme", style = MaterialTheme.typography.titleMedium)
            AppTheme.entries.forEach { theme ->
                Row(Modifier.fillMaxWidth().clickable { onAppThemeChange(theme) }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = appTheme == theme, onClick = { onAppThemeChange(theme) })
                    Text(theme.name.lowercase().replaceFirstChar { it.titlecase() })
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 16.dp))
            // Avatar: which face the companion wears. The full picker (with previews
            // and the animation shelf) lives on the Avatar tile; this is the same
            // setting for anyone who looks for it here first.
            Text("Avatar", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Spacer(modifier = Modifier.height(8.dp))
            AvatarStyle.entries.filter { it.pack == null }.forEach { option ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onAvatarStyleChange(option) }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = option == avatarStyle,
                        onClick = { onAvatarStyleChange(option) },
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column {
                        Text(option.label, color = MaterialTheme.colorScheme.onSurface)
                        Text(
                            option.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            }
            if (page == "Driving" || page == "Auto") {
                Text("Driving and navigation now live together in Auto.")
                TextButton(onClick = onOpenAuto) { Text("Open Auto") }
            }
            if (page == "Connections & memory" && com.example.meowmba.core.config.PublicBuildPolicy.integrationsEnabled) {
            SettingsSectionCard(
                title = "Desktop Bridge",
                summary = "Pair once with the desktop helper. Network first; USB tunnel when the LAN cannot connect.",
            ) {
                DesktopBridgeSection(
                    secureStorage,
                    usbAutoBridgeEnabled = usbAutoBridgeEnabled,
                    onUsbAutoBridgeChange = onUsbAutoBridgeChange,
                    showHeading = false,
                )
            }
            Spacer(Modifier.height(12.dp))

            SettingsSectionCard(
                title = "Server brains",
                summary = "Hosted neural brains available when a compatible server is paired.",
            ) {
                val maleReady = maleCnsServer.paired
                Text(
                    if (maleReady) "MaleCNS is paired${maleCnsServer.serverName.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()}."
                    else "MaleCNS runs the full fly graph on Meow or another compatible server. Pair it under Neural / Lumen, then select it here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = maleReady) { onNeuralSubstrate(com.example.meowmba.core.neural.NeuralSubstrate.MALECNS_REMOTE) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = neuralSubstrate == com.example.meowmba.core.neural.NeuralSubstrate.MALECNS_REMOTE,
                        onClick = { if (maleReady) onNeuralSubstrate(com.example.meowmba.core.neural.NeuralSubstrate.MALECNS_REMOTE) },
                        enabled = maleReady,
                    )
                    Column(Modifier.weight(1f)) {
                        Text("MaleCNS · server brain", color = MaterialTheme.colorScheme.onSurface)
                        Text(
                            if (maleReady) "Use the paired MaleCNS graph for avatar reactions."
                            else "Unavailable until a MaleCNS server is paired.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (neuralSubstrate == com.example.meowmba.core.neural.NeuralSubstrate.MALECNS_REMOTE) {
                    TextButton(onClick = { onNeuralSubstrate(com.example.meowmba.core.neural.NeuralSubstrate.RATE) }) {
                        Text("Switch back to local Rate brain")
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            }
            if (page == "AI & models") {
            OutlinedButton(onClick = { saveProviders(); onOpenModels() }, modifier = Modifier.fillMaxWidth()) { Text("Open LLM settings") }
            Text(if (com.example.meowmba.core.config.PublicBuildPolicy.integrationsEnabled) "OpenRouter, OpenAI and vision settings are now in their cards on the AI and models page." else "Offline Basic is included. Optional local models and downloads are on the AI page.", style = MaterialTheme.typography.bodySmall)
            VoiceToggle(
                label = "Agent brain",
                description = "Understands natural tool commands (\"make a file called todo.txt\") " +
                    "using the active model. Select a local model on the AI and models page for fully " +
                    "offline use — a local model file must be present.",
                checked = agentBrainEnabled,
                onCheckedChange = onAgentBrainChange
            )
            Spacer(modifier = Modifier.height(8.dp))
            if (com.example.meowmba.core.config.PublicBuildPolicy.integrationsEnabled) {
            SettingsTextField(
                value = hermesAgentUrl,
                onValueChange = onHermesUrlChange,
                label = { Text("Hermes agent endpoint (optional)") },
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = "OpenAI-compatible agent (hermes-agent v0.19+), e.g. http://192.0.2.15:8642. " +
                    "Leave blank for on-device routing only.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(24.dp))



            // BigPickle (OpenCode Zen) — free fallback brain, can be made the default.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("BigPickle (OpenCode Zen)", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                Spacer(modifier = Modifier.width(8.dp))
                KeyStatusBadge(opencodeKey.isNotBlank(), "BigPickle")
            }
            BeginnerHelp("A free fallback brain from OpenCode Zen. Sign up at opencode.ai to get a key — no payment needed to start.")
            ApiKeyField(
                value = opencodeKey,
                onValueChange = { opencodeKey = it; secureStorage.saveApiKey("opencode", it.trim()) },
                label = "OpenCode Zen API key",
                show = showKey,
                onToggleShow = { showKey = !showKey },
            )
            CopyKeyButton(opencodeKey, "Copy BigPickle key")
            ApiKeyLink(
                url = "https://opencode.ai/zen",
                label = "Get a BigPickle / OpenCode Zen key",
            )
            ProviderEndpointField(
                value = opencodeEndpoint,
                onValueChange = { opencodeEndpoint = it },
                label = "OpenCode Zen base URL (optional)",
                helper = "Leave blank for https://opencode.ai/zen/v1.",
            )
            Spacer(modifier = Modifier.height(8.dp))
            Box {
                OutlinedButton(onClick = { brainMenuOpen = true }) {
                    Text("Default brain: " + brainLabel(defaultBrain))
                }
                DropdownMenu(expanded = brainMenuOpen, onDismissRequest = { brainMenuOpen = false }) {
                    BRAIN_CHOICES.forEach { (id, label) ->
                        DropdownMenuItem(
                            text = { Text(label) },
                            onClick = { defaultBrain = id; brainMenuOpen = false },
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            }
            Text("Local downloads, Hugging Face access and model files now live in AI and models → Local.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = onOpenModels, modifier = Modifier.fillMaxWidth()) { Text("Open LLM model settings") }
            }
            if (page == "Connections & memory" && com.example.meowmba.core.config.PublicBuildPolicy.integrationsEnabled) {
            SettingsSectionCard(
                title = "Servers (SSH)",
                summary = "Previously connected hosts stay saved. Tap one to edit, or add a new server. Passwords stay encrypted on this phone.",
            ) {
                val hosts = remember(savedServers) { sshRegistry.list() }
                if (hosts.isEmpty()) {
                    Text("No saved servers yet.", style = MaterialTheme.typography.bodySmall)
                } else {
                    Text("Saved connections", style = MaterialTheme.typography.titleSmall)
                    hosts.forEach { host ->
                        val selected = sshName.equals(host.name, ignoreCase = true) && sshHost == host.host
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    sshName = host.name
                                    sshHost = host.host
                                    sshPort = host.port.toString()
                                    sshUser = host.user
                                    sshPassword = host.password
                                },
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(host.name, style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        "${host.user}@${host.host}:${host.port}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                TextButton(onClick = {
                                    sshRegistry.delete(host.name)
                                    savedServers = sshRegistry.list().map { it.name }
                                    if (sshName.equals(host.name, ignoreCase = true)) {
                                        sshName = ""; sshHost = ""; sshUser = ""; sshPassword = ""
                                    }
                                }) { Text("Remove") }
                            }
                        }
                    }
                }
                Text(
                    if (hosts.any { it.name.equals(sshName, ignoreCase = true) }) "Edit connection" else "Add connection",
                    style = MaterialTheme.typography.titleSmall,
                )
                SettingsTextField(
                    value = sshName, onValueChange = { sshName = it },
                    label = { Text("Server name (e.g. meow-nb)") },
                    modifier = Modifier.fillMaxWidth(),
                )
                SettingsTextField(
                    value = sshHost, onValueChange = { sshHost = it },
                    label = { Text("Host (IP or hostname)") },
                    modifier = Modifier.fillMaxWidth(),
                )
                SettingsTextField(
                    value = sshPort, onValueChange = { sshPort = it },
                    label = { Text("Port") },
                    modifier = Modifier.fillMaxWidth(),
                )
                SettingsTextField(
                    value = sshUser, onValueChange = { sshUser = it },
                    label = { Text("Username") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = sshPassword, onValueChange = { sshPassword = it },
                    label = { Text("Password (encrypted on this phone)") },
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            val port = sshPort.toIntOrNull() ?: 22
                            if (sshName.isNotBlank() && sshHost.isNotBlank() && sshUser.isNotBlank()) {
                                sshRegistry.save(
                                    com.example.meowmba.core.ssh.SshHost(
                                        name = sshName.trim(), host = sshHost.trim(),
                                        port = port, user = sshUser.trim(), password = sshPassword,
                                    ),
                                )
                                savedServers = sshRegistry.list().map { it.name }
                                sshPassword = ""
                            }
                        },
                    ) { Text("Save server") }
                    TextButton(onClick = {
                        sshName = ""; sshHost = ""; sshPort = "22"; sshUser = ""; sshPassword = ""
                    }) { Text("Clear form") }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))

            if (connectionProfiles.isNotEmpty() || agenticRuntimeV1) {
                SettingsSectionCard(
                    title = "Agentic connection profiles",
                    summary = "SSH targets used when task automation is enabled. Edit under Computer & task tools → Saved connections, or pick a saved profile below to reuse host details.",
                ) {
                    if (connectionProfiles.isEmpty()) {
                        Text("No agentic profiles yet. Open Computer & task tools → Saved connections to add one.", style = MaterialTheme.typography.bodySmall)
                    } else {
                        connectionProfiles.forEach { profile ->
                            Surface(
                                shape = MaterialTheme.shapes.medium,
                                color = MaterialTheme.colorScheme.surface,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        sshName = profile.displayName
                                        sshHost = profile.host
                                        sshPort = profile.port.toString()
                                        sshUser = profile.username
                                    },
                            ) {
                                Column(Modifier.padding(12.dp)) {
                                    Text(profile.displayName, style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        "${profile.username}@${profile.host}:${profile.port}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
            }
            Spacer(modifier = Modifier.height(40.dp))

            Button(
                onClick = {
                    back()
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (page == null) "Close settings" else "Done")
            }
        }
        }
    }
}

@Composable
fun DesktopBridgeSection(
    secureStorage: SecureStorageManager,
    usbAutoBridgeEnabled: Boolean = false,
    onUsbAutoBridgeChange: ((Boolean) -> Unit)? = null,
    showHeading: Boolean = true,
) {
    if (!com.example.meowmba.core.config.PublicBuildPolicy.integrationsEnabled) { Text(com.example.meowmba.core.config.PublicBuildPolicy.UNAVAILABLE); return }
    val bridgeManager = remember { DesktopBridgeManager(secureStorage) }
    var paired by remember { mutableStateOf(bridgeManager.pairedBridge()) }
    var payload by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var messageIsError by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    if (showHeading) {
        Text("Desktop Bridge", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        Spacer(modifier = Modifier.height(4.dp))
        Text("Pair once with the desktop helper's code. If the network cannot connect, Meow tries the same trusted Mac through a configured USB tunnel. Keep the helper running; USB debugging and the Mac tunnel must be enabled.", style = MaterialTheme.typography.bodySmall)
    }
    Text("Bridge 0.9 supports Logic workflows through its menus, track and region controls, plugin Controls view and export dialogs. Each edit has an approval and audit receipt. WAV checks include loudness and true peak when the Mac has libebur128. Enable Logic in the Mac helper and grant Accessibility. Custom controls and finished mixes still need review.", style = MaterialTheme.typography.bodySmall)

    val current = paired
    if (current != null) {
        Text("Paired: ${current.name} (${current.host}:${current.port})", color = MaterialTheme.colorScheme.onSurface)
        Text(
            text = "cert ${current.certSha256.take(16)}… · requests are HMAC-signed, cert pinned",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row {
            OutlinedButton(
                enabled = !busy,
                onClick = {
                    scope.launch {
                        busy = true
                        message = bridgeManager.ping().fold(
                            onSuccess = { messageIsError = false; "Pong — desktop alive via ${bridgeManager.connectionDescription()} (ts $it)" },
                            onFailure = { messageIsError = true; it.message ?: "ping failed" }
                        )
                        busy = false
                    }
                }
            ) { Text(if (busy) "…" else "Ping") }
            Spacer(modifier = Modifier.width(12.dp))
            OutlinedButton(
                enabled = !busy,
                onClick = {
                    bridgeManager.unpair()
                    paired = null
                    message = null
                }
            ) { Text("Unpair") }
        }

        Spacer(modifier = Modifier.height(12.dp))
        BridgeWorkspaceBrowser(bridgeManager)
    } else {
        var discovered by remember {
            mutableStateOf<List<com.example.meowmba.core.bridge.DesktopBridgeProtocol.DiscoveredBridge>>(emptyList())
        }
        var scanning by remember { mutableStateOf(false) }
        var selected by remember {
            mutableStateOf<com.example.meowmba.core.bridge.DesktopBridgeProtocol.DiscoveredBridge?>(null)
        }
        var pairCode by remember { mutableStateOf("") }
        val discovery = remember { com.example.meowmba.core.bridge.BridgeDiscovery() }

        Text(
            text = "Run `meowmba-bridge.py --pair` on a computer on this network, then find it here and enter the code it shows.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            enabled = !busy && !scanning,
            onClick = {
                scope.launch {
                    scanning = true
                    message = null
                    discovered = discovery.discover()
                    if (discovered.isEmpty()) {
                        messageIsError = true
                        message = "No desktops heard — is the daemon running? Is the phone on the same Wi-Fi?"
                    }
                    scanning = false
                }
            }
        ) { Text(if (scanning) "Listening…" else "Find desktops") }

        discovered.forEach { d ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { selected = d }
                    .padding(vertical = 6.dp)
            ) {
                RadioButton(selected = selected == d, onClick = null)
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text("${d.name} · ${d.host}:${d.port}", color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp)
                    Text(
                        "cert ${d.certSha256.take(12)}…" + (if (d.pairingOpen) " · pairing open" else ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (d.pairingOpen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        selected?.let { d ->
            Spacer(modifier = Modifier.height(4.dp))
            SettingsTextField(
                value = pairCode,
                onValueChange = { pairCode = it.uppercase().take(9) },
                label = { Text("Pairing code (e.g. ABCD-1234)") },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                enabled = !busy && pairCode.length >= 8,
                onClick = {
                    scope.launch {
                        busy = true
                        message = bridgeManager.pairWithCode(d, pairCode.trim(), Build.MODEL ?: "phone").fold(
                            onSuccess = {
                                messageIsError = false
                                paired = bridgeManager.pairedBridge()
                                discovered = emptyList()
                                selected = null
                                "Paired with $it"
                            },
                            onFailure = { messageIsError = true; it.message ?: "pairing failed" }
                        )
                        busy = false
                    }
                }
            ) { Text(if (busy) "Pairing…" else "Pair ${d.name}") }
        }

        Spacer(modifier = Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = usbAutoBridgeEnabled, onCheckedChange = {
                onUsbAutoBridgeChange?.invoke(it)
            })
            Spacer(modifier = Modifier.width(8.dp))
            Column {
                Text("USB bridge discovery", color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp)
                Text(
                    text = if (usbAutoBridgeEnabled) "Checks the trusted desktop when USB reconnects; keeps pairing on disconnect" else "Discover over USB tethering; one-time code pairing is required",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
        Text("Or paste the full payload manually:", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(modifier = Modifier.height(4.dp))
        SettingsTextField(
            value = payload,
            onValueChange = { payload = it },
            label = { Text("Pairing payload") },
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedButton(
            enabled = !busy && payload.isNotBlank(),
            onClick = {
                scope.launch {
                    busy = true
                    message = bridgeManager.pair(payload.trim(), Build.MODEL ?: "phone").fold(
                        onSuccess = { messageIsError = false; paired = bridgeManager.pairedBridge(); "Paired with $it" },
                        onFailure = { messageIsError = true; it.message ?: "pairing failed" }
                    )
                    busy = false
                }
            }
        ) { Text(if (busy) "Pairing…" else "Pair with payload") }
    }

    message?.let {
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = it,
            style = MaterialTheme.typography.bodySmall,
            color = if (messageIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
        )
    }
}

/**
 * Read-only browser for the paired desktop's workspace roots (P6b).
 * Directories descend; files open a size-capped utf-8 preview. Every row the
 * daemon served is shown — escapes and sensitive names never reach the list.
 */
@Composable
fun BridgeWorkspaceBrowser(bridgeManager: DesktopBridgeManager) {
    if (!com.example.meowmba.core.config.PublicBuildPolicy.integrationsEnabled) { Text(com.example.meowmba.core.config.PublicBuildPolicy.UNAVAILABLE); return }
    var active by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var roots by remember { mutableStateOf<List<String>>(emptyList()) }
    var currentPath by remember { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<DesktopBridgeManager.BridgeFileEntry>>(emptyList()) }
    var listTruncated by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<DesktopBridgeManager.BridgeFileContent?>(null) }
    val scope = rememberCoroutineScope()

    fun load(path: String) {
        scope.launch {
            busy = true
            error = null
            bridgeManager.listFiles(path).fold(
                onSuccess = {
                    currentPath = it.path
                    entries = it.entries
                    listTruncated = it.truncated
                },
                onFailure = { error = it.message ?: "list failed" }
            )
            busy = false
        }
    }

    TextButton(
        enabled = !busy,
        onClick = {
            if (!active) {
                active = true
                scope.launch {
                    busy = true
                    roots = bridgeManager.status().getOrNull()?.workspaceRoots ?: emptyList()
                    busy = false
                    load("")
                }
            } else {
                active = false
                preview = null
                error = null
            }
        }
    ) {
        Text(if (active) "Hide workspace browser" else "Browse workspace (read-only)", color = MaterialTheme.colorScheme.primary, fontSize = 13.sp)
    }

    if (active) {
        if (roots.isEmpty()) {
            Text(
                "No workspace roots declared on the desktop — add them to ~/.meowmba-bridge/config.json",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary
            )
        }
        Text(currentPath, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, fontFamily = FontFamily.Monospace)
        Spacer(modifier = Modifier.height(4.dp))

        val floor = roots.firstOrNull()
        if (floor != null && currentPath != floor) {
            TextButton(onClick = { preview = null; load(currentPath.substringBeforeLast('/', "/")) }) {
                Text(".. (up)", color = MaterialTheme.colorScheme.primary, fontSize = 12.sp)
            }
        }

        error?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }

        entries.forEach { entry ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !busy) {
                        preview = null
                        if (entry.dir) {
                            load("$currentPath/${entry.name}")
                        } else {
                            scope.launch {
                                busy = true
                                error = null
                                bridgeManager.readFile("$currentPath/${entry.name}", maxBytes = 8192).fold(
                                    onSuccess = { preview = it },
                                    onFailure = { error = it.message ?: "read failed" }
                                )
                                busy = false
                            }
                        }
                    }
                    .padding(vertical = 4.dp)
            ) {
                Text(
                    text = if (entry.dir) "[dir] ${entry.name}" else "${entry.name} · ${entry.size / 1024} KB",
                    color = if (entry.dir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    fontSize = 12.sp,
                    fontFamily = if (entry.dir) FontFamily.Default else FontFamily.Monospace
                )
            }
        }
        if (listTruncated) {
            Text("…listing capped by the desktop", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        preview?.let { file ->
            Spacer(modifier = Modifier.height(8.dp))
            Surface(color = MaterialTheme.colorScheme.surface, shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp)) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            file.path.substringAfterLast('/'),
                            color = MaterialTheme.colorScheme.onSurface,
                            fontSize = 12.sp,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { preview = null }) { Text("Close", fontSize = 11.sp) }
                    }
                    Text(
                        file.content.take(4000),
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    if (file.truncated || file.content.length > 4000) {
                        Text(
                            "preview capped — full file is ${file.size / 1024} KB on the desktop",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun SpokenInterruptionControls(
    enabled: Boolean,
    sensitivity: SpokenInterruptionSensitivity,
    onEnabledChange: (Boolean) -> Unit,
    onSensitivityChange: (SpokenInterruptionSensitivity) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth()
                .testTag("spoken-interruption-toggle")
                .toggleable(value = enabled, role = Role.Switch, onValueChange = onEnabledChange)
                .semantics(mergeDescendants = true) {}
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Interrupt spoken replies", color = MaterialTheme.colorScheme.onSurface)
                Text("Allow a steady spoken phrase to stop Meow while a reply is playing. Echo filtering still applies.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(16.dp))
            Switch(checked = enabled, onCheckedChange = null)
        }
        Text("On-screen Stop and the microphone button remain available. Follow-ups after completed replies use Conversation mode and wake-word settings.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        Text("Spoken interruption sensitivity", style = MaterialTheme.typography.titleSmall,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = .38f))
        Text(if (enabled) "Controls phrase length and how long it remains steady."
            else "Inactive while spoken interruption is off.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.selectableGroup()) {
            SpokenInterruptionSensitivity.entries.forEach { option ->
                val (label, description) = when (option) {
                    SpokenInterruptionSensitivity.LOW -> "Low" to "Requires a longer phrase that stays steady for longer."
                    SpokenInterruptionSensitivity.BALANCED -> "Balanced" to "A middle ground for phrase length and steadiness."
                    SpokenInterruptionSensitivity.HIGH -> "High" to "Accepts a shorter phrase sooner; may interrupt more easily."
                }
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .testTag("spoken-interruption-sensitivity-${option.storageKey}")
                        .selectable(selected = sensitivity == option, enabled = enabled, role = Role.RadioButton,
                            onClick = { if (enabled) onSensitivityChange(option) })
                        .semantics(mergeDescendants = true) {}
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = sensitivity == option, onClick = null, enabled = enabled)
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(label, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = .38f))
                        Text(description, style = MaterialTheme.typography.bodySmall,
                            color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .38f))
                    }
                }
            }
        }
    }
}

@Composable
fun VoiceToggle(
    label: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, color = MaterialTheme.colorScheme.onSurface)
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(modifier = Modifier.width(16.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OpenRouterModelPicker(
    label: String,
    selectedId: String,
    models: List<OpenRouterModel>,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val selected = models.firstOrNull { it.id == selectedId }
    val display = selected?.let { "${it.name}${if (it.free) " · free" else ""}" } ?: selectedId
    val shown = remember(models, query) {
        val q = query.trim()
        val base = if (q.isEmpty()) models else models.filter {
            it.id.contains(q, ignoreCase = true) || it.name.contains(q, ignoreCase = true)
        }
        base.take(80)
    }
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
    ) {
        TextField(
            value = if (expanded) query else display,
            onValueChange = { query = it; expanded = true },
            label = { Text(label) },
            placeholder = { Text("Type to search", color = MaterialTheme.colorScheme.onSurfaceVariant) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                focusedTextColor = MaterialTheme.colorScheme.onSurface,
                unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
            ),
        )
        ExposedDropdownMenu(
            shape = MaterialTheme.shapes.medium,
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            border = com.example.meowmba.ui.theme.cartoonBorder(),
            tonalElevation = 0.dp,
            expanded = expanded && (shown.isNotEmpty() || query.isNotBlank()),
            onDismissRequest = { expanded = false; query = "" },
        ) {
            if (query.isNotBlank() && models.none { it.id == query.trim() }) {
                DropdownMenuItem(text = { Text("Use model ID: ${query.trim()}") }, onClick = {
                    onSelect(query.trim()); query = ""; expanded = false
                })
            }
            shown.forEach { model ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(model.name, color = MaterialTheme.colorScheme.onSurface)
                            Text(
                                model.id + if (model.free) " · free" else "",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 11.sp,
                            )
                        }
                    },
                    onClick = {
                        onSelect(model.id)
                        query = ""
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun KeyStatusBadge(configured: Boolean, providerName: String) {
    Surface(
        color = if (configured) MaterialTheme.colorScheme.primary.copy(alpha = 0.15f) else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.15f),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
    ) {
        Text(
            text = if (configured) "\u2713 Connected" else "Not set",
            color = if (configured) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun CopyKeyButton(key: String, label: String = "Copy") {
    val clipboard = LocalClipboardManager.current
    var justCopied by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(justCopied) {
        if (justCopied) {
            kotlinx.coroutines.delay(1500)
            justCopied = false
        }
    }
    OutlinedButton(
        onClick = {
            if (key.isNotBlank()) {
                clipboard.setText(AnnotatedString(key))
                justCopied = true
            }
        },
    ) {
        Text(if (justCopied) "Copied!" else label, fontSize = 12.sp)
    }
}

@Composable
private fun BeginnerHelp(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 2.dp),
    )
}

@Composable
private fun PlainStep(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 2.dp),
    )
}

@Composable
private fun ApiKeyLink(url: String, label: String) {
    val context = LocalContext.current
    Text(
        text = label,
        color = MaterialTheme.colorScheme.primary,
        fontSize = 13.sp,
        modifier = Modifier
            .padding(top = 4.dp)
            .clickable {
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            },
    )
}

@Composable
fun SettingsTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier
) {
    TextField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        modifier = modifier,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
            focusedTextColor = MaterialTheme.colorScheme.onSurface,
            unfocusedTextColor = MaterialTheme.colorScheme.onSurface
        )
    )
}

/**
 * API-key text field that hides the secret behind dots until the user taps the
 * eye toggle. Mask visually, never replace the editable value with bullets:
 * doing that corrupts existing keys when the user edits a masked field.
 */
@Composable
internal fun ApiKeyField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    show: Boolean,
    onToggleShow: () -> Unit,
) {
    TextField(
        value = value,
        onValueChange = onValueChange,
        visualTransformation = if (show) androidx.compose.ui.text.input.VisualTransformation.None else androidx.compose.ui.text.input.PasswordVisualTransformation(),
        label = { Text(label) },
        singleLine = true,
        trailingIcon = {
            IconButton(onClick = onToggleShow) {
                Icon(
                    imageVector = if (show) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                    contentDescription = if (show) "Hide key" else "Show key",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        modifier = Modifier.fillMaxWidth(),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
            focusedTextColor = MaterialTheme.colorScheme.onSurface,
            unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
            cursorColor = MaterialTheme.colorScheme.onSurface,
        ),
    )
}

/** Secondary endpoint/base-URL field with a gray helper line underneath. */
@Composable
internal fun ProviderEndpointField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    helper: String,
) {
    SettingsTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        modifier = Modifier.fillMaxWidth()
    )
    Text(
        text = helper,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}



@Composable
private fun SettingsSectionCard(title: String, summary: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
        }
    }
}

/** Route-id → display label for the "Default brain" selector. */
private fun brainLabel(id: String): String = BRAIN_CHOICES.firstOrNull { it.first == id }?.second ?: "Auto"

private val SETTINGS_CATEGORIES = listOf(
    SettingsCategory("Voice & behavior", "Recognition, voice response, speech and wake", Icons.Default.Mic),
    SettingsCategory(COMPUTER_TOOLS_TITLE, "Workspace, tasks, approvals, devices and connections", Icons.Default.Computer),
    SettingsCategory("AI & models", "AI providers, language models, routing and downloads", Icons.Default.Psychology),
    SettingsCategory("Images", if (com.example.meowmba.core.config.PublicBuildPolicy.integrationsEnabled) "AI Horde, Cloudflare and on-phone images" else "On-phone image models and saved images", Icons.Default.Image),
    SettingsCategory("Music & video", "Media-generation services", Icons.Default.Movie),
    SettingsCategory("Smart Ring", "R08 gestures, live sensor tests and scrolling", Icons.Default.Link),
    SettingsCategory("Phone & device", "Pairing, app access and device capabilities", Icons.Default.PhoneAndroid),
    SettingsCategory("Appearance", "Home view, avatar, background and visual choices", Icons.Default.Palette),
    SettingsCategory("Neural / Lumen", "Avatar reactions and diagnostics; technical parameters are under Advanced", Icons.Default.Bolt),
    SettingsCategory("Connections & memory", "Workspace memory plus desktop, SSH and service connections", Icons.Default.Link),
    SettingsCategory("Auto", "Driving, navigation and vehicle settings", Icons.Default.DirectionsCar),
    SettingsCategory("Backup & updates", "Protect keys, restore data and update safely", Icons.Default.Security),
    SettingsCategory("Help & feedback", "Beta help, testing and support", Icons.Default.HelpOutline),
)

/** Category cards navigate to a focused page, never expand a long form in the overview. */
@Composable
private fun SettingsCategoryCard(category: SettingsCategory, onOpen: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.primaryContainer) {
                Icon(category.icon, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(10.dp).size(22.dp))
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(category.title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(category.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.Default.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private val BRAIN_CHOICES = listOf(
    "auto" to "Auto (Omniroute)",
    "bigpickle" to "OpenCode Zen",
    "openrouter" to "OpenRouter",
    "openai" to "OpenAI",
    "anthropic" to "Claude / Anthropic",
    "custom" to "Custom API",
    "local" to "On-device",
)
