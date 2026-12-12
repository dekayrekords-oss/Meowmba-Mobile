package com.example.meowmba.ui.onboarding

import android.content.Context
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.meowmba.core.background.BackgroundAnimation
import com.example.meowmba.core.background.BackgroundKind
import com.example.meowmba.core.background.BackgroundSelection
import com.example.meowmba.ui.companion.*
import kotlin.math.sin

internal val WelcomeInk = Color(0xFF101725)
internal val WelcomeMint = Color(0xFFBFECCD)
internal val WelcomeCream = Color(0xFFFFF4DD)
private val WelcomeLilac = Color(0xFFD6CAFF)
private val WelcomeMuted = Color(0xFFC1C7D7)

/** The Play welcome is self-contained: no model, permission or network is needed to learn. */
@Composable
internal fun PublicWelcomeTutorial(
    onFinished: () -> Unit,
    onOpenNeuralSetup: () -> Unit,
    onOpenConnectionsSetup: () -> Unit,
    onOpenChat: () -> Unit,
    onAvatarPicked: (AvatarStyle) -> Unit,
    onAnimalPicked: (AvatarAnimal) -> Unit,
    onBackgroundPicked: (BackgroundSelection) -> Unit,
    onUseIncludedAi: () -> Unit = {},
    onOpenWelcomeConnection: (Int) -> Unit = { onOpenConnectionsSetup() },
) {
    val context = LocalContext.current
    val preferences = remember { context.getSharedPreferences("public_welcome", Context.MODE_PRIVATE) }
    var chapter by rememberSaveable { mutableIntStateOf(preferences.getInt("chapter", 0).coerceIn(0, 4)) }
    var style by rememberSaveable { mutableStateOf(AvatarStyle.LUMEN_CAT.key) }
    var animal by rememberSaveable { mutableStateOf(AvatarAnimal.CAT.key) }
    var scene by rememberSaveable { mutableStateOf(BackgroundAnimation.AURORA.id) }
    val motion = rememberWelcomeMotionAllowed()
    val chapters = listOf("A first hello", "A mind of your own", "Make a little world", "Your connections", "Your first Flow")
    LaunchedEffect(chapter) { preferences.edit().putInt("chapter", chapter).apply() }
    fun finish(action: () -> Unit) { preferences.edit().remove("chapter").apply(); action() }
    Surface(Modifier.fillMaxSize(), color = WelcomeInk, contentColor = WelcomeCream) {
        Box {
            WelcomeSky(motion, Modifier.fillMaxSize())
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 22.dp, vertical = 12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("meow", fontWeight = FontWeight.Black, fontSize = 26.sp, color = WelcomeCream)
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { finish(onFinished) }) { Text("Explore now", color = WelcomeMuted) }
                }
                Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    repeat(5) { index ->
                        Box(Modifier.weight(1f).height(4.dp).clip(CircleShape)
                            .background(if (index <= chapter) WelcomeMint else Color.White.copy(alpha = .13f)))
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("0${chapter + 1} / 05", color = WelcomeMint, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    Text("   ${chapters[chapter]}", color = WelcomeMuted, fontSize = 12.sp)
                    Spacer(Modifier.weight(1f))
                    if (chapter > 0) TextButton(onClick = { chapter-- }) { Text("Back", color = WelcomeMuted) }
                }
                AnimatedContent(chapter, modifier = Modifier.weight(1f).fillMaxWidth(), label = "welcome-chapter",
                    transitionSpec = {
                        if (motion) (fadeIn(tween(320)) + slideInHorizontally(tween(420)) { it / 10 }) togetherWith
                            (fadeOut(tween(150)) + slideOutHorizontally(tween(260)) { -it / 10 })
                        else fadeIn(tween(0)) togetherWith fadeOut(tween(0))
                    }) { page ->
                    when (page) {
                        0 -> HomeLauncherSetup { chapter = 1 }
                        1 -> MindChapter(onContinue = { chapter = 2 }, onModels = onOpenNeuralSetup, onIncluded = onUseIncludedAi)
                        2 -> WorldChapter(style, animal, scene, motion,
                            { style = it.key
                                if (it == AvatarStyle.LUMEN_CAT) { animal = AvatarAnimal.CAT.key; onAnimalPicked(AvatarAnimal.CAT) }
                                onAvatarPicked(it) },
                            { animal = it.key; onAnimalPicked(it)
                                style = AvatarStyle.LUMEN.key; onAvatarPicked(AvatarStyle.LUMEN) },
                            { scene = it.id; onBackgroundPicked(BackgroundSelection(BackgroundKind.ANIMATION, it.id)) },
                            {
                                onAnimalPicked(AvatarAnimal.entries.firstOrNull { it.key == animal } ?: AvatarAnimal.CAT)
                                onAvatarPicked(AvatarStyle.fromKey(style))
                                onBackgroundPicked(BackgroundSelection(BackgroundKind.ANIMATION, scene))
                                chapter = 3
                            })
                        3 -> ConnectionsChapter(onOpenWelcomeConnection) { chapter = 4 }
                        else -> FirstFlowChapter(motion, { finish(onFinished) }, { finish(onOpenChat) })
                    }
                }
            }
        }
    }
}

@Composable internal fun rememberWelcomeMotionAllowed(): Boolean {
    val context = LocalContext.current
    fun allowed() = runCatching { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f }.getOrDefault(true)
    var enabled by remember { mutableStateOf(allowed()) }
    DisposableEffect(context) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { enabled = allowed() }
        }
        context.contentResolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        onDispose { context.contentResolver.unregisterContentObserver(observer) }
    }
    return enabled && Build.FINGERPRINT != "robolectric"
}

@Composable private fun WelcomeSky(motion: Boolean, modifier: Modifier = Modifier) {
    val clock = rememberInfiniteTransition(label = "welcome-sky")
    val phase by clock.animateFloat(0f, 6.283f, infiniteRepeatable(tween(16000), RepeatMode.Restart), label = "star-drift")
    Canvas(modifier.background(Brush.verticalGradient(listOf(WelcomeInk, Color(0xFF182137), WelcomeInk)))) {
        val t = if (motion) phase else 0f
        drawCircle(Brush.radialGradient(listOf(WelcomeLilac.copy(alpha = .09f), Color.Transparent), center = Offset(size.width * .82f, size.height * .25f), radius = size.width * .8f), size.width * .8f, Offset(size.width * .82f, size.height * .25f))
        repeat(27) { i ->
            val x = ((i * 137 % 997) / 997f) * size.width
            val y = ((i * 241 % 991) / 991f) * size.height
            drawCircle(WelcomeCream.copy(alpha = .10f + .16f * ((sin(t + i).toFloat() + 1f) / 2)), (if (i % 4 == 0) 1.5f else .8f) * density, Offset(x, y))
        }
    }
}

/** Real avatar anatomy and scene rendering; the tutorial does not enable camera or mic. */
@Composable internal fun WelcomeMeowScene(
    modifier: Modifier = Modifier,
    style: AvatarStyle = AvatarStyle.LUMEN_CAT,
    animal: AvatarAnimal = AvatarAnimal.CAT,
    scene: BackgroundAnimation = BackgroundAnimation.AURORA,
    motion: Boolean = rememberWelcomeMotionAllowed(),
    onHello: () -> Unit = {},
) {
    var hello by remember { mutableIntStateOf(0) }
    val clock = rememberInfiniteTransition(label = "welcome-meow")
    val lift by clock.animateFloat(-3f, 3f, infiniteRepeatable(tween(2100), RepeatMode.Reverse), label = "gentle-float")
    Box(modifier.clip(RoundedCornerShape(30.dp)).border(1.dp, WelcomeMint.copy(alpha = .22f), RoundedCornerShape(30.dp))
        .semantics(mergeDescendants = true) {
            role = Role.Button
            contentDescription = "Meow, your companion"
            onClick(label = "Say hello to Meow") { hello++; onHello(); true }
        }) {
        if (Build.FINGERPRINT != "robolectric") AnimatedBackground(scene, Modifier.fillMaxSize(), paused = !motion)
        else Box(Modifier.fillMaxSize().background(Color(0xFF223045)))
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, WelcomeInk.copy(alpha = .65f)))))
        if (Build.FINGERPRINT != "robolectric") {
            AvatarRenderer(
                CompanionState(avatarStyle = style, avatarAnimal = animal, avatarScale = 1.6f,
                    emotion = if (hello > 0) CompanionEmotion.HAPPY else CompanionEmotion.CURIOUS,
                    avatarPerformanceSequence = hello.toLong()),
                onZoneClick = { hello++; onHello() }, onPet = { hello++; onHello() },
                paused = !motion, restingPreview = !motion, pointerEnabled = true,
                modifier = Modifier.fillMaxSize().graphicsLayer { translationY = if (motion) lift.dp.toPx() else 0f })
        } else {
            Text("Meow", color = WelcomeCream, modifier = Modifier.align(Alignment.Center)
                .clickable(role = Role.Button) { hello++; onHello() }.testTag("welcome-meow"))
        }
        Text(if (hello > 0) "✦  That’s a hello." else "Touch Meow to say hello", color = WelcomeCream,
            fontSize = 12.sp, modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp))
    }
}

@Composable internal fun WelcomeHeading(eyebrow: String, title: String, body: String) {
    Text(eyebrow.uppercase(), color = WelcomeMint, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
    Text(title, fontSize = 31.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold, color = WelcomeCream)
    Text(body, color = WelcomeMuted, fontSize = 15.sp, lineHeight = 22.sp)
}

@Composable internal fun WelcomePrimary(label: String, onClick: () -> Unit) {
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 54.dp), shape = RoundedCornerShape(18.dp),
        colors = ButtonDefaults.buttonColors(containerColor = WelcomeMint, contentColor = WelcomeInk)) {
        Text(label, fontWeight = FontWeight.Bold, fontSize = 16.sp)
    }
}

@Composable private fun MeowSays(text: String) {
    Surface(color = Color.White.copy(alpha = .07f), shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("✦", color = WelcomeMint, fontSize = 23.sp)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("MEOW", fontSize = 10.sp, letterSpacing = 2.sp, color = WelcomeMint, fontWeight = FontWeight.Bold)
                Text(text, color = WelcomeCream, fontSize = 14.sp, lineHeight = 21.sp)
            }
        }
    }
}

@Composable private fun MindChapter(onContinue: () -> Unit, onModels: () -> Unit, onIncluded: () -> Unit) {
    var path by rememberSaveable { mutableIntStateOf(0) }
    var explain by rememberSaveable { mutableStateOf(false) }
    val descriptions = listOf(
        "I already have a small offline mind. No sign-in or download. It’s best for short chats; my built-in feature guide is ready too.",
        "A stronger local model downloads onto your phone. It needs storage and memory, then replies offline. The model chooser shows compatible options.",
        "OpenRouter’s free router uses online models. You need an OpenRouter account, an API key and internet. Availability and limits can change.",
        "Your own provider’s API key connects its online models. Its privacy rules and prices apply. You choose when to use it.")
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 18.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        WelcomeHeading("A mind of your own", "Small now.\nMore when you want.", "You can start offline and add other choices later. There’s no wrong first choice.")
        listOf("Included offline AI" to "Ready on this phone", "Stronger local model" to "Download once · use offline", "OpenRouter free router" to "Online · account and key", "My own API key" to "Online · your provider").forEachIndexed { i, item ->
            WelcomeChoice(item.first, item.second, path == i) { path = i; explain = false }
        }
        MeowSays(descriptions[path])
        TextButton(onClick = { explain = !explain }, modifier = Modifier.align(Alignment.Start)) { Text(if (explain) "Got it" else "What’s a model or an API key?", color = WelcomeLilac) }
        if (explain) MeowSays("A model is the AI that turns your words into a reply. Local means it works here on your phone. An API key is a private access code for an online provider. You can set up several and switch in AI & models.")
        WelcomePrimary(if (path == 0) "Start with included AI" else "Open AI & models") {
            if (path == 0) { onIncluded(); onContinue() } else onModels()
        }
        if (path != 0) TextButton(onContinue, Modifier.fillMaxWidth()) { Text("Keep exploring first", color = WelcomeMuted) }
    }
}

@Composable private fun WelcomeChoice(title: String, subtitle: String, selected: Boolean, onClick: () -> Unit) {
    Surface(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).selectable(selected, role = Role.RadioButton, onClick = onClick)
        .border(1.dp, if (selected) WelcomeMint else Color.White.copy(alpha = .12f), RoundedCornerShape(18.dp)),
        color = if (selected) WelcomeMint.copy(alpha = .10f) else Color.White.copy(alpha = .035f)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, color = WelcomeCream, fontWeight = FontWeight.SemiBold)
                Text(subtitle, color = WelcomeMuted, fontSize = 12.sp)
            }
            RadioButton(selected, null, colors = RadioButtonDefaults.colors(selectedColor = WelcomeMint, unselectedColor = WelcomeMuted))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun WorldChapter(style: String, animal: String, scene: String, motion: Boolean,
    pickStyle: (AvatarStyle) -> Unit, pickAnimal: (AvatarAnimal) -> Unit, pickScene: (BackgroundAnimation) -> Unit, next: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 18.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        WelcomeHeading("A little world", "Find your kind\nof magic.", "Touch the scenes. Change the face. This is the real Meow, and your choices save as you go.")
        WelcomeMeowScene(Modifier.fillMaxWidth().height(240.dp), AvatarStyle.fromKey(style), AvatarAnimal.entries.firstOrNull { it.key == animal } ?: AvatarAnimal.CAT, BackgroundAnimation.byId(scene) ?: BackgroundAnimation.AURORA, motion)
        Text("Choose a face", color = WelcomeCream, fontWeight = FontWeight.Bold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(AvatarStyle.LUMEN_CAT, AvatarStyle.LUMEN, AvatarStyle.SIGNAL).forEach { WelcomeChip(it.label, it.key == style) { pickStyle(it) } }
        }
        Text("Choose a companion", color = WelcomeCream, fontWeight = FontWeight.Bold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(AvatarAnimal.CAT, AvatarAnimal.OWL, AvatarAnimal.NONE).forEach { WelcomeChip(it.label, it.key == animal) { pickAnimal(it) } }
        }
        Text("Choose a world", color = WelcomeCream, fontWeight = FontWeight.Bold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(BackgroundAnimation.AURORA, BackgroundAnimation.STARFIELD, BackgroundAnimation.RAINY_LOFT, BackgroundAnimation.CARTOON_MOON_GARDEN).forEach { WelcomeChip(it.label, it.id == scene) { pickScene(it) } }
        }
        MeowSays("I can be a quiet companion or a curious one. We’ll get to know each other when you’re ready. You can change all of this in Appearance.")
        WelcomePrimary("This feels like me", next)
    }
}

@Composable private fun WelcomeChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(selected, onClick, label = { Text(label) }, colors = FilterChipDefaults.filterChipColors(
        containerColor = Color.White.copy(alpha = .035f), labelColor = WelcomeMuted,
        selectedContainerColor = WelcomeMint.copy(alpha = .17f), selectedLabelColor = WelcomeMint))
}

@Composable private fun ConnectionsChapter(onConnection: (Int) -> Unit, next: () -> Unit) {
    var selected by rememberSaveable { mutableIntStateOf(0) }
    val details = listOf(
        "Notifications can feed Flow after you choose notification access. Pick which apps Meow can watch. You can turn access off in Android Settings.",
        "R08 can scroll and click through its user-operated accessibility service. Pair your R08 in Smart Ring settings, then enable its controls in Android Accessibility. This Play edition supports R08; SR16 display and health features are not included.",
        "Microphone and camera are optional. Android asks for each permission when you use that feature. Skipping them keeps typed chat available.")
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 18.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        WelcomeHeading("Your connections", "Open only\nthe doors you want.", "Meow starts private. Connections explain what this edition can use, and each permission stays your choice.")
        listOf("Flow & notifications" to "Keep an eye on what matters", "Your R08 smart ring" to "Scroll and click with your ring", "Voice & camera" to "Ask aloud or share what you see").forEachIndexed { index, item ->
            WelcomeChoice(item.first, item.second, index == selected) { selected = index }
        }
        MeowSays(details[selected])
        Text("This Play edition does not enable desktop/server integrations or autonomous control of other apps. Ring controls are operated by you.", color = WelcomeMuted, fontSize = 12.sp, lineHeight = 18.sp)
        WelcomePrimary("Continue without permissions", next)
        OutlinedButton({ onConnection(selected) }, Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
            Text(listOf("Open notification access", "Open Smart Ring settings", "Open voice settings")[selected], color = WelcomeLilac)
        }
    }
}

@Composable private fun FirstFlowChapter(motion: Boolean, finish: () -> Unit, chat: () -> Unit) {
    var practiced by rememberSaveable { mutableStateOf(false) }
    var kept by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 18.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        WelcomeHeading("Try it together", "One thought.\nA little momentum.", "Flow is your everyday starting point. Tap the thought below to see how a next step takes shape.")
        WelcomeMeowScene(Modifier.fillMaxWidth().height(180.dp), motion = motion)
        Surface(color = Color.White.copy(alpha = .06f), shape = RoundedCornerShape(22.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("PRACTICE · nothing is saved yet", color = WelcomeMuted, fontSize = 10.sp, letterSpacing = 1.sp)
                OutlinedButton({ practiced = true }, Modifier.fillMaxWidth()) { Text("I want a calmer morning", color = WelcomeCream) }
                AnimatedContent(practiced, label = "first-flow-reveal", transitionSpec = { fadeIn(tween(if (motion) 300 else 0)) togetherWith fadeOut(tween(0)) }) { revealed ->
                    if (revealed) Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("MEOW’S EXAMPLE", color = WelcomeMint, fontSize = 10.sp, letterSpacing = 1.sp)
                        Text("Pick one small thing for tomorrow. Lay out your clothes or make a short breakfast plan.", color = WelcomeCream, lineHeight = 22.sp)
                        WelcomeChoice("Keep a small next step", if (kept) "✓ You tried it. Your real Flow is next." else "Tap to practice keeping a thought", kept) { kept = true }
                    } else Text("Your next step appears here.", color = WelcomeMuted, fontSize = 13.sp)
                }
            }
        }
        MeowSays(if (kept) "Nice. In the real Flow, add thoughts and things you want to follow. You can always ask me how to use a feature. Next, let’s make introductions." else "No big setup needed. Ask ‘What can you do?’ or ‘How do I use Flow?’ whenever you need a hand. My feature guide works without a download.")
        WelcomePrimary("Let’s meet Meow", finish)
        TextButton(chat, Modifier.fillMaxWidth()) { Text("Go straight to Chat", color = WelcomeMuted) }
    }
}
