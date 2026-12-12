package com.example.meowmba.core.agent.tools

import android.app.ActivityManager
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.location.LocationManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.StatFs
import android.provider.Settings
import com.example.meowmba.core.agent.DeviceTopic
import com.example.meowmba.core.flow.sources.UsageSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.Locale

/**
 * What this phone reports right now. Every field is read live and null means Android would
 * not say, so a missing reading is stated as unknown, never guessed. Nothing here changes
 * a setting or closes an app. This reader has no network transport; callers control
 * where requested readings are used. Recent apps are read only when asked for,
 * as app names from usage access; Android does not offer a list of what is open.
 */
data class DeviceSnapshot(
    val model: String? = null,
    val androidVersion: String? = null,
    val ramTotalBytes: Long? = null,
    val ramAvailableBytes: Long? = null,
    val lowMemory: Boolean = false,
    val meowMemoryBytes: Long? = null,
    val storageTotalBytes: Long? = null,
    val storageFreeBytes: Long? = null,
    val battery: BatteryReading.Snapshot? = null,
    val batteryTemperatureC: Double? = null,
    val thermalStatus: Int? = null,
    val network: String? = null,
    val brightnessPercent: Int? = null,
    val autoBrightness: Boolean? = null,
    val mediaVolumePercent: Int? = null,
    val ringer: String? = null,
    val doNotDisturb: Boolean? = null,
    val bluetoothOn: Boolean? = null,
    val locationOn: Boolean? = null,
    val airplaneMode: Boolean? = null,
    val darkMode: Boolean? = null,
    /** Null when usage access or the reading is unavailable. Bounded, newest first. */
    val recentApps: List<String>? = null,
) {
    /** Prompt lines for [topics]. Unknown readings say so, so a model cannot fill them in. */
    fun factLines(topics: Set<DeviceTopic>): List<String> = buildList {
        if (DeviceTopic.DEVICE in topics) add("Phone: ${model ?: "unknown model"}, Android ${androidVersion ?: "unknown"}.")
        if (DeviceTopic.MEMORY in topics) add(memoryLine())
        if (DeviceTopic.STORAGE in topics) add(storageLine())
        if (DeviceTopic.POWER in topics) add(powerLine())
        if (DeviceTopic.SETTINGS in topics) add(settingsLine())
        if (DeviceTopic.APPS in topics) add(appsLine())
    }

    fun spoken(topics: Set<DeviceTopic>): String = factLines(topics).joinToString(" ")

    private fun memoryLine(): String {
        val available = ramAvailableBytes
        val total = ramTotalBytes
        if (available == null || total == null) return "Available RAM is unknown."
        return buildString {
            append("Android reports ${gb(available)} of ${gb(total)} of RAM available")
            append(if (lowMemory) ", and it says memory is low." else ".")
            meowMemoryBytes?.let { append(" Meow is using about ${mb(it)}.") }
            append(" Android keeps background apps in memory and closes them when needed.")
        }
    }

    private fun storageLine(): String {
        val free = storageFreeBytes
        val total = storageTotalBytes
        return if (free == null || total == null) "Free storage is unknown." else "Storage: ${gb(free)} free of ${gb(total)}."
    }

    private fun powerLine(): String = buildString {
        val reading = battery
        append(if (reading == null) "Battery level is unknown." else BatteryReading.spoken(reading))
        batteryTemperatureC?.let { append(" Battery temperature is ${String.format(Locale.US, "%.0f", it)} degrees C.") }
        thermalLabel(thermalStatus)?.let { append(" Heat status: $it.") }
    }

    private fun settingsLine(): String {
        val parts = buildList {
            brightnessPercent?.let { add("brightness $it%${if (autoBrightness == true) " (auto)" else ""}") }
            mediaVolumePercent?.let { add("media volume $it%") }
            ringer?.let { add("ringer $it") }
            add("Do Not Disturb ${onOff(doNotDisturb)}")
            add("Wi-Fi or data: ${network ?: "unknown"}")
            add("Bluetooth ${onOff(bluetoothOn)}")
            add("location ${onOff(locationOn)}")
            add("airplane mode ${onOff(airplaneMode)}")
            add("dark mode ${onOff(darkMode)}")
        }
        return "Settings: ${parts.joinToString(", ")}."
    }

    private fun appsLine(): String = when {
        recentApps == null -> "Recent apps are unavailable. Usage access may be off, or Android may not provide a reading. " +
            "Usage access can be reviewed in Android settings under Special app access, Usage access."
        recentApps.isEmpty() -> "Android returned no recent foreground-app entries for the last hour. " +
            "This does not establish which apps are open."
        else -> "Recent app names from up to ${UsageSource.MAX_EVENTS} foreground entries in the last hour, newest first: " +
            "${recentApps.joinToString(", ")}. This list may be incomplete. Android does not list which apps are still open."
    }

    companion object {
        private const val GIB = 1024.0 * 1024 * 1024
        private const val MIB = 1024.0 * 1024
        private const val RECENT_WINDOW_MS = 60 * 60_000L

        private fun gb(bytes: Long) = String.format(Locale.US, "%.1f GiB", bytes / GIB)
        private fun mb(bytes: Long) = String.format(Locale.US, "%.0f MiB", bytes / MIB)
        private fun onOff(value: Boolean?) = when (value) { true -> "on"; false -> "off"; null -> "unknown" }

        private fun thermalLabel(status: Int?): String? = when (status) {
            PowerManager.THERMAL_STATUS_NONE -> "normal"
            PowerManager.THERMAL_STATUS_LIGHT -> "slightly warm"
            PowerManager.THERMAL_STATUS_MODERATE -> "warm"
            PowerManager.THERMAL_STATUS_SEVERE -> "hot"
            PowerManager.THERMAL_STATUS_CRITICAL, PowerManager.THERMAL_STATUS_EMERGENCY,
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "dangerously hot"
            else -> null
        }

        /** Binder and disk reads: call off the main thread. */
        fun read(context: Context, topics: Set<DeviceTopic>): DeviceSnapshot {
            fun <T> reading(block: () -> T?): T? = try { block() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            val wantsMemory = DeviceTopic.MEMORY in topics
            val wantsPower = DeviceTopic.POWER in topics
            val wantsSettings = DeviceTopic.SETTINGS in topics
            fun <T> setting(block: () -> T?): T? = if (wantsSettings) reading(block) else null
            val activity = if (wantsMemory) reading { context.getSystemService(ActivityManager::class.java) } else null
            val memory = if (wantsMemory) reading { ActivityManager.MemoryInfo().also { activity?.getMemoryInfo(it)
                ?: return@reading null } } else null
            val storage = if (DeviceTopic.STORAGE in topics) reading { StatFs(context.filesDir.path) } else null
            val sticky = if (wantsPower) reading {
                context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            } else null
            val audio = setting { context.getSystemService(AudioManager::class.java) }
            return DeviceSnapshot(
                model = if (DeviceTopic.DEVICE in topics) "${Build.MANUFACTURER} ${Build.MODEL}" else null,
                androidVersion = if (DeviceTopic.DEVICE in topics) Build.VERSION.RELEASE else null,
                ramTotalBytes = memory?.totalMem,
                ramAvailableBytes = memory?.availMem,
                lowMemory = memory?.lowMemory == true,
                meowMemoryBytes = if (wantsMemory) reading {
                    activity?.getProcessMemoryInfo(intArrayOf(Process.myPid()))?.single()?.totalPss?.times(1024L)
                } else null,
                storageTotalBytes = storage?.totalBytes,
                storageFreeBytes = storage?.availableBytes,
                battery = if (wantsPower) reading { BatteryReading.read(context) } else null,
                batteryTemperatureC = sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                    ?.takeIf { it != Int.MIN_VALUE }?.div(10.0),
                thermalStatus = if (wantsPower) reading {
                    context.getSystemService(PowerManager::class.java).currentThermalStatus
                } else null,
                network = setting { networkLabel(context) },
                brightnessPercent = setting {
                    Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
                        .takeIf { it in 0..255 }?.let { it * 100 / 255 }
                },
                autoBrightness = setting {
                    Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE) ==
                        Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                },
                mediaVolumePercent = setting {
                    audio?.let { it.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 /
                        it.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }
                },
                ringer = setting {
                    audio?.ringerMode?.let { when (it) {
                        AudioManager.RINGER_MODE_SILENT -> "silent"
                        AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
                        else -> "normal"
                    } }
                },
                doNotDisturb = setting {
                    interruptionFilterEnabled(context.getSystemService(NotificationManager::class.java).currentInterruptionFilter)
                },
                bluetoothOn = setting { context.getSystemService(BluetoothManager::class.java).adapter?.isEnabled },
                locationOn = setting { context.getSystemService(LocationManager::class.java).isLocationEnabled },
                airplaneMode = setting { Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1 },
                darkMode = setting {
                    context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                        Configuration.UI_MODE_NIGHT_YES
                },
                recentApps = if (DeviceTopic.APPS in topics) reading { recentApps(context) } else null,
            )
        }

        internal fun interruptionFilterEnabled(filter: Int?): Boolean? = when (filter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> false
            NotificationManager.INTERRUPTION_FILTER_PRIORITY, NotificationManager.INTERRUPTION_FILTER_ALARMS,
            NotificationManager.INTERRUPTION_FILTER_NONE -> true
            else -> null
        }

        private fun networkLabel(context: Context): String {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return "not connected"
            return when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "connected over Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "connected over mobile data"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "connected over Ethernet"
                else -> "connected"
            }
        }

        private fun recentApps(context: Context): List<String>? {
            val usage = UsageSource(context) { emptySet() }
            if (!usage.hasAccess()) return null
            val now = System.currentTimeMillis()
            return usage.foregroundEvidence(now - RECENT_WINDOW_MS, now).mapNotNull { it.label }.reversed().distinct()
        }
    }
}

/** `phone.status` — live phone readings for the model (read-only). */
class DeviceStatusTool(
    private val context: Context,
    private val snapshotReader: (Context, Set<DeviceTopic>) -> DeviceSnapshot = { ctx, topics -> DeviceSnapshot.read(ctx, topics) },
) : Tool {
    override val definition = ToolDefinition(
        id = "phone.status",
        displayName = "Phone status",
        description = "Read phone RAM, storage, power and model. Optional topics: comma-separated memory,storage,power,device,settings; omit for overview. Does not read recent apps, change settings or grant usage access.",
        inputSchema = mapOf("topics" to "string"),
        riskLevel = RiskLevel.SAFE,
    )

    override suspend fun execute(args: Map<String, String>): ToolResult = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        try {
            val topics = requestedTopics(args)
            currentCoroutineContext().ensureActive()
            val result = snapshotReader(context, topics).spoken(topics)
            currentCoroutineContext().ensureActive()
            ToolResult.Success(result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalArgumentException) {
            ToolResult.Failure("Use only these phone-status topics: memory, storage, power, device, settings. Recent-app readings require a direct question in chat.")
        } catch (_: Exception) {
            ToolResult.Failure("Couldn't read the requested phone status. Android did not provide a reading.")
        }
    }

    companion object {
        internal val OVERVIEW_TOPICS = setOf(DeviceTopic.MEMORY, DeviceTopic.STORAGE, DeviceTopic.POWER, DeviceTopic.DEVICE)

        internal fun requestedTopics(args: Map<String, String>): Set<DeviceTopic> {
            require(args.keys.all { it == "topics" })
            val raw = args["topics"]?.trim().orEmpty()
            if (raw.isEmpty()) return OVERVIEW_TOPICS
            require(raw.length <= 128)
            val names = raw.split(',').map { it.trim().lowercase(Locale.ROOT) }
            // A model-produced tool argument is not evidence that the user asked
            // for usage history. Only the direct question path can request APPS.
            val allowed = DeviceTopic.entries.filter { it != DeviceTopic.APPS }
                .associateBy { it.name.lowercase(Locale.ROOT) }
            require(names.size in 1..allowed.size)
            return names.map { requireNotNull(allowed[it]) }.toSet()
        }
    }
}
