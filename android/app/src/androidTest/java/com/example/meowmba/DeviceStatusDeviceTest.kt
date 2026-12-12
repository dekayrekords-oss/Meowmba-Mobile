package com.example.meowmba

import android.app.ActivityManager
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.meowmba.core.agent.DeviceTopic
import com.example.meowmba.core.agent.tools.DeviceSnapshot
import com.example.meowmba.core.agent.tools.DeviceStatusTool
import com.example.meowmba.core.agent.tools.ToolResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Read-only system metadata. No activity, microphone, usage history, settings or model. */
@RunWith(AndroidJUnit4::class)
class DeviceStatusDeviceTest {
    @Before fun requireDedicatedQaTarget() { Qa229DeviceGuard.requireTarget() }

    @Test fun overviewReadingsMatchSystemAndDefaultToolStaysScoped() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue("Expected Phone Status QA build", BuildConfig.VERSION_NAME in setOf("2.0.30-qa245-phone1", "2.0.30-qa245-voice1", "2.0.30-qa245-voice2", "2.0.30-qa245-memory-release1"))
        // Give the external supervisor a bounded window to verify the fresh
        // PID/UID/start identity and exact active AMS instrumentation record.
        // This is test coordination, not a product latency measurement.
        kotlinx.coroutines.delay(3000)
        val topics = setOf(DeviceTopic.MEMORY, DeviceTopic.STORAGE, DeviceTopic.POWER, DeviceTopic.DEVICE)
        val activity = context.getSystemService(ActivityManager::class.java)
        fun memory() = runCatching { ActivityManager.MemoryInfo().also { activity.getMemoryInfo(it) } }.getOrNull()
        fun storage() = runCatching { StatFs(context.filesDir.path) }.getOrNull()
        fun thermal() = runCatching { context.getSystemService(PowerManager::class.java).currentThermalStatus }.getOrNull()
        val memoryBefore = memory()
        val storageBefore = storage()
        val thermalBefore = thermal()
        val batteryIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val batteryCapacity = runCatching {
            context.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                .takeIf { it in 0..100 }
        }.getOrNull()
        val referenceBattery = batteryCapacity ?: batteryIntent?.let {
            val level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level >= 0 && scale > 0) (level * 100 / scale).coerceIn(0, 100) else null
        }
        val snapshot = DeviceSnapshot.read(context, topics)
        val memoryAfter = memory()
        val storageAfter = storage()
        val thermalAfter = thermal()
        val memoryKnown = snapshot.ramTotalBytes != null && snapshot.ramAvailableBytes != null
        if (memoryKnown) {
            val total = checkNotNull(snapshot.ramTotalBytes)
            val available = checkNotNull(snapshot.ramAvailableBytes)
            assertTrue("System RAM total must be positive", total > 0)
            assertTrue("Available RAM outside system total", available in 0..total)
            memoryBefore?.let { assertTrue("RAM total differs from OS", total == it.totalMem) }
            memoryAfter?.let { assertTrue("RAM total changed unexpectedly", total == it.totalMem) }
            if (memoryBefore != null && memoryAfter != null) {
                // Other system processes may change while these independent Binder reads run.
                val tolerance = 256L * 1024 * 1024
                assertTrue("Available RAM differs substantially from bracketing OS reads",
                    available >= min(memoryBefore.availMem, memoryAfter.availMem) - tolerance &&
                        available <= max(memoryBefore.availMem, memoryAfter.availMem) + tolerance)
                if (memoryBefore.lowMemory == memoryAfter.lowMemory) {
                    assertTrue("Low-memory status differs from stable OS readings", snapshot.lowMemory == memoryBefore.lowMemory)
                }
            }
            assertTrue("Binary memory units must be explicit", snapshot.spoken(setOf(DeviceTopic.MEMORY)).contains("GiB"))
            println("DEVICE_STATUS_RAM_TOTAL_BYTES=$total")
            println("DEVICE_STATUS_RAM_AVAILABLE_BYTES=$available")
        } else {
            assertTrue("Unavailable RAM must be unknown", snapshot.spoken(setOf(DeviceTopic.MEMORY)).contains("unknown"))
        }
        snapshot.meowMemoryBytes?.let {
            assertTrue("Own proportional memory must be nonnegative", it >= 0)
            assertTrue("Own binary memory units must be explicit", snapshot.spoken(setOf(DeviceTopic.MEMORY)).contains("MiB"))
            println("DEVICE_STATUS_OWN_PSS_BYTES=$it")
        }
        val storageKnown = snapshot.storageTotalBytes != null && snapshot.storageFreeBytes != null
        if (storageKnown) {
            val total = checkNotNull(snapshot.storageTotalBytes)
            val free = checkNotNull(snapshot.storageFreeBytes)
            assertTrue("Storage reading outside OS capacity", total > 0 && free in 0..total)
            storageBefore?.let { assertTrue("Storage total differs from OS", total == it.totalBytes) }
            storageAfter?.let { assertTrue("Storage total changed unexpectedly", total == it.totalBytes) }
            if (storageBefore != null && storageAfter != null) {
                val tolerance = 64L * 1024 * 1024
                assertTrue("Free storage differs substantially from OS reads",
                    free >= min(storageBefore.availableBytes, storageAfter.availableBytes) - tolerance &&
                        free <= max(storageBefore.availableBytes, storageAfter.availableBytes) + tolerance)
            }
            assertTrue("Binary storage units must be explicit", snapshot.spoken(setOf(DeviceTopic.STORAGE)).contains("GiB"))
        } else {
            assertTrue("Unavailable storage must be unknown", snapshot.spoken(setOf(DeviceTopic.STORAGE)).contains("unknown"))
        }
        val percent = snapshot.battery?.percent
        percent?.let {
            assertTrue("Battery percentage outside valid range", it in 0..100)
            referenceBattery?.let { expected -> assertTrue("Battery differs from OS", abs(it - expected) <= 1) }
        }
        val deciC = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?.takeIf { it != Int.MIN_VALUE }
        val batteryC = snapshot.batteryTemperatureC
        if (deciC != null && batteryC != null) {
            assertTrue("Battery Celsius differs from OS deci-Celsius", abs(batteryC - deciC / 10.0) <= 1.0)
        }
        val status = snapshot.thermalStatus
        if (status != null) {
            assertTrue("Unexpected thermal status ordinal", status in 0..6)
            if (thermalBefore != null && thermalBefore == thermalAfter) {
                assertTrue("Thermal category differs from stable OS reads", status == thermalBefore)
            }
            val expectedLabel = when (status) {
                0 -> "normal"
                1 -> "slightly warm"
                2 -> "warm"
                3 -> "hot"
                else -> "dangerously hot"
            }
            val categoryOnly = snapshot.copy(batteryTemperatureC = null).spoken(setOf(DeviceTopic.POWER))
            assertTrue("Thermal category was not rendered", categoryOnly.contains("Heat status: $expectedLabel."))
            assertFalse("Thermal status ordinal must not become Celsius", categoryOnly.contains("degrees"))
        }
        assertTrue("Device identity must come from OS without guessing",
            snapshot.model == "${Build.MANUFACTURER} ${Build.MODEL}" && snapshot.androidVersion == Build.VERSION.RELEASE)
        assertNull("Overview must not request recent apps", snapshot.recentApps)
        assertNull("Overview must not request Bluetooth state", snapshot.bluetoothOn)
        assertNull("Overview must not request network state", snapshot.network)
        assertNull("Overview must not request brightness", snapshot.brightnessPercent)
        assertNull("Overview must not request media volume", snapshot.mediaVolumePercent)
        assertNull("Overview must not request DND", snapshot.doNotDisturb)
        assertNull("Overview must not request location", snapshot.locationOn)
        assertNull("Overview must not request airplane mode", snapshot.airplaneMode)
        assertNull("Overview must not request dark mode", snapshot.darkMode)
        var observed: Set<DeviceTopic>? = null
        var calls = 0
        val tool = DeviceStatusTool(context) { _, requested -> observed = requested; calls++; snapshot }
        val result = tool.execute(emptyMap())
        assertTrue("Default status tool failed", result is ToolResult.Success)
        assertTrue("Default tool broadened requested readings", observed == topics && calls == 1)
        assertTrue("Tool must reject usage-history arguments", tool.execute(mapOf("topics" to "apps")) is ToolResult.Failure)
        assertTrue("Rejected usage-history argument reached reader", calls == 1)
        println("DEVICE_STATUS_MEMORY_KNOWN=$memoryKnown")
        println("DEVICE_STATUS_STORAGE_KNOWN=$storageKnown")
        println("DEVICE_STATUS_BATTERY_KNOWN=${percent != null}")
        println("DEVICE_STATUS_THERMAL_KNOWN=${status != null}")
        println("DEVICE_STATUS_DEFAULT_SCOPE_SAFE=true")
        println("DEVICE_STATUS_NO_SETTINGS_OR_APPS=true")
        println("DEVICE_STATUS_READONLY_COMPLETE=true")
    }
}
