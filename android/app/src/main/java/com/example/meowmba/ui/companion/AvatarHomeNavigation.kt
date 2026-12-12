package com.example.meowmba.ui.companion

/** Only the launcher Home action resets navigation. Notifications and resume keep their destination. */
internal fun isAvatarHomeIntent(action: String?, categories: Set<String>?): Boolean =
    action == "android.intent.action.MAIN" && categories?.contains("android.intent.category.HOME") == true

/** Consume this delivery once so returning from a picker cannot close its owning panel. */
internal fun consumeAvatarHomeIntent(intent: android.content.Intent?): Boolean {
    if (!isAvatarHomeIntent(intent?.action, intent?.categories)) return false
    intent?.removeCategory(android.content.Intent.CATEGORY_HOME)
    return true
}

/** Navigation reset only: drafts, ongoing work, appearance and privacy preferences survive. */
internal fun CompanionState.atAvatarHome() = copy(
    features = features.copy(showCozmoScreen = false, showTaskHistory = false, selectedWorkTaskId = null, archivedWorkTask = null, taskHistoryNotice = null),
    isChatExpanded = false, isPreviewVisible = false,
    showTiles = false, showSettings = false, showModelManager = false, showAppGuide = false,
    showPrivacyDashboard = false, showMemoryScreen = false, showStudioScreen = false,
    showAssetBrowser = false, showWeatherScreen = false, showBackgroundScreen = false,
    showNavScreen = false, showAgentsScreen = false, showBusinessAgents = false,
    showProjectsScreen = false, showToolsScreen = false, showRobotScreen = false,
    showConnectorsScreen = false, showVaultScreen = false, showBrowser = false,
    showAvatarScreen = false, showAppDrawer = false, showVoiceModelScreen = false,
    showNeuralInfo = false, settingsInitialPage = null, neuralInputNotice = null,
)
