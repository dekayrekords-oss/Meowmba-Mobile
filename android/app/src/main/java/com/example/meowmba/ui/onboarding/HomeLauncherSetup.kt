package com.example.meowmba.ui.onboarding

import android.app.role.RoleManager
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable
internal fun HomeLauncherSetup(onContinue: () -> Unit) {
    val context = LocalContext.current
    val role = remember { context.getSystemService(RoleManager::class.java) }
    fun isHome() = role?.isRoleHeld(RoleManager.ROLE_HOME) == true
    var selected by remember { mutableStateOf(isHome()) }
    var error by remember { mutableStateOf(false) }
    var greeted by rememberSaveable { mutableStateOf(false) }
    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { selected = isHome() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) selected = isHome() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 18.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        WelcomeHeading("Your first hello", "Make Meow your home screen?",
            "A familiar little face. A calmer place to start. Your apps, shortcuts and Flow, together when you press Home.")
        WelcomeMeowScene(Modifier.fillMaxWidth().height(240.dp), onHello = { greeted = true })
        Text(if (greeted) "Meow! You found me. Let’s make this little world yours." else
            "Hi, I’m Meow. I can greet you from your home screen—or we can simply explore first.",
            color = WelcomeCream, style = MaterialTheme.typography.bodyLarge)
        if (selected) Text("Meow is already your home-screen launcher.", color = WelcomeMint)
        else WelcomePrimary("Choose Meow as home screen") {
            error = runCatching {
                chooser.launch(if (role?.isRoleAvailable(RoleManager.ROLE_HOME) == true)
                    role.createRequestRoleIntent(RoleManager.ROLE_HOME) else Intent(Settings.ACTION_HOME_SETTINGS))
            }.isFailure
        }
        if (error) Text("Android could not open the chooser. Open Settings → Apps → Default apps → Home app to choose Meow.", color = WelcomeCream)
        OutlinedButton(onContinue, Modifier.fillMaxWidth()) { Text(if (selected) "Continue" else "Not now", color = WelcomeCream) }
        Text("Android will ask you to choose. Your apps and data stay on the phone. Switch back anytime in Settings → Apps → Default apps → Home app.",
            color = WelcomeMint.copy(alpha = .75f), style = MaterialTheme.typography.bodySmall)
    }
}
