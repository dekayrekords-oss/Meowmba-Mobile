package com.example.meowmba

import com.example.meowmba.core.agent.LocalInferenceBuildPolicy as Policy
import org.junit.Assert.*
import org.junit.Test

class LocalInferenceBuildPolicyTest {
    @Test fun disabledDevelopmentBuildsStayDisabled() {
        for (id in listOf("com.example.meowmba", "com.example.meowmba.test227", Policy.PRODUCTION_PACKAGE, Policy.QA_PACKAGE)) {
            assertEquals(Policy.Profile.DISABLED, Policy.resolve(id, backendEnabled = false, qaProfile = false))
        }
    }

    @Test fun supportedProductionAndDiagnosticProfilesAreDistinct() {
        assertEquals(Policy.Profile.PRODUCTION, Policy.resolve(Policy.PRODUCTION_PACKAGE, true, false))
        assertEquals(Policy.Profile.QA, Policy.resolve(Policy.QA_PACKAGE, true, true))
    }

    @Test fun offlineFlowQaRequiresItsBackendAndPackage() {
        val id = Policy.FLOW_QA_PACKAGE
        assertEquals(Policy.Profile.FLOW_QA, Policy.resolve(id, true, false, flowQaProfile = true))
        Policy.requirePackage(Policy.Profile.FLOW_QA, id, id)
        rejects { Policy.resolve(id, true, false) }
        rejects { Policy.resolve(id, false, false, flowQaProfile = true) }
        rejects { Policy.resolve(id, true, true, flowQaProfile = true) }
        rejects { Policy.resolve(Policy.PRODUCTION_PACKAGE, true, false, flowQaProfile = true) }
        rejects { Policy.requirePackage(Policy.Profile.FLOW_QA, id, Policy.QA_PACKAGE) }
    }

    @Test fun qaMarkerCannotEnableMissingBackendOrAnyOtherPackage() {
        rejects { Policy.resolve(Policy.QA_PACKAGE, false, true) }
        for (id in listOf(Policy.PRODUCTION_PACKAGE, "com.example.meowmba", "com.example.meowmba.test227")) {
            rejects { Policy.resolve(id, true, true) }
        }
    }

    @Test fun productionFlagCannotTurnOwnerOrUnmarkedQaPackageIntoProduction() {
        for (id in listOf(Policy.QA_PACKAGE, "com.example.meowmba", "com.example.meowmba.test227", "com.meow.meowmba.other")) {
            rejects { Policy.resolve(id, true, false) }
        }
    }

    @Test fun runtimeContextMustMatchBothCompiledIdentityAndProfile() {
        Policy.requirePackage(Policy.Profile.PRODUCTION, Policy.PRODUCTION_PACKAGE, Policy.PRODUCTION_PACKAGE)
        Policy.requirePackage(Policy.Profile.QA, Policy.QA_PACKAGE, Policy.QA_PACKAGE)
        rejects { Policy.requirePackage(Policy.Profile.PRODUCTION, Policy.PRODUCTION_PACKAGE, Policy.QA_PACKAGE) }
        rejects { Policy.requirePackage(Policy.Profile.PRODUCTION, Policy.QA_PACKAGE, Policy.PRODUCTION_PACKAGE) }
        rejects { Policy.requirePackage(Policy.Profile.QA, Policy.QA_PACKAGE, Policy.PRODUCTION_PACKAGE) }
        rejects { Policy.requirePackage(Policy.Profile.DISABLED, Policy.PRODUCTION_PACKAGE, Policy.PRODUCTION_PACKAGE) }
    }

    @Test fun packagedNativeManifestCannotUseMissingOrPlaceholderHash() {
        val valid = "0123456789abcdef".repeat(4)
        assertEquals(valid, Policy.requireNativeFingerprint(valid))
        for (value in listOf("", "0".repeat(64), valid.uppercase(), valid.dropLast(1), "x".repeat(64))) {
            rejects { Policy.requireNativeFingerprint(value) }
        }
    }

    @Test fun coldBudgetIsExplicitAndCannotEraseResidentReserve() {
        val reserve = 900L * 1024 * 1024
        val unchanged = 3072L * 1024 * 1024
        assertEquals(unchanged, Policy.requireColdBudget(unchanged, reserve))
        for (value in listOf(-1L, 0L, reserve - 1, reserve)) rejects { Policy.requireColdBudget(value, reserve) }
        rejects { Policy.requireColdBudget(unchanged, 0L) }
    }

    private fun rejects(action: () -> Unit) {
        try { action(); fail("Expected fail-closed local backend policy") }
        catch (_: IllegalStateException) { }
    }
}
