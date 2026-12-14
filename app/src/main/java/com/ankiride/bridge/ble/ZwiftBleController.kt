package com.ankiride.bridge.ble

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import com.ankiride.bridge.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.EnumMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@SuppressLint("MissingPermission")
class ZwiftBleController(
    private val context: Context,
    private val scope: CoroutineScope
) : ClickBleController {

    companion object {
        val ZWIFT_FC82_SERVICE_UUID: UUID = UUID.fromString("0000fc82-0000-1000-8000-00805f9b34fb")
        val ZWIFT_LEGACY_SERVICE_UUID: UUID = UUID.fromString("00000001-19ca-4651-86e5-fa29dcdd09d1")

        val MEASUREMENT_CHAR_UUID: UUID = UUID.fromString("00000002-19ca-4651-86e5-fa29dcdd09d1")
        val CONTROL_POINT_CHAR_UUID: UUID = UUID.fromString("00000003-19ca-4651-86e5-fa29dcdd09d1")
        val COMMAND_RESPONSE_CHAR_UUID: UUID = UUID.fromString("00000004-19ca-4651-86e5-fa29dcdd09d1")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // The one table of Zwift pod ids, shared with the desktop worker.
        const val ZWIFT_MANUFACTURER_ID = ZwiftPods.MANUFACTURER_ID
        const val DEVICE_ID_RIGHT_POD: Byte = ZwiftPods.RIDE_RIGHT
        const val DEVICE_ID_LEFT_POD: Byte = ZwiftPods.RIDE_LEFT
        const val DEVICE_ID_CLICK: Byte = ZwiftPods.CLICK_V1
        const val DEVICE_ID_CLICK_V2_RIGHT: Byte = ZwiftPods.CLICK_V2_RIGHT
        const val DEVICE_ID_RIDE_LEFT: Byte = ZwiftPods.CLICK_V2_LEFT

        val RIDE_ON_HANDSHAKE = byteArrayOf(0x52, 0x69, 0x64, 0x65, 0x4F, 0x6E) // "RideOn"

        private const val WATCHDOG_POLL_MS = 500L
        private const val RIGHT_POD_IDLE_POLL_MS = 1_000L
        private const val MAX_ADVERT_ENTRIES = 128
        private const val MAX_DEVICE_NAME_LOG_LEN = 40

        private val _discoveredAddresses = MutableStateFlow<List<String>>(emptyList())
        val discoveredAddresses: StateFlow<List<String>> = _discoveredAddresses.asStateFlow()

        private val _lastRightMac = MutableStateFlow<String?>(null)
        val lastRightMac: StateFlow<String?> = _lastRightMac.asStateFlow()

        private val _lastLeftMac = MutableStateFlow<String?>(null)
        val lastLeftMac: StateFlow<String?> = _lastLeftMac.asStateFlow()

        private val _pressedButtons = MutableStateFlow<Set<ClickButton>>(emptySet())
        val pressedButtons: StateFlow<Set<ClickButton>> = _pressedButtons.asStateFlow()

        private val _sharedPodBattery = MutableStateFlow<Map<String, Int>>(emptyMap())
        val sharedPodBattery: StateFlow<Map<String, Int>> = _sharedPodBattery.asStateFlow()
    }

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter

    private val _connectionState = MutableStateFlow(BleConnectionState.DISCONNECTED)
    override val connectionState: StateFlow<BleConnectionState> = _connectionState

    private val _gestureEvents = MutableSharedFlow<ButtonGestureEvent>(extraBufferCapacity = 64)
    override val gestureEvents: SharedFlow<ButtonGestureEvent> = _gestureEvents

    private val _holdEvents = MutableSharedFlow<ButtonHoldEvent>(extraBufferCapacity = 64)
    val holdEvents: SharedFlow<ButtonHoldEvent> = _holdEvents.asSharedFlow()

    private val gestureEngine = ZwiftGestureEngine(
        isRepeatEnabled = { button -> PresetStore.isRepeatEnabled(currentConfig, button) },
        onRepeatReleased = { button -> com.ankiride.bridge.service.AndroidGenericInputDispatcher.cancelPendingRepeats(button.canonicalButton) },
        profileProvider = { button -> PresetStore.buttonPressProfile(currentConfig, button) },
        onHoldStarted = { button, action ->
            activeHoldButtons.add(button)
            val event = ButtonHoldEvent(button, action, isStart = true)
            if (!_holdEvents.tryEmit(event)) scope.launch { _holdEvents.emit(event) }
        },
        onHoldReleased = { button ->
            activeHoldButtons.remove(button)
            val event = ButtonHoldEvent(button, MappedTargetAction.NONE, isStart = false)
            if (!_holdEvents.tryEmit(event)) scope.launch { _holdEvents.emit(event) }
        }
    ) { event ->
        DiagnosticLogger.info(
            LogCategory.BLE,
            "Gesture detected: button=${event.button.name} (${event.button.displayName}), type=${event.type.name}"
        )
        scope.launch { _gestureEvents.emit(event) }
    }

    // Exactly one live GATT client and at most one in-flight connectGatt() per pod address.
    private val gattLock = Any()
    private val activeGatts = ConcurrentHashMap<String, BluetoothGatt>()
    private val pendingConnects = HashMap<String, Any>() // address -> token of the unfinished connect attempt; guarded by gattLock
    private val connectedPods = ConcurrentHashMap<String, Boolean>() // address -> isLeftPod
    private val podTypes = ConcurrentHashMap<String, Byte>() // address -> advertised Zwift device id
    private val podActiveMasks = ConcurrentHashMap<String, Int>() // address -> last activeMask
    private val lastLoggedPayloadHex = ConcurrentHashMap<String, String>()
    private val lastPacketAtMs = ConcurrentHashMap<String, Long>() // address -> elapsedRealtime() of the newest notification
    private val lastButtonAtMs = ConcurrentHashMap<String, Long>() // address -> elapsedRealtime() of newest button message (0x23/0x37) or handshake
    private val activeHoldButtons = ConcurrentHashMap.newKeySet<ClickButton>() // buttons currently executing a hold action
    private val refreshingPods = ConcurrentHashMap<String, Job>() // display grace period for planned 0x18 reconnects
    private val fourArrowSessions = ConcurrentHashMap<String, FourArrowSession>() // address -> state of the running 4-Arrow handshake
    private val advertLastMs = ConcurrentHashMap<String, Long>() // address -> elapsedRealtime() of its newest advertisement
    private val pendingReleaseHoldMs = ConcurrentHashMap<String, Long>() // address -> reconnect hold asked for by the release in progress
    private val reconnectGates = ConcurrentHashMap<String, ReconnectGate>()
    private val pendingCccdWrites = ConcurrentHashMap<String, ArrayDeque<Pair<BluetoothGattCharacteristic, ByteArray>>>()
    private val subscribedNotifyChars = ConcurrentHashMap<String, MutableSet<UUID>>()
    private val rideOnRetried = ConcurrentHashMap<String, Boolean>()

    /** Earliest moment a rediscovery may connect; [untilBack] also admits it once the pod is back after being away. */
    private class ReconnectGate(val untilMs: Long, val untilBack: Boolean)

    private class FourArrowSession(val handshakeAtMs: Long) {
        @Volatile var trafficAfterBoot: Boolean = false
        @Volatile var unlockRequestSeen: Boolean = false
    }

    /** One watchdog per connected 4-Arrow pod address, so two pods in two-controller mode are both followed. */
    private val fourArrowWatchdogs = ConcurrentHashMap<String, Job>()
    /** One volatile 0x18 idle-reboot watchdog per connected Right Click v2 (0x0A) pod address. */
    private val rightPodIdleWatchdogs = ConcurrentHashMap<String, Job>()

    private val _controllerNotice = MutableStateFlow<PodKeepAlivePolicy.Notice?>(null)
    /** What the user should know about the connected 4-Arrow pod; null while it simply works. */
    val controllerNotice: StateFlow<PodKeepAlivePolicy.Notice?> = _controllerNotice.asStateFlow()

    private val _podBattery = MutableStateFlow<Map<String, Int>>(emptyMap())
    /** Latest battery level per pod address, as the pod's `19 10` notifications report it. */
    val podBattery: StateFlow<Map<String, Int>> = _podBattery.asStateFlow()
    private val _batteryEvents = MutableSharedFlow<PodBatteryEvent>(extraBufferCapacity = 32)
    /** Every battery report as it arrives. */
    val batteryEvents: SharedFlow<PodBatteryEvent> = _batteryEvents.asSharedFlow()

    private var tickerJob: Job? = null
    private var currentConfig = AppConfiguration()
    private var isScanning = false

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            val device = result?.device ?: return
            val address = device.address ?: return
            if (!_discoveredAddresses.value.contains(address)) {
                _discoveredAddresses.value = (_discoveredAddresses.value + address).takeLast(20)
            }
            if (activeGatts.containsKey(address)) return
            val now = SystemClock.elapsedRealtime()
            val previousAdvert = recordAdvertisement(address, now)
            reconnectGates[address]?.let { gate ->
                val cameBack = previousAdvert != null && now - previousAdvert >= PodKeepAlivePolicy.AWAY_MS
                if (now < gate.untilMs && !(gate.untilBack && cameBack)) return
                reconnectGates.remove(address, gate)
            }

            // Single-controller modes connect at most one pod so any second controller stays free.
            if (currentConfig.podAssignment.isSingleControllerMode && hasLiveOrPendingClient()) {
                return
            }

            val mfgData = result.scanRecord?.getManufacturerSpecificData(ZWIFT_MANUFACTURER_ID)
            val podType = if (mfgData != null && mfgData.isNotEmpty()) mfgData[0] else null
            val side = PodSelectionPolicy.sideFor(address, podType, currentConfig) ?: return
            if (podType != null) podTypes[address] = podType else podTypes.remove(address)
            val isLeftPod = side == PodSelectionPolicy.Side.LEFT

            val safeName = sanitizeBleDeviceName(try { device.name } catch (_: SecurityException) { null })
            DiagnosticLogger.info(
                LogCategory.BLE,
                "Discovered Zwift controller: name=$safeName, mac=$address, pod=${ZwiftPods.label(podType)}, rssi=${result.rssi}dBm"
            )
            connectToDevice(device, isLeftPod, podType)
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            DiagnosticLogger.error(LogCategory.BLE, "Bluetooth scan failed (errorCode=$errorCode) — toggle Bluetooth or restart ClickControl")
            _connectionState.value = BleConnectionState.ERROR
        }
    }

    fun updateConfiguration(config: AppConfiguration) {
        val presetChanged = currentConfig.activePresetId != config.activePresetId ||
            currentConfig.presets != config.presets
        val ownershipChanged = currentConfig.podAssignment != config.podAssignment ||
            currentConfig.pinnedRightPodMac != config.pinnedRightPodMac ||
            currentConfig.pinnedLeftPodMac != config.pinnedLeftPodMac
        val idleRebootChanged = currentConfig.rightPodIdleRebootSec != config.rightPodIdleRebootSec
        currentConfig = config
        if (presetChanged) {
            // In-flight button presses finish using their press-start snapshot; only cancel queued repeats.
            com.ankiride.bridge.service.AndroidGenericInputDispatcher.cancelPendingRepeats(null)
        }
        if (ownershipChanged && isScanning) {
            disconnect()
            startScanAndConnect(config)
        } else if (idleRebootChanged) {
            connectedPods.keys.forEach { address ->
                val podType = podTypes[address]
                if (PodKeepAlivePolicy.isRightPodIdleRebootEligible(podType)) {
                    armRightPodIdleRebootWatchdog(address, podType)
                }
            }
        }
    }

    private fun recordAdvertisement(address: String, nowMs: Long): Long? {
        if (!advertLastMs.containsKey(address) && advertLastMs.size >= MAX_ADVERT_ENTRIES) {
            val oldestKey = advertLastMs.entries.minByOrNull { it.value }?.key
            if (oldestKey != null) advertLastMs.remove(oldestKey)
        }
        return advertLastMs.put(address, nowMs)
    }

    private fun sanitizeBleDeviceName(rawName: String?): String {
        if (rawName.isNullOrBlank()) return "Zwift Click"
        val cleaned = rawName.replace(Regex("[\\p{Cntrl}\\r\\n]+"), " ").trim()
        return if (cleaned.isEmpty()) "Zwift Click" else cleaned.take(MAX_DEVICE_NAME_LOG_LEN)
    }

    private fun closeFailedGatt(address: String, gatt: BluetoothGatt?) {
        if (gatt != null) {
            try {
                gatt.disconnect()
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            }
        }
        onPodLinkClosed(address, gatt)
    }

    override fun startScanAndConnect(config: AppConfiguration) {
        currentConfig = config
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            isScanning = false
            DiagnosticLogger.error(LogCategory.BLE, "Bluetooth is turned off — enable Bluetooth on your phone to connect your controller")
            _connectionState.value = BleConnectionState.ERROR
            return
        }

        val scanner = bluetoothAdapter.bluetoothLeScanner ?: run {
            isScanning = false
            DiagnosticLogger.error(LogCategory.BLE, "Bluetooth LE scanner unavailable — turn Bluetooth off and back on")
            _connectionState.value = BleConnectionState.ERROR
            return
        }

        val filters = listOf(
            ScanFilter.Builder().setServiceUuid(ParcelUuid(ZWIFT_FC82_SERVICE_UUID)).build(),
            ScanFilter.Builder().setServiceUuid(ParcelUuid(ZWIFT_LEGACY_SERVICE_UUID)).build()
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        DiagnosticLogger.info(
            LogCategory.BLE,
            "Starting BLE scan (mode=${config.podAssignment.name})"
        )
        _connectionState.value = BleConnectionState.SCANNING
        isScanning = true
        reconnectGates.clear()
        startTicker()
        try {
            scanner.startScan(filters, settings, scanCallback)
        } catch (e: SecurityException) {
            isScanning = false
            tickerJob?.cancel()
            tickerJob = null
            DiagnosticLogger.error(LogCategory.BLE, "Missing Bluetooth scan permission: ${e.message}")
            _connectionState.value = BleConnectionState.ERROR
        }
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(25L)
                if (podActiveMasks.values.any { it != 0 } || gestureEngine.hasPendingWork()) {
                    val combinedMask = podActiveMasks.values.fold(0) { acc, m -> acc or m }
                    val combinedMap = EnumMap<ClickButton, Boolean>(ClickButton::class.java)
                    ClickButton.entries.forEach { button ->
                        combinedMap[button] = (combinedMask and button.bitmask) != 0
                    }
                    gestureEngine.processButtonStates(combinedMap)
                }
            }
        }
    }

    private fun hasLiveOrPendingClient(): Boolean = synchronized(gattLock) {
        activeGatts.isNotEmpty() || pendingConnects.isNotEmpty()
    }

    /** True while [gatt] is the pod's registered client, or the connect attempt that is about to register it. */
    private fun isLiveClient(address: String, attempt: Any, gatt: BluetoothGatt?): Boolean {
        if (gatt == null) return false
        synchronized(gattLock) {
            return activeGatts[address] === gatt || (activeGatts[address] == null && pendingConnects[address] === attempt)
        }
    }

    private fun connectToDevice(device: BluetoothDevice, isLeftPod: Boolean, podType: Byte?) {
        val address = device.address
        val attempt = Any()
        synchronized(gattLock) {
            if (activeGatts.containsKey(address) || pendingConnects.containsKey(address)) return
            pendingConnects[address] = attempt
        }
        if (refreshingPods.isEmpty()) _connectionState.value = BleConnectionState.CONNECTING
        DiagnosticLogger.info(LogCategory.BLE, "Connecting GATT to $address...")
        val callback = createGattCallback(device, isLeftPod, podType, attempt)
        val gatt = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(context, false, callback)
            }
        } catch (e: SecurityException) {
            synchronized(gattLock) { pendingConnects.remove(address, attempt) }
            DiagnosticLogger.error(LogCategory.BLE, "Missing Bluetooth connect permission for $address: ${e.message}")
            _connectionState.value = BleConnectionState.ERROR
            return
        } catch (e: Exception) {
            synchronized(gattLock) { pendingConnects.remove(address, attempt) }
            throw e
        }
        synchronized(gattLock) {
            // disconnect() may have run while connectGatt() was in flight; never keep an abandoned client.
            if (pendingConnects.remove(address, attempt) && gatt != null) {
                activeGatts[address] = gatt
            } else {
                gatt?.close()
            }
        }
        if (gatt == null) {
            DiagnosticLogger.warn(LogCategory.BLE, "connectGatt returned no client for $address; retrying on the next advertisement")
        }
    }

    private fun updateConnectionState() {
        val hasLeft = connectedPods.containsValue(true)
        val hasRight = connectedPods.containsValue(false) || refreshingPods.isNotEmpty()
        val nextState = when {
            hasLeft && hasRight -> BleConnectionState.CONNECTED_BOTH_PODS
            hasLeft -> BleConnectionState.CONNECTED_LEFT_ONLY
            hasRight -> BleConnectionState.CONNECTED_RIGHT_ONLY
            activeGatts.isNotEmpty() -> BleConnectionState.CONNECTING
            isScanning -> BleConnectionState.SCANNING
            else -> BleConnectionState.DISCONNECTED
        }
        _connectionState.value = nextState
    }

    private fun createGattCallback(
        device: BluetoothDevice,
        isLeftPod: Boolean,
        podType: Byte?,
        attempt: Any
    ) = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt?, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && gatt != null) {
                if (!isLiveClient(device.address, attempt, gatt)) {
                    // A client that disconnect() already abandoned must not revive the link.
                    gatt.disconnect()
                    gatt.close()
                    return
                }
                DiagnosticLogger.info(LogCategory.BLE, "GATT connected to ${device.address}. Discovering services...")
                if (refreshingPods.isEmpty()) _connectionState.value = BleConnectionState.HANDSHAKING
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (refreshingPods.containsKey(device.address)) {
                    DiagnosticLogger.info(LogCategory.BLE, "GATT disconnected from ${device.address} after preventive 0x18 idle reboot (status=$status)")
                } else {
                    DiagnosticLogger.warn(LogCategory.BLE, "GATT disconnected from ${device.address} (status=$status)")
                }
                if (gatt != null && activeGatts[device.address] !== gatt) {
                    // Callbacks need not run on the thread that called connectGatt(), so an attempt can end
                    // before connectToDevice() registers its client. End the attempt, or the registration
                    // would keep the closed client and block every later reconnect to this pod.
                    val endedBeforeRegistration = synchronized(gattLock) { pendingConnects.remove(device.address, attempt) }
                    if (endedBeforeRegistration) updateConnectionState()
                }
                onPodLinkClosed(device.address, gatt)
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
            if (gatt == null || !isLiveClient(device.address, attempt, gatt)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                DiagnosticLogger.error(LogCategory.BLE, "Service discovery failed (status=$status) on ${device.address}")
                closeFailedGatt(device.address, gatt)
                _connectionState.value = BleConnectionState.ERROR
                return
            }
            val service = gatt.getService(ZWIFT_FC82_SERVICE_UUID)
                ?: gatt.getService(ZWIFT_LEGACY_SERVICE_UUID)
                ?: run {
                    DiagnosticLogger.error(LogCategory.BLE, "Zwift GATT service missing on ${device.address}")
                    closeFailedGatt(device.address, gatt)
                    _connectionState.value = BleConnectionState.ERROR
                    return
                }

            val queue = ArrayDeque<Pair<BluetoothGattCharacteristic, ByteArray>>()
            val notifyUuids = ConcurrentHashMap.newKeySet<UUID>()

            service.getCharacteristic(MEASUREMENT_CHAR_UUID)?.let { ch ->
                queue.add(ch to BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                notifyUuids.add(ch.uuid)
            }

            // Click v2 (0x0A/0x0B) uses indications on COMMAND_RESPONSE_CHAR_UUID (00000004) for the RideOn ack.
            service.getCharacteristic(COMMAND_RESPONSE_CHAR_UUID)?.let { ch ->
                val enableVal = when {
                    (ch.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0 ->
                        BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    (ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ->
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    else -> null
                }
                if (enableVal != null) {
                    queue.add(ch to enableVal)
                }
            }

            // Subscribe to any additional notify characteristics in the Zwift service.
            service.characteristics.forEach { ch ->
                if (ch.uuid != MEASUREMENT_CHAR_UUID &&
                    ch.uuid != COMMAND_RESPONSE_CHAR_UUID &&
                    (ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                ) {
                    queue.add(ch to BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    notifyUuids.add(ch.uuid)
                }
            }

            subscribedNotifyChars[device.address] = notifyUuids
            pendingCccdWrites[device.address] = queue
            rideOnRetried[device.address] = false
            processNextCccdOrHandshake(gatt, service, device.address)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt?, descriptor: BluetoothGattDescriptor?, status: Int) {
            if (gatt == null || !isLiveClient(device.address, attempt, gatt)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                DiagnosticLogger.warn(
                    LogCategory.BLE,
                    "CCCD write failed (status=$status) for ${descriptor?.characteristic?.uuid} on ${device.address}"
                )
            }
            val service = gatt.getService(ZWIFT_FC82_SERVICE_UUID)
                ?: gatt.getService(ZWIFT_LEGACY_SERVICE_UUID)
                ?: run {
                    closeFailedGatt(device.address, gatt)
                    return
                }
            processNextCccdOrHandshake(gatt, service, device.address)
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt?, characteristic: BluetoothGattCharacteristic?, status: Int) {
            if (!isLiveClient(device.address, attempt, gatt)) return
            if (characteristic?.uuid != CONTROL_POINT_CHAR_UUID) return
            // Ignore write callbacks for post-handshake control commands (e.g. volatile 0x18 idle reboot).
            if (connectedPods.containsKey(device.address)) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                connectedPods[device.address] = isLeftPod
                refreshingPods.remove(device.address)?.cancel()
                lastButtonAtMs[device.address] = SystemClock.elapsedRealtime()
                if (isLeftPod) _lastLeftMac.value = device.address
                else _lastRightMac.value = device.address
                DiagnosticLogger.info(LogCategory.BLE, "'RideOn' handshake complete on ${device.address}")
                updateConnectionState()
                if (PodKeepAlivePolicy.manages(podType)) {
                    armFourArrowWatchdog(device)
                }
                // Guardrail: only arm the Right Click v2 idle-reboot watchdog after CCCD writes and RideOn complete.
                if (PodKeepAlivePolicy.isRightPodIdleRebootEligible(podType)) {
                    armRightPodIdleRebootWatchdog(device.address, podType)
                }
            } else if (gatt != null && rideOnRetried[device.address] != true) {
                rideOnRetried[device.address] = true
                val service = gatt.getService(ZWIFT_FC82_SERVICE_UUID)
                    ?: gatt.getService(ZWIFT_LEGACY_SERVICE_UUID)
                    ?: run {
                        closeFailedGatt(device.address, gatt)
                        return
                    }
                DiagnosticLogger.warn(
                    LogCategory.BLE,
                    "'RideOn' write failed (status=$status) on ${device.address}; retrying with alternate write type"
                )
                writeRideOnHandshake(gatt, service, preferNoResponse = true)
            } else {
                DiagnosticLogger.error(LogCategory.BLE, "'RideOn' handshake failed (status=$status) on ${device.address}")
                closeFailedGatt(device.address, gatt)
            }
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (!isLiveClient(device.address, attempt, gatt)) return
            handleMeasurementNotification(device.address, isLeftPod, characteristic.uuid, value)
        }

        @Suppress("OVERRIDE_DEPRECATION")
        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(gatt: BluetoothGatt?, characteristic: BluetoothGattCharacteristic?) {
            if (!isLiveClient(device.address, attempt, gatt)) return
            if (characteristic != null) {
                @Suppress("DEPRECATION")
                val value = characteristic.value ?: return
                handleMeasurementNotification(device.address, isLeftPod, characteristic.uuid, value)
            }
        }
    }

    private fun processNextCccdOrHandshake(gatt: BluetoothGatt, service: BluetoothGattService, address: String) {
        val queue = pendingCccdWrites[address]
        while (queue != null && queue.isNotEmpty()) {
            val (char, value) = queue.removeFirst()
            gatt.setCharacteristicNotification(char, true)
            val cccd = char.getDescriptor(CCCD_UUID)
            if (cccd != null) {
                val modeLabel = if (value.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE)) "indications" else "notifications"
                DiagnosticLogger.info(LogCategory.BLE, "Enabling $modeLabel on ${char.uuid} ($address)")
                writeDescriptorCompat(gatt, cccd, value)
                return
            }
        }
        pendingCccdWrites.remove(address)
        writeRideOnHandshake(gatt, service)
    }

    private fun reportBattery(address: String, percent: Int, fromNotification: Boolean) {
        _podBattery.update { it + (address to percent) }
        _sharedPodBattery.value = _podBattery.value
        DiagnosticLogger.info(LogCategory.BLE, "Battery $percent% reported by $address (${if (fromNotification) "notification" else "battery read"})")
        _batteryEvents.tryEmit(PodBatteryEvent(address, percent, fromNotification))
    }

    private fun updatePressedButtonsFlow(combinedMask: Int) {
        val active = ClickButton.entries
            .filter { (combinedMask and it.bitmask) != 0 }
            .map { it.canonicalButton }
            .toSet()
        if (_pressedButtons.value != active) {
            _pressedButtons.value = active
        }
    }

    private fun handleMeasurementNotification(address: String, isLeftPod: Boolean, charUuid: UUID, value: ByteArray) {
        if (value.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        lastPacketAtMs[address] = now
        val fourArrow = fourArrowSessions[address]
        if (fourArrow != null && now - fourArrow.handshakeAtMs >= PodKeepAlivePolicy.BOOT_BURST_MS) {
            fourArrow.trafficAfterBoot = true
        }
        if (charUuid == COMMAND_RESPONSE_CHAR_UUID) {
            val ascii = String(value, Charsets.UTF_8).replace(Regex("[^\\x20-\\x7E]"), ".")
            val hex = value.joinToString(" ") { "%02X".format(it) }
            DiagnosticLogger.info(LogCategory.BLE, "Command response on $address: '$ascii' [$hex]")
            return
        }
        val allowedChars = subscribedNotifyChars[address]
        if (charUuid != MEASUREMENT_CHAR_UUID && (allowedChars == null || charUuid !in allowedChars)) return

        val msgId = value[0]
        // Ignore the periodic idle keep-alive heartbeat (0x15).
        if (msgId == 0x15.toByte()) return
        if (msgId == ZwiftPacketParser.MSG_KEYPAD_STATUS || msgId == ZwiftPacketParser.MSG_CLICK_V1_SHIFT) {
            lastButtonAtMs[address] = now
        }
        // `19 10 <percent>` is the pod's battery level, not a button state.
        if (msgId == ZwiftPacketParser.MSG_BATTERY_STATUS) {
            ZwiftPacketParser.parseBatteryPercent(value)?.let { reportBattery(address, it, fromNotification = true) }
            return
        }

        val hex = value.joinToString(" ") { "%02X".format(it) }
        var parsedMask = ZwiftPacketParser.parseActiveButtonMask(value)
        if (parsedMask != null && currentConfig.podAssignment != PodAssignment.SINGLE_CONTROLLER && value[0] == ZwiftPacketParser.MSG_CLICK_V1_SHIFT) {
            parsedMask = ZwiftPacketParser.translateClickV1Mask(parsedMask, isLeftPod)
        }
        val mask = parsedMask?.let {
            PodSelectionPolicy.filterMask(it, if (isLeftPod) PodSelectionPolicy.Side.LEFT else PodSelectionPolicy.Side.RIGHT, currentConfig.podAssignment)
        }

        if (mask == null) {
            if (ZwiftPacketParser.isZwiftUnlockRequest(value)) {
                if (fourArrow != null) fourArrow.unlockRequestSeen = true
                DiagnosticLogger.info(LogCategory.PACKET, "Zwift unlock request from $address: the pod is not unlocked by the Zwift app [$hex]")
            } else {
                DiagnosticLogger.info(LogCategory.PACKET, "Non-0x23 packet from $address (msgId=0x${"%02X".format(msgId)}): [$hex]")
            }
            return
        }
        if (mask != 0) fourArrow?.trafficAfterBoot = true

        if (parsedMask != 0 && mask == 0) {
            DiagnosticLogger.warn(
                LogCategory.PACKET,
                "0x23 packet from $address filtered out by ${currentConfig.podAssignment.name} (side=${if (isLeftPod) "LEFT" else "RIGHT"}, rawMask=0x${"%05X".format(parsedMask)})"
            )
        }

        val prevMask = podActiveMasks.put(address, mask) ?: 0
        if (mask != 0 || prevMask != 0 || lastLoggedPayloadHex.put(address, hex) != hex) {
            if (mask != 0) {
                val matchedNames = ClickButton.entries.filter { (mask and it.bitmask) != 0 }.joinToString(",") { it.name }
                DiagnosticLogger.info(
                    LogCategory.PACKET,
                    "0x23 packet from $address: [$hex] -> activeMask=0x${"%05X".format(mask)} (${matchedNames.ifEmpty { "UNMAPPED_BIT" }})"
                )
            }
        }

        // Combine active button masks across connected pods so mirrored pods don't cancel or double-trigger
        val combinedMask = podActiveMasks.values.fold(0) { acc, m -> acc or m }
        updatePressedButtonsFlow(combinedMask)
        val combinedMap = EnumMap<ClickButton, Boolean>(ClickButton::class.java)
        ClickButton.entries.forEach { button ->
            combinedMap[button] = (combinedMask and button.bitmask) != 0
        }
        gestureEngine.processButtonStates(combinedMap)
    }

    private fun writeRideOnHandshake(
        gatt: BluetoothGatt,
        service: BluetoothGattService,
        preferNoResponse: Boolean = false
    ) {
        val controlChar = service.getCharacteristic(CONTROL_POINT_CHAR_UUID) ?: run {
            DiagnosticLogger.error(LogCategory.BLE, "Control point characteristic missing on ${gatt.device.address}")
            closeFailedGatt(gatt.device.address, gatt)
            return
        }
        val supportsWrite = (controlChar.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
        val supportsNoResp = (controlChar.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        val writeType = when {
            preferNoResponse && supportsNoResp -> BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            supportsNoResp && !supportsWrite -> BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            else -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }

        writeControlPointCommand(gatt, controlChar, RIDE_ON_HANDSHAKE, writeType)
    }

    private fun writeControlPointCommand(
        gatt: BluetoothGatt,
        controlChar: BluetoothGattCharacteristic,
        payload: ByteArray,
        writeType: Int
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(controlChar, payload, writeType)
        } else {
            @Suppress("DEPRECATION")
            controlChar.writeType = writeType
            @Suppress("DEPRECATION")
            controlChar.value = payload
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(controlChar)
        }
    }

    /**
     * Prevents Right Click v2 (0x0A) 60 s deep sleep via volatile 0x18 reboot when enabled.
     * Adapted from `recover_before_sleep` in benoitzelsmann/swift-click@e517a2d (GPL-3.0).
     * Armed only after CCCD writes and RideOn handshake succeed.
     */
    private fun armRightPodIdleRebootWatchdog(address: String, podType: Byte?) {
        rightPodIdleWatchdogs.remove(address)?.cancel()
        if (!PodKeepAlivePolicy.isRightPodIdleRebootEligible(podType)) return
        if (currentConfig.rightPodIdleRebootSec <= 0) return
        rightPodIdleWatchdogs[address] = scope.launch {
            while (isActive) {
                delay(RIGHT_POD_IDLE_POLL_MS)
                val lastBtn = lastButtonAtMs[address] ?: return@launch
                if (!PodKeepAlivePolicy.isRightPodIdleRebootDue(
                        podType = podType,
                        idleRebootSec = currentConfig.rightPodIdleRebootSec,
                        nowMonotonicMs = SystemClock.elapsedRealtime(),
                        lastButtonAtMonotonicMs = lastBtn,
                        anyButtonHeld = (podActiveMasks[address] ?: 0) != 0,
                        activeHoldAction = activeHoldButtons.isNotEmpty()
                    )
                ) {
                    continue
                }
                val gattToDisconnect: BluetoothGatt? = synchronized(gattLock) {
                    val liveGatt = activeGatts[address] ?: return@synchronized null
                    val recheckLastBtn = lastButtonAtMs[address] ?: return@synchronized null
                    // Input or a hold action may have arrived while waiting on gattLock.
                    if (!PodKeepAlivePolicy.isRightPodIdleRebootDue(
                            podType = podType,
                            idleRebootSec = currentConfig.rightPodIdleRebootSec,
                            nowMonotonicMs = SystemClock.elapsedRealtime(),
                            lastButtonAtMonotonicMs = recheckLastBtn,
                            anyButtonHeld = (podActiveMasks[address] ?: 0) != 0,
                            activeHoldAction = activeHoldButtons.isNotEmpty()
                        )
                    ) {
                        return@synchronized null
                    }
                    val service = liveGatt.getService(ZWIFT_FC82_SERVICE_UUID)
                        ?: liveGatt.getService(ZWIFT_LEGACY_SERVICE_UUID)
                        ?: return@synchronized null
                    val controlChar = service.getCharacteristic(CONTROL_POINT_CHAR_UUID)
                        ?: return@synchronized null
                    val grace = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                        delay(4_000L)
                        synchronized(gattLock) {
                            if (refreshingPods.remove(address, coroutineContext[Job])) {
                                if (!connectedPods.containsKey(address)) {
                                    _podBattery.update { it - address }
                                    _sharedPodBattery.value = _podBattery.value
                                }
                                updateConnectionState()
                            }
                        }
                    }
                    refreshingPods.put(address, grace)?.cancel()
                    grace.start()
                    DiagnosticLogger.info(
                        LogCategory.BLE,
                        "Right Click v2 $address idle for ${currentConfig.rightPodIdleRebootSec}s; sending volatile 0x18 reboot"
                    )
                    writeControlPointCommand(
                        liveGatt,
                        controlChar,
                        PodKeepAlivePolicy.VOLATILE_IDLE_REBOOT_COMMAND,
                        BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    )
                    liveGatt
                }
                if (gattToDisconnect == null) continue
                delay(PodKeepAlivePolicy.RIGHT_POD_IDLE_REBOOT_SETTLE_MS)
                forceDisconnect(address, gattToDisconnect)
                return@launch
            }
        }
    }

    private fun writeDescriptorCompat(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, value: ByteArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, value)
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        }
    }

    /**
     * Follows one 4-Arrow session from its 'RideOn' handshake (see PodKeepAlivePolicy). A pod that
     * works is left alone, one that asked for Zwift's unlock is re-established ahead of the 60s limit,
     * and one that falls silent is released; the running scanner reconnects it when it is back.
     */
    private fun armFourArrowWatchdog(leftDevice: BluetoothDevice) {
        val address = leftDevice.address
        fourArrowWatchdogs.remove(address)?.cancel()
        val thresholdMs = PodKeepAlivePolicy.silenceThresholdMs(currentConfig.leftPodAutoReconnectSec)
        if (thresholdMs <= 0L) {
            fourArrowSessions.remove(address)
            DiagnosticLogger.info(LogCategory.BLE, "4-Arrow pod $address keep-alive check is off")
            return
        }
        val session = FourArrowSession(SystemClock.elapsedRealtime())
        fourArrowSessions[address] = session
        lastPacketAtMs[address] = session.handshakeAtMs
        DiagnosticLogger.info(
            LogCategory.BLE,
            "4-Arrow pod $address connected: refreshed before Zwift's 60s limit while it needs the Zwift unlock, released after ${thresholdMs / 1000L}s of silence"
        )
        // Only the 4-Arrow pod is followed. The old timer also cycled the Ride left pod (0x08) every
        // 55 s, which no report shows a need for.
        fourArrowWatchdogs[address] = scope.launch {
            while (isActive) {
                val now = SystemClock.elapsedRealtime()
                val lastPacketAt = lastPacketAtMs[address] ?: return@launch
                val phase = PodKeepAlivePolicy.phase(
                    now - session.handshakeAtMs,
                    session.trafficAfterBoot,
                    session.unlockRequestSeen,
                    now - lastPacketAt,
                    thresholdMs
                )
                when (phase) {
                    PodKeepAlivePolicy.SessionPhase.SILENT -> {
                        DiagnosticLogger.warn(
                            LogCategory.BLE,
                            "4-Arrow pod $address has been silent for ${thresholdMs / 1000L}s; releasing it so it can switch off"
                        )
                        _controllerNotice.value = PodKeepAlivePolicy.Notice.NOT_RESPONDING
                        val gatt = activeGatts[address] ?: return@launch
                        release(address, gatt, PodKeepAlivePolicy.LOCKED_RELEASE_HOLD_MS)
                        return@launch
                    }
                    PodKeepAlivePolicy.SessionPhase.REFRESH_BEFORE_LIMIT -> {
                        waitForButtonsReleased(address, now + PodKeepAlivePolicy.RELEASE_WAIT_MS)
                        ensureActive()
                        val gatt = activeGatts[address] ?: return@launch
                        DiagnosticLogger.info(
                            LogCategory.BLE,
                            "4-Arrow pod $address has no Zwift unlock; refreshing its session ahead of the 60s limit"
                        )
                        release(address, gatt, 0L)
                        return@launch
                    }
                    // A new session keeps the previous notice until it has shown which state it is in.
                    else -> if (phase != PodKeepAlivePolicy.SessionPhase.STARTING) {
                        _controllerNotice.value = PodKeepAlivePolicy.noticeFor(phase, session.unlockRequestSeen)
                    }
                }
                delay(WATCHDOG_POLL_MS)
            }
        }
    }

    private suspend fun waitForButtonsReleased(address: String, deadlineMs: Long) {
        while (SystemClock.elapsedRealtime() < deadlineMs && (podActiveMasks[address] ?: 0) != 0) {
            delay(100L)
        }
    }

    /** Disconnects [gatt] and, through the link-closed cleanup, holds the pod's rediscovery for [holdMs]. */
    private fun release(address: String, gatt: BluetoothGatt, holdMs: Long) {
        pendingReleaseHoldMs[address] = holdMs
        forceDisconnect(address, gatt)
    }

    private fun forceDisconnect(address: String, gatt: BluetoothGatt) {
        gatt.disconnect()
        // onConnectionStateChange(STATE_DISCONNECTED) finishes the cleanup; cover a stack that never reports it.
        scope.launch {
            delay(PodKeepAlivePolicy.DISCONNECT_CALLBACK_TIMEOUT_MS)
            if (activeGatts[address] === gatt) {
                DiagnosticLogger.warn(LogCategory.BLE, "No disconnect callback for $address; closing its GATT client")
                onPodLinkClosed(address, gatt)
            }
        }
    }

    private fun onPodLinkClosed(address: String, gatt: BluetoothGatt?) {
        gatt?.close()
        if (gatt != null && !activeGatts.remove(address, gatt)) return
        fourArrowWatchdogs.remove(address)?.cancel()
        rightPodIdleWatchdogs.remove(address)?.cancel()
        connectedPods.remove(address)
        podActiveMasks.remove(address)
        if (!refreshingPods.containsKey(address)) {
            _podBattery.update { it - address }
            _sharedPodBattery.value = _podBattery.value
        }
        pendingCccdWrites.remove(address)
        subscribedNotifyChars.remove(address)
        rideOnRetried.remove(address)
        lastPacketAtMs.remove(address)
        lastButtonAtMs.remove(address)
        fourArrowSessions.remove(address)
        val holdMs = pendingReleaseHoldMs.remove(address) ?: 0L
        if (PodKeepAlivePolicy.manages(podTypes[address])) {
            // Its next advertisement is not a return. Give the link a moment to settle, or a released
            // pod time to switch off (~1 minute) or to pair with Zwift, before connecting it again.
            val now = SystemClock.elapsedRealtime()
            advertLastMs.remove(address)
            reconnectGates[address] = if (holdMs > 0L) {
                ReconnectGate(now + holdMs, untilBack = true)
            } else {
                ReconnectGate(now + PodKeepAlivePolicy.RECONNECT_SETTLE_MS, untilBack = false)
            }
        }
        val remainingMask = podActiveMasks.values.fold(0) { acc, mask -> acc or mask }
        activeHoldButtons.removeAll { (remainingMask and it.bitmask) == 0 }
        gestureEngine.clearDisconnectedButtons(remainingMask)
        updatePressedButtonsFlow(remainingMask)
        updateConnectionState()
    }

    override fun disconnect() {
        fourArrowWatchdogs.values.forEach { it.cancel() }
        fourArrowWatchdogs.clear()
        rightPodIdleWatchdogs.values.forEach { it.cancel() }
        rightPodIdleWatchdogs.clear()
        _controllerNotice.value = null
        tickerJob?.cancel()
        tickerJob = null
        if (isScanning) {
            if (bluetoothAdapter?.isEnabled == true) {
                try {
                    bluetoothAdapter.bluetoothLeScanner?.stopScan(scanCallback)
                } catch (_: SecurityException) {
                } catch (_: Exception) {
                }
            }
            isScanning = false
        }
        val clients = synchronized(gattLock) {
            val live = activeGatts.values.toList()
            activeGatts.clear()
            pendingConnects.clear()
            live
        }
        clients.forEach {
            try {
                it.disconnect()
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            }
            try {
                it.close()
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            }
        }
        connectedPods.clear()
        podActiveMasks.clear()
        pendingCccdWrites.clear()
        subscribedNotifyChars.clear()
        rideOnRetried.clear()
        lastPacketAtMs.clear()
        lastButtonAtMs.clear()
        refreshingPods.values.forEach { it.cancel() }
        refreshingPods.clear()
        activeHoldButtons.clear()
        fourArrowSessions.clear()
        advertLastMs.clear()
        pendingReleaseHoldMs.clear()
        reconnectGates.clear()
        podTypes.clear()
        _podBattery.value = emptyMap()
        _sharedPodBattery.value = emptyMap()
        _pressedButtons.value = emptySet()
        gestureEngine.reset()
        _connectionState.value = BleConnectionState.DISCONNECTED
    }
}
