package com.ringly.app.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Persistent BLE GATT client for the SR116 (JiangYun) smart ring.
 * Handles auto-discovery from bonded devices + BLE scan, CCCD notify setup,
 * serialized write queue, 2s keepalive heartbeat, and automatic reconnect.
 */
@SuppressLint("MissingPermission")
class Sr116BleManager(
    private val context: Context,
    private val listener: Listener,
) {
    interface Listener {
        fun onConnectionChanged(connected: Boolean, deviceName: String?, address: String?, detail: String)
        fun onPacket(packet: Sr116Protocol.Packet)
        fun onRawLog(direction: String, hex: String)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = bluetoothManager.adapter

    private var gatt: BluetoothGatt? = null
    private var connectedDevice: BluetoothDevice? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var batteryChar: BluetoothGattCharacteristic? = null

    private val writeQueue = ConcurrentLinkedQueue<ByteArray>()
    private var drainingQueue = false
    private var writeInFlight = false
    private var writeRetryCount = 0
    @Volatile private var manualDisconnect = false
    @Volatile private var connected = false
    @Volatile private var lastRxAtMs = 0L
    private var targetAddress: String? = null
    private var targetName: String? = null
    private var scanning = false

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (!connected || writeChar == null) return
            val dev = connectedDevice
            val gattState = dev?.let {
                runCatching { bluetoothManager.getConnectionState(it, BluetoothProfile.GATT) }.getOrDefault(BluetoothProfile.STATE_DISCONNECTED)
            } ?: BluetoothProfile.STATE_DISCONNECTED
            if (gattState != BluetoothProfile.STATE_CONNECTED) {
                Log.i(TAG, "GATT link no longer connected (state=$gattState) — dropping immediately")
                handleUnexpectedLinkLoss("Disconnected", allowAutoReconnect = false)
                return
            }
            val now = System.currentTimeMillis()
            val silentMs = if (lastRxAtMs > 0L) now - lastRxAtMs else 0L
            if (silentMs > DEAD_LINK_SILENCE_MS) {
                Log.w(TAG, "BLE link silent for ${silentMs}ms — treating SR116 as disconnected")
                handleUnexpectedLinkLoss("Disconnected", allowAutoReconnect = false)
                return
            }
            if (silentMs > RSSI_PROBE_SILENCE_MS) {
                runCatching { gatt?.readRemoteRssi() }
            }
            enqueueCommand(Sr116Protocol.cmdHeartbeat(), silent = true)
            handler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    private val queueDrainRunnable = object : Runnable {
        override fun run() {
            writeInFlight = false
            drainCommandQueue()
        }
    }

    private val reconnectRunnable = Runnable {
        if (!manualDisconnect && !connected) {
            Log.i(TAG, "Auto-reconnecting to SR116...")
            connectBestRing(targetAddress)
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device ?: return
            val name = dev.name ?: result.scanRecord?.deviceName ?: return
            if (isMatchingRing(name, dev.address)) {
                stopScan()
                connectDevice(dev)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            listener.onConnectionChanged(false, targetName, targetAddress, "BLE scan failed ($errorCode)")
        }
    }

    fun isConnected(): Boolean = connected

    fun requestHighPriority() {
        handler.post {
            runCatching { gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
        }
    }

    fun getDeviceName(): String? = targetName
    fun getDeviceAddress(): String? = targetAddress

    fun connectBestRing(savedAddress: String? = null) {
        manualDisconnect = false
        handler.removeCallbacks(reconnectRunnable)
        val bt = adapter
        if (bt == null || !bt.isEnabled) {
            listener.onConnectionChanged(false, targetName, targetAddress, "Bluetooth is off")
            return
        }

        // 1. Prefer saved MAC or bonded SR116 device immediately (zero scan delay).
        val bonded = runCatching { bt.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        val match = bonded.firstOrNull { !savedAddress.isNullOrBlank() && it.address.equals(savedAddress, true) }
            ?: bonded.firstOrNull { isMatchingRing(it.name, it.address) }

        if (match != null) {
            connectDevice(match)
            return
        }

        if (!savedAddress.isNullOrBlank()) {
            val remote = runCatching { bt.getRemoteDevice(savedAddress) }.getOrNull()
            if (remote != null) {
                connectDevice(remote)
                return
            }
        }

        // 2. Fallback to active BLE scan for SR116-*.
        startScan()
    }

    private fun startScan() {
        val scanner = adapter?.bluetoothLeScanner ?: return
        if (scanning) return
        scanning = true
        listener.onConnectionChanged(false, null, null, "Scanning for SR116 ring...")
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanner.startScan(null, settings, scanCallback)
        handler.postDelayed({
            if (scanning) {
                stopScan()
                listener.onConnectionChanged(false, null, null, "SR116 not found (ensure paired or nearby)")
            }
        }, 12_000)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
    }

    private fun connectDevice(device: BluetoothDevice) {
        closeGattInternal()
        connectedDevice = device
        targetAddress = device.address
        targetName = device.name ?: "SR116"
        listener.onConnectionChanged(false, targetName, targetAddress, "Connecting to $targetName...")
        Log.i(TAG, "Connecting GATT to $targetName (${device.address})")
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    /**
     * Called immediately when Android reports Bluetooth ACL disconnect or HID host disconnect for our ring
     * (e.g. user tapped Disconnect in Android Bluetooth settings or ring went out of range).
     * Closes GATT immediately and avoids reconnecting behind the user's back until ACL/user reconnects.
     */
    fun onOsRingDisconnected(reason: String = "Disconnected") {
        handler.post {
            if (!connected && gatt == null && !scanning) return@post
            stopScan()
            handler.removeCallbacks(reconnectRunnable)
            handleUnexpectedLinkLoss(reason, allowAutoReconnect = false)
        }
    }

    /** Temporarily drops GATT (without clearing saved MAC) so SR116 resumes BLE advertising for CompanionDeviceManager. */
    fun pauseForCompanionBind() {
        handler.post {
            manualDisconnect = true
            stopScan()
            handler.removeCallbacksAndMessages(null)
            writeQueue.clear()
            drainingQueue = false
            writeInFlight = false
            connected = false
            closeGattInternal()
            listener.onConnectionChanged(false, targetName, targetAddress, "Binding companion ring...")
        }
    }

    fun disconnect(permanent: Boolean = true) {
        manualDisconnect = permanent
        stopScan()
        handler.removeCallbacksAndMessages(null)
        writeQueue.clear()
        drainingQueue = false
        writeInFlight = false
        connected = false
        closeGattInternal()
        listener.onConnectionChanged(false, targetName, targetAddress, if (permanent) "Disconnected" else "Reconnecting...")
    }

    private fun closeGattInternal() {
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        connectedDevice = null
        writeChar = null
        notifyChar = null
        batteryChar = null
        lastRxAtMs = 0L
    }

    fun enqueueCommand(cmd: ByteArray, silent: Boolean = false): Boolean {
        if (!connected || gatt == null || writeChar == null) return false
        if (!silent) listener.onRawLog("TX", Sr116Protocol.toHex(cmd))
        // Serialize all queue state on MainLooper so Binder-thread onPacket calls cannot race drainingQueue.
        handler.post {
            if (!connected || gatt == null || writeChar == null) return@post
            writeQueue.offer(cmd)
            if (!drainingQueue) {
                drainingQueue = true
                drainCommandQueue()
            }
        }
        return true
    }

    /** Urgent writes (like start/stop ring mic on button press) jump straight ahead. */
    fun sendImmediate(cmd: ByteArray): Boolean {
        val g = gatt ?: return false
        val ch = writeChar ?: return false
        listener.onRawLog("TX!", Sr116Protocol.toHex(cmd))
        return performWrite(g, ch, cmd)
    }

    private fun drainCommandQueue() {
        if (writeInFlight) return
        val next = writeQueue.peek()
        val g = gatt
        val ch = writeChar
        if (next == null || g == null || ch == null || !connected) {
            drainingQueue = false
            writeRetryCount = 0
            return
        }
        if (performWrite(g, ch, next)) {
            writeQueue.poll()
            writeRetryCount = 0
            writeInFlight = true
            // Safety watchdog if Android omits onCharacteristicWrite on WRITE_NO_RESPONSE.
            handler.removeCallbacks(queueDrainRunnable)
            handler.postDelayed(queueDrainRunnable, 320L)
        } else {
            writeRetryCount += 1
            if (writeRetryCount > 6) {
                Log.w(TAG, "Dropping failed BLE write after 6 retries: ${Sr116Protocol.toHex(next)}")
                writeQueue.poll()
                writeRetryCount = 0
            }
            handler.removeCallbacks(queueDrainRunnable)
            handler.postDelayed(queueDrainRunnable, 160L)
        }
    }

    @Suppress("DEPRECATION")
    private fun performWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, payload: ByteArray): Boolean {
        return try {
            val writeType =
                if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                }
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(ch, payload, writeType) == 0
            } else {
                ch.writeType = writeType
                ch.value = payload
                g.writeCharacteristic(ch)
            }
        } catch (t: Throwable) {
            // Guards against DeadObjectException when Android Bluetooth stack restarts or toggles off.
            Log.w(TAG, "BLE write threw ${t.javaClass.simpleName}: ${t.message}")
            handleUnexpectedLinkLoss("Bluetooth stack reset (${t.javaClass.simpleName})")
            false
        }
    }

    private fun handleUnexpectedLinkLoss(reason: String, allowAutoReconnect: Boolean = true) {
        connected = false
        handler.removeCallbacks(heartbeatRunnable)
        writeQueue.clear()
        drainingQueue = false
        writeInFlight = false
        closeGattInternal()
        listener.onConnectionChanged(false, targetName, targetAddress, reason)
        if (allowAutoReconnect && !manualDisconnect) {
            handler.removeCallbacks(reconnectRunnable)
            handler.postDelayed(reconnectRunnable, 5_000L)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            Log.i(TAG, "onConnectionStateChange status=$status newState=$newState")
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                handler.post {
                    g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                    listener.onConnectionChanged(false, targetName, targetAddress, "Discovering GATT services...")
                    g.requestMtu(512)
                }
            } else {
                // Status 19 (remote disconnect) or 22 (local host disconnect) -> wait for OS ACL reconnect / user Connect.
                val shouldRetry = status != 19 && status != 22 && status != 0
                handleUnexpectedLinkLoss("Disconnected (status=$status)", allowAutoReconnect = shouldRetry)
            }
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                lastRxAtMs = System.currentTimeMillis()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            Log.i(TAG, "MTU negotiated: $mtu (status=$status)")
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                listener.onConnectionChanged(false, targetName, targetAddress, "Service discovery failed ($status)")
                return
            }
            var tx: BluetoothGattCharacteristic? = null
            var rx: BluetoothGattCharacteristic? = null
            var bat: BluetoothGattCharacteristic? = null

            for (svc in g.services) {
                val svcUuid = svc.uuid.toString().uppercase()
                if (svcUuid.contains(Sr116Protocol.SERVICE_UUID_HINT)) {
                    for (ch in svc.characteristics) {
                        val u = ch.uuid.toString().uppercase()
                        if (u.contains(Sr116Protocol.WRITE_CHAR_HINT)) tx = ch
                        if (u.contains(Sr116Protocol.NOTIFY_CHAR_HINT)) rx = ch
                    }
                } else if (svcUuid.contains(Sr116Protocol.BATTERY_SERVICE_HINT)) {
                    for (ch in svc.characteristics) {
                        if (ch.uuid.toString().uppercase().contains(Sr116Protocol.BATTERY_CHAR_HINT)) bat = ch
                    }
                }
            }

            if (tx == null || rx == null) {
                listener.onConnectionChanged(false, targetName, targetAddress, "SR116 56FF/33F3/33F4 GATT not found")
                return
            }

            writeChar = tx
            notifyChar = rx
            batteryChar = bat

            enableNotifications(g, rx)
        }

        @Suppress("DEPRECATION")
        private fun enableNotifications(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            val ok = runCatching {
                g.setCharacteristicNotification(ch, true)
                val cccd = ch.getDescriptor(CCCD_UUID) ?: ch.descriptors.firstOrNull()
                if (cccd == null) {
                    onRingReady()
                    return
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == 0
                } else {
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    g.writeDescriptor(cccd)
                }
            }.getOrDefault(false)
            if (!ok) {
                handler.postDelayed({
                    if (gatt === g) enableNotifications(g, ch)
                }, 500L)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.characteristic.uuid.toString().uppercase().contains(Sr116Protocol.NOTIFY_CHAR_HINT)) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    onRingReady()
                } else {
                    handler.postDelayed({ notifyChar?.let { enableNotifications(g, it) } }, 500L)
                }
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            handler.post {
                writeInFlight = false
                handler.removeCallbacks(queueDrainRunnable)
                if (writeQueue.isNotEmpty()) {
                    handler.postDelayed(queueDrainRunnable, 60L)
                } else {
                    drainingQueue = false
                }
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            handleIncoming(characteristic, value)
        }

        @Deprecated("Android < 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            handleIncoming(characteristic, characteristic.value ?: return)
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                lastRxAtMs = System.currentTimeMillis()
            }
            if (status == BluetoothGatt.GATT_SUCCESS &&
                characteristic.uuid.toString().uppercase().contains(Sr116Protocol.BATTERY_CHAR_HINT) &&
                value.isNotEmpty()
            ) {
                val pct = value[0].toInt() and 0xFF
                listener.onPacket(Sr116Protocol.Packet.Battery(pct.coerceIn(0, 100), false))
            }
        }
    }

    private fun onRingReady() {
        connected = true
        lastRxAtMs = System.currentTimeMillis()
        listener.onConnectionChanged(true, targetName, targetAddress, "Connected to $targetName")

        // Standard JiangYun post-connect init sequence verified from CardManager2/f97.
        handler.postDelayed({
            enqueueCommand(Sr116Protocol.cmdSetTime())
            enqueueCommand(Sr116Protocol.cmdSetAppInfo())
            enqueueCommand(Sr116Protocol.cmdGetDeviceInfo())
            enqueueCommand(Sr116Protocol.cmdGetBattery())
            enqueueCommand(Sr116Protocol.cmdQueryFeatures())
            enqueueCommand(Sr116Protocol.cmdGetCurrentSteps())
            enqueueCommand(Sr116Protocol.cmdQueryShortVideoControl())
            enqueueCommand(Sr116Protocol.cmdQueryOfflineAudioCount())
            handler.removeCallbacks(heartbeatRunnable)
            handler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
        }, 400L)
    }

    private fun handleIncoming(ch: BluetoothGattCharacteristic, value: ByteArray) {
        val uuid = ch.uuid.toString().uppercase()
        if (!uuid.contains(Sr116Protocol.NOTIFY_CHAR_HINT)) return
        lastRxAtMs = System.currentTimeMillis()
        val packet = Sr116Protocol.parsePacket(value) ?: return
        // Avoid spamming logs with high-rate audio packets.
        if (packet !is Sr116Protocol.Packet.AudioData) {
            listener.onRawLog("RX", Sr116Protocol.toHex(value))
        }
        listener.onPacket(packet)
    }

    private fun isMatchingRing(name: String?, address: String?): Boolean {
        val n = name?.uppercase() ?: ""
        return n.startsWith("SR116") || n.startsWith("R-") || n.contains("RING") ||
            (targetAddress != null && address.equals(targetAddress, true))
    }

    companion object {
        private const val TAG = "Sr116BleManager"
        private const val HEARTBEAT_INTERVAL_MS = 2000L
        private const val RSSI_PROBE_SILENCE_MS = 4500L
        private const val DEAD_LINK_SILENCE_MS = 9000L
        private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
