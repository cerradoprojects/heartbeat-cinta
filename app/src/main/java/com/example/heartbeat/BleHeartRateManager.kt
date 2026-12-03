package com.example.heartbeat

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

class BleHeartRateManager(private val context: Context) {

    companion object {
        private const val TAG = "BleHR"
        val HR_SERVICE_UUID: UUID = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
        val HR_CHAR_UUID: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        val BATTERY_SERVICE_UUID: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        val BATTERY_CHAR_UUID: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")

        /** Below this the strap battery gets a warning of its own. */
        const val LOW_BATTERY_PERCENT = 30

        /** Reported while the strap has not told us its level yet, or exposes none. */
        const val BATTERY_UNKNOWN = -1

        /** A battery moves slowly; one read every few minutes is plenty. */
        private const val BATTERY_POLL_MS = 5 * 60 * 1000L

        /**
         * The stack takes one GATT operation at a time, so the first battery read waits for the
         * heart-rate subscription to land.
         */
        private const val BATTERY_FIRST_READ_MS = 1_500L

        /** An unexpected drop is tolerated for this long before the link is given up. */
        const val RECONNECT_GRACE_SECONDS = 120

        /**
         * Past the tolerance window, while [holdLink] says a session still needs the strap, the
         * GATT client is rebuilt this often — a client left retrying for minutes can go stale.
         */
        private const val HOLD_REARM_SECONDS = 30

        private const val SCAN_TIMEOUT_MS = 15_000L

        /**
         * Auto-connect waits this long after the scan starts before choosing, so a device higher
         * in the MRU list still wins when several known straps are in range at once.
         */
        private const val AUTO_CONNECT_DECISION_MS = 2_500L
    }

    data class BleDevice(val name: String, val address: String, val device: BluetoothDevice)

    enum class ConnectionState {
        DISCONNECTED,
        CONNECTING,
        CONNECTED,

        /** Link dropped on its own; inside the [RECONNECT_GRACE_SECONDS] tolerance window. */
        RECONNECTING
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val known = KnownDevices(context)

    private val _heartRate = MutableStateFlow(0)
    val heartRate: StateFlow<Int> = _heartRate

    /** Strap battery in percent, or [BATTERY_UNKNOWN] while it is not known. */
    private val _batteryPercent = MutableStateFlow(BATTERY_UNKNOWN)
    val batteryPercent: StateFlow<Int> = _batteryPercent

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState

    private val _discoveredDevices = MutableStateFlow<List<BleDevice>>(emptyList())
    val discoveredDevices: StateFlow<List<BleDevice>> = _discoveredDevices

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning

    /** Seconds left in the tolerance window while [ConnectionState.RECONNECTING]. */
    private val _reconnectSecondsLeft = MutableStateFlow(0)
    val reconnectSecondsLeft: StateFlow<Int> = _reconnectSecondsLeft

    private val _knownDevices = MutableStateFlow(known.all())
    val knownDevices: StateFlow<List<KnownDevices.Entry>> = _knownDevices

    private val _autoConnectEnabled = MutableStateFlow(known.autoConnectEnabled)
    val autoConnectEnabled: StateFlow<Boolean> = _autoConnectEnabled

    /** Fires when the tolerance window runs out — a running session should be closed. */
    private val _reconnectExpired = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val reconnectExpired: SharedFlow<Unit> = _reconnectExpired

    private var bluetoothGatt: BluetoothGatt? = null
    private var scanner: BluetoothLeScanner? = null

    /** Name of the device currently being connected to; the scan record is the only source. */
    private var connectingName: String? = null

    private var scanTimeoutJob: Job? = null
    private var autoConnectJob: Job? = null
    private var reconnectJob: Job? = null
    private var batteryJob: Job? = null

    /** True while the user asked for the disconnect — no tolerance window in that case. */
    private var userDisconnected = false

    /**
     * Asked once the tolerance window runs out: while it answers true (a session is recording)
     * the link is never given up, the stack just keeps looking for the strap.
     */
    var holdLink: () -> Boolean = { false }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val name = device.name ?: return
            val bleDevice = BleDevice(name, device.address, device)
            val current = _discoveredDevices.value
            if (current.none { it.address == bleDevice.address }) {
                _discoveredDevices.value = current + bleDevice
            }
            // The most recent device cannot be outranked, so take it without waiting for others.
            if (known.rankOf(bleDevice.address) == 0) autoConnectTo(bleDevice)
        }

        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "Scan failed: $errorCode")
            _isScanning.value = false
            scanTimeoutJob?.cancel()
            autoConnectJob?.cancel()
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    Log.d(TAG, "Connected to GATT")
                    reconnectJob?.cancel()
                    reconnectJob = null
                    _reconnectSecondsLeft.value = 0
                    _connectionState.value = ConnectionState.CONNECTED
                    connectingName?.let { rememberDevice(gatt.device.address, it) }
                    gatt.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    Log.d(TAG, "Disconnected from GATT (userDisconnected=$userDisconnected)")
                    _heartRate.value = 0
                    batteryJob?.cancel()
                    batteryJob = null
                    if (userDisconnected) {
                        closeGatt(gatt)
                        _connectionState.value = ConnectionState.DISCONNECTED
                    } else {
                        openReconnectWindow(gatt.device, rearm = true)
                    }
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                val service = gatt.getService(HR_SERVICE_UUID)
                val characteristic = service?.getCharacteristic(HR_CHAR_UUID)
                if (characteristic != null) {
                    gatt.setCharacteristicNotification(characteristic, true)
                    val descriptor = characteristic.getDescriptor(CCCD_UUID)
                    if (descriptor != null) {
                        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        gatt.writeDescriptor(descriptor)
                        Log.d(TAG, "Subscribed to HR notifications")
                    }
                } else {
                    Log.e(TAG, "HR characteristic not found")
                }
                startBatteryWatch(gatt)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val data = characteristic.value ?: return
            when (characteristic.uuid) {
                HR_CHAR_UUID -> if (data.isNotEmpty()) _heartRate.value = parseHeartRate(data)
                BATTERY_CHAR_UUID -> publishBattery(data)
            }
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            when (characteristic.uuid) {
                HR_CHAR_UUID -> _heartRate.value = parseHeartRate(value)
                BATTERY_CHAR_UUID -> publishBattery(value)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            if (characteristic.uuid != BATTERY_CHAR_UUID) return
            @Suppress("DEPRECATION")
            characteristic.value?.let { publishBattery(it) }
        }

        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            if (characteristic.uuid == BATTERY_CHAR_UUID) publishBattery(value)
        }
    }

    // --- Scanning ---

    @SuppressLint("MissingPermission")
    fun startScan() {
        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = bluetoothManager.adapter ?: return
        scanner = adapter.bluetoothLeScanner ?: return

        _discoveredDevices.value = emptyList()
        _isScanning.value = true

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(HR_SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        scanner?.startScan(listOf(filter), settings, scanCallback)

        scanTimeoutJob?.cancel()
        scanTimeoutJob = scope.launch {
            delay(SCAN_TIMEOUT_MS)
            stopScan()
        }

        autoConnectJob?.cancel()
        if (_autoConnectEnabled.value && known.all().isNotEmpty()) {
            autoConnectJob = scope.launch {
                delay(AUTO_CONNECT_DECISION_MS)
                bestKnownInRange()?.let { autoConnectTo(it) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        scanTimeoutJob?.cancel()
        scanTimeoutJob = null
        if (_isScanning.value) runCatching { scanner?.stopScan(scanCallback) }
        _isScanning.value = false
    }

    /** Whichever discovered device sits highest in the MRU list, or null if none is known. */
    private fun bestKnownInRange(): BleDevice? = _discoveredDevices.value
        .mapNotNull { device -> known.rankOf(device.address).takeIf { it >= 0 }?.to(device) }
        .minByOrNull { it.first }
        ?.second

    private fun autoConnectTo(device: BleDevice) {
        if (!_autoConnectEnabled.value) return
        if (_connectionState.value != ConnectionState.DISCONNECTED) return
        Log.d(TAG, "Auto-connecting to ${device.name}")
        connect(device)
    }

    // --- Connection ---

    @SuppressLint("MissingPermission")
    fun connect(device: BleDevice) {
        stopScan()
        autoConnectJob?.cancel()
        autoConnectJob = null
        closeGatt(bluetoothGatt)
        userDisconnected = false
        connectingName = device.name
        _connectionState.value = ConnectionState.CONNECTING
        bluetoothGatt = device.device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        userDisconnected = true
        val gatt = bluetoothGatt
        val wasReconnecting = _connectionState.value == ConnectionState.RECONNECTING
        reconnectJob?.cancel()
        reconnectJob = null
        _reconnectSecondsLeft.value = 0

        // A GATT that is already down never reports the state change, so close it directly.
        if (gatt != null && !wasReconnecting) {
            gatt.disconnect()
        } else {
            closeGatt(gatt)
            _heartRate.value = 0
            _connectionState.value = ConnectionState.DISCONNECTED
        }
    }

    /**
     * Picks a strap back up by its address alone, with no scan — used when the process comes
     * back after the system killed it mid-session. Goes straight into the tolerance window.
     */
    @SuppressLint("MissingPermission")
    fun resume(address: String, name: String) {
        if (_connectionState.value != ConnectionState.DISCONNECTED) return
        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = bluetoothManager.adapter ?: return
        val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull() ?: return
        Log.d(TAG, "Resuming link to $name")
        userDisconnected = false
        connectingName = name
        bluetoothGatt = runCatching {
            device.connectGatt(context, true, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }.getOrNull()
        openReconnectWindow(device, rearm = false)
    }

    /**
     * Keeps the GATT client alive and retrying for [RECONNECT_GRACE_SECONDS] so a brief radio
     * glitch does not cost the session. Gives the link up once the window runs out — unless
     * [holdLink] says a session is still recording, in which case it keeps looking for good.
     */
    @SuppressLint("MissingPermission")
    private fun openReconnectWindow(device: BluetoothDevice, rearm: Boolean) {
        if (reconnectJob?.isActive == true) return

        _connectionState.value = ConnectionState.RECONNECTING
        _reconnectSecondsLeft.value = RECONNECT_GRACE_SECONDS
        // Re-arms the same client; the stack keeps retrying in the background until it lands.
        if (rearm) runCatching { bluetoothGatt?.connect() }

        reconnectJob = scope.launch {
            for (secondsLeft in RECONNECT_GRACE_SECONDS - 1 downTo 0) {
                delay(1000)
                _reconnectSecondsLeft.value = secondsLeft
            }
            var sinceRearm = 0
            while (holdLink()) {
                delay(1000)
                if (++sinceRearm >= HOLD_REARM_SECONDS) {
                    sinceRearm = 0
                    rebuildGatt(device)
                }
            }
            Log.d(TAG, "Reconnect window expired")
            closeGatt(bluetoothGatt)
            _connectionState.value = ConnectionState.DISCONNECTED
            _reconnectExpired.tryEmit(Unit)
        }
    }

    /** Swaps a GATT client that has been retrying for a while for a fresh background one. */
    @SuppressLint("MissingPermission")
    private fun rebuildGatt(device: BluetoothDevice) {
        bluetoothGatt?.let { old -> runCatching { old.close() } }
        bluetoothGatt = runCatching {
            device.connectGatt(context, true, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt(gatt: BluetoothGatt?) {
        reconnectJob?.cancel()
        reconnectJob = null
        _reconnectSecondsLeft.value = 0
        batteryJob?.cancel()
        batteryJob = null
        _batteryPercent.value = BATTERY_UNKNOWN
        if (gatt == null) return
        runCatching { gatt.close() }
        if (gatt === bluetoothGatt) bluetoothGatt = null
    }

    // --- Strap battery ---

    /**
     * Reads the standard Battery Service (0x180F) right after connecting and then every few
     * minutes, and subscribes to its notifications when the strap offers them. A strap that
     * exposes no battery service simply keeps reporting [BATTERY_UNKNOWN].
     */
    @SuppressLint("MissingPermission")
    private fun startBatteryWatch(gatt: BluetoothGatt) {
        val characteristic = gatt.getService(BATTERY_SERVICE_UUID)
            ?.getCharacteristic(BATTERY_CHAR_UUID)
        if (characteristic == null) {
            Log.d(TAG, "Strap exposes no battery service")
            return
        }

        batteryJob?.cancel()
        batteryJob = scope.launch {
            delay(BATTERY_FIRST_READ_MS)
            var subscribed = false
            while (isActive) {
                runCatching { gatt.readCharacteristic(characteristic) }
                if (!subscribed && characteristic.supportsNotify()) {
                    delay(500)
                    subscribed = subscribeBattery(gatt, characteristic)
                }
                delay(BATTERY_POLL_MS)
            }
        }
    }

    private fun BluetoothGattCharacteristic.supportsNotify(): Boolean =
        (properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0

    @SuppressLint("MissingPermission")
    private fun subscribeBattery(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic
    ): Boolean {
        val descriptor = characteristic.getDescriptor(CCCD_UUID) ?: return false
        gatt.setCharacteristicNotification(characteristic, true)
        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        return runCatching { gatt.writeDescriptor(descriptor) }.getOrDefault(false)
    }

    private fun publishBattery(data: ByteArray) {
        if (data.isEmpty()) return
        val percent = data[0].toInt() and 0xFF
        if (percent in 0..100) _batteryPercent.value = percent
    }

    // --- Known devices ---

    private fun rememberDevice(address: String, name: String) {
        known.remember(address, name)
        _knownDevices.value = known.all()
    }

    fun forgetDevice(address: String) {
        known.forget(address)
        _knownDevices.value = known.all()
    }

    fun setAutoConnectEnabled(enabled: Boolean) {
        known.autoConnectEnabled = enabled
        _autoConnectEnabled.value = enabled
        if (!enabled) {
            autoConnectJob?.cancel()
            autoConnectJob = null
        }
    }

    /** Drops every pending job; call once the owner is gone. */
    fun release() {
        stopScan()
        userDisconnected = true
        closeGatt(bluetoothGatt)
        scope.cancel()
    }

    private fun parseHeartRate(data: ByteArray): Int {
        if (data.isEmpty()) return 0
        val flags = data[0].toInt()
        val is16Bit = (flags and 0x01) != 0
        return if (is16Bit && data.size >= 3) {
            (data[1].toInt() and 0xFF) or ((data[2].toInt() and 0xFF) shl 8)
        } else if (data.size >= 2) {
            data[1].toInt() and 0xFF
        } else {
            0
        }
    }
}
