package com.example.meowmba.ui.companion

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.util.Log
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pure host-side rules for the living face (docs/LIVING_FACE.md). Kept free of
 * Android types so the mapping is unit-tested on the JVM.
 *
 * Data flows ONE way: app -> face. The face's own report (FaceHost.onFace) is
 * logged only. Nothing here may reach RobotManager, BodyScheduler or any motor.
 */
object LivingFaceBridge {
    const val ASSET_URL = "file:///android_asset/living_face/living-face.html"
    const val BACKGROUND = 0xFF02070A.toInt()

    data class Feeling(val name: String, val amount: Float, val reason: String)

    /** Companion emotion -> one of the face's nine feelings, or null for "let it drift". */
    fun feelingFor(emotion: CompanionEmotion, interaction: InteractionState): Feeling? {
        val fromEmotion = when (emotion) {
            CompanionEmotion.IDLE -> null
            CompanionEmotion.HAPPY -> Feeling("happy", 0.7f, "feeling happy")
            CompanionEmotion.CURIOUS -> Feeling("curious", 0.7f, "something is interesting")
            CompanionEmotion.ALERT -> Feeling("curious", 0.9f, "on alert")
            CompanionEmotion.SLEEPY -> Feeling("tired", 0.8f, "getting sleepy")
            CompanionEmotion.CONFUSED -> Feeling("curious", 0.5f, "a bit puzzled")
            CompanionEmotion.PROUD -> Feeling("happy", 0.8f, "proud of that")
            CompanionEmotion.ATTENTIVE -> Feeling("curious", 0.5f, "paying attention")
            CompanionEmotion.UNDERSTANDING -> Feeling("love", 0.4f, "understanding you")
            CompanionEmotion.CONCERNED -> Feeling("sad", 0.5f, "a little worried")
            CompanionEmotion.APOLOGETIC -> Feeling("sad", 0.4f, "sorry about that")
            CompanionEmotion.SURPRISED -> Feeling("excited", 0.7f, "a surprise")
            CompanionEmotion.PLAYFUL -> Feeling("excited", 0.7f, "feeling playful")
            CompanionEmotion.AFFECTIONATE -> Feeling("love", 0.8f, "feeling fond of you")
            CompanionEmotion.DETERMINED -> Feeling("excited", 0.5f, "focused on it")
            CompanionEmotion.RELIEVED -> Feeling("happy", 0.5f, "relieved")
        }
        return fromEmotion ?: when (interaction) {
            InteractionState.LISTENING -> Feeling("curious", 0.5f, "listening to you")
            else -> null
        }
    }

    /** JS for a mood change: a previewed emotion is pinned; otherwise the face keeps its own moods and is nudged. */
    fun moodScript(emotion: CompanionEmotion, preview: CompanionEmotion?, interaction: InteractionState): String {
        val pinned = preview?.let { feelingFor(it, InteractionState.IDLE) }
        if (pinned != null) return "LivingFace.pin(${js(pinned.name)});"
        val f = feelingFor(emotion, interaction) ?: return "LivingFace.pin('auto');"
        return "LivingFace.pin('auto');LivingFace.feel(${js(f.name)},${f.amount},${js(f.reason)});"
    }

    /** The face's character ids (LIVING_FACE.md v2, `LivingFace.characters()`). */
    val CHARACTERS = listOf("meow", "toto", "pip", "clover", "hoot", "cinder", "zib")

    /** Pick the face, then start (seconds 5..3600) or stop (0) the faces taking turns. Unknown ids fall back to meow. */
    fun characterScript(character: String, cycleSeconds: Int = 0): String {
        val id = if (character in CHARACTERS) character else "meow"
        val cycle = if (cycleSeconds <= 0) 0 else cycleSeconds.coerceIn(5, 3600)
        return "LivingFace.character(${js(id)});LivingFace.cycle($cycle);"
    }

    /** Quoted, escaped JS string literal. */
    fun js(value: String): String = buildString {
        append('\'')
        value.forEach { c ->
            when (c) {
                '\\' -> append("\\\\"); '\'' -> append("\\'"); '"' -> append("\\\"")
                '\n' -> append("\\n"); '\r' -> append("\\r"); '<' -> append("\\u003c")
                ' ' -> append("\\u2028"); ' ' -> append("\\u2029")
                else -> append(c)
            }
        }
        append('\'')
    }
}

/** Face -> host report. Display/logging only, by rule: never wire this to the robot. */
private class LivingFaceReport {
    @JavascriptInterface
    fun onFace(json: String) {
        Log.d("LivingFace", json.take(300))
    }
}

/**
 * The living face as an [AvatarStyle]. A bundled, offline page in a WebView
 * (network blocked, no storage, no file access beyond android_asset). The face
 * owns its own touch reactions; privacy toggles stay in Settings, and the
 * mic/camera state is shown honestly as a small caption because the page
 * cannot draw the Canvas avatar's privacy marks.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun LivingFaceView(
    character: String,
    cycleSeconds: Int = 0,
    emotion: CompanionEmotion,
    emotionPreview: CompanionEmotion?,
    interaction: InteractionState,
    micOff: Boolean,
    cameraOn: Boolean,
    shakeCount: Int,
    pointerEnabled: Boolean,
    paused: Boolean,
    modifier: Modifier = Modifier,
    onPet: () -> Unit = {},
    onPlay: () -> Unit = {},
    onSwipeUp: () -> Unit = {},
    onSwipeDown: () -> Unit = {},
    onSwipeLeft: () -> Unit = {},
    onSwipeRight: () -> Unit = {},
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    var ready by remember { mutableStateOf(false) }
    val webView = remember {
        WebView(context).apply {
            setBackgroundColor(LivingFaceBridge.BACKGROUND)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = false
            settings.blockNetworkLoads = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setGeolocationEnabled(false)
            settings.mediaPlaybackRequiresUserGesture = true
            addJavascriptInterface(LivingFaceReport(), "FaceHost")
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) { ready = false }
                override fun onPageFinished(view: WebView?, url: String?) { ready = true }
                // The face is one self-contained page; it never navigates anywhere.
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?) = true
            }
            loadUrl(LivingFaceBridge.ASSET_URL)
        }
    }
    DisposableEffect(webView) {
        onDispose {
            webView.stopLoading()
            webView.removeJavascriptInterface("FaceHost")
            webView.destroy()
        }
    }
    LaunchedEffect(paused) { if (paused) webView.onPause() else webView.onResume() }
    LaunchedEffect(ready, character, cycleSeconds) {
        if (ready) webView.evaluateJavascript(LivingFaceBridge.characterScript(character, cycleSeconds), null)
    }
    LaunchedEffect(ready, emotion, emotionPreview, interaction) {
        if (ready) webView.evaluateJavascript(LivingFaceBridge.moodScript(emotion, emotionPreview, interaction), null)
    }
    // Phone shakes are already counted for the Canvas avatar; forward new ones only.
    val lastShake = remember { intArrayOf(shakeCount) }
    LaunchedEffect(ready, shakeCount) {
        if (ready && shakeCount != lastShake[0]) webView.evaluateJavascript("LivingFace.event('shake');", null)
        lastShake[0] = shakeCount
    }
    // LOOI motion is NOT fed to LivingFace.robot(): its sensor frames are still
    // undecoded (LooiSensorParser returns Unknown), so there is no real speed,
    // turn or tilt to send. Wire robot() here once telemetry is decoded.

    // Home navigation and petting keep working on this style. Observed on the
    // Initial pass WITHOUT consuming, so the page still gets every touch for its
    // own reactions. Same thresholds as AvatarRenderer's Canvas gestures.
    val pet by rememberUpdatedState(onPet)
    val play by rememberUpdatedState(onPlay)
    val up by rememberUpdatedState(onSwipeUp)
    val downSwipe by rememberUpdatedState(onSwipeDown)
    val left by rememberUpdatedState(onSwipeLeft)
    val right by rememberUpdatedState(onSwipeRight)
    val gestures = if (!pointerEnabled) Modifier else Modifier.pointerInput(Unit) {
        var lastTapUpMs = 0L
        var lastTapAt = Offset.Zero
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var at = down.position
            var upMs = down.uptimeMillis
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                at = change.position; upMs = change.uptimeMillis
                if (!change.pressed) break
            }
            val dx = at.x - down.position.x
            val dy = at.y - down.position.y
            var plainTap = false
            when {
                abs(dy) > abs(dx) && abs(dy) > 140f -> if (dy < 0) up() else downSwipe()
                abs(dx) > abs(dy) && abs(dx) > 280f -> if (dx < 0) left() else right()
                hypot(dx, dy) > viewConfiguration.touchSlop -> pet()
                upMs - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis -> {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress); pet()
                }
                upMs - lastTapUpMs <= viewConfiguration.doubleTapTimeoutMillis && (at - lastTapAt).getDistance() < 100f -> {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress); play(); lastTapUpMs = 0L
                }
                else -> { pet(); plainTap = true }
            }
            if (plainTap) { lastTapUpMs = upMs; lastTapAt = at }
        }
    }

    val described = Modifier.semantics {
        contentDescription = "Living face avatar ($character), currently ${interaction.name.lowercase()}" +
            (if (cameraOn) ", camera enabled" else ", camera off") + (if (micOff) ", microphone off" else "")
    }
    Box(modifier.fillMaxSize().then(described).then(gestures)) {
        AndroidView(
            factory = { webView },
            modifier = Modifier.fillMaxSize(),
            update = { view ->
                view.setOnTouchListener(if (pointerEnabled) null else View.OnTouchListener { _, _ -> true })
            },
        )
        val caption = listOfNotNull("Mic off".takeIf { micOff }, "Camera on".takeIf { cameraOn }).joinToString(" · ")
        if (caption.isNotEmpty()) {
            Text(caption, color = Color(0xB3FFFFFF), fontSize = 12.sp,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp))
        }
    }
}
