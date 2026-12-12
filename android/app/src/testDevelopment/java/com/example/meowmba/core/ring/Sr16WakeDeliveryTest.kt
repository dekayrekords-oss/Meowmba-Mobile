package com.example.meowmba.core.ring

import android.accessibilityservice.AccessibilityService
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Sr16WakeDeliveryTest {
    private class Harness {
        val service = Robolectric.buildService(RingAccessibilityService::class.java).create().get()
        val ring = mock(AndroidSmartRing::class.java)
        val state = MutableStateFlow(RingState(profile = RingProfile.SR16, controlsConsent = true,
            connected = true, paused = false, allApps = true, sleeping = true,
            sr16 = Sr16State(hidMode = 3, tapNavigation = true, tapWindowMillis = 1800),
            verifiedGestures = setOf("Double tap", "Triple tap", "Quadruple tap"),
            mappings = mapOf("Double tap" to RingAction.BACK, "Triple tap" to RingAction.BACK,
                "Quadruple tap" to RingAction.BACK)))
        val root = mock(AccessibilityNodeInfo::class.java)
        init {
            `when`(ring.state).thenReturn(state)
            `when`(ring.verifiedDescriptor).thenReturn("sr16:test-ring")
            `when`(ring.verifyInput(anyString(), anyString())).thenReturn(true)
            `when`(root.packageName).thenReturn("test.app")
            val window = mock(AccessibilityWindowInfo::class.java)
            `when`(window.type).thenReturn(AccessibilityWindowInfo.TYPE_APPLICATION)
            `when`(window.isFocused).thenReturn(true); `when`(window.root).thenReturn(root)
            shadowOf(service).setWindows(listOf(window))
            for ((name, value) in listOf("ring" to ring, "clickTarget" to RingClickTarget(service))) {
                RingAccessibilityService::class.java.getDeclaredField(name).apply { isAccessible = true }.set(service, value)
            }
            doAnswer {
                val sleeping = state.value.sleeping
                if (sleeping && it.getArgument<String>(0) == "Double tap") {
                    state.value = state.value.copy(sleeping = false)
                    service.cancelPending() // Real driver cancels outstanding taps on wake.
                }
                sleeping
            }.`when`(ring).consumeSleepingGesture(anyString())
        }
        fun tap() = service.onSr16Input("test-ring", 3)
        fun advance(millis: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))
        fun backs(count: Int) = assertEquals(count,
            shadowOf(service).globalActionsPerformed.count { it == AccessibilityService.GLOBAL_ACTION_BACK })
    }

    @Test fun secondPacketWakesImmediatelyAndNeverDispatchesItsMappedActionLater() {
        val h = Harness(); h.tap(); h.advance(1000)
        assertTrue(h.state.value.sleeping)
        h.tap(); assertFalse(h.state.value.sleeping); h.backs(0)
        verify(h.ring).recordGesture("Double tap")
        h.advance(1801); h.backs(0)
        verify(h.ring, times(1)).recordGesture(anyString())
    }
    @Test fun delayedReleasedTapsMatchObservedRingDeliveryAndWakeOnSecondPacket() {
        val h = Harness(); h.tap(); h.advance(3000)
        assertTrue(h.state.value.sleeping)
        h.tap(); assertFalse(h.state.value.sleeping); h.backs(0)
        verify(h.ring).recordGesture("Double tap")
        h.advance(4001); h.backs(0)
        verify(h.ring, times(1)).recordGesture(anyString())
    }
    @Test fun isolatedOrMissingSecondPacketDoesNotWakeAndNextPairStillWorks() {
        val h = Harness(); h.tap(); h.advance(4001)
        assertTrue(h.state.value.sleeping)
        h.tap(); h.advance(1000); assertTrue(h.state.value.sleeping)
        h.tap(); assertFalse(h.state.value.sleeping); h.backs(0)
    }
    @Test fun awakeDoubleTapStillWaitsForThirdPacketAndDispatchesOneTriple() {
        val h = Harness(); h.state.value = h.state.value.copy(sleeping = false)
        h.tap(); h.advance(1000); h.tap(); h.backs(0)
        h.advance(1000); h.tap(); h.advance(1801); h.backs(1)
        verify(h.ring).recordGesture("Triple tap")
        verify(h.ring, never()).recordGesture("Double tap")
    }
    @Test fun testerKeepsTripleAndFourTapVerificationWithoutWakingOrDispatching() {
        val h = Harness(); h.state.value = h.state.value.copy(testing = true)
        h.tap(); h.advance(1000); h.tap(); h.advance(1000); h.tap(); h.advance(1801)
        verify(h.ring).verifyGesture("Triple tap"); assertTrue(h.state.value.sleeping); h.backs(0)
        repeat(4) { h.tap(); if (it < 3) h.advance(1000) }
        verify(h.ring).verifyGesture("Quadruple tap"); h.backs(0)
        verify(h.ring, never()).consumeSleepingGesture(anyString())
    }
    @Test fun foregroundChangeSeparatesTapsAndPauseOrUnverifiedInputCannotWake() {
        val h = Harness(); h.tap(); h.advance(1000)
        `when`(h.root.packageName).thenReturn("other.app")
        h.tap(); assertTrue(h.state.value.sleeping)
        h.advance(1801); assertTrue(h.state.value.sleeping)
        h.state.value = h.state.value.copy(paused = true)
        h.tap(); h.tap(); assertTrue(h.state.value.sleeping)
        h.state.value = h.state.value.copy(paused = false)
        `when`(h.ring.verifiedDescriptor).thenReturn("another-ring")
        h.tap(); h.tap(); assertTrue(h.state.value.sleeping); h.backs(0)
    }
}
