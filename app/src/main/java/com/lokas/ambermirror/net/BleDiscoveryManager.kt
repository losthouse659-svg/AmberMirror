package com.lokas.ambermirror.net

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

@SuppressLint("MissingPermission")
class BleDiscoveryManager(
    private val context: Context,
    private val scope: CoroutineScope
) {
    companion object {
        private const val TAG = "BleDiscoveryManager"
    }

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? get() = bluetoothManager?.adapter

    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var gattServer: BluetoothGattServer? = null

    private val peersMap = ConcurrentHashMap<String, DiscoveredPeer>()
    private val gattQueryTimestamps = ConcurrentHashMap<String, Long>()

    private val _peers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    val peers: StateFlow<List<DiscoveredPeer>> = _peers.asStateFlow()

    private val _isBluetoothReady = MutableStateFlow(false)
    val isBluetoothReady: StateFlow<Boolean> = _isBluetoothReady.asStateFlow()

    @Volatile
    var isHostingLocal: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                refreshAdvertising()
            }
        }

    @Volatile
    var p2pIpOverride: String? = null
        set(value) {
            if (field != value) {
                field = value
                refreshAdvertising()
            }
        }

    @Volatile
    var p2pSsid: String? = null

    @Volatile
    var p2pPass: String? = null

    private var cleanupJob: Job? = null
    private var udpTxJob: Job? = null
    private var udpRxJob: Job? = null
    private var udpRxSocket: DatagramSocket? = null
    private var btReceiverRegistered = false
    @Volatile
    private var isAdvertising = false
    @Volatile
    private var isScanning = false
    private val gattInFlight = AtomicBoolean(false)

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                if (state == BluetoothAdapter.STATE_ON) {
                    start()
                } else if (state == BluetoothAdapter.STATE_OFF) {
                    _isBluetoothReady.value = false
                    stopBleOperationsOnly()
                }
            }
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            isAdvertising = true
            Log.d(TAG, "BLE Advertising started successfully")
        }

        override fun onStartFailure(errorCode: Int) {
            isAdvertising = (errorCode == ADVERTISE_FAILED_ALREADY_STARTED)
            Log.e(TAG, "BLE Advertising failed: $errorCode")
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val addr = device.address ?: return
            val record = result.scanRecord
            val recordName = record?.deviceName ?: safeDeviceName(device)

            // Parse compact IPv4 + hosting flag directly from ServiceData if present
            val svcData = record?.getServiceData(ParcelUuid(MirrorProtocol.BLE_SERVICE_UUID))
            var parsedIp: String? = null
            var parsedHosting: Boolean? = null
            if (svcData != null && svcData.size >= 5) {
                val b0 = svcData[0].toInt() and 0xFF
                val b1 = svcData[1].toInt() and 0xFF
                val b2 = svcData[2].toInt() and 0xFF
                val b3 = svcData[3].toInt() and 0xFF
                if (b0 != 0 || b1 != 0 || b2 != 0 || b3 != 0) {
                    parsedIp = "$b0.$b1.$b2.$b3"
                }
                parsedHosting = svcData[4].toInt() == 1
            }

            val existing = peersMap[addr]
            val peer = existing?.copy(
                rssi = result.rssi,
                lastSeenMs = System.currentTimeMillis(),
                displayName = recordName.ifBlank { existing.displayName },
                lanIp = parsedIp ?: existing.lanIp,
                isHosting = parsedHosting ?: existing.isHosting
            ) ?: DiscoveredPeer(
                bleAddress = addr,
                displayName = recordName.ifBlank { "Zařízení ${addr.takeLast(5)}" },
                rssi = result.rssi,
                lanIp = parsedIp,
                isHosting = parsedHosting ?: false
            )
            peersMap[addr] = peer
            publishPeers()

            val lastQuery = gattQueryTimestamps[addr] ?: 0L
            if (System.currentTimeMillis() - lastQuery > 5000L) {
                gattQueryTimestamps[addr] = System.currentTimeMillis()
                queryPeerGattInfo(device)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = (errorCode == SCAN_FAILED_ALREADY_STARTED)
            Log.e(TAG, "BLE Scan failed: $errorCode")
        }
    }

    fun start() {
        registerBtReceiverIfNeeded()
        startUdpDiscovery()

        val bt = adapter
        if (bt == null || !bt.isEnabled) {
            _isBluetoothReady.value = false
        } else {
            _isBluetoothReady.value = true
            startGattServer()
            startAdvertising(bt)
            startScanning(bt)
        }

        cleanupJob?.cancel()
        cleanupJob = scope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(3000)
                val now = System.currentTimeMillis()
                var changed = false
                peersMap.entries.removeIf {
                    val expired = now - it.value.lastSeenMs > 12_000L
                    if (expired) changed = true
                    expired
                }
                if (changed) publishPeers()
            }
        }
    }

    fun pauseForStream() {
        stopBleOperationsOnly()
        udpTxJob?.cancel()
    }

    fun resumeAfterStream() {
        start()
    }

    fun stop() {
        cleanupJob?.cancel()
        udpTxJob?.cancel()
        udpRxJob?.cancel()
        try {
            udpRxSocket?.close()
        } catch (_: Throwable) {
        }
        udpRxSocket = null
        stopBleOperationsOnly()
        if (btReceiverRegistered) {
            try {
                context.unregisterReceiver(btStateReceiver)
            } catch (_: Throwable) {
            }
            btReceiverRegistered = false
        }
    }

    private fun stopBleOperationsOnly() {
        isAdvertising = false
        isScanning = false
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Throwable) {
        }
        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Throwable) {
        }
        try {
            gattServer?.close()
        } catch (_: Throwable) {
        }
        gattServer = null
    }

    private fun refreshAdvertising() {
        val bt = adapter ?: return
        if (!bt.isEnabled) return
        isAdvertising = false
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Throwable) {
        }
        startAdvertising(bt)
    }

    private fun registerBtReceiverIfNeeded() {
        if (btReceiverRegistered) return
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(btStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(btStateReceiver, filter)
        }
        btReceiverRegistered = true
    }

    private fun startGattServer() {
        val mgr = bluetoothManager ?: return
        try {
            gattServer?.close()
            gattServer = mgr.openGattServer(context, object : BluetoothGattServerCallback() {
                override fun onCharacteristicReadRequest(
                    device: BluetoothDevice,
                    requestId: Int,
                    offset: Int,
                    characteristic: BluetoothGattCharacteristic
                ) {
                    if (characteristic.uuid == MirrorProtocol.BLE_CHAR_INFO_UUID) {
                        val payload = buildLocalInfoPayload().toByteArray(StandardCharsets.UTF_8)
                        val slice = if (offset < payload.size) {
                            payload.copyOfRange(offset, payload.size)
                        } else {
                            ByteArray(0)
                        }
                        gattServer?.sendResponse(
                            device,
                            requestId,
                            BluetoothGatt.GATT_SUCCESS,
                            offset,
                            slice
                        )
                    } else {
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                    }
                }
            })

            val service = BluetoothGattService(
                MirrorProtocol.BLE_SERVICE_UUID,
                BluetoothGattService.SERVICE_TYPE_PRIMARY
            )
            val infoChar = BluetoothGattCharacteristic(
                MirrorProtocol.BLE_CHAR_INFO_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
            )
            service.addCharacteristic(infoChar)
            gattServer?.addService(service)
        } catch (t: Throwable) {
            Log.e(TAG, "GATT server error", t)
        }
    }

    private fun startAdvertising(bt: BluetoothAdapter) {
        if (isAdvertising) return
        advertiser = bt.bluetoothLeAdvertiser ?: return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .build()

        // Primary packet: ONLY 128-bit Service UUID (18 bytes <= 31-byte limit).
        // Name + IP + hosting status are exchanged via GATT BLE_CHAR_INFO_UUID.
        val advertiseData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(MirrorProtocol.BLE_SERVICE_UUID))
            .build()

        try {
            isAdvertising = true
            advertiser?.startAdvertising(settings, advertiseData, advertiseCallback)
        } catch (t: Throwable) {
            isAdvertising = false
            Log.e(TAG, "Start advertising error", t)
        }
    }

    private fun startScanning(bt: BluetoothAdapter) {
        if (isScanning) return
        scanner = bt.bluetoothLeScanner ?: return
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(MirrorProtocol.BLE_SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            isScanning = true
            scanner?.startScan(listOf(filter), settings, scanCallback)
        } catch (t: Throwable) {
            isScanning = false
            Log.e(TAG, "Start scanning error", t)
        }
    }

    private fun queryPeerGattInfo(device: BluetoothDevice, retryOnError: Boolean = true) {
        if (!gattInFlight.compareAndSet(false, true)) return
        try {
            device.connectGatt(context, false, object : BluetoothGattCallback() {
                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                    Log.d(TAG, "GATT state=${newState} status=${status} addr=${device.address}")
                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        gatt.discoverServices()
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        gatt.close()
                        gattInFlight.set(false)
                        if (status != BluetoothGatt.GATT_SUCCESS && retryOnError) {
                            scope.launch {
                                delay(600)
                                queryPeerGattInfo(device, retryOnError = false)
                            }
                        }
                    }
                }

                override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        val svc = gatt.getService(MirrorProtocol.BLE_SERVICE_UUID)
                        val ch = svc?.getCharacteristic(MirrorProtocol.BLE_CHAR_INFO_UUID)
                        if (ch != null) {
                            gatt.readCharacteristic(ch)
                        } else {
                            Log.w(TAG, "GATT char not found on ${device.address}")
                            gatt.disconnect()
                        }
                    } else {
                        gatt.disconnect()
                    }
                }

                // Android 13+ (API 33+)
                override fun onCharacteristicRead(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray,
                    status: Int
                ) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        val raw = String(value, StandardCharsets.UTF_8)
                        Log.d(TAG, "GATT read(33+): $raw")
                        applyPeerPayload(device.address, raw)
                    }
                    gatt.disconnect()
                }

                // Android 12 and below
                @Deprecated("Deprecated in Java")
                override fun onCharacteristicRead(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int
                ) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        @Suppress("DEPRECATION")
                        val bytes = characteristic.value ?: ByteArray(0)
                        val raw = String(bytes, StandardCharsets.UTF_8)
                        Log.d(TAG, "GATT read(legacy): $raw")
                        applyPeerPayload(device.address, raw)
                    }
                    gatt.disconnect()
                }
            }, BluetoothDevice.TRANSPORT_LE)
        } catch (t: Throwable) {
            gattInFlight.set(false)
            Log.w(TAG, "GATT query failed for ${device.address}", t)
        }
    }

    private fun startUdpDiscovery() {
        if (udpRxJob?.isActive == true && udpTxJob?.isActive == true) return
        udpRxJob?.cancel()
        udpTxJob?.cancel()
        try {
            udpRxSocket?.close()
        } catch (_: Throwable) {
        }

        udpRxJob = scope.launch(Dispatchers.IO) {
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(48722))
                }
                udpRxSocket = sock
                val buf = ByteArray(1024)
                val packet = DatagramPacket(buf, buf.size)
                while (isActive) {
                    sock.receive(packet)
                    val msg = String(packet.data, 0, packet.length, StandardCharsets.UTF_8)
                    val senderIp = packet.address?.hostAddress ?: continue
                    val localIp = p2pIpOverride ?: getLocalIpv4Address()
                    if (senderIp == localIp) continue
                    if (msg.startsWith("AMBER|")) {
                        val payload = msg.removePrefix("AMBER|")
                        val parts = payload.split("|")
                        val name = parts.getOrNull(0)?.takeIf { it.isNotBlank() } ?: senderIp
                        val ip = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: senderIp
                        val hosting = parts.getOrNull(2) == "1"
                        val ssid = parts.getOrNull(3)?.takeIf { it.isNotBlank() }
                        val pass = parts.getOrNull(4)?.takeIf { it.isNotBlank() }

                        // Merge into existing BLE peer with same name or key by IP
                        val existingKey = peersMap.entries.firstOrNull {
                            it.value.lanIp == ip || it.value.displayName.equals(name, ignoreCase = true)
                        }?.key ?: "udp:$ip"

                        val current = peersMap[existingKey]
                        peersMap[existingKey] = (current ?: DiscoveredPeer(
                            bleAddress = existingKey,
                            displayName = name,
                            rssi = -35
                        )).copy(
                            displayName = name,
                            lanIp = ip,
                            isHosting = hosting,
                            p2pSsid = ssid ?: current?.p2pSsid,
                            p2pPass = pass ?: current?.p2pPass,
                            lastSeenMs = System.currentTimeMillis()
                        )
                        publishPeers()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "UDP RX stopped: ${t.message}")
            } finally {
                try {
                    sock?.close()
                } catch (_: Throwable) {
                }
            }
        }

        udpTxJob = scope.launch(Dispatchers.IO) {
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket().apply { broadcast = true }
                while (isActive) {
                    val data = ("AMBER|" + buildLocalInfoPayload()).toByteArray(StandardCharsets.UTF_8)
                    val targets = LinkedHashSet<InetAddress>()
                    try {
                        val interfaces = NetworkInterface.getNetworkInterfaces()
                        while (interfaces != null && interfaces.hasMoreElements()) {
                            val intf = interfaces.nextElement()
                            if (!intf.isUp || intf.isLoopback) continue
                            for (ia in intf.interfaceAddresses) {
                                val addr = ia.address
                                val bcast = ia.broadcast
                                if (addr is Inet4Address && !addr.isLoopbackAddress && bcast != null) {
                                    targets.add(bcast)
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    }
                    targets.add(InetAddress.getByName("192.168.49.255"))
                    targets.add(InetAddress.getByName("255.255.255.255"))

                    for (addr in targets) {
                        try {
                            sock.send(DatagramPacket(data, data.size, addr, 48722))
                        } catch (_: Throwable) {
                        }
                    }
                    delay(1000)
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    sock?.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun applyPeerPayload(bleAddress: String, raw: String) {
        val parts = raw.split("|")
        if (parts.isEmpty()) return
        val name = parts.getOrNull(0)?.takeIf { it.isNotBlank() }
        val ip = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
        val hosting = parts.getOrNull(2) == "1"
        val ssid = parts.getOrNull(3)?.takeIf { it.isNotBlank() }
        val pass = parts.getOrNull(4)?.takeIf { it.isNotBlank() }

        val current = peersMap[bleAddress] ?: return
        peersMap[bleAddress] = current.copy(
            displayName = name ?: current.displayName,
            lanIp = ip ?: current.lanIp,
            isHosting = hosting,
            p2pSsid = ssid ?: current.p2pSsid,
            p2pPass = pass ?: current.p2pPass,
            lastSeenMs = System.currentTimeMillis()
        )
        publishPeers()
    }

    private fun buildCompactServiceData(): ByteArray {
        val ipStr = p2pIpOverride ?: getLocalIpv4Address() ?: "0.0.0.0"
        val parts = ipStr.split(".")
        val out = ByteArray(5)
        if (parts.size == 4) {
            for (i in 0 until 4) {
                out[i] = (parts[i].toIntOrNull() ?: 0).toByte()
            }
        }
        out[4] = if (isHostingLocal) 1 else 0
        return out
    }

    private fun buildLocalInfoPayload(): String {
        val model = Build.MODEL ?: "Android"
        val ip = p2pIpOverride ?: getLocalIpv4Address() ?: ""
        val hosting = if (isHostingLocal) "1" else "0"
        val ssid = p2pSsid ?: ""
        val pass = p2pPass ?: ""
        return "$model|$ip|$hosting|$ssid|$pass"
    }

    private fun safeDeviceName(device: BluetoothDevice): String {
        return try {
            device.name ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    private fun publishPeers() {
        _peers.value = peersMap.values.sortedByDescending { it.rssi }
    }

    fun isUsbNetworkActive(): Boolean {
        return getUsbIpv4Address() != null
    }

    fun getUsbIpv4Address(): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                val n = intf.name.lowercase()
                if (n.contains("rndis") || n.contains("usb") || n.contains("ncm") || n.contains("eth")) {
                    val addrs = intf.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            return addr.hostAddress
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return null
    }

    fun getLocalIpv4Address(): String? {
        getUsbIpv4Address()?.let { return it }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallbackIp: String? = null
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                val addrs = intf.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("192.168.49.")) return ip
                        if (fallbackIp == null) fallbackIp = ip
                    }
                }
            }
            return fallbackIp
        } catch (_: Throwable) {
            return null
        }
    }
}
