package com.meowmba.shared.platform

/*
 * Native capabilities implemented by the host app (Swift on iOS) and registered at launch, the same
 * way [com.meowmba.shared.agent.OnDeviceModel.driver] is. Shared code only sees these interfaces, so
 * JVM tests run without them and every caller must handle "not registered".
 */

/** Speech-to-text. iOS: SFSpeechRecognizer + AVAudioEngine, on-device when the locale supports it. */
interface SpeechInputDriver {
    /** Asks for microphone + speech-recognition permission; reports a readable reason on refusal. */
    fun requestPermission(onResult: (granted: Boolean, reason: String?) -> Unit)
    /** Streams partial transcripts, then one final transcript (possibly empty), then stops itself. */
    fun start(onPartial: (String) -> Unit, onFinal: (String) -> Unit, onError: (String) -> Unit)
    /** Ends capture early; a final transcript for what was heard still arrives. */
    fun stop()
}

/** Text-to-speech. iOS: AVSpeechSynthesizer. */
interface SpeechOutputDriver {
    fun speak(text: String, onDone: () -> Unit)
    fun stop()
}

/** Receives face positions in normalized view coordinates (0..1, origin top-left). */
interface FaceSink {
    fun onFace(x: Float, y: Float)
    fun onNoFace()
    fun onStatus(label: String)
}

/** Front-camera face tracking for avatar attention. iOS: AVCaptureSession + Vision. No preview, no storage. */
interface FaceTrackingDriver {
    fun requestPermission(onResult: (granted: Boolean, reason: String?) -> Unit)
    fun start(sink: FaceSink)
    fun stop()
}

/** The system share sheet (Android: ACTION_SEND chooser; iOS: UIActivityViewController). */
interface ShareDriver {
    fun shareText(text: String, subject: String)
}

/**
 * The system photo picker (iOS: PHPickerViewController). The chosen image is copied into app
 * storage and its path returned, so a background survives restarts; null = cancelled.
 */
interface PhotoPickerDriver {
    fun pickImage(onPicked: (path: String?) -> Unit)
}

/** One location fix for weather (iOS: CLLocationManager, when-in-use, city-level accuracy). */
interface LocationDriver {
    fun requestFix(onFix: (latitude: Double, longitude: Double) -> Unit, onError: (String) -> Unit)
}

/**
 * The chat/Flow "+" (Android AttachSheet): [kind] is PHOTO (camera), IMAGE (photo library) or FILE.
 * The host reads the pick on the phone and returns its name, type and any text it found.
 */
interface AttachmentDriver {
    fun pick(kind: String, onRead: (name: String, mime: String, text: String) -> Unit, onCancel: () -> Unit, onError: (String) -> Unit)
}

/** An optional on-device call accelerator. A nil answer keeps the selected local provider. */
interface LocalCallDriver {
    fun prepare()
    fun answer(question: String, recent: String, onResult: (String?) -> Unit)
    fun elaborate(question: String, first: String, onResult: (String) -> Unit)
    fun cancel()
}

object PlatformDrivers {
    var localCall: LocalCallDriver? = null
    var speechIn: SpeechInputDriver? = null
    var speechOut: SpeechOutputDriver? = null
    var face: FaceTrackingDriver? = null
    var share: ShareDriver? = null
    var photos: PhotoPickerDriver? = null
    var location: LocationDriver? = null
    var attach: AttachmentDriver? = null
    var apps: AppLauncherDriver? = null
    var calendar: CalendarDriver? = null
    var status: DeviceStatusDriver? = null
    var scanner: CodeScannerDriver? = null
    var music: MusicDriver? = null
    var clipboard: ClipboardDriver? = null
    var places: com.meowmba.shared.core.shopping.PlacesDriver? = null
}
