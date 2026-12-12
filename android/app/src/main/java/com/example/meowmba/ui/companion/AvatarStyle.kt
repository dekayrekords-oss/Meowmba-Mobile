package com.example.meowmba.ui.companion

import com.example.meowmba.core.billing.FacePack
import com.example.meowmba.core.billing.FacePackAccess

/**
 * Which face the companion wears. The cat styles share every animation, pose
 * and gaze input — only the eye rendering differs — so switching is instant and
 * nothing else in the app has to know which one is active. The Jarvis Orb
 * keeps the same pose inputs but renders the Meow OS particle sphere instead.
 */
enum class AvatarStyle(val key: String, val label: String, val description: String, val pack: FacePack? = null) {
    LUMEN(
        key = "lumen",
        label = "Lumen",
        description = "One expressive companion with animal forms, playful scenes and a changing wardrobe.",
    ),
    FULL_FLY(
        key = "full_fly", label = "Fly companion",
        description = "A whole animated fruit fly: explore, play, read and care for it optionally.",
    ),
    LUMEN_CAT(
        key = "lumen_cat",
        label = "Lumen Cat",
        description = "Living glass eyes, velvet ears and floating whiskers. The same attentive motion, in a cat.",
    ),
    PEARL(
        key = "pearl",
        label = "Pearl",
        description = "Sculpted floating features, expressive eyes and a soft glow. Inspired by the concept.",
    ),
    SIGNAL(
        key = "signal",
        label = "Jarvis Orb",
        description = "The Meow OS avatar: every dot a model parameter, thinking ejects them.",
    ),

    /** The realistic cat eye: almond aperture, iris fibres, slit pupil. */
    NEO(
        key = "neo",
        label = "Godot",
        description = "Cat Assistant look — floating features, green almond eyes, Godot motion.",
    ),

    /** The original capsule eye the app shipped with. */
    CLASSIC(
        key = "classic",
        label = "Classic",
        description = "The original look: soft glowing capsules with rounded pupils.",
    ),

    /**
     * The "living face" (assets/living_face, docs/LIVING_FACE.md): flat glowing
     * features with depth, drawn by a bundled offline page in a WebView. Display
     * only: it is fed mood and motion, and never drives the robot.
     */
    LIVING_MEOW(
        key = "living_meow",
        label = "Living Meowmba",
        description = "Meowmba's living face: glowing almond cat eyes, depth behind the glass. Feels, blinks and reacts to touch.",
    ),
    LIVING_TOTO(
        key = "living_toto",
        label = "Living Toto",
        description = "Toto's living face: the same glowing, depth-layered face in Toto's character.",
    ),
    LIVING_PIP(
        key = "living_pip",
        label = "Living Pip",
        description = "Pip the puppy, as a living face.",
    ),
    LIVING_CLOVER(
        key = "living_clover",
        label = "Living Clover",
        description = "Clover the rabbit, as a living face.",
    ),
    LIVING_HOOT(
        key = "living_hoot",
        label = "Living Hoot",
        description = "Hoot the owl, as a living face.",
    ),
    LIVING_CINDER(
        key = "living_cinder",
        label = "Living Cinder",
        description = "Cinder the dragon, as a living face.",
    ),
    LIVING_ZIB(
        key = "living_zib",
        label = "Living Zib",
        description = "Zib the little visitor, as a living face.",
    ),
    /** All seven living faces taking turns: a new one every [LIVING_CYCLE_SECONDS] seconds. */
    LIVING_CYCLE(
        key = "living_cycle",
        label = "Living faces, taking turns",
        description = "Meowmba, Toto, Pip, Clover, Hoot, Cinder and Zib take turns on the living face.",
    ),
    LIVING_VOLTA("living_volta", "Volta", "A lime-lit robot with an angular visor.", FacePack.Robots),
    LIVING_RELAY("living_relay", "Relay", "An ice-blue robot with round optical lamps.", FacePack.Robots),
    LIVING_WISP("living_wisp", "Wisp", "A quiet, pale blue spirit with floating eyes.", FacePack.Spirits),
    LIVING_EMBER_SPIRIT("living_ember_spirit", "Ember Spirit", "A rose-colored spirit with warm amber eyes.", FacePack.Spirits);

    val isLumen: Boolean get() = this == LUMEN || this == LUMEN_CAT || this == FULL_FLY

    /** Drawn by [LivingFaceView], not by the Canvas renderers. */
    val isLivingFace: Boolean get() = livingFaceCharacter != null

    /** The living face's `LivingFace.character(...)` id (the first face when cycling), or null for other styles. */
    val livingFaceCharacter: String? get() = when (this) {
        LIVING_MEOW, LIVING_CYCLE -> "meow"
        LIVING_TOTO -> "toto"
        LIVING_PIP -> "pip"
        LIVING_CLOVER -> "clover"
        LIVING_HOOT -> "hoot"
        LIVING_CINDER -> "cinder"
        LIVING_ZIB -> "zib"
        LIVING_VOLTA -> "volta"
        LIVING_RELAY -> "relay"
        LIVING_WISP -> "wisp"
        LIVING_EMBER_SPIRIT -> "ember_spirit"
        else -> null
    }

    /** Seconds between faces for `LivingFace.cycle(...)`; 0 holds the one face. */
    val livingFaceCycleSeconds: Int get() = if (this == LIVING_CYCLE) LIVING_CYCLE_SECONDS else 0

    companion object {
        const val LIVING_CYCLE_SECONDS = 40
        val DEFAULT = LUMEN // first-run / picker default: catalog "Lumen" (no "Lumen 2" entry)

        fun resolveRequest(text: String): AvatarStyle? {
            val value = text.trim().lowercase(java.util.Locale.ROOT)
            return entries.firstOrNull { it.pack == null && (it.key == value || it.label.lowercase(java.util.Locale.ROOT) == value) }
                ?: when (value) {
                    "orb", "jarvis" -> SIGNAL; "full fly" -> FULL_FLY
                    "living face", "living meow" -> LIVING_MEOW; "living toto" -> LIVING_TOTO
                    "living faces", "taking turns" -> LIVING_CYCLE
                    else -> null
                }
        }

        /** Unknown or missing keys fall back rather than crashing on stale prefs. */
        fun fromKey(key: String?): AvatarStyle =
            entries.firstOrNull { it.key == key } ?: DEFAULT

        fun fromSavedKey(context: android.content.Context, key: String?): AvatarStyle =
            fromKey(key).takeIf { it.isAvailable(context) } ?: DEFAULT
    }

    fun isAvailable(context: android.content.Context): Boolean =
        pack?.let { FacePackAccess.owns(context, it) } ?: true
}
