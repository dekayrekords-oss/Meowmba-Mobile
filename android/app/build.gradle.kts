import java.util.Properties
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

// Release signing. Reads keystore.properties (gitignored) from the project
// root when present. Production releases never fall back to a debug certificate.
// Example keystore.properties:
//   storeFile=/path/to/meowmba-release.keystore
//   storePassword=...
//   keyAlias=meowmba
//   keyPassword=...
val keystorePropsFile = rootProject.file(
    providers.gradleProperty("releaseSigningProperties").orNull ?: "keystore.properties"
)
val keystoreProps = Properties()
if (keystorePropsFile.exists()) {
    keystorePropsFile.inputStream().use { keystoreProps.load(it) }
}
val hasCompleteReleaseSigning = listOf("storeFile", "storePassword", "keyAlias", "keyPassword").all {
    !keystoreProps.getProperty(it).isNullOrBlank()
}

// Meta registration/camera is a development integration. Public release excludes
// its SDK and UI; development variants may enable the real SDK explicitly.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val hasMwdat = gradle.extra["mwdat.enabled"] as Boolean
val hasMwdatDownloadToken = gradle.extra["mwdat.hasGithubToken"] as Boolean
val mwdatApplicationId = gradle.extra["mwdat.applicationId"] as String
val mwdatClientToken = gradle.extra["mwdat.clientToken"] as String

// Debug signing: `adb install -r` only replaces the on-device build if the
// signature matches, and the phone's build was signed with meow's debug key —
// any other debug key makes every install fail with UPDATE_INCOMPATIBLE and
// the only way out is an uninstall that wipes Room. Point debugKeystore at
// that key in local.properties (gitignored); without it the default
// per-machine debug keystore is used, as before.
val debugKeystorePath = (localProps.getProperty("debugKeystore") ?: "").trim()
// One isolated, approved diagnostic copy. A misspelled or installed owner ID
// must fail configuration rather than replace either app on the phone.
val qaApplicationId = providers.gradleProperty("qaApplicationId").orNull?.also {
    require(it == "com.example.meowmba.test229fix") {
        "QA must use the dedicated com.example.meowmba.test229fix package"
    }
}
val isQa229 = qaApplicationId != null
// A production backend is an explicit build profile, separate from diagnostic
// package identity. The unsigned/signed release driver enables it deliberately.
val productionLocalModels = providers.gradleProperty("localLfmChat").orElse("false").get().let {
    require(it == "true" || it == "false") { "localLfmChat must be exactly true or false" }
    it == "true"
}
val qaSmolProbe = providers.gradleProperty("qaSmolProbe").orElse("false").get().toBoolean()
require(!qaSmolProbe || isQa229) { "Smol calibration assets are restricted to the dedicated QA package" }
val qaSmolChat = providers.gradleProperty("qaSmolChat").orElse("false").get().let {
    require(it == "true" || it == "false") { "qaSmolChat must be exactly true or false" }
    it == "true"
}
require(!qaSmolChat || isQa229) { "Smol chat is restricted to the dedicated test-only QA package" }
require(!qaSmolChat || !qaSmolProbe) { "Active derived Smol chat and the publisher calibration asset flag are separate experiments" }
val qaLfm3Chat = providers.gradleProperty("qaLfm3Chat").orElse("false").get().let {
    require(it == "true" || it == "false") { "qaLfm3Chat must be exactly true or false" }
    it == "true"
}
require(!qaLfm3Chat || (isQa229 && !qaSmolChat && !qaSmolProbe)) {
    "LFM3 is restricted to the separate QA package and cannot share the Smol profile"
}
require(!productionLocalModels || (!qaSmolChat && !qaSmolProbe && !hasMwdat)) {
    "Production local models cannot share calibration assets or development integrations"
}
val localLfmChat = productionLocalModels || qaLfm3Chat
// Calibration must not rewrite the accepted production payload pins. It is a
// test-only identity and independently verifies the same asset list plus the
// separately source-verified experimental native SHA.
val qaLocalMemoryCalibration = providers.gradleProperty("qaLocalMemoryCalibration").orElse("false").get().let {
    require(it == "true" || it == "false")
    it == "true"
}
require(!qaLocalMemoryCalibration || (isQa229 && qaLfm3Chat && productionLocalModels)) {
    "Memory calibration requires the dedicated QA package and portable runtime"
}
val qaCompactLfmChat = providers.gradleProperty("qaCompactLfmChat").orElse("false").get().let {
    require(it == "true" || it == "false") { "qaCompactLfmChat must be exactly true or false" }
    it == "true"
}
require(!qaCompactLfmChat || (qaLocalMemoryCalibration && isQa229 && qaLfm3Chat && productionLocalModels)) {
    "Compact QAD chat requires the dedicated QA memory calibration profile"
}
val qaCameraMemoryAcceptance = providers.gradleProperty("qaCameraMemoryAcceptance").orElse("false").get().let {
    require(it == "true" || it == "false") { "qaCameraMemoryAcceptance must be exactly true or false" }
    it.toBoolean()
}
require(!qaCameraMemoryAcceptance || (isQa229 && qaCompactLfmChat)) {
    "Camera memory acceptance identity requires the dedicated compact QA profile"
}
val qaDemandMemoryAcceptance = providers.gradleProperty("qaDemandMemoryAcceptance").orElse("false").get().let {
    require(it == "true" || it == "false") { "qaDemandMemoryAcceptance must be exactly true or false" }
    it.toBoolean()
}
require(!qaDemandMemoryAcceptance || (isQa229 && qaCompactLfmChat && qaCameraMemoryAcceptance)) {
    "Demand-memory acceptance requires the separate compact camera QA profile"
}
val qaSmallChatProbe = providers.gradleProperty("qaSmallChatProbe").orElse("false").get().let {
    require(it == "true" || it == "false") { "qaSmallChatProbe must be exactly true or false" }
    it.toBoolean()
}
require(!qaSmallChatProbe || (isQa229 && qaLfm3Chat && productionLocalModels &&
        qaLocalMemoryCalibration && !qaCameraMemoryAcceptance && !qaCompactLfmChat)) {
    "Small chat acceptance requires the dedicated portable QA calibration profile"
}
// Same original model with an independently built diagnostic bridge. Neither
// this experiment nor its allocation estimates grant production admission.
val qaReviewerProfile = providers.gradleProperty("qaReviewerProfile").orElse("off").get().also {
    require(it in setOf("off", "baseline", "fit")) {
        "qaReviewerProfile must be exactly off, baseline or fit"
    }
}
val qaReviewerEnabled = qaReviewerProfile != "off"
require(!qaReviewerEnabled || (isQa229 && qaLfm3Chat && productionLocalModels &&
        !qaLocalMemoryCalibration && !qaCompactLfmChat && !qaSmallChatProbe &&
        !qaCameraMemoryAcceptance && !qaDemandMemoryAcceptance)) {
    "Reviewer-budget measurement requires only the dedicated original-model QA profile"
}
// Identity only for the owner's separate speech-recovery test update. This
// never selects another runtime, changes memory policy or changes production.
val qaAsrRecoveryAcceptance = providers.gradleProperty("qaAsrRecoveryAcceptance").orElse("false").get().let {
    require(it == "true" || it == "false") { "qaAsrRecoveryAcceptance must be exactly true or false" }
    it == "true"
}
require(!qaAsrRecoveryAcceptance || (isQa229 && productionLocalModels && qaLfm3Chat &&
    !qaReviewerEnabled && !qaLocalMemoryCalibration && !qaCompactLfmChat &&
    !qaSmallChatProbe && !qaCameraMemoryAcceptance && !qaDemandMemoryAcceptance)) {
    "Speech recovery identity requires only the separate production-runtime QA profile"
}
// Calibration must not overwrite the accepted production source or output.
// Its preserved graph is historical verification evidence, never a build target.
val localNativeSourceDir = rootProject.file(if (qaReviewerEnabled)
    "app/src/qaReviewerFit/cpp/local_inference" else if (qaLocalMemoryCalibration)
    "app/src/qaLocalCalibration/cpp/local_inference" else "app/src/main/cpp/local_inference")
val localNativeBuildDir = rootProject.file(if (qaReviewerEnabled)
    "work/production-native/reviewer-fit-20261101/android-arm64" else if (qaLocalMemoryCalibration)
    "work/production-native/qa-calibration-preserved-20261031" else "work/production-native/android-arm64")
val productionLocalNativeDir = rootProject.file(if (qaReviewerEnabled)
    "app/build/generated/localInference/qaReviewerFit/jniLibs" else if (qaLocalMemoryCalibration)
    "app/build/generated/localInference/qaCalibration/jniLibs" else "app/build/generated/localInference/jniLibs")
val qaLfm3NativeDir = if (qaLfm3Chat) {
    if (productionLocalModels) productionLocalNativeDir else rootProject.file("work/lfm3-20261028/jniLibs")
} else null
val qaLfm3NativeSha256 = if (qaLfm3Chat) {
    val library = checkNotNull(qaLfm3NativeDir).resolve("arm64-v8a/libmeow_lfm3_jni.so")
    require(library.isFile) { "Build and verify the isolated native runtime before configuring QA" }
    MessageDigest.getInstance("SHA-256").digest(library.readBytes())
        .joinToString("") { "%02x".format(it.toInt() and 255) }
} else ""
val productionLocalNativeSha256 = if (productionLocalModels) {
    val library = productionLocalNativeDir.resolve("arm64-v8a/libmeow_lfm3_jni.so")
    require(library.isFile) { "Build the pinned portable local runtime before configuring the production profile" }
    MessageDigest.getInstance("SHA-256").digest(library.readBytes())
        .joinToString("") { "%02x".format(it.toInt() and 255) }
} else ""
// LFM3 original Q4_K_M / portable CPU profile: the 2026-11-02 15:20 UTC frozen
// single-phone sample completed 35 cold two-turn runs, including four in the
// exact 2281–2485 MiB reviewer range. This is empirical single-device evidence,
// not an all-device guarantee. See lowmem-20261102/acceptance-snapshot-20261102T152011Z-dfab2a.
// Default 2048 MiB keeps margin above the tested floor; Android low-memory and
// the unchanged 900 MiB resident reserve continue to refuse/stop unsafe work.
// QA-only measurement override, never set for production: lets a test build attempt the
// real model below the shipped guard so its actual floor can be measured.
val qaColdFreeMib = providers.gradleProperty("qaColdFreeMib").orNull?.toLong()?.also {
    require(isQa229 && it in 1024L..3072L) { "qaColdFreeMib is a QA measurement property" }
}
val qaLfm3ColdFreeBytes = (qaColdFreeMib ?: 2048L) * 1024 * 1024
// QA calibration: max observed whole-process HWM 611448 KiB across publisher
// and derived-system CPU probes + 900 MiB resident reserve + 256 MiB variability
// margin, rounded upward to 64 MiB = 1792 MiB. One physical phone; no claim
// of all-device validation or direct reviewer-range memory-pressure coverage.
val qaSmolMeasuredColdFreeBytes: Long? = 1792L * 1024 * 1024
require(!qaSmolChat || (qaSmolMeasuredColdFreeBytes?.let { it > 900L * 1024 * 1024 } == true)) {
    "Smol chat is disabled pending a reviewed measured cold-memory budget for the derived model and system prompt"
}
require(!isQa229 || !hasMwdat) { "QA uses the public profile; pass -PincludeMwdat=false" }
val qaPrebuiltNativeDir = providers.gradleProperty("qaPrebuiltNativeDir").orNull?.also {
    require(it.isNotBlank()) { "qaPrebuiltNativeDir must name the verified native directory" }
}
require(qaPrebuiltNativeDir == null || isQa229) {
    "qaPrebuiltNativeDir is forbidden for production; select the dedicated QA package"
}
// Preview Kotlin/UI builds may reuse unchanged JNI bridges from a verified APK.
// This applies to debug and daily; Play release always uses the pinned sources.
val prebuiltDebugNativeDir = providers.gradleProperty("prebuiltDebugNativeDir").orNull
val chatHistoryQa = providers.gradleProperty("chatHistoryQa").orNull == "true"
require(!chatHistoryQa || !isQa229) { "ChatGPT history QA uses its own debug package." }
val qwen4DraftRuntimeDir = providers.gradleProperty("qwen4DraftRuntimeDir").orNull?.let { path ->
    require(!isQa229 && !productionLocalModels && prebuiltDebugNativeDir == null) {
        "The Qwen 4 draft runtime uses its own debug test package."
    }
    file(path).also {
        val runtime = it.resolve("jniLibs/arm64-v8a")
        require(runtime.resolve("libbmoe-flow.so").isFile &&
            it.resolve("assets/licenses/qwen4-flow/LICENSE").isFile) {
            "qwen4DraftRuntimeDir must contain the arm64 Flow executable and its license."
        }
        require(runtime.resolve("libbmoe-flow-armv8.so").isFile ==
            runtime.resolve("libbmoe-flow-dotprod-i8mm.so").isFile) {
            "The Qwen 4 launcher needs both the ARMv8-A and dot-product/I8MM executables."
        }
        require(!runtime.resolve("libbmoe-flow-dotprod.so").isFile ||
            runtime.resolve("libbmoe-flow-armv8.so").isFile) {
            "The dot-product Qwen 4 executable requires the portable fallback."
        }
    }
}
val qwen4Lfm3ChatNativeDir = providers.gradleProperty("qwen4Lfm3ChatNativeDir").orNull?.let { path ->
    require(qwen4DraftRuntimeDir != null && !chatHistoryQa && !hasMwdat) {
        "LFM3 direct chat requires the isolated Qwen 4 debug package and public profile."
    }
    file(path).also {
        require(it.resolve("arm64-v8a/libmeow_lfm3_jni.so").isFile) {
            "Build and verify the isolated LFM3 chat runtime first."
        }
    }
}
val qwen4Lfm3ChatNativeSha256 = qwen4Lfm3ChatNativeDir?.resolve("arm64-v8a/libmeow_lfm3_jni.so")?.let {
    MessageDigest.getInstance("SHA-256").digest(it.readBytes())
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}
val chatCodingQa = providers.gradleProperty("chatCodingQa").orNull == "true"
val facePackPlayKey = providers.gradleProperty("facePackPlayKey").orNull?.trim().orEmpty()
require(facePackPlayKey.isEmpty() || facePackPlayKey.matches(Regex("[A-Za-z0-9+/]+={0,2}"))) {
    "facePackPlayKey must be a base64 Google Play license verification key."
}
require(!chatCodingQa || qwen4Lfm3ChatNativeDir != null) { "Chat coding requires the Fold offline QA profile." }
require(!isQa229 || prebuiltDebugNativeDir == null) {
    "QA release uses qaPrebuiltNativeDir; prebuiltDebugNativeDir is not a release input"
}
val instrumentationBuildType = providers.gradleProperty("instrumentationBuildType")
    .orElse(if (isQa229) "release" else "debug").get()
require(!isQa229 || instrumentationBuildType == "release") {
    "QA instrumentation must target the isolated release profile"
}
println(
    when {
        hasMwdat -> "MWDAT (Meta glasses SDK): ENABLED"
        else -> "MWDAT: disabled. Public release excludes Meta registration/camera; enable SDK for development builds only."
    }
)

android {
    // A self-contained QA APK avoids an AAB/APKS installation chain. The
    // publisher model bytes and assets paths are unchanged; Play retains PAD.
    if (!isQa229 && qwen4DraftRuntimeDir == null) assetPacks += if (productionLocalModels)
        listOf(":lfm_chat_pack") else listOf(":basic_chat_pack")
    namespace = "com.example.meowmba"
    compileSdk = 37
    // Device acceptance must target the actual variant/package under review.
    // Keep ordinary development instrumentation on debug by default.
    testBuildType = instrumentationBuildType.also {
            require(it in setOf("debug", "daily", "release")) {
                "instrumentationBuildType must be debug, daily, or release"
            }
        }

    ndkVersion = "27.0.12077973"  // match whatever Task 1 confirmed available

    if (prebuiltDebugNativeDir == null && qaPrebuiltNativeDir == null &&
        qwen4DraftRuntimeDir == null && !productionLocalModels
    ) externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    defaultConfig {
        // Verified against the existing Play Console app. The debug variant
        // retains com.example.meowmba below, preserving its installed data.
        applicationId = qaApplicationId ?: "com.meow.meowmba"
        manifestPlaceholders["meowAppLabel"] = if (qaAsrRecoveryAcceptance) "Meow QA 245 Memory Release 1" else if (qaReviewerEnabled) "Meow QA 245 Budget ${if (qaReviewerProfile == "fit") "Fit" else "Baseline"} 3" else if (qaDemandMemoryAcceptance) "Meow QA 245 Demand Memory" else if (qaSmallChatProbe) "Meow QA 245 Small Probe" else if (qaCameraMemoryAcceptance) "Meow QA 245 Camera 1" else if (qaCompactLfmChat) "Meow QA 245 QAD Chat" else if (qaLocalMemoryCalibration) "Meow QA 245 Memory Test" else if (isQa229) "Meow QA Release 245" else "@string/app_name"
        manifestPlaceholders["meowTestOnly"] = isQa229.toString()
        minSdk = 31
        targetSdk = 36
        // Bumped from 20 for the appearance upgrade: the phone is already on
        // versionCode 20 (1.3.16), so an install at 20 would not register as an
        // upgrade and preserving app data would be a coin flip. 21 > 20 makes it
        // a genuine in-place upgrade that keeps the Room database and models.
        // 81 > 80 so the accessibility-event fix installs as a genuine in-place
        // upgrade that keeps the Room database and selected models.
        // 82 > 81 so the adaptive driving-GPS-cadence fix installs the same way.
        // 83 > 82 so the idle MicButton glow fix installs the same way.
        // 84 > 83 so the continuous-drive (nervous system) behaviour installs as
        // a genuine in-place upgrade, and so it is distinguishable on-device from
        // the 83 thermal build when testing.
        // 85 > 84 so the affect/valence + pet wiring installs as a genuine
        // in-place upgrade, and so it is distinguishable on-device from 84 (which
        // has the drives but not the reply affect or the touch sense).
        // 246 / 2.0.31: store update with proactive Flow (allocated 2026-11-25, BUILD_MASTER.md). QA profile names
        // below keep their 2.0.30-qa245 labels because QA device tests match on them; only the code advances.
        versionCode = if (chatCodingQa) 305 else if (qwen4Lfm3ChatNativeDir != null) 249 else 248
        versionName = if (chatCodingQa) "2.0.89-chat-qa" else if (qwen4Lfm3ChatNativeDir != null) "2.0.34-qa" else if (qaColdFreeMib != null) "2.0.30-qa245-lowmem$qaColdFreeMib" else if (qaAsrRecoveryAcceptance) "2.0.30-qa245-memory-release1" else if (qaReviewerEnabled) "2.0.30-qa245-budget-${qaReviewerProfile}3" else if (qaDemandMemoryAcceptance) "2.0.30-qa245-demand1" else if (qaSmallChatProbe) "2.0.30-qa245-small-probe1" else if (qaCameraMemoryAcceptance) "2.0.30-qa245-qad-camera1" else if (qaCompactLfmChat) "2.0.30-qa245-qad-chat" else if (qaLocalMemoryCalibration) "2.0.30-qa245-memtest" else if (isQa229) "2.0.30-qa245" else "2.0.33"

        buildConfigField("boolean", "HAS_MWDAT_SDK", hasMwdat.toString())
        buildConfigField("boolean", "QA_SMOL_CHAT", qaSmolChat.toString())
        buildConfigField("boolean", "QA_LFM3_CHAT", qaLfm3Chat.toString())
        buildConfigField("boolean", "QA_QWEN4_LFM3_CHAT", (qwen4Lfm3ChatNativeDir != null).toString())
        buildConfigField("boolean", "QA_CHAT_CODING", chatCodingQa.toString())
        buildConfigField("String", "FACE_PACK_PLAY_KEY", "\"$facePackPlayKey\"")
        buildConfigField("String", "QA_REVIEWER_PROFILE", "\"$qaReviewerProfile\"")
        buildConfigField("boolean", "QA_COMPACT_LFM_CHAT", qaCompactLfmChat.toString())
        buildConfigField("boolean", "QA_SMALL_CHAT_PROBE", qaSmallChatProbe.toString())
        buildConfigField("boolean", "LOCAL_LFM_CHAT", localLfmChat.toString())
        buildConfigField("String", "LOCAL_LFM_NATIVE_SHA256", "\"$productionLocalNativeSha256\"")
        buildConfigField("long", "LOCAL_LFM_COLD_FREE_BYTES", "${if (productionLocalModels) qaLfm3ColdFreeBytes else 0L}L")
        // Remains conservative until a bound exact-profile Android receipt is
        // reviewed. Merely packaging a smaller file never lowers admission.
        buildConfigField("boolean", "LOCAL_SMALL_CHAT", qaSmallChatProbe.toString())
        // Both evaluated small checkpoints failed the current quality gate;
        // host RSS alone also cannot validate Android admission. Fail closed.
        buildConfigField("boolean", "LOCAL_SMALL_CHAT_VALIDATED", "false")
        buildConfigField("long", "LOCAL_SMALL_CHAT_COLD_FREE_BYTES", "3072L * 1024L * 1024L")
        buildConfigField("String", "QA_LFM3_NATIVE_SHA256", "\"$qaLfm3NativeSha256\"")
        buildConfigField("long", "QA_LFM3_COLD_FREE_BYTES", "${if (qaLfm3Chat) qaLfm3ColdFreeBytes else 0L}L")
        buildConfigField("long", "QA_SMOL_COLD_FREE_BYTES", "${if (qaSmolChat) checkNotNull(qaSmolMeasuredColdFreeBytes) else 0L}L")
        manifestPlaceholders["mwdat_application_id"] = mwdatApplicationId
        manifestPlaceholders["mwdat_client_token"] = mwdatClientToken

        ndk {
            abiFilters += "arm64-v8a"
            debugSymbolLevel = "SYMBOL_TABLE"
        }

        testInstrumentationRunner = if (isQa229 && providers.gradleProperty("qaAuditAcceptanceRunner").orNull == "true") {
            "com.example.meowmba.AuditAcceptanceRunner"
        } else if (isQa229) {
            "androidx.test.runner.AndroidJUnitRunner"
        } else if (instrumentationBuildType == "release") {
            "com.example.meowmba.Cleanup215ReleaseSmokeInstrumentation"
        } else "androidx.test.runner.AndroidJUnitRunner"
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_PLATFORM=android-31",
                    "-DCMAKE_C_FLAGS=-march=armv8-a",
                    "-DCMAKE_CXX_FLAGS=-march=armv8-a",
                    "-DGGML_NATIVE=OFF",
                    "-DGGML_CPU_ARM_ARCH=armv8-a",
                    "-DGGML_OPENMP=OFF",
                    "-DGGML_LLAMAFILE=OFF"
                )
                abiFilters += "arm64-v8a"
                providers.gradleProperty("nativeNeedleLibrary").orNull?.let {
                    arguments += "-DNEEDLE_LIBRARY=$it"
                }
                providers.gradleProperty("nativeSdSource").orNull?.let {
                    arguments += "-DFETCHCONTENT_SOURCE_DIR_STABLE_DIFFUSION_CPP=$it"
                }
            }
        }
    }

    signingConfigs {
        create("release") {
            if (hasCompleteReleaseSigning) {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
        if (debugKeystorePath.isNotBlank() && file(debugKeystorePath).exists()) {
            getByName("debug") {
                storeFile = file(debugKeystorePath)
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
                // Samsung / Android 16 sideload: keep v1 + v2 + v3. AGP defaulted
                // debug to v2-only which some PackageInstaller paths reject.
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            when {
                qwen4Lfm3ChatNativeDir != null -> manifestPlaceholders["meowAppLabel"] = "Meow QA Offline"
                chatHistoryQa -> manifestPlaceholders["meowAppLabel"] = "Meow QA History"
                qwen4DraftRuntimeDir != null -> manifestPlaceholders["meowAppLabel"] = "Meow QA Qwen 4"
            }
            buildConfigField("boolean", "LOCAL_LFM_CHAT", (qwen4Lfm3ChatNativeDir != null).toString())
            if (qwen4Lfm3ChatNativeSha256 != null) {
                buildConfigField("String", "LOCAL_LFM_NATIVE_SHA256", "\"$qwen4Lfm3ChatNativeSha256\"")
                buildConfigField("long", "LOCAL_LFM_COLD_FREE_BYTES", "${qaLfm3ColdFreeBytes}L")
            }
            buildConfigField("boolean", "LOCAL_SMALL_CHAT", "false")
            buildConfigField("boolean", "EXTERNAL_INTEGRATIONS_ENABLED", "true")
            buildConfigField("boolean", "OPTIONAL_CLOUD_CHAT_ENABLED", "true")
            buildConfigField("boolean", "BACKGROUND_LOCATION_ENABLED", "true")
            buildConfigField("boolean", "PHONE_AUTOMATION_ENABLED", "true")
            buildConfigField("boolean", "RING_CONTROLS_ENABLED", "true")
            buildConfigField("boolean", "PHONE_MEDIA_LIBRARY_ENABLED", "true")
        }
        release {
            buildConfigField("boolean", "EXTERNAL_INTEGRATIONS_ENABLED", "false")
            buildConfigField("boolean", "OPTIONAL_CLOUD_CHAT_ENABLED", "true")
            buildConfigField("boolean", "HAS_MWDAT_SDK", "false")
            buildConfigField("boolean", "BACKGROUND_LOCATION_ENABLED", "false")
            // Play excludes autonomous Accessibility-based phone control.
            // The release manifest removes the service as a second boundary.
            buildConfigField("boolean", "PHONE_AUTOMATION_ENABLED", "false")
            // Explicit physical ring input is separate from autonomous phone tools.
            buildConfigField("boolean", "RING_CONTROLS_ENABLED", "true")
            buildConfigField("boolean", "PHONE_MEDIA_LIBRARY_ENABLED", "false")
            // Shrink + obfuscate for Play. JNI / Room / MediaPipe kept via
            // src/main/keepRules/rules.keep.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "src/main/keepRules/rules.keep",
            )
            if (isQa229) proguardFiles("src/qa229/keepRules/instrumentation.keep")
            optimization {
                enable = false
            }
            // An explicitly requested unsigned candidate can be inspected,
            // but can never be mistaken for a signed Play upload.
            signingConfig = if (isQa229) {
                // A separate test-only package reuses the existing machine key;
                // the preflight below refuses to generate a missing credential.
                signingConfigs.getByName("debug")
            } else if (hasCompleteReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                null
            }
        }
        create("daily") {
            initWith(getByName("release"))
            buildConfigField("boolean", "LOCAL_LFM_CHAT", "false")
            buildConfigField("boolean", "LOCAL_SMALL_CHAT", "false")
            buildConfigField("boolean", "EXTERNAL_INTEGRATIONS_ENABLED", "true")
            buildConfigField("boolean", "OPTIONAL_CLOUD_CHAT_ENABLED", "true")
            buildConfigField("boolean", "HAS_MWDAT_SDK", hasMwdat.toString())
            isDebuggable = false
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            buildConfigField("boolean", "PHONE_AUTOMATION_ENABLED", "true")
            buildConfigField("boolean", "PHONE_MEDIA_LIBRARY_ENABLED", "true")
            buildConfigField("boolean", "BACKGROUND_LOCATION_ENABLED", "true")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    // Meta Wearables DAT (Ray-Ban glasses). Compiles the real SDK bridge only
    // when configured in settings.gradle.kts, for debug/daily only. Public release
    // excludes registration, camera SDK and its callback manifest entries.
    sourceSets {
        if (productionLocalModels) {
            getByName("release").jniLibs.srcDir(productionLocalNativeDir)
            if (isQa229) {
                getByName("release").assets.srcDir(rootProject.file(if (qaSmallChatProbe)
                    "work/production-release/small-provider-20261030/assets" else if (qaCompactLfmChat)
                    "work/production-release/lowram-20261030/qad-assets" else "lfm_chat_pack/src/main/assets"))
            }
        }
        if (isQa229 && !productionLocalModels) {
            if (!qaLfm3Chat) getByName("release").assets.srcDir(rootProject.file("basic_chat_pack/src/main/assets"))
            if (qaLfm3Chat) {
                getByName("release").assets.srcDir(rootProject.file("work/lfm3-20261028/assets"))
                getByName("release").assets.srcDir("src/qa229/assets")
                getByName("release").jniLibs.srcDir(checkNotNull(qaLfm3NativeDir))
            }
            if (qaSmolProbe) getByName("release").assets.srcDir(rootProject.file("work/smol135-assets"))
            // Keep original Qwen assets; production PAD/baseline pins stay intact.
            if (qaSmolChat) getByName("release").assets.srcDir(rootProject.file("work/smol135-chat-assets"))
            if (qaPrebuiltNativeDir != null) getByName("release").jniLibs.srcDir(qaPrebuiltNativeDir)
        }
        // Play compiles the R08-only implementation in src/release. SR16 and
        // dual-ring code are development sources, absent from release inputs.
        listOf("debug", "daily").forEach { variant ->
            getByName(variant).java.srcDir("src/development/java")
            getByName(variant).kotlin.srcDir("src/development/java")
            maybeCreate("test${variant.replaceFirstChar(Char::uppercaseChar)}")
                .java.srcDir("src/testDevelopment/java")
            maybeCreate("test${variant.replaceFirstChar(Char::uppercaseChar)}")
                .kotlin.srcDir("src/testDevelopment/java")
        }
        if (instrumentationBuildType in listOf("debug", "daily")) {
            getByName("androidTest").java.srcDir("src/androidTestDevelopment/java")
            getByName("androidTest").kotlin.srcDir("src/androidTestDevelopment/java")
        }
        if (prebuiltDebugNativeDir != null) {
            getByName("debug").jniLibs.srcDir(prebuiltDebugNativeDir)
            getByName("daily").jniLibs.srcDir(prebuiltDebugNativeDir)
        }
        if (qwen4DraftRuntimeDir != null) {
            getByName("debug").jniLibs.srcDir(qwen4DraftRuntimeDir.resolve("jniLibs"))
            getByName("debug").assets.srcDir(qwen4DraftRuntimeDir.resolve("assets"))
        }
        if (qwen4Lfm3ChatNativeDir != null) {
            getByName("debug").jniLibs.srcDir(qwen4Lfm3ChatNativeDir)
            getByName("debug").assets.srcDir(rootProject.file("lfm_chat_pack/src/main/assets"))
        }
        getByName("main").kotlin.srcDir(
            if (chatCodingQa) "src/chatCodingQa/java" else "src/standardCoding/java",
        )
        if (hasMwdat) {
            listOf("debug", "daily").forEach { variant ->
                getByName(variant).java.srcDir("src/mwdat/java")
                getByName(variant).kotlin.srcDir("src/mwdat/java")
            }
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions.unitTests.isIncludeAndroidResources = true
    if (localLfmChat || qwen4Lfm3ChatNativeDir != null) androidResources.noCompress += "gguf"

    // MediaPipe / LiteRT AARs ship every ABI. We only ship arm64 (the Fold).
    // This avoids packaging unused ABIs and reduces the Play download size.
    packaging {
        jniLibs {
            // Uncompressed + 16 KB zip-aligned — Play rejects 4 KB-only ELF
            // alignment on targetSdk 36 devices.
            useLegacyPackaging = false
            excludes += listOf(
                "**/lib/x86/**",
                "**/lib/x86_64/**",
                "**/lib/armeabi-v7a/**",
                "lib/x86/**",
                "lib/x86_64/**",
                "lib/armeabi-v7a/**",
            )
            // AGP merges project JNI first: use Sherpa's ORT 1.27.1 with Laya's 1.27 Java API.
            pickFirsts += listOf("**/libonnxruntime.so")
        }
    }
}

androidComponents {
    if (qwen4DraftRuntimeDir != null || chatHistoryQa) {
        beforeVariants(selector().withBuildType("release")) { it.enable = false }
        beforeVariants(selector().withBuildType("daily")) { it.enable = false }
    }
    if (isQa229) {
        // These variants deliberately keep the installed development ID in
        // ordinary builds. Disable them entirely during a QA invocation.
        beforeVariants(selector().withBuildType("debug")) { it.enable = false }
        beforeVariants(selector().withBuildType("daily")) { it.enable = false }
    }
    beforeVariants(selector().withBuildType("release")) { variant ->
        // Exercise the actual Play feature boundaries, not only the debug defaults.
        (variant as com.android.build.api.variant.HasUnitTestBuilder).enableUnitTest = true
    }
    onVariants(selector().withBuildType("daily")) { variant ->
        variant.applicationId.set("com.example.meowmba")
    }

    onVariants(selector().withBuildType("debug")) { variant ->
        // Fold still has the old id. Release / Play stays com.meow.meowmba.
        variant.applicationId.set(when {
            chatHistoryQa -> "com.example.meowmba.historyqa"
            qwen4DraftRuntimeDir != null -> "com.example.meowmba.qwen4test"
            else -> "com.example.meowmba"
        })
        if (qwen4DraftRuntimeDir != null) {
            // The packaged PIE executable needs a real path under nativeLibraryDir.
            variant.packaging.jniLibs.useLegacyPackaging.set(true)
        }
        // Use defaultConfig's allocated version for debug as well as daily.
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// Unit tests run on a virtual coroutine clock: the forever-loop inside
// IdleAnimationDirector would spin forever there, so keep it off for the
// whole test task. IdleBehaviorTest re-enables it explicitly.
tasks.withType<Test>().configureEach {
    if (name == "testReleaseUnitTest") {
        // Compose's test activity belongs to debugImplementation and must not
        // ship in Play. Release UI tests use the actual SmartRingActivity;
        // validate the R08-only classpath, consent and dispatch on this variant.
        filter {
            includeTestsMatching("com.example.meowmba.HardwareModelPolicyTest")
            includeTestsMatching("com.example.meowmba.LocalAiModelCatalogTest")
            includeTestsMatching("com.example.meowmba.LocalRamMonitorTest")
            includeTestsMatching("com.example.meowmba.LocalRamMonitorAndroidTest")
            includeTestsMatching("com.example.meowmba.LocalAiMemoryUiPolicyTest")
            includeTestsMatching("com.example.meowmba.LocalAiPressurePresenterTest")
            includeTestsMatching("com.example.meowmba.LocalAiPressureWarningUiTest")
            includeTestsMatching("com.example.meowmba.SmolVlmCandidatePolicyTest")
            includeTestsMatching("com.example.meowmba.core.agent.bundles.ManagedModelSelectionTest")
            includeTestsMatching("com.example.meowmba.PlayMediaAccessTest")
            includeTestsMatching("com.example.meowmba.PlayLocationAccessTest")
            includeTestsMatching("com.example.meowmba.PlayRingControlsTest")
            includeTestsMatching("com.example.meowmba.PlaySr16ExclusionTest")
            // This suite asserts the real Play applicationId and must run on
            // production, rather than reject the intentionally separate QA ID.
            if (!isQa229) includeTestsMatching("com.example.meowmba.PlayR08UiTest")
            includeTestsMatching("com.example.meowmba.core.ring.*")
            includeTestsMatching("com.example.meowmba.PublicUxGuideTest")
            includeTestsMatching("com.example.meowmba.AvatarHomeNavigationTest")
            includeTestsMatching("com.example.meowmba.HomeIntentConsumptionTest")
            includeTestsMatching("com.example.meowmba.core.backup.*")
            includeTestsMatching("com.example.meowmba.PublicBuildPolicyTest")
            includeTestsMatching("com.example.meowmba.PublicRuntimeBoundaryTest")
            includeTestsMatching("com.example.meowmba.BasicChatBoundaryTest")
            includeTestsMatching("com.example.meowmba.BasicChatPolicyTest")
            includeTestsMatching("com.example.meowmba.BasicChatRecoveryTest")
            includeTestsMatching("com.example.meowmba.ModelDownloadRecoveryTest")
            includeTestsMatching("com.example.meowmba.ModelDownloadPolicyTest")
            includeTestsMatching("com.example.meowmba.ModelDownloadImageCatalogTest")
            includeTestsMatching("com.example.meowmba.ModelDownloadTransportTest")
            includeTestsMatching("com.example.meowmba.SmolQaProfileTest")
            includeTestsMatching("com.example.meowmba.LocalModelIdleReleaseTest")
            includeTestsMatching("com.example.meowmba.LocalInferenceLifetimeTest")
            includeTestsMatching("com.example.meowmba.LocalInferenceCancellationTest")
            includeTestsMatching("com.example.meowmba.LocalMemoryRecoveryTest")
            includeTestsMatching("com.example.meowmba.LocalMemoryOwnershipStressTest")
            includeTestsMatching("com.example.meowmba.IdleNativeResourceTest")
            includeTestsMatching("com.example.meowmba.IdleResourceReleaseTest")
            includeTestsMatching("com.example.meowmba.OwnedMemoryTrimPolicyTest")
            includeTestsMatching("com.example.meowmba.SpeechSessionOwnershipTest")
            includeTestsMatching("com.example.meowmba.core.audio.NativeAudioCleanupTest")
            includeTestsMatching("com.example.meowmba.core.audio.SherpaKwsMicOwnershipTest")
            includeTestsMatching("com.example.meowmba.core.audio.WhisperNativeOwnershipTest")
            includeTestsMatching("com.example.meowmba.core.audio.WhisperAsrEngineTest")
            includeTestsMatching("com.example.meowmba.core.audio.SherpaAsrIdleOwnershipTest")
            includeTestsMatching("com.example.meowmba.core.audio.AsrMemoryRecoveryTest")
            includeTestsMatching("com.example.meowmba.DeviceSelfAwarenessTest")
            includeTestsMatching("com.example.meowmba.DeviceQuestionTurnTest")
            includeTestsMatching("com.example.meowmba.BargeInPartialPolicyTest")
            includeTestsMatching("com.example.meowmba.BargeInViewModelTest")
            includeTestsMatching("com.example.meowmba.PhaseETest")
            includeTestsMatching("com.example.meowmba.VoicePipelineTest")
            includeTestsMatching("com.example.meowmba.SpokenInterruptionSensitivityTest")
            includeTestsMatching("com.example.meowmba.SpokenInterruptionSettingsUiTest")
            includeTestsMatching("com.example.meowmba.core.thermal.ThermalGovernorTest")
            includeTestsMatching("com.example.meowmba.UtteranceCaptureTest")
            includeTestsMatching("com.example.meowmba.core.audio.TextToSpeechLazyInitTest")
            includeTestsMatching("com.example.meowmba.ChatAttachmentRoutingTest")
            includeTestsMatching("com.example.meowmba.ChatAttachmentViewModelTest")
            includeTestsMatching("com.example.meowmba.MicrophonePrivacyTest")
            includeTestsMatching("com.example.meowmba.CompanionViewModelTest.ear tap re-enable re-arms wake standby")
            includeTestsMatching("com.example.meowmba.ModelProgressBoundaryTest")
            includeTestsMatching("com.example.meowmba.LocalBackendRetryTest")
            includeTestsMatching("com.example.meowmba.Lfm3*")
            includeTestsMatching("com.example.meowmba.LocalInferenceBuildPolicyTest")
            includeTestsMatching("com.example.meowmba.LocalOfflineTextPolicyTest")
            includeTestsMatching("com.example.meowmba.SmallChatProbePolicyTest")
            includeTestsMatching("com.example.meowmba.ui.companion.Lfm3MediaUiInputsTest")
            includeTestsMatching("com.example.meowmba.core.agent.bundles.*")
            includeTestsMatching("com.example.meowmba.core.agent.AdmissionGapStateTest")
            includeTestsMatching("com.example.meowmba.core.agent.LocalChatTurnObserverTest")
            includeTestsMatching("com.example.meowmba.BasicChatUpgradeGuideUiTest")
            includeTestsMatching("com.example.meowmba.BasicChatUpgradeNavigationTest")
            includeTestsMatching("com.example.meowmba.ExplicitModelRoutingTest")
            includeTestsMatching("com.example.meowmba.LocalModelActivationViewModelTest")
            includeTestsMatching("com.example.meowmba.ProviderCallOwnershipTest")
            includeTestsMatching("com.example.meowmba.CompanionModelDownloadsIntegrityTest")
            includeTestsMatching("com.example.meowmba.core.agent.LocalModelFileLeaseTest")
            includeTestsMatching("com.example.meowmba.ui.companion.LocalModelLibraryOperationsTest")
            includeTestsMatching("com.example.meowmba.ui.companion.LocalModelIntegrityMetadataTest")
            includeTestsMatching("com.example.meowmba.ui.companion.LocalModelMemoryAdviceTest")
            includeTestsMatching("com.example.meowmba.RoutineStatusViewModelTest")
            includeTestsMatching("com.example.meowmba.ProjectPlanDraftTest")
            includeTestsMatching("com.example.meowmba.AvatarFormInventorTest")
            includeTestsMatching("com.example.meowmba.PropInventorTest")
            includeTestsMatching("com.example.meowmba.ModelDownloadTest")
            includeTestsMatching("com.example.meowmba.OmniRouteStreamBoundaryTest")
            includeTestsMatching("com.example.meowmba.OmniRouteTest")
            includeTestsMatching("com.example.meowmba.StreamParsersTest")
            includeTestsMatching("com.example.meowmba.MainActivityRuntimeLifecycleTest")
            includeTestsMatching("com.example.meowmba.VisionManagerLifecycleTest")
            includeTestsMatching("com.example.meowmba.CameraJpegPolicyTest")
            includeTestsMatching("com.example.meowmba.CameraCaptureGateTest")
            includeTestsMatching("com.example.meowmba.RoutineScheduleValidationTest")
            includeTestsMatching("com.example.meowmba.RoutineAlarmDeliveryTest")
            includeTestsMatching("com.example.meowmba.RoutineReschedulePolicyTest")
            includeTestsMatching("com.example.meowmba.RoutineSchedulingStatusTest")
            includeTestsMatching("com.example.meowmba.PhaseETest")
            includeTestsMatching("com.example.meowmba.ModelDownloadIntegrityTest")
            includeTestsMatching("com.example.meowmba.ModelSourceResolverTest")
            includeTestsMatching("com.example.meowmba.LocalModelImportTest")
            includeTestsMatching("com.example.meowmba.PhoneModelDiscoveryTest")
            includeTestsMatching("com.example.meowmba.DownloadServiceRecoveryTest")
            includeTestsMatching("com.example.meowmba.AsrBackendTest")
            includeTestsMatching("com.example.meowmba.WhistleModelStoreTest")
            includeTestsMatching("com.example.meowmba.WhistleAsrTest")
            includeTestsMatching("com.example.meowmba.core.agent.runtime.PublicCommandRouterTest")
            includeTestsMatching("com.example.meowmba.BusinessWorkflowTest")
            includeTestsMatching("com.example.meowmba.WorkflowStartersTest")
            includeTestsMatching("com.example.meowmba.FacebookPostWorkflowTest")
            includeTestsMatching("com.example.meowmba.StudioTest")
            includeTestsMatching("com.example.meowmba.MemorySystemTest")
            includeTestsMatching("com.example.meowmba.LongTermMemoryTest")

        }
    }
    systemProperty("meowmba.idleAnimations", "false")
    if (providers.gradleProperty("testProgress").orNull == "true") testLogging.events("started", "failed", "skipped")

    // The full suite died with OutOfMemoryError twice under the old defaults
    // (512m worker heap, no JVM recycling). Raising the heap alone did NOT fix
    // it — it still died at 3g — because Robolectric retains an SDK classloader
    // per test class, so the heap climbs monotonically across the run and never
    // gives anything back. The fix is to recycle the worker JVM after every test
    // class: slower, but each JVM then only ever holds one class's worth of
    // Robolectric state.
    //
    // One worker at a time, holding a large heap. Two concurrent workers made
    // the OOM worse, not better: the host was already swapping (5.4 of 6.1 GB
    // swap in use) while this ran, so total footprint matters more than
    // throughput. The daemon is trimmed to 4g in gradle.properties to leave the
    // worker room.
    maxHeapSize = "6g"
    maxParallelForks = 1

    // forkEvery = 1 (recycling the worker JVM after every test class) did stop
    // the OutOfMemoryError, but it made the suite unusably slow: zero results
    // written in 20 minutes, because each of the ~118 Robolectric cold starts
    // re-instruments the whole SDK on a host that was already swapping.
    //
    // Recycling is therefore OFF by default. Re-enable it (forkEvery = 1) only if
    // the suite OOMs again on a machine that actually has free RAM — it trades a
    // lot of wall-clock for a bounded heap.
    // forkEvery = 1

    // Deliberately NO -XX:+HeapDumpOnOutOfMemoryError here: on the first OOM it
    // wrote a 5.0 GB dump into app/build/ and nearly filled the disk, and the
    // dump told us nothing that forkEvery does not already address.
}

val verifyReleaseSigningConfiguration = tasks.register("verifyReleaseSigningConfiguration") {
    // Capture values at configuration time; task execution must not access
    // the Project/script object (configuration-cache compatibility).
    val allowUnsigned = providers.gradleProperty("allowUnsignedRelease").orNull == "true"
    val hasSigningFile = keystorePropsFile.exists()
    val completeSigning = hasCompleteReleaseSigning
    val releaseKeyFile = keystoreProps.getProperty("storeFile")?.takeIf { it.isNotBlank() }?.let { file(it) }
    val qaKeyFile = if (isQa229) android.signingConfigs.getByName("debug").storeFile else null
    val qaBuild = isQa229
    doLast {
        if (qaBuild) {
            check(qaKeyFile?.let { it.isFile && it.length() > 0L } == true) {
                "QA signing requires an existing debug keystore; no new key may be generated"
            }
            return@doLast
        }
        check(hasSigningFile || allowUnsigned) {
            "Release signing is missing. Configure keystore.properties, or use -PallowUnsignedRelease=true for an unsigned validation artifact."
        }
        if (hasSigningFile) {
            check(completeSigning) { "keystore.properties is incomplete" }
            check(releaseKeyFile?.isFile == true) { "Release keystore does not exist" }
        }
    }
}
val verifyQa229NativeInputs = tasks.register<Exec>("verifyQa229NativeInputs") {
    val useQaPrebuilt = qaPrebuiltNativeDir != null
    onlyIf { useQaPrebuilt }
    commandLine("python3", rootProject.file("scripts/verify_qa229_inputs.py").absolutePath,
        "--native-dir", qaPrebuiltNativeDir ?: "")
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    dependsOn(verifyReleaseSigningConfiguration)
    if (isQa229) dependsOn(verifyQa229NativeInputs)
    val usesPrebuiltDebugNative = prebuiltDebugNativeDir != null
    doFirst { check(!usesPrebuiltDebugNative) { "Release cannot use prebuiltDebugNativeDir. Build the pinned native sources." } }
}

// These gitignored runtimes must be restored in every fresh release checkout.
// Downloadable voice models cannot replace missing native executable libraries.
val voiceRuntimeDirectory = layout.projectDirectory.dir("src/main/jniLibs/arm64-v8a")
val verifyVoiceReleaseConfiguration = tasks.register<Exec>("verifyVoiceReleaseConfiguration") {
    commandLine("bash", rootProject.file("scripts/fetch_kws_assets.sh").absolutePath,
        "--verify-runtime", voiceRuntimeDirectory.asFile.absolutePath)
}
val verifyVoiceDebugConfiguration = tasks.register<Exec>("verifyVoiceDebugConfiguration") {
    val sherpa = voiceRuntimeDirectory.file("libsherpa-onnx-jni.so").asFile
    onlyIf { sherpa.exists() }
    commandLine("bash", rootProject.file("scripts/fetch_kws_assets.sh").absolutePath,
        "--verify-runtime", voiceRuntimeDirectory.asFile.absolutePath)
}
tasks.matching { it.name in listOf("mergeDebugJniLibFolders", "mergeDailyJniLibFolders") }.configureEach {
    dependsOn(verifyVoiceDebugConfiguration)
}

// One shared offline ASR pack serves every variant. Fail before packaging if
// a fresh checkout has not restored the exact pinned files.
val verifyBundledAsrAssets = tasks.register<Exec>("verifyBundledAsrAssets") {
    commandLine("python3", rootProject.file("scripts/restore_voice_assets.py").absolutePath,
        "--verify-only")
}
val verifyBundledWhistleAsset = tasks.register<Exec>("verifyBundledWhistleAsset") {
    commandLine("bash", rootProject.file("scripts/fetch_whistle_asset.sh").absolutePath,
        "--verify-only")
}
tasks.matching { it.name in listOf("mergeDebugAssets", "mergeDailyAssets", "mergeReleaseAssets") }
    .configureEach { dependsOn(verifyBundledAsrAssets, verifyBundledWhistleAsset) }
tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    dependsOn(verifyVoiceReleaseConfiguration)
}

// Check the packaged artifact as well as the inputs, catching packaging omissions
// and incompatible ELF alignment before the bundle can be handed off to Play.
val verifyReleaseBundle = tasks.register<Exec>("verifyReleaseBundle") {
    commandLine("python3", rootProject.file("scripts/check_release_bundle.py").absolutePath,
        layout.buildDirectory.file("outputs/bundle/release/app-release.aab").get().asFile.absolutePath)
}
tasks.matching { it.name == "bundleRelease" }.configureEach {
    finalizedBy(verifyReleaseBundle)
}

val verifyMwdatSdkConfiguration = tasks.register("verifyMwdatSdkConfiguration") {
    val included = hasMwdat
    val tokenPresent = hasMwdatDownloadToken
    doLast {
        check(included && tokenPresent) {
            "Meta glasses SDK is missing. Configure a GitHub classic PAT with read:packages in an external mwdat.properties file, then build with -PincludeMwdat=true -PmwdatProperties=/absolute/path/mwdat.properties. See docs/META_GLASSES_SETUP.md."
        }
    }
}
val verifyMwdatReleaseConfiguration = tasks.register("verifyMwdatReleaseConfiguration") {
    dependsOn(verifyMwdatSdkConfiguration)
    val registeredApp = mwdatApplicationId != "0" && mwdatClientToken != "0"
    doLast {
        check(registeredApp) {
            "Meta glasses release registration is missing. Set mwdat_application_id and mwdat_client_token from the Wearables Developer Center. Zero values are for debug Developer Mode only. See docs/META_GLASSES_SETUP.md."
        }
    }
}
// The public edition contains no Meta registration/camera implementation.
// Development keeps the original SDK verification.

if (hasMwdat) {
    tasks.matching { it.name == "preDebugBuild" }.configureEach {
        dependsOn(verifyMwdatSdkConfiguration)
    }
}

dependencies {
    if (chatCodingQa) implementation(project(":coding-runtime"))
    implementation("com.android.billingclient:billing:9.1.0")
    if (hasMwdat) {
        add("debugImplementation", libs.mwdat.core)
        add("debugImplementation", libs.mwdat.camera)
        add("dailyImplementation", libs.mwdat.core)
        add("dailyImplementation", libs.mwdat.camera)
    }
    // SSH client (mwiede fork is the maintained jsch).
    implementation(libs.jsch)
    // Unpack the sherpa KWS tar.bz2 on first launch (Play cannot ship it in the AAB).
    implementation(libs.commons.compress)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    // Only used extended vectors are vendored; retain the core icon helpers.
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.mediapipe.tasks.genai)
    implementation(libs.mediapipe.tasks.core)
    implementation(libs.androidx.security.crypto)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.litert.lm.android)
    // Laya uses the 1.27 Java API with the 1.27.1 native runtime from Sherpa.
    implementation(libs.onnxruntime.android)
    // Low-power activity recognition + fused location for Meow's always-on context.
    implementation(libs.play.services.location)
    implementation(libs.play.app.update)
    implementation(libs.mlkit.image.labeling)
    implementation(libs.mlkit.text.recognition)
    implementation(libs.mlkit.face.detection)
    implementation(libs.mlkit.pose.detection)
    implementation(libs.mlkit.barcode.scanning)
    implementation(libs.ktor.client.android)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.websockets)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    testImplementation(libs.junit)
    // Real org.json for unit tests. The android.jar stub throws
    // "Method put in org.json.JSONArray not mocked", so anything that persists JSON
    // (VoiceProfileStore) is untestable without it.
    testImplementation(libs.org.json)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.okhttp.mockwebserver3)
    testImplementation(libs.okhttp.tls)
    testImplementation(libs.mockitoCore)
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

// Fail closed before packaging the built-in chat pack. No network downloads.
val verifyBundledBasicChat by tasks.registering(Exec::class) {
    onlyIf { !productionLocalModels }
    commandLine("python3", rootProject.file("scripts/verify_basic_chat_pack.py").absolutePath)
}
tasks.named("preBuild").configure {
    if (qwen4DraftRuntimeDir == null) dependsOn(verifyBundledBasicChat)
}
val verifyQaSmolProbeAssets by tasks.registering(Exec::class) {
    onlyIf { isQa229 && qaSmolProbe }
    commandLine("python3", rootProject.file("scripts/verify_smol135_assets.py").absolutePath,
        rootProject.file("work/smol135-assets").absolutePath)
}
tasks.named("preBuild").configure { if (isQa229 && qaSmolProbe) dependsOn(verifyQaSmolProbeAssets) }

// The reviewed derived artifact is local-only; no build-time download or edit.
val verifyQaSmolChatAssets by tasks.registering(Exec::class) {
    val activeQaSmolChat = isQa229 && qaSmolChat
    onlyIf { activeQaSmolChat }
    commandLine("python3", rootProject.file("scripts/verify_qa_smol_chat_assets.py").absolutePath,
        "--assets-dir", rootProject.file("work/smol135-chat-assets").absolutePath)
}
tasks.named("preBuild").configure { if (isQa229 && qaSmolChat) dependsOn(verifyQaSmolChatAssets) }

val verifyQaLfm3Assets = tasks.register<Exec>("verifyQaLfm3Assets") {
    onlyIf { isQa229 && qaLfm3Chat && !productionLocalModels }
    commandLine("python3", rootProject.file("scripts/verify_qa_lfm3_inputs.py").absolutePath)
}
tasks.named("preBuild").configure { if (isQa229 && qaLfm3Chat) dependsOn(verifyQaLfm3Assets) }

val verifyProductionLocalInputs = tasks.register<Exec>("verifyProductionLocalInputs") {
    onlyIf { productionLocalModels }
    val command = mutableListOf(providers.gradleProperty("localInferencePython").orElse("python3").get(), rootProject.file("scripts/verify_production_inputs.py").absolutePath)
    if (qaLocalMemoryCalibration) command.add("--qa-calibration")
    if (qaCompactLfmChat) command.add("--qa-compact")
    if (qaSmallChatProbe) command.add("--qa-small-probe")
    if (qaReviewerEnabled) command.add("--qa-reviewer-profile")
    commandLine(command)
}
val verifyPortableLocalRuntime = tasks.register<Exec>("verifyPortableLocalRuntime") {
    onlyIf { productionLocalModels }
    commandLine(providers.gradleProperty("localInferencePython").orElse("python3").get(), rootProject.file("scripts/build_local_inference.py").absolutePath,
        "--verify-only", "--source-dir", rootProject.file("work/production-native/source").absolutePath,
        "--native-dir", localNativeSourceDir.absolutePath,
        "--build-dir", localNativeBuildDir.absolutePath,
        "--output-dir", productionLocalNativeDir.absolutePath)
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    if (productionLocalModels) dependsOn(verifyProductionLocalInputs, verifyPortableLocalRuntime)
}
