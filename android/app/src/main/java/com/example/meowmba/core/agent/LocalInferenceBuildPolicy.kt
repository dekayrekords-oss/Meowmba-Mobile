package com.example.meowmba.core.agent

import com.example.meowmba.BuildConfig

/** Each local backend profile requires its assigned package and bundled runtime. */
internal object LocalInferenceBuildPolicy {
    const val PRODUCTION_PACKAGE = "com.meow.meowmba"
    const val QA_PACKAGE = "com.example.meowmba.test229fix"
    const val FLOW_QA_PACKAGE = "com.example.meowmba.qwen4test"

    enum class Profile { DISABLED, QA, FLOW_QA, PRODUCTION }

    fun resolve(
        applicationId: String,
        backendEnabled: Boolean,
        qaProfile: Boolean,
        flowQaProfile: Boolean = false,
    ): Profile {
        if (flowQaProfile) {
            check(backendEnabled && !qaProfile && applicationId == FLOW_QA_PACKAGE) {
                "The offline Flow QA profile requires its dedicated package and packaged backend"
            }
            return Profile.FLOW_QA
        }
        if (qaProfile) {
            check(backendEnabled && applicationId == QA_PACKAGE) {
                "The local QA profile requires its dedicated package and packaged backend"
            }
            return Profile.QA
        }
        if (!backendEnabled) return Profile.DISABLED
        check(applicationId == PRODUCTION_PACKAGE) {
            "The production local backend requires the existing Play package"
        }
        return Profile.PRODUCTION
    }

    fun requirePackage(profile: Profile, compiledPackage: String, runtimePackage: String) {
        val expected = when (profile) {
            Profile.QA -> QA_PACKAGE
            Profile.FLOW_QA -> FLOW_QA_PACKAGE
            Profile.PRODUCTION -> PRODUCTION_PACKAGE
            Profile.DISABLED -> error("The local backend is not included in this build")
        }
        check(compiledPackage == expected && runtimePackage == expected) {
            "The local backend cannot run under another application package"
        }
    }

    fun requireNativeFingerprint(value: String): String = value.also {
        check(it.matches(Regex("[0-9a-f]{64}")) && it.any { c -> c != '0' }) {
            "The compiled local native fingerprint is missing or invalid"
        }
    }

    fun requireColdBudget(value: Long, residentReserve: Long): Long = value.also {
        check(residentReserve > 0 && it > residentReserve) {
            "The local model requires an explicit cold-memory budget above its resident reserve"
        }
    }
}

/** Runtime view of the build manifest; it performs no load, cleanup or routing.
 * Fingerprint syntax validation is not a claim that the library bytes were
 * verified here: exact packaged bytes remain a release-artifact verification.
 */
internal object LocalInferenceRuntimeProfile {
    val profile: LocalInferenceBuildPolicy.Profile by lazy {
        LocalInferenceBuildPolicy.resolve(
            BuildConfig.APPLICATION_ID, BuildConfig.LOCAL_LFM_CHAT, BuildConfig.QA_LFM3_CHAT,
            BuildConfig.QA_QWEN4_LFM3_CHAT,
        )
    }
    val enabled: Boolean get() = profile != LocalInferenceBuildPolicy.Profile.DISABLED
    val diagnosticsProfile: Boolean get() = profile == LocalInferenceBuildPolicy.Profile.QA

    fun requirePackage(runtimePackage: String = BuildConfig.APPLICATION_ID) =
        LocalInferenceBuildPolicy.requirePackage(profile, BuildConfig.APPLICATION_ID, runtimePackage)

    val nativeLibrarySha256: String by lazy {
        requirePackage()
        LocalInferenceBuildPolicy.requireNativeFingerprint(
            if (diagnosticsProfile) BuildConfig.QA_LFM3_NATIVE_SHA256 else BuildConfig.LOCAL_LFM_NATIVE_SHA256,
        )
    }

    val coldFreeBytes: Long by lazy {
        requirePackage()
        LocalInferenceBuildPolicy.requireColdBudget(
            if (diagnosticsProfile) BuildConfig.QA_LFM3_COLD_FREE_BYTES else BuildConfig.LOCAL_LFM_COLD_FREE_BYTES,
            BasicChatPolicy.RESIDENT_FREE_BYTES,
        )
    }
}
