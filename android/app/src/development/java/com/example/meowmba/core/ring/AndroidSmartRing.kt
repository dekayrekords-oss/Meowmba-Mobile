package com.example.meowmba.core.ring

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.*
import android.content.pm.PackageManager
import android.os.*
import android.provider.Settings
import android.media.AudioManager
import android.view.KeyEvent
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.*
import java.util.UUID

/** One GATT owner per ring role. All Bluetooth callbacks are serialized on the main thread. */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class AndroidSmartRing private constructor(private val context: Context, private val role: RingProfile) : SmartRingDriver {
    companion object {
        private var singleton: AndroidSmartRing? = null
        private var displaySingleton: AndroidSmartRing? = null
        fun get(context: Context) = singleton ?: AndroidSmartRing(context.applicationContext, RingProfile.R08).also { singleton = it }
        fun getDisplay(context: Context) = displaySingleton ?: AndroidSmartRing(context.applicationContext, RingProfile.SR16).also { displaySingleton = it }
        private val SERVICE = UUID.fromString("6e40fff0-b5a3-f393-e0a9-e50e24dcca9e")
        private val WRITE = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        private val NOTIFY = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
    private val connectionPrefs = context.getSharedPreferences("ring_connection", Context.MODE_PRIVATE)
    private var prefs = context.getSharedPreferences(ringRoleSettingsFile(role,
        connectionPrefs.getString("sr16_settings_file", null), connectionPrefs.getString("settings_file", null)), Context.MODE_PRIVATE)
    override val state = MutableStateFlow(RingState(
        profile = role,
        sr16 = if (role == RingProfile.SR16) savedSr16State() else Sr16State(),
        // Renew consent for the corrected disclosure; keep earlier consent records.
        controlsConsent = role == RingProfile.R08 && prefs.getBoolean("controls_consent_v3", false),
        sleepEnabled = prefs.getBoolean("sleep_enabled", true),
        sleepAfterSeconds = prefs.getInt("sleep_after_seconds", 30).coerceIn(5, 300),
        paused = role == RingProfile.SR16 || !prefs.getBoolean("controls_consent_v3", false) || prefs.getBoolean("paused", true), reverse = prefs.getBoolean("reverse", false),
        distance = normalizeRingScrollDistance(prefs.getFloat("distance", .35f)),
        allApps = prefs.getBoolean("all_apps", false), showTarget = prefs.getBoolean("show_target", true),
        allowlist = prefs.getString("allowlist", context.packageName) ?: context.packageName,
        verifiedGestures = prefs.getStringSet("verified_gestures", emptySet())?.toSet() ?: emptySet(),
        inputDevice = prefs.getString("input_name", "") ?: "",
        mappings = defaultRingMappings().mapValues { (key, default) ->
            RingAction.entries.find { it.name == prefs.getString("map_$key", "") } ?: default
        },
        customApps = defaultRingMappings().keys.associateWith { prefs.getString("app_$it", "").orEmpty() },
        customCommands = defaultRingMappings().keys.associateWith { prefs.getString("command_$it", "").orEmpty() },
    ))
    init {
        if (prefs.getInt("cursor_axes_revision", 0) < 1) {
            val migrated = ringMigrateCursorAxes(state.value.mappings)
            val edit = prefs.edit().putInt("cursor_axes_revision", 1)
            if (migrated != state.value.mappings) {
                state.value = state.value.copy(mappings = migrated)
                migrated.forEach { (gesture, action) -> edit.putString("map_$gesture", action.name) }
            }
            edit.apply()
        }
        val savedMode = RingMode.entries.find { it.name == prefs.getString("mode", "") }
        state.value = state.value.copy(mode = savedMode ?: RingMode.entries.firstOrNull {
            it != RingMode.CUSTOM && state.value.mappings == ringModeMappings(it)
        } ?: RingMode.CUSTOM)
    }
    private val main = Handler(Looper.getMainLooper())
    private val mediaInput = Sr16MediaInput(SystemClock::elapsedRealtime) { action ->
        val code = when (action) {
            Sr16MediaAction.PLAY_PAUSE -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            Sr16MediaAction.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
            Sr16MediaAction.PREVIOUS -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        }
        runCatching {
            val audio = context.getSystemService(AudioManager::class.java)
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }.onSuccess { log("SR16 ${action.label}: sent to active media app") }
            .onFailure { log("SR16 media control unavailable") }
    }
    private val idleSleep = RingIdleSleep(
        now = SystemClock::elapsedRealtime,
        schedule = { delay, action ->
            val task = Runnable { action() }; main.postDelayed(task, delay)
            val cancel: () -> Unit = { main.removeCallbacks(task) }; cancel
        },
        publish = { asleep ->
            state.value = state.value.copy(sleeping = asleep, pressedKeys = emptySet())
            cancelControlActions()
            log(if (asleep) "Ring controls asleep; double tap to wake" else "Ring controls awake")
        },
    )
    private val sleepMonitor = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
        state.map { ringSleepEligible(it) to it.sleepAfterSeconds }.distinctUntilChanged()
            .collect { (enabled, seconds) -> idleSleep.configure(enabled, seconds) }
    }
    fun checkSleepDeadline() = idleSleep.checkIdle()
    private fun cancelControlActions() { if (role == RingProfile.R08) RingAccessibilityService.instance?.cancelPending() }
    fun controlsActivity() = idleSleep.activity()
    fun consumeSleepingGesture(gesture: String): Boolean {
        val consumed = idleSleep.consumeSleepingGesture(gesture)
        if (consumed) log(if (state.value.sleeping) "$gesture: ignored while asleep" else "Double tap: wake only")
        return consumed
    }
    override fun setSleepEnabled(value: Boolean) {
        prefs.edit().putBoolean("sleep_enabled", value).apply(); state.value = state.value.copy(sleepEnabled = value)
    }
    override fun setSleepAfterSeconds(value: Int) {
        val seconds = value.coerceIn(5, 300)
        prefs.edit().putInt("sleep_after_seconds", seconds).apply(); state.value = state.value.copy(sleepAfterSeconds = seconds)
    }
    override fun sleepNow() = idleSleep.sleepNow()
    override fun wakeControls() = idleSleep.wake()
    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter
    private var scanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null
    private var write: BluetoothGattCharacteristic? = null
    private var commandIndex = 0
    private val sensorWriteTimeout = Runnable { fail("Sensor Bluetooth write timed out. Reconnect the ring.") }
    private val sensorSession = RingSensorSession(
        send = { bytes ->
            val client = gatt
            val characteristic = write
            val accepted = client != null && characteristic != null && hasPermissions() && runCatching {
                val type = if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0)
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                if (Build.VERSION.SDK_INT >= 33) client.writeCharacteristic(characteristic, bytes, type) == BluetoothStatusCodes.SUCCESS
                else { characteristic.value = bytes; characteristic.writeType = type; client.writeCharacteristic(characteristic) }
            }.getOrDefault(false)
            if (accepted) main.postDelayed(sensorWriteTimeout, 8_000)
            accepted
        },
        schedule = { delay, action ->
            val task = Runnable { action() }; main.postDelayed(task, delay)
            val cancel: () -> Unit = { main.removeCallbacks(task) }; cancel
        },
        publish = { active, readings -> state.value = state.value.copy(activeSensor = active, sensors = readings) },
    )
    private var selected: BluetoothDevice? = null
    private var bondReceiver: BroadcastReceiver? = null
    private var pendingScan = false
    private var wantedConnection = false
    private var retries = 0
    private val retry = Runnable { selected?.let(::openGatt) }
    private val timeout = Runnable { fail("Connection timed out. Wake the ring and try again.") }
    private var sr16WriteBytes = 20
    private val sr16Session = Sr16Session(
        write = { bytes ->
            val client = gatt; val characteristic = write
            if (client == null || characteristic == null || !hasPermissions()) false else runCatching {
                if (Build.VERSION.SDK_INT >= 33) client.writeCharacteristic(characteristic, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
                else { characteristic.value = bytes; characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; client.writeCharacteristic(characteristic) }
            }.getOrDefault(false)
        },
        schedule = { delay, action -> val task = Runnable { action() }; main.postDelayed(task, delay); val cancel: () -> Unit = { main.removeCallbacks(task) }; cancel },
        publish = ::receiveSr16,
        status = { text, busy -> state.value = state.value.copy(sr16 = state.value.sr16.copy(status = text, busy = busy)) },
        transportFailure = { reason -> fail(reason) },
        maxWriteBytes = { sr16WriteBytes },
    )
    private var sr16MeasureStop: Runnable? = null
    private val stopScan = Runnable {
        scanner?.let { runCatching { it.stopScan(scanCallback) } }; scanner = null
        state.value = state.value.copy(scanning = false,
            status = if (state.value.devices.isEmpty()) "No supported ring found. Wake it and disconnect its companion app." else "Select your ring")
    }
    var verifiedDescriptor: String = prefs.getString("input_descriptor", "") ?: ""
        private set
    fun verifyInput(descriptor: String, name: String): Boolean {
        if (verifiedDescriptor.isNotEmpty() && verifiedDescriptor != descriptor) return false
        verifiedDescriptor = descriptor
        prefs.edit().putString("input_descriptor", descriptor).putString("input_name", name).apply()
        state.value = state.value.copy(inputDevice = name)
        return true
    }
    fun recordPress(key: Int, down: Boolean, label: String) {
        controlsActivity()
        val current = state.value
        state.value = current.copy(pressedKeys = if (down) current.pressedKeys + key else current.pressedKeys - key,
            lastInput = "${if (down) "Pressed" else "Released"}: $label", inputSequence = current.inputSequence + 1)
        log("${if (down) "Press" else "Release"}: $label")
    }
    fun recordGesture(gesture: String) {
        val current = state.value
        state.value = current.copy(lastInput = gesture, inputSequence = current.inputSequence + 1,
            gestureCounts = current.gestureCounts + (gesture to ((current.gestureCounts[gesture] ?: 0) + 1)))
    }
    fun verifyGesture(gesture: String) {
        val verified = state.value.verifiedGestures + gesture
        prefs.edit().putStringSet("verified_gestures", verified).apply()
        state.value = state.value.copy(verifiedGestures = verified)
        log("Confirmed: $gesture (test only)")
    }
    var permissionRequest: (() -> Unit)? = null
    private fun hasPermissions() = permissions().all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    fun permissions() = if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    fun permissionResult() {
        if (pendingScan) { pendingScan = false; if (hasPermissions()) scan() else message("Bluetooth permission was denied") }
    }
    fun message(text: String) { state.value = state.value.copy(status = text); log(text) }
    fun log(text: String) {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        state.value = state.value.copy(events = (listOf("$stamp $text") + state.value.events).take(60))
    }
    override fun scan() {
        if (!hasPermissions()) { pendingScan = true; permissionRequest?.invoke() ?: message("Open Meowmba to grant Bluetooth permission"); return }
        if (adapter?.isEnabled != true) { message("Turn on Bluetooth, then scan again"); return }
        main.removeCallbacks(stopScan)
        runCatching { scanner?.stopScan(scanCallback) }
        state.value = state.value.copy(devices = emptyList())
        adapter?.bondedDevices?.filter { supportedRingName(it.name) }?.forEach { addDevice(it, it.name ?: "R08") }
        scanner = adapter?.bluetoothLeScanner
        if (scanner == null) { message("Bluetooth LE scanning is unavailable"); return }
        state.value = state.value.copy(scanning = true, status = "Scanning for ${role.name} (15 seconds)")
        runCatching { scanner?.startScan(scanCallback) }.onFailure { scanner = null; state.value = state.value.copy(scanning = false); message("Scan failed: ${it.message}"); return }
        main.postDelayed(stopScan, 15_000)
    }
    private fun addDevice(device: BluetoothDevice, name: String) {
        if (state.value.devices.none { it.address == device.address })
            state.value = state.value.copy(devices = state.value.devices + RingDevice(device.address, name))
    }
    private val scanCallback: ScanCallback = object : ScanCallback() {
        override fun onScanResult(type: Int, result: ScanResult) { main.post {
            if (!state.value.scanning || !hasPermissions()) return@post
            val name = result.scanRecord?.deviceName ?: result.device.name ?: return@post
            if (supportedRingName(name)) addDevice(result.device, name)
        } }
        override fun onScanFailed(error: Int) { main.post { main.removeCallbacks(stopScan); scanner = null
            state.value = state.value.copy(scanning = false); message("Scan failed ($error). Try Bluetooth settings.") } }
    }
    override fun connect(address: String) {
        if (!hasPermissions()) { message("Grant Bluetooth permission using Scan first"); return }
        if (state.value.devices.none { it.address == address }) return
        val device = adapter?.getRemoteDevice(address) ?: return
        if (!supportedRingName(device.name)) return
        disconnect()
        selectProfile(device); selected = device; wantedConnection = true; retries = 0
        if (prefs.getString("address", "") != address) {
            verifiedDescriptor = ""
            prefs.edit().remove("input_descriptor").remove("input_name").remove("verified_gestures").putBoolean("paused", true).apply()
            state.value = state.value.copy(paused = true, verifiedGestures = emptySet(), inputDevice = "")
        }
        prefs.edit().putString("address", address).apply()
        state.value = state.value.copy(selectedName = device.name ?: "R08", status = "Pairing / connecting")
        if (device.bondState == BluetoothDevice.BOND_BONDED) openGatt(device)
        else {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, intent: Intent?) {
                    if (intent == null) return
                    val changed = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                    if (changed?.address != selected?.address) return
                    when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)) {
                        BluetoothDevice.BOND_BONDED -> { clearBondReceiver(); main.removeCallbacks(timeout); openGatt(device) }
                        BluetoothDevice.BOND_NONE -> fail("Pairing cancelled or failed. Try again.")
                    }
                }
            }
            bondReceiver = receiver
            val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            else context.registerReceiver(receiver, filter)
            if (device.bondState != BluetoothDevice.BOND_BONDING && !device.createBond()) fail("Android could not start pairing")
            else main.postDelayed(timeout, 45_000)
        }
    }
    private fun clearBondReceiver() { bondReceiver?.let { runCatching { context.unregisterReceiver(it) } }; bondReceiver = null }
    private fun openGatt(device: BluetoothDevice) {
        if (!wantedConnection || !hasPermissions()) return
        main.removeCallbacks(timeout)
        gatt?.let { runCatching { it.close() } }; write = null
        sr16WriteBytes = 20
        message("Connecting to ${state.value.selectedName}")
        runCatching { gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE) }
            .onFailure { fail("Bluetooth connection failed: ${it.message}"); return }
        main.postDelayed(timeout, 20_000)
    }
    private val callback: BluetoothGattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(client: BluetoothGatt, status: Int, newState: Int) { main.post {
            if (client !== gatt) return@post
            if (!hasPermissions()) { fail("Bluetooth permission was removed"); return@post }
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                message("Discovering ring features")
                if (!client.discoverServices()) fail("Service discovery could not start")
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                main.removeCallbacks(timeout); client.close(); gatt = null; write = null
                main.removeCallbacks(sensorWriteTimeout); sensorSession.disconnected(); sr16Session.reset(); sr16MeasureStop?.let(main::removeCallbacks); sr16MeasureStop = null
                state.value = state.value.copy(connected = false, activeSensor = null, pressedKeys = emptySet(), sr16 = state.value.sr16.copy(busy = false))
                if (wantedConnection && hasPermissions() && retries++ < 3) {
                    message("Ring disconnected ($status); reconnecting"); main.postDelayed(retry, 3000)
                } else { wantedConnection = false; message("Disconnected ($status). Wake the ring and reconnect.") }
            }
        } }
        override fun onServicesDiscovered(client: BluetoothGatt, status: Int) { main.post {
            if (client !== gatt) return@post
            if (!hasPermissions()) { fail("Bluetooth permission was removed"); return@post }
            if (status != BluetoothGatt.GATT_SUCCESS) { fail("Ring service discovery failed ($status)"); return@post }
            val sr16 = state.value.profile == RingProfile.SR16
            val service = client.getService(if (sr16) sr16Uuid("a00a") else SERVICE)
            write = service?.getCharacteristic(if (sr16) sr16Uuid("b002") else WRITE)
            val notify = service?.getCharacteristic(if (sr16) sr16Uuid("b003") else NOTIFY)
            val descriptor = notify?.getDescriptor(CCCD)
            if (write == null || notify == null || descriptor == null) { fail("This device does not expose the selected ring protocol"); return@post }
            if (!client.setCharacteristicNotification(notify, true)) { fail("Could not enable ring notifications"); return@post }
            val accepted = if (Build.VERSION.SDK_INT >= 33) client.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
                else { descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; client.writeDescriptor(descriptor) }
            if (!accepted) fail("Could not subscribe to ring features")
        } }
        override fun onDescriptorWrite(client: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) { main.post {
            if (client !== gatt) return@post
            if (!hasPermissions()) { fail("Bluetooth permission was removed"); return@post }
            if (status != BluetoothGatt.GATT_SUCCESS) { fail("Notification setup failed ($status)"); return@post }
            if (state.value.profile == RingProfile.SR16) {
                message("Preparing SR16 display connection")
                if (!client.requestMtu(509)) finishSr16Connection(23)
            } else { commandIndex = 0; sendCommand() }
        } }
        override fun onMtuChanged(client: BluetoothGatt, mtu: Int, status: Int) { main.post {
            if (client !== gatt || state.value.profile != RingProfile.SR16) return@post
            finishSr16Connection(if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23)
        } }
        override fun onCharacteristicWrite(client: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) { main.post {
            if (client !== gatt || characteristic.uuid != write?.uuid) return@post
            if (state.value.profile == RingProfile.SR16) { sr16Session.onWrite(status == BluetoothGatt.GATT_SUCCESS); return@post }
            if (state.value.connected) {
                main.removeCallbacks(sensorWriteTimeout)
                sensorSession.onWrite(status == BluetoothGatt.GATT_SUCCESS)
                if (status != BluetoothGatt.GATT_SUCCESS) fail("Sensor Bluetooth write failed ($status). Reconnect the ring.")
                return@post
            }
            if (status != BluetoothGatt.GATT_SUCCESS) { fail("Ring configuration failed ($status)"); return@post }
            commandIndex++
            // Small gap prevents overwhelming older R08 firmware; only one GATT write is outstanding.
            main.postDelayed({ if (client === gatt) sendCommand() }, 180)
        } }
        override fun onCharacteristicChanged(client: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid !in listOf(NOTIFY, sr16Uuid("b003"))) return
            val bytes = value.copyOf()
            main.post {
                if (client !== gatt) return@post
                if (state.value.profile == RingProfile.SR16) sr16Session.receive(bytes)
                else if (bytes.firstOrNull() == 0x3b.toByte()) log("Ring control acknowledgement")
                else sensorSession.receive(bytes)
            }
        }
        @Deprecated("Legacy callback")
        override fun onCharacteristicChanged(client: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) { val bytes = characteristic.value?.copyOf() ?: return; onCharacteristicChanged(client, characteristic, bytes) }
        }
    }
    private fun sendCommand() {
        if (!hasPermissions()) { fail("Bluetooth permission was removed"); return }
        val client = gatt ?: return
        val characteristic = write ?: return
        if (commandIndex >= 3) {
            main.removeCallbacks(timeout); retries = 0
            state.value = state.value.copy(connected = true)
            message("R08 media-key mode configured. Test swipes and taps.")
            return
        }
        val bytes = ringPacket(commandIndex)
        val type = if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        val accepted = if (Build.VERSION.SDK_INT >= 33) client.writeCharacteristic(characteristic, bytes, type) == BluetoothStatusCodes.SUCCESS
            else { characteristic.value = bytes; characteristic.writeType = type; client.writeCharacteristic(characteristic) }
        if (!accepted) fail("Could not write R08 configuration")
        else log("Configure media-key mode: step ${commandIndex + 1}/3")
    }
    private fun fail(reason: String) { disconnect(); message(reason) }
    override fun testSensor(sensor: RingSensor) {
        if (state.value.profile == RingProfile.SR16) { testSr16Sensor(sensor); return }
        if (state.value.connected && hasPermissions()) sensorSession.start(sensor)
        else message("Connect the ring before testing sensors")
    }
    override fun stopSensorTest() {
        if (state.value.profile == RingProfile.SR16) stopSr16Measure() else sensorSession.stop()
    }
    override fun clearTestResults() {
        sensorSession.clear()
        state.value = state.value.copy(gestureCounts = emptyMap(), lastInput = "Waiting for ring input", events = emptyList(), sr16 = state.value.sr16.copy(history = emptyMap(), historyReceived = emptySet()))
    }
    override fun disconnect() {
        mediaInput.reset()
        sr16Session.reset(); sr16MeasureStop?.let(main::removeCallbacks); sr16MeasureStop = null
        main.removeCallbacks(sensorWriteTimeout); sensorSession.disconnected()
        wantedConnection = false; main.removeCallbacks(retry); main.removeCallbacks(timeout); main.removeCallbacks(stopScan)
        scanner?.let { runCatching { it.stopScan(scanCallback) } }; scanner = null
        clearBondReceiver(); val old = gatt; gatt = null; write = null
        old?.let { runCatching { it.disconnect(); it.close() } }
        state.value = state.value.copy(scanning = false, connected = false, testing = false, activeSensor = null, pressedKeys = emptySet(), sr16 = state.value.sr16.copy(busy = false), status = "Disconnected")
        cancelControlActions()
    }
    fun restoreConnection() {
        retries = 0
        if (!hasPermissions() || wantedConnection) return
        val address = prefs.getString("address", null) ?: return
        val device = adapter?.bondedDevices?.find { it.address == address } ?: return
        if (!supportedRingName(device.name)) return
        selected = device; wantedConnection = true
        state.value = state.value.copy(selectedName = device.name ?: "R08")
        openGatt(device)
    }
    fun accessibilityConnected(value: Boolean) { state.value = state.value.copy(accessibility = value) }
    private fun launch(intent: Intent) { runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.onFailure { message("Could not open settings: ${it.message}") } }
    override fun openAccessibility() {
        if (com.example.meowmba.BuildConfig.RING_CONTROLS_ENABLED && state.value.controlsConsent) launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        else if (!state.value.controlsConsent) message("Review and accept the ring controls disclosure first.")
        else message("Cross-app ring controls are unavailable in this edition.")
    }
    override fun setControlsConsent(value: Boolean) {
        if (role != RingProfile.R08) return
        prefs.edit().putBoolean("controls_consent_v3", value).putBoolean("paused", true).apply()
        state.value = state.value.copy(controlsConsent = value, paused = true, testing = false, pressedKeys = emptySet())
        cancelControlActions()
    }
    override fun openBluetooth() = launch(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
    override fun resetVerification() {
        verifiedDescriptor = ""
        prefs.edit().remove("input_descriptor").remove("input_name").remove("verified_gestures").putBoolean("paused", true).apply()
        state.value = state.value.copy(paused = true, testing = false, inputDevice = "", verifiedGestures = emptySet())
        cancelControlActions()
    }
    override fun setPaused(value: Boolean) { if (role != RingProfile.R08) return; val paused = value || !state.value.controlsConsent; prefs.edit().putBoolean("paused", paused).apply(); state.value = state.value.copy(paused = paused); cancelControlActions() }
    override fun setTesting(value: Boolean) { if (role != RingProfile.R08) return; state.value = state.value.copy(testing = value && state.value.controlsConsent, pressedKeys = emptySet()); cancelControlActions() }
    override fun setReverse(value: Boolean) { prefs.edit().putBoolean("reverse", value).apply(); state.value = state.value.copy(reverse = value) }
    override fun setDistance(value: Float) { val distance = normalizeRingScrollDistance(value); prefs.edit().putFloat("distance", distance).apply(); state.value = state.value.copy(distance = distance) }
    override fun setAllApps(value: Boolean) {
        prefs.edit().putBoolean("all_apps", value).apply(); state.value = state.value.copy(allApps = value)
        cancelControlActions()
    }
    override fun setShowTarget(value: Boolean) {
        prefs.edit().putBoolean("show_target", value).apply(); state.value = state.value.copy(showTarget = value)
    }
    override fun centerTarget() { if (role == RingProfile.R08) RingAccessibilityService.instance?.centerTarget() }
    override fun setAllowlist(value: String) { prefs.edit().putString("allowlist", value).apply(); state.value = state.value.copy(allowlist = value); cancelControlActions() }
    override fun setMode(mode: RingMode) {
        val current = state.value
        val edit = prefs.edit().putString("mode", mode.name).putBoolean("paused", true)
        if (current.mode == RingMode.CUSTOM) current.mappings.forEach { (gesture, action) -> edit.putString("custom_map_$gesture", action.name) }
        val mappings = if (mode == RingMode.CUSTOM) defaultRingMappings().mapValues { (gesture, fallback) ->
            val name = if (current.mode == RingMode.CUSTOM) current.mappings[gesture]?.name else prefs.getString("custom_map_$gesture", null)
            RingAction.entries.find { it.name == name } ?: fallback
        } else if (mode == RingMode.NAVIGATION && current.profile == RingProfile.SR16 && current.sr16.tapNavigation) sr16TapNavigationMappings() else ringModeMappings(mode)
        mappings.forEach { (gesture, action) -> edit.putString("map_$gesture", action.name) }
        edit.apply()
        state.value = current.copy(mode = mode, mappings = mappings, paused = true, testing = false, pressedKeys = emptySet())
        if (role == RingProfile.R08) SmartRing.commands.clear(); cancelControlActions()
    }
    override fun setMapping(gesture: String, action: RingAction) {
        if (gesture !in defaultRingMappings()) return
        val mappings = state.value.mappings + (gesture to action)
        val edit = prefs.edit().putString("mode", RingMode.CUSTOM.name).putBoolean("paused", true)
        mappings.forEach { (key, value) -> edit.putString("map_$key", value.name).putString("custom_map_$key", value.name) }
        edit.apply()
        state.value = state.value.copy(mode = RingMode.CUSTOM, mappings = mappings, paused = true, testing = false)
        if (role == RingProfile.R08) SmartRing.commands.clear(); cancelControlActions()
    }
    override fun setCustomApp(gesture: String, packageName: String) {
        if (gesture !in defaultRingMappings() || allowedAppChoices().none { it.first == packageName }) return
        prefs.edit().putString("app_$gesture", packageName).apply()
        state.value = state.value.copy(customApps = state.value.customApps + (gesture to packageName))
        setMapping(gesture, RingAction.OPEN_APP)
    }
    override fun setCustomCommand(gesture: String, text: String) {
        if (gesture !in defaultRingMappings() || text.trim().length > 2_000) { message("Keep Meow requests within 2,000 characters"); return }
        val trimmed = text.trim()
        prefs.edit().putString("command_$gesture", trimmed).apply()
        state.value = state.value.copy(customCommands = state.value.customCommands + (gesture to trimmed))
        setMapping(gesture, RingAction.MEOW_COMMAND)
    }
    private fun sr16Uuid(short: String) = UUID.fromString("0000$short-0000-1000-8000-00805f9b34fb")
    private fun finishSr16Connection(mtu: Int) {
        if (state.value.connected) return
        main.removeCallbacks(timeout); retries = 0
        sr16WriteBytes = (mtu - 3).coerceIn(20, 514)
        state.value = state.value.copy(connected = true, sr16 = savedSr16State().copy(notificationTextBytes = (sr16WriteBytes - 80).coerceIn(0, 250)))
        message("SR16 connected for notifications and sensors")
        refreshSr16()
    }
    private fun supportedRingName(name: String?) = when (role) {
        RingProfile.R08 -> name?.contains("R08", true) == true
        RingProfile.SR16 -> name?.let { it.equals("SR16", true) || it.startsWith("SR16_", true) } == true
    }
    private fun savedSr16State() = Sr16State(
        mediaEnabled = prefs.getBoolean("media_enabled", false),
        tapNavigation = prefs.getBoolean("tap_navigation", false),
        tapWindowMillis = prefs.getInt("tap_window_ms", 1200).coerceIn(400, 1800),
        notificationConsent = prefs.getBoolean("notification_consent_v1", false),
        notificationsEnabled = prefs.getBoolean("notification_consent_v1", false) && prefs.getBoolean("notifications_enabled", false),
        notificationPackages = prefs.getString("notification_packages", "").orEmpty(),
        notificationContent = prefs.getBoolean("notification_consent_v1", false) && prefs.getBoolean("notification_content", false),
        notificationAccess = hasNotificationAccess(),
        customText = prefs.getString("custom_text", "").orEmpty(),
    )
    private fun selectProfile(device: BluetoothDevice) {
        val sr16 = device.name?.startsWith("SR16", true) == true
        val file = if (sr16) "smart_ring_sr16_${device.address.replace(":", "")}" else "smart_ring"
        val next = context.getSharedPreferences(file, Context.MODE_PRIVATE)
        if (sr16 && !next.contains("sr16_profile")) {
            val edit = next.edit().putBoolean("sr16_profile", true).putString("mode", RingMode.NAVIGATION.name)
                .putBoolean("tap_navigation", true)
                .putBoolean("controls_consent_v3", state.value.controlsConsent).putBoolean("all_apps", state.value.allApps)
                .putString("allowlist", state.value.allowlist).putFloat("distance", state.value.distance).putBoolean("paused", true)
            sr16TapNavigationMappings().forEach { (gesture, action) -> edit.putString("map_$gesture", action.name) }
            edit.apply()
        }
        prefs = next
        if (sr16) connectionPrefs.edit().putString("sr16_settings_file", file).apply()
        verifiedDescriptor = prefs.getString("input_descriptor", "").orEmpty()
        val defaults = if (sr16 && prefs.getBoolean("tap_navigation", false)) sr16TapNavigationMappings() else if (sr16) ringModeMappings(RingMode.NAVIGATION) else defaultRingMappings()
        state.value = state.value.copy(
            profile = if (sr16) RingProfile.SR16 else RingProfile.R08, sr16 = savedSr16State(),
            controlsConsent = !sr16 && prefs.getBoolean("controls_consent_v3", false), paused = true,
            sleepEnabled = prefs.getBoolean("sleep_enabled", true), sleepAfterSeconds = prefs.getInt("sleep_after_seconds", 30).coerceIn(5, 300),
            verifiedGestures = prefs.getStringSet("verified_gestures", emptySet())?.toSet().orEmpty(), inputDevice = prefs.getString("input_name", "").orEmpty(),
            reverse = prefs.getBoolean("reverse", false), distance = normalizeRingScrollDistance(prefs.getFloat("distance", .35f)),
            allApps = prefs.getBoolean("all_apps", false), showTarget = prefs.getBoolean("show_target", true), allowlist = prefs.getString("allowlist", context.packageName).orEmpty(),
            mode = RingMode.entries.find { it.name == prefs.getString("mode", "") } ?: RingMode.CUSTOM,
            mappings = defaults.mapValues { (key, default) -> RingAction.entries.find { it.name == prefs.getString("map_$key", "") } ?: default },
            customApps = defaults.keys.associateWith { prefs.getString("app_$it", "").orEmpty() }, customCommands = defaults.keys.associateWith { prefs.getString("command_$it", "").orEmpty() },
            sensors = RingSensor.entries.associateWith { RingReading() }, activeSensor = null,
        )
    }
    fun setSr16TapWindowMillis(value: Int) {
        val millis = value.coerceIn(400, 1800)
        prefs.edit().putInt("tap_window_ms", millis).apply()
        state.value = state.value.copy(sr16 = state.value.sr16.copy(tapWindowMillis = millis))
        setPaused(true)
    }
    fun setSr16TapNavigation(enabled: Boolean) {
        if (state.value.profile != RingProfile.SR16) return
        prefs.edit().putBoolean("tap_navigation", enabled).apply()
        state.value = state.value.copy(sr16 = state.value.sr16.copy(tapNavigation = enabled))
        resetVerification(); setMode(RingMode.NAVIGATION)
    }
    fun refreshSr16() {
        if (!sr16Connected()) return
        sr16Session.request(Sr16Protocol.query(4), "Reading firmware")
        sr16Session.request(Sr16Protocol.query(99), "Reading supported features") { response ->
            val caps = response?.let(Sr16Protocol::capabilities) ?: return@request
            if (caps.input) applySr16MediaMode()
            if (caps.wearHand) sr16Session.request(Sr16Protocol.query(104), "Reading wearing hand")
            if (caps.led) sr16Session.request(Sr16Protocol.query(102), "Reading LED brightness")
            Sr16Measure.entries.filter { it.supported(caps) }.forEach { metric -> sr16Session.request(Sr16Protocol.query(metric.scheduleKey), "Reading ${metric.label} schedule") }
        }
        sr16Session.request(Sr16Protocol.query(3), "Reading battery")
    }
    private fun sr16Connected() = state.value.connected && state.value.profile == RingProfile.SR16 && hasPermissions()
    private fun receiveSr16(frame: Sr16Frame) {
        val b = frame.body
        fun n(i: Int) = b[i].toInt() and 255
        if (b.size < 3) return
        if (frame.direction == 1 && b.take(3) == Sr16Protocol.body(4, 2, 0).toList() && b.size == 4) {
            // Media goes straight to Android, independently of the R08 mouse and Accessibility.
            if (role == RingProfile.SR16) mediaInput.receive(frame, state.value.sr16.mediaEnabled,
                state.value.connected, state.value.sr16.hidMode)
            return
        }
        sr16History(b)?.let { (kind, samples) ->
            if (state.value.sr16.capabilities?.let(kind::supported) == true) {
                val previous = state.value.sr16.history[kind].orEmpty()
                val combined = (previous + samples).distinct().sortedByDescending { it.localTime }.take(512)
                state.value = state.value.copy(sr16 = state.value.sr16.copy(history = state.value.sr16.history + (kind to combined), historyReceived = state.value.sr16.historyReceived + kind))
            }
        }
        if (n(0) == 2 && n(2) == 16) when (n(1)) {
            4 -> if (b.size >= 6) state.value = state.value.copy(sr16 = state.value.sr16.copy(firmware = "${n(3)}.${n(4)}.${n(5)}"))
            99 -> Sr16Protocol.capabilities(b)?.let { state.value = state.value.copy(sr16 = state.value.sr16.copy(capabilities = it)) }
            3 -> if (b.size >= 4 && n(3) <= 100) reading(RingSensor.BATTERY, "${n(3)}%", "Received from ring")
            100 -> if (b.size >= 5 && n(3) in 0..3 && n(4) in 0..1) state.value = state.value.copy(sr16 = state.value.sr16.copy(hidMode = n(3), hidDefault = n(4) == 1))
            104 -> if (b.size >= 4 && n(3) in 0..1) state.value = state.value.copy(sr16 = state.value.sr16.copy(rightHand = n(3) == 1))
            102 -> if (b.size >= 5 && n(3) in 0..1 && n(4) in 1..3) state.value = state.value.copy(sr16 = state.value.sr16.copy(ledEnabled = n(3) == 1, brightness = n(4)))
            else -> Sr16Measure.entries.find { it.scheduleKey == n(1) }?.let { metric -> Sr16Protocol.parseSchedule(b)?.let { state.value = state.value.copy(sr16 = state.value.sr16.copy(schedules = state.value.sr16.schedules + (metric to it))) } }
        }
        if (n(0) == 2 && n(2) == 0) {
            val metric = Sr16Measure.entries.find { it.dataKey == n(1) } ?: return
            // Each live sample is timestamp(4), value(1), reserved(1).
            if (b.size < 9 || (b.size - 3) % 6 != 0 || state.value.sr16.capabilities?.let(metric::supported) != true) return
            val value = n(b.size - 2)
            if (value > 0 && (metric != Sr16Measure.OXYGEN || value <= 100)) reading(metric.sensor, "$value ${metric.sensor.unit}", "Received from ring")
        }
    }
    private fun reading(sensor: RingSensor, value: String, status: String) {
        state.value = state.value.copy(sensors = state.value.sensors + (sensor to RingReading(value, status, if (value == "—") 0L else System.currentTimeMillis())))
    }
    fun readSr16History() {
        if (!sr16Connected()) return
        val caps = state.value.sr16.capabilities ?: return
        Sr16HistoryKind.entries.filter { it.supported(caps) }.forEach { kind ->
            sr16Session.request(Sr16Protocol.body(5, kind.key, 16), "Reading ${kind.label} records")
        }
    }
    fun setSr16WearingHand(right: Boolean) {
        if (sr16Connected() && state.value.sr16.rightHand != null)
            sr16Session.change(Sr16Protocol.body(2, 104, 0, if (right) 1 else 0), "Wearing hand", 104)
    }
    fun setSr16Brightness(enabled: Boolean, level: Int) {
        if (sr16Connected() && state.value.sr16.ledEnabled != null && level in 1..3)
            sr16Session.change(Sr16Protocol.brightness(enabled, level), "LED brightness", 102)
    }
    fun syncSr16Time() { if (sr16Connected()) sr16Session.request(Sr16Protocol.time(java.time.LocalDateTime.now()), "Setting ring time") }
    fun setSr16Schedule(metric: Sr16Measure, schedule: Sr16Schedule) {
        if (sr16Connected() && schedule.valid() && state.value.sr16.schedules.containsKey(metric) && state.value.sr16.capabilities?.let(metric::supported) == true)
            sr16Session.change(Sr16Protocol.schedule(metric, schedule), "${metric.label} schedule", metric.scheduleKey)
    }
    fun setSr16CustomText(text: String) {
        val value = text.take(500); prefs.edit().putString("custom_text", value).apply(); state.value = state.value.copy(sr16 = state.value.sr16.copy(customText = value))
    }
    fun sendSr16Text() = sendRingNotification(context.packageName, "Meowmba", state.value.sr16.customText)
    fun setSr16MediaEnabled(enabled: Boolean) {
        if (role != RingProfile.SR16) return
        prefs.edit().putBoolean("media_enabled", enabled).apply()
        state.value = state.value.copy(sr16 = state.value.sr16.copy(mediaEnabled = enabled))
        mediaInput.reset()
        if (sr16Connected() && state.value.sr16.capabilities?.input == true) applySr16MediaMode()
    }
    private fun applySr16MediaMode() {
        val media = state.value.sr16.mediaEnabled && state.value.sr16.capabilities?.music == true
        sr16Session.change(Sr16Protocol.inputMode(if (media) 3 else 0), if (media) "Media controls" else "Media controls off", 100)
    }
    fun sendRingNotification(app: String, title: String, text: String) {
        if (sr16Connected() && state.value.sr16.capabilities?.notifications == true && state.value.sr16.notificationTextBytes > 0 && (text.isNotBlank() || title.isNotBlank()))
            sr16Session.request(Sr16Protocol.notification(app, title, text, java.time.LocalDateTime.now(), state.value.sr16.notificationTextBytes), "Sending LED notification")
    }
    fun hasNotificationAccess(): Boolean = androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
    fun openNotificationAccess() {
        if (role != RingProfile.SR16) return
        if (state.value.sr16.notificationConsent) launch(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        else message("Review and accept the SR16 notification disclosure first.")
    }
    fun refreshNotificationAccess() { state.value = state.value.copy(sr16 = state.value.sr16.copy(notificationAccess = hasNotificationAccess())) }
    /** Called only by the disclosure's affirmative button or explicit withdrawal. */
    fun setNotificationConsent(value: Boolean, includeContent: Boolean = false) {
        if (role != RingProfile.SR16) return
        val current = state.value.sr16
        val enabled = value && current.notificationsEnabled
        val content = value && includeContent
        prefs.edit().putBoolean("notification_consent_v1", value)
            .putBoolean("notifications_enabled", enabled).putBoolean("notification_content", content).apply()
        state.value = state.value.copy(sr16 = current.copy(notificationConsent = value,
            notificationsEnabled = enabled, notificationContent = content))
    }
    fun setRingNotifications(enabled: Boolean, packages: String, content: Boolean) {
        if (role != RingProfile.SR16) return
        val current = state.value.sr16
        val forwarding = enabled && current.notificationConsent
        // New message-content access must be agreed in the prominent disclosure,
        // rather than being enabled by an ordinary settings update.
        val includeContent = content && current.notificationConsent && current.notificationContent
        prefs.edit().putBoolean("notifications_enabled", forwarding).putString("notification_packages", packages).putBoolean("notification_content", includeContent).apply()
        state.value = state.value.copy(sr16 = current.copy(notificationsEnabled = forwarding,
            notificationPackages = packages, notificationContent = includeContent, notificationAccess = hasNotificationAccess()))
        if ((enabled && !current.notificationConsent) || (content && !includeContent))
            message("Review and accept the SR16 notification disclosure first.")
    }
    private fun testSr16Sensor(sensor: RingSensor) {
        if (!sr16Connected()) { message("Connect the ring before testing sensors"); return }
        if (sensor == RingSensor.BATTERY) { sr16Session.request(Sr16Protocol.query(3), "Reading battery"); return }
        val metric = Sr16Measure.entries.find { it.sensor == sensor }
        if (metric == null || state.value.sr16.capabilities?.let(metric::supported) != true) { message("This sensor is not available through the SR16 live protocol"); return }
        if (state.value.activeSensor != null) { message("Stop the current measurement first"); return }
        reading(sensor, "—", "Starting measurement…")
        state.value = state.value.copy(activeSensor = sensor)
        sr16Session.request(Sr16Protocol.measure(metric, true), "Starting ${metric.label}") { reply ->
            if (reply == null) { state.value = state.value.copy(activeSensor = null); reading(sensor, "—", "Could not start"); return@request }
            val current = state.value.sensors.getValue(sensor)
            state.value = state.value.copy(sensors = state.value.sensors + (sensor to current.copy(status = "Measuring; wear the ring and keep still")))
            val stop = Runnable { stopSr16Measure() }; sr16MeasureStop = stop; main.postDelayed(stop, sensor.duration)
        }
    }
    private fun stopSr16Measure() {
        sr16MeasureStop?.let(main::removeCallbacks); sr16MeasureStop = null
        val sensor = state.value.activeSensor ?: return
        val metric = Sr16Measure.entries.find { it.sensor == sensor } ?: return
        if (sr16Connected()) sr16Session.request(Sr16Protocol.measure(metric, false), "Stopping ${metric.label}") {
            val old = state.value.sensors.getValue(sensor)
            state.value = state.value.copy(activeSensor = null, sensors = state.value.sensors + (sensor to old.copy(status = if (it == null) "Stop not confirmed. Reconnect ring." else if (old.receivedAt == 0L) "No sample received; check ring contact" else "Measurement stopped")))
        } else state.value = state.value.copy(activeSensor = null)
    }
    fun allowedAppChoices(): List<Pair<String, String>> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return runCatching {
            val apps = context.packageManager.queryIntentActivities(intent, 0)
                .map { it.activityInfo.packageName to it.loadLabel(context.packageManager).toString() }
            (apps + (context.packageName to context.applicationInfo.loadLabel(context.packageManager).toString()))
                .distinctBy { it.first }.sortedBy { it.second.lowercase() }
        }.getOrElse { listOf(context.packageName to "Meowmba") }
    }
    override fun exportDiagnostics() {
        val text = "Meowmba ring diagnostics\n${state.value.status}\nAccessibility: ${state.value.accessibility}\n" + state.value.events.reversed().joinToString("\n")
        launch(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Share ring diagnostics"))
    }
}
