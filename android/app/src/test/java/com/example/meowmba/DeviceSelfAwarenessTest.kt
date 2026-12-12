package com.example.meowmba

import android.app.NotificationManager
import android.content.Context
import com.example.meowmba.core.agent.DeviceQuestionParser
import com.example.meowmba.core.agent.DeviceTopic
import com.example.meowmba.core.agent.tools.BatteryReading
import com.example.meowmba.core.agent.tools.DeviceSnapshot
import com.example.meowmba.core.agent.tools.DeviceStatusTool
import com.example.meowmba.core.agent.tools.ToolResult
import com.example.meowmba.core.memory.PromptBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions

class DeviceSelfAwarenessTest {
    private val gib = 1024L * 1024 * 1024

    @Test fun `questions about the phone find their topics`() {
        assertEquals(setOf(DeviceTopic.MEMORY), DeviceQuestionParser.parse("How much RAM is left?"))
        assertEquals(setOf(DeviceTopic.MEMORY), DeviceQuestionParser.parse("how much memory does my phone have left"))
        assertEquals(setOf(DeviceTopic.STORAGE), DeviceQuestionParser.parse("how much storage do I have"))
        assertEquals(setOf(DeviceTopic.POWER), DeviceQuestionParser.parse("what's my battery at"))
        assertEquals(setOf(DeviceTopic.SETTINGS), DeviceQuestionParser.parse("is bluetooth on"))
        assertEquals(setOf(DeviceTopic.APPS), DeviceQuestionParser.parse("what apps are open"))
        assertEquals(setOf(DeviceTopic.DEVICE), DeviceQuestionParser.parse("what phone is this"))
        val hardware = DeviceQuestionParser.parse("tell me about your hardware")
        assertTrue(DeviceTopic.DEVICE in hardware)
        assertFalse(DeviceTopic.APPS in hardware || DeviceTopic.SETTINGS in hardware)
        val overview = DeviceQuestionParser.parse("how's my phone doing")
        assertTrue(DeviceTopic.MEMORY in overview && DeviceTopic.POWER in overview)
        assertFalse(DeviceTopic.APPS in overview)
    }

    @Test fun `commands and general chat are left alone`() {
        listOf(
            "set brightness to 50", "turn on bluetooth", "close my apps", "open battery settings",
            "what is the volume of a sphere", "do you remember my birthday", "how much memory of me do you keep",
            "what percent of 20 is 5", "tell me a story about my battery", "tell me a joke",
            "what is the location of the eiffel tower", "how do batteries work",
            "how does bluetooth work", "what is Wi-Fi", "what is RAM", "what is dark mode",
            "how much storage does a PS5 have", "what apps are running on my laptop",
        ).forEach { assertEquals(it, emptySet<DeviceTopic>(), DeviceQuestionParser.parse(it)) }
    }

    @Test fun `readings are reported for the asked topic only`() {
        val snapshot = DeviceSnapshot(
            ramTotalBytes = 11 * gib, ramAvailableBytes = 3 * gib, meowMemoryBytes = 350L * 1024 * 1024,
            storageTotalBytes = 220 * gib, storageFreeBytes = 80 * gib,
            battery = BatteryReading.Snapshot(percent = 73, charging = false, saver = false),
        )
        val memory = snapshot.spoken(setOf(DeviceTopic.MEMORY))
        assertTrue(memory.contains("3.0 GiB of 11.0 GiB"))
        assertTrue(memory.contains("350 MiB"))
        assertFalse(memory.contains("73%"))
        assertTrue(snapshot.spoken(setOf(DeviceTopic.POWER)).contains("73%"))
        assertTrue(snapshot.spoken(setOf(DeviceTopic.STORAGE)).contains("80.0 GiB free of 220.0 GiB"))
    }

    @Test fun `missing readings say unknown and recent apps explain usage access`() {
        val empty = DeviceSnapshot()
        assertTrue(empty.spoken(setOf(DeviceTopic.MEMORY)).contains("unknown"))
        assertTrue(empty.spoken(setOf(DeviceTopic.POWER)).contains("unknown"))
        assertTrue(empty.spoken(setOf(DeviceTopic.SETTINGS)).contains("Bluetooth unknown"))
        assertTrue(empty.spoken(setOf(DeviceTopic.APPS)).contains("Usage access"))
        val apps = DeviceSnapshot(recentApps = listOf("Spotify", "Chrome")).spoken(setOf(DeviceTopic.APPS))
        assertTrue(apps.contains("Spotify, Chrome"))
        assertTrue(apps.contains("does not list which apps are still open"))
        assertTrue(apps.contains("up to 5 foreground entries"))
        assertTrue(apps.contains("may be incomplete"))
        val emptyApps = DeviceSnapshot(recentApps = emptyList()).spoken(setOf(DeviceTopic.APPS))
        assertTrue(emptyApps.contains("no recent foreground-app entries"))
        assertFalse(emptyApps.contains("No other apps were used"))
    }

    @Test fun `device readings reach the prompt facts`() {
        val facts = PromptBuilder.deviceFacts("", false, "none", includeBattery = false,
            extraLines = listOf("Storage: 80.0 GiB free of 220.0 GiB."))
        assertTrue(facts.contains("- Storage: 80.0 GiB free of 220.0 GiB."))
    }

    @Test fun `generic status overview excludes settings and usage history`() {
        val expected = setOf(DeviceTopic.MEMORY, DeviceTopic.STORAGE, DeviceTopic.POWER, DeviceTopic.DEVICE)
        assertEquals(expected, DeviceStatusTool.requestedTopics(emptyMap()))
        assertEquals(expected, DeviceStatusTool.requestedTopics(mapOf("topics" to " ")))
        assertEquals(expected, DeviceQuestionParser.parse("tell me about my phone"))
        assertFalse(DeviceTopic.APPS in DeviceQuestionParser.parse("show phone status"))
    }

    @Test fun `tool accepts only explicitly named whitelisted topics`() {
        assertEquals(setOf(DeviceTopic.STORAGE), DeviceStatusTool.requestedTopics(mapOf("topics" to "storage")))
        assertEquals(setOf(DeviceTopic.MEMORY, DeviceTopic.SETTINGS),
            DeviceStatusTool.requestedTopics(mapOf("topics" to "MEMORY, settings")))
        for (args in listOf(mapOf("topics" to "all"), mapOf("topics" to "apps"), mapOf("topics" to "apps,credentials"),
            mapOf("topics" to ",apps"), mapOf("permission" to "grant"), mapOf("topics" to "x".repeat(129)))) {
            try { DeviceStatusTool.requestedTopics(args); fail("Invalid topics accepted: $args") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun `default tool passes only overview topics to reader`() = runBlocking {
        var observed: Set<DeviceTopic>? = null
        val context = mock(Context::class.java)
        val tool = DeviceStatusTool(context) { _, topics -> observed = topics; DeviceSnapshot() }
        assertEquals(mapOf("topics" to "string"), tool.definition.inputSchema)
        assertTrue(tool.execute(emptyMap()) is ToolResult.Success)
        assertEquals(DeviceStatusTool.OVERVIEW_TOPICS, observed)
        verifyNoInteractions(context)
    }

    @Test fun `invalid tool topics do not read device data`() = runBlocking {
        var calls = 0
        val context = mock(Context::class.java)
        val tool = DeviceStatusTool(context) { _, _ -> calls++; DeviceSnapshot() }
        assertTrue(tool.execute(mapOf("topics" to "credentials")) is ToolResult.Failure)
        assertTrue(tool.execute(mapOf("topics" to "apps")) is ToolResult.Failure)
        assertEquals(0, calls)
        verifyNoInteractions(context)
    }

    @Test fun `tool cancellation propagates without status fallback`() {
        val tool = DeviceStatusTool(mock(Context::class.java)) { _, _ -> throw CancellationException("synthetic cancel") }
        try { runBlocking { tool.execute(emptyMap()) }; fail("Cancellation must propagate") }
        catch (_: CancellationException) { }
    }

    @Test fun `reader exception text is not leaked into tool result`() = runBlocking {
        val tool = DeviceStatusTool(mock(Context::class.java)) { _, _ -> error("private-config-token") }
        val result = tool.execute(emptyMap())
        assertTrue(result is ToolResult.Failure)
        assertFalse(result.toString().contains("private-config-token"))
    }

    @Test fun `empty topic read does not query Android services or settings`() {
        val context = mock(Context::class.java)
        val snapshot = DeviceSnapshot.read(context, emptySet())
        assertTrue(snapshot.factLines(emptySet()).isEmpty())
        assertNull(snapshot.recentApps)
        verifyNoInteractions(context)
    }

    @Test fun `thermal status remains distinct from battery Celsius`() {
        val text = DeviceSnapshot(batteryTemperatureC = 32.1, thermalStatus = 3).spoken(setOf(DeviceTopic.POWER))
        assertTrue(text.contains("Battery temperature is 32 degrees C"))
        assertTrue(text.contains("Heat status: hot"))
        assertFalse(text.contains("3 degrees"))
    }

    @Test fun `unknown DND filter is not reported as enabled`() {
        assertNull(DeviceSnapshot.interruptionFilterEnabled(NotificationManager.INTERRUPTION_FILTER_UNKNOWN))
        assertNull(DeviceSnapshot.interruptionFilterEnabled(null))
        assertFalse(DeviceSnapshot.interruptionFilterEnabled(NotificationManager.INTERRUPTION_FILTER_ALL)!!)
        assertTrue(DeviceSnapshot.interruptionFilterEnabled(NotificationManager.INTERRUPTION_FILTER_PRIORITY)!!)
        assertTrue(DeviceSnapshot.interruptionFilterEnabled(NotificationManager.INTERRUPTION_FILTER_NONE)!!)
        assertTrue(DeviceSnapshot.interruptionFilterEnabled(NotificationManager.INTERRUPTION_FILTER_ALARMS)!!)
    }
}
