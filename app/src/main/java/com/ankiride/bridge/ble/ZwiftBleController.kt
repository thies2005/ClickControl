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
import kotlinx.coroutines.flow.asStateFlow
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

        const val ZWIFT_MANUFACTURER_ID = 0x094A
        const val DEVICE_ID_RIGHT_POD: Byte = 0x07
        const val DEVICE_ID_LEFT_POD: Byte = 0x08
        const val DEVICE_ID_CLICK: Byte = 0x09
        const val DEVICE_ID_CLICK_V2_RIGHT: Byte = 0x0A
        const val DEVICE_ID_RIDE_LEFT: Byte = 0x0B

        val RIDE_ON_HANDSHAKE = byteArrayOf(0x52, 0x69, 0x64, 0x65, 0x4F, 0x6E) // "RideOn"

        private val _discoveredAddresses = MutableStateFlow<List<String>>(emptyList())
        val discoveredAddresses: StateFlow<List<String>> = _discoveredAddresses.asStateFlow()

        private val _lastRightMac = MutableStateFlow<String?>(null)
        val lastRightMac: StateFlow<String?> = _lastRightMac.asStateFlow()

        private val _lastLeftMac = MutableStateFlow<String?>(null)
        val lastLeftMac: StateFlow<String?> = _lastLeftMac.asStateFlow()

        private val _pressedButtons = MutableStateFlow<Set<ClickButton>>(emptySet())
        val pressedButtons: StateFlow<Set<ClickButton>> = _pressedButtons.asStateFlow()
    }

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter

    private val _connectionState = MutableStateFlow(BleConnectionState.DISCONNECTED)
    override val connectionState: StateFlow<BleConnectionState> = _connectionState

    private val _gestureEvents = MutableSharedFlow<ButtonGestureEvent>(extraBufferCapacity = 64)
    override val gestureEvents: SharedFlow<ButtonGestureEvent> = _gestureEvents

    private val gestureEngine = ZwiftGestureEngine(
        isRepeatEnabled = { button -> PresetStore.isRepeatEnabled(currentConfig, button) },
        onRepeatReleased = { button -> com.ankiride.bridge.service.AndroidGenericInputDispatcher.cancelPendingRepeats(button.canonicalButton) }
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
    private val reconnectNotBeforeMs = ConcurrentHashMap<String, Long>() // address -> earliest elapsedRealtime() a rediscovery may connect
    private val pendingCccdWrites = ConcurrentHashMap<String, ArrayDeque<Pair<BluetoothGattCharacteristic, ByteArray>>>()
    private val subscribedNotifyChars = ConcurrentHashMap<String, MutableSet<UUID>>()
    private val rideOnRetried = ConcurrentHashMap<String, Boolean>()

    private class PodWatchdog(val address: String, val job: Job)

    @Volatile
    private var leftPodWatchdog: PodWatchdog? = null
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
            // A pod that just disconnected gets time to finish its own link teardown before we connect again.
            val notBefore = reconnectNotBeforeMs[address]
            if (notBefore != null && SystemClock.elapsedRealtime() < notBefore) return

            // Single-controller modes connect at most one pod so any second controller stays free.
            if (currentConfig.podAssignment.isSingleControllerMode && hasLiveOrPendingClient()) {
                return
            }

            val mfgData = result.scanRecord?.getManufacturerSpecificData(ZWIFT_MANUFACTURER_ID)
            val podType = if (mfgData != null && mfgData.isNotEmpty()) mfgData[0] else null
            val side = PodSelectionPolicy.sideFor(address, podType, currentConfig) ?: return
            if (podType != null) podTypes[address] = podType else podTypes.remove(address)
            val isLeftPod = side == PodSelectionPolicy.Side.LEFT
            val podLabel = when (podType) {
                DEVICE_ID_RIGHT_POD -> "RightPod(0x07)"
                DEVICE_ID_LEFT_POD -> "LeftPod(0x08)"
                DEVICE_ID_CLICK -> "Click(0x09)"
                DEVICE_ID_CLICK_V2_RIGHT -> "ClickV2Right(0x0A)"
                DEVICE_ID_RIDE_LEFT -> "Click4Way(0x0B)"
                null -> "ZwiftPod"
                else -> "Pod(0x%02X)".format(podType)
            }

            DiagnosticLogger.info(
                LogCategory.BLE,
                "Discovered Zwift controller: name=${device.name ?: "Zwift Click"}, mac=$address, pod=$podLabel, rssi=${result.rssi}dBm"
            )
            connectToDevice(device, isLeftPod, podType)
        }

        override fun onScanFailed(errorCode: Int) {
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
        currentConfig = config
        if (presetChanged) {
            gestureEngine.reset()
            com.ankiride.bridge.service.AndroidGenericInputDispatcher.cancelPendingRepeats(null)
        }
        if (ownershipChanged && isScanning) {
            disconnect()
            startScanAndConnect(config)
        }
    }

    override fun startScanAndConnect(config: AppConfiguration) {
        currentConfig = config
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            DiagnosticLogger.error(LogCategory.BLE, "Bluetooth is turned off — enable Bluetooth on your phone to connect your controller")
            _connectionState.value = BleConnectionState.ERROR
            return
        }

        val scanner = bluetoothAdapter.bluetoothLeScanner ?: run {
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
        reconnectNotBeforeMs.clear()
        startTicker()
        scanner.startScan(filters, settings, scanCallback)
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(25L)
                if (podActiveMasks.values.any { it != 0 }) {
                    val combinedMask = podActiveMasks.values.fold(0) { acc, m -> acc or m }
                    val combinedMap = EnumMap<ClickButton, Boolean>(ClickButton::class.java)
                    ClickButton.entries.forEach { button ->
                        combinedMap[button] = (combinedMask and button.bitmask) != 0
                    }
                    gestureEngine.processButtonStates(combinedMap, System.currentTimeMillis())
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
        _connectionState.value = BleConnectionState.CONNECTING
        DiagnosticLogger.info(LogCategory.BLE, "Connecting GATT to $address...")
        val callback = createGattCallback(device, isLeftPod, podType, attempt)
        val gatt = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(context, false, callback)
            }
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
        val count = connectedPods.size
        val nextState = when {
            count >= 2 -> BleConnectionState.CONNECTED_BOTH_PODS
            count == 1 -> if (connectedPods.values.firstOrNull() == true) {
                BleConnectionState.CONNECTED_LEFT_ONLY
            } else {
                BleConnectionState.CONNECTED_RIGHT_ONLY
            }
            activeGatts.isEmpty() -> BleConnectionState.DISCONNECTED
            else -> BleConnectionState.CONNECTING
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
                _connectionState.value = BleConnectionState.HANDSHAKING
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                DiagnosticLogger.warn(LogCategory.BLE, "GATT disconnected from ${device.address} (status=$status)")
                onPodLinkClosed(device.address, gatt)
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
            if (gatt == null || !isLiveClient(device.address, attempt, gatt)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                _connectionState.value = BleConnectionState.ERROR
                return
            }
            val service = gatt.getService(ZWIFT_FC82_SERVICE_UUID)
                ?: gatt.getService(ZWIFT_LEGACY_SERVICE_UUID)
                ?: run {
                    DiagnosticLogger.error(LogCategory.BLE, "Zwift GATT service missing on ${device.address}")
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
                ?: return
            processNextCccdOrHandshake(gatt, service, device.address)
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt?, characteristic: BluetoothGattCharacteristic?, status: Int) {
            if (!isLiveClient(device.address, attempt, gatt)) return
            if (characteristic?.uuid != CONTROL_POINT_CHAR_UUID) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                connectedPods[device.address] = isLeftPod
                if (isLeftPod) _lastLeftMac.value = device.address
                else _lastRightMac.value = device.address
                DiagnosticLogger.info(LogCategory.BLE, "'RideOn' handshake complete on ${device.address}")
                updateConnectionState()
                if (PodKeepAlivePolicy.manages(podType)) {
                    scheduleLeftPodWatchdog(device)
                }
            } else if (gatt != null && rideOnRetried[device.address] != true) {
                rideOnRetried[device.address] = true
                val service = gatt.getService(ZWIFT_FC82_SERVICE_UUID)
                    ?: gatt.getService(ZWIFT_LEGACY_SERVICE_UUID)
                    ?: return
                DiagnosticLogger.warn(
                    LogCategory.BLE,
                    "'RideOn' write failed (status=$status) on ${device.address}; retrying with alternate write type"
                )
                writeRideOnHandshake(gatt, service, preferNoResponse = true)
            } else {
                DiagnosticLogger.error(LogCategory.BLE, "'RideOn' handshake failed (status=$status) on ${device.address}")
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
        lastPacketAtMs[address] = SystemClock.elapsedRealtime()
        if (charUuid == COMMAND_RESPONSE_CHAR_UUID) {
            val ascii = String(value, Charsets.UTF_8).replace(Regex("[^\\x20-\\x7E]"), ".")
            val hex = value.joinToString(" ") { "%02X".format(it) }
            DiagnosticLogger.info(LogCategory.BLE, "Command response on $address: '$ascii' [$hex]")
            return
        }
        val allowedChars = subscribedNotifyChars[address]
        if (charUuid != MEASUREMENT_CHAR_UUID && (allowedChars == null || charUuid !in allowedChars)) return

        val msgId = value[0]
        // Ignore periodic idle keep-alive heartbeats (0x15, 0x19)
        if (msgId == 0x15.toByte() || msgId == 0x19.toByte()) return

        val hex = value.joinToString(" ") { "%02X".format(it) }
        var parsedMask = ZwiftPacketParser.parseActiveButtonMask(value)
        if (parsedMask != null && currentConfig.podAssignment != PodAssignment.SINGLE_CONTROLLER && value[0] == ZwiftPacketParser.MSG_CLICK_V1_SHIFT) {
            parsedMask = when {
                isLeftPod && parsedMask == ClickButton.SHIFT_UP_RIGHT.bitmask -> ClickButton.SHIFT_UP_LEFT.bitmask
                !isLeftPod && parsedMask == ClickButton.SHIFT_DOWN_LEFT.bitmask -> ClickButton.SHIFT_DOWN_RIGHT.bitmask
                else -> parsedMask
            }
        }
        val mask = parsedMask?.let {
            PodSelectionPolicy.filterMask(it, if (isLeftPod) PodSelectionPolicy.Side.LEFT else PodSelectionPolicy.Side.RIGHT, currentConfig.podAssignment)
        }

        if (mask == null) {
            DiagnosticLogger.info(LogCategory.PACKET, "Non-0x23 packet from $address (msgId=0x${"%02X".format(msgId)}): [$hex]")
            return
        }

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
        val controlChar = service.getCharacteristic(CONTROL_POINT_CHAR_UUID) ?: return
        val supportsWrite = (controlChar.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
        val supportsNoResp = (controlChar.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        val writeType = when {
            preferNoResponse && supportsNoResp -> BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            supportsNoResp && !supportsWrite -> BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            else -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(controlChar, RIDE_ON_HANDSHAKE, writeType)
        } else {
            @Suppress("DEPRECATION")
            controlChar.writeType = writeType
            @Suppress("DEPRECATION")
            controlChar.value = RIDE_ON_HANDSHAKE
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(controlChar)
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
     * Never interrupts a working 4-Arrow session. The pod is only re-established once it has stopped
     * sending anything, and the running scanner then reconnects it exactly like a fresh discovery.
     */
    private fun scheduleLeftPodWatchdog(leftDevice: BluetoothDevice) {
        leftPodWatchdog?.job?.cancel()
        val address = leftDevice.address
        val thresholdMs = PodKeepAlivePolicy.silenceThresholdMs(currentConfig.leftPodAutoReconnectSec)
        lastPacketAtMs[address] = SystemClock.elapsedRealtime()
        if (thresholdMs <= 0L) {
            leftPodWatchdog = null
            DiagnosticLogger.info(LogCategory.BLE, "4-Arrow pod $address keep-alive check is off")
            return
        }
        DiagnosticLogger.info(
            LogCategory.BLE,
            "4-Arrow pod $address is only re-established if it falls silent for ${thresholdMs / 1000L}s"
        )
        leftPodWatchdog = PodWatchdog(
            address,
            scope.launch {
                while (isActive) {
                    val lastPacketAt = lastPacketAtMs[address] ?: return@launch
                    val now = SystemClock.elapsedRealtime()
                    if (!PodKeepAlivePolicy.isSilent(thresholdMs, lastPacketAt, now)) {
                        delay(thresholdMs - (now - lastPacketAt))
                        continue
                    }
                    val gatt = activeGatts[address] ?: return@launch
                    DiagnosticLogger.warn(
                        LogCategory.BLE,
                        "4-Arrow pod $address has been silent for ${thresholdMs / 1000L}s; re-establishing its session"
                    )
                    forceDisconnect(address, gatt)
                    return@launch
                }
            }
        )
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
        if (leftPodWatchdog?.address == address) {
            leftPodWatchdog?.job?.cancel()
            leftPodWatchdog = null
        }
        connectedPods.remove(address)
        podActiveMasks.remove(address)
        pendingCccdWrites.remove(address)
        subscribedNotifyChars.remove(address)
        rideOnRetried.remove(address)
        lastPacketAtMs.remove(address)
        if (PodKeepAlivePolicy.manages(podTypes[address])) {
            // Reconnecting within a few ms of the drop leaves the 4-Arrow pod handshake-able but mute.
            reconnectNotBeforeMs[address] = SystemClock.elapsedRealtime() + PodKeepAlivePolicy.RECONNECT_SETTLE_MS
        }
        val remainingMask = podActiveMasks.values.fold(0) { acc, mask -> acc or mask }
        gestureEngine.clearDisconnectedButtons(remainingMask)
        updatePressedButtonsFlow(remainingMask)
        updateConnectionState()
    }

    override fun disconnect() {
        leftPodWatchdog?.job?.cancel()
        leftPodWatchdog = null
        tickerJob?.cancel()
        tickerJob = null
        if (isScanning && bluetoothAdapter?.isEnabled == true) {
            bluetoothAdapter.bluetoothLeScanner?.stopScan(scanCallback)
            isScanning = false
        }
        val clients = synchronized(gattLock) {
            val live = activeGatts.values.toList()
            activeGatts.clear()
            pendingConnects.clear()
            live
        }
        clients.forEach {
            it.disconnect()
            it.close()
        }
        connectedPods.clear()
        podActiveMasks.clear()
        pendingCccdWrites.clear()
        subscribedNotifyChars.clear()
        rideOnRetried.clear()
        lastPacketAtMs.clear()
        reconnectNotBeforeMs.clear()
        podTypes.clear()
        _pressedButtons.value = emptySet()
        gestureEngine.reset()
        _connectionState.value = BleConnectionState.DISCONNECTED
    }
}
