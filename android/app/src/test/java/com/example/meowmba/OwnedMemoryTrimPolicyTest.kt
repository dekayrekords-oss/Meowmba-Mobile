package com.example.meowmba

import org.junit.Assert.*
import org.junit.Test

class OwnedMemoryTrimPolicyTest {
    @Test fun pressureHintsReleaseOwnedIdleResourcesButVisibilityIsNotSeverity() {
        listOf(5, 10, 15, 40, 60, 80).forEach { assertTrue(OwnedMemoryTrimPolicy.shouldRelease(it)) }
        listOf(-1, 0, 1, 19, 20, 21, 100).forEach { assertFalse(OwnedMemoryTrimPolicy.shouldRelease(it)) }
    }
}
