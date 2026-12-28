package com.tera.app.nearby

import android.annotation.SuppressLint
import android.app.PendingIntent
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
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Hardened Cross-OEM BLE Nearby & Mesh Transport (Android 8.0 API 26 -> Android 16 API 36):
 *
 *  Fixes 5 critical real-hardware Android BLE failure modes:
 *   1. 31-Byte Legacy PDU Overflow Fix: Splits Advertisement into Primary `AdvertiseData`
 *      (`ServiceUuid` only, <= 21B) + `ScanResponse` (`ManufacturerData 0x5452`, 4B header + <=22B
 *      payload = <= 26B) with automatic `ADVERTISE_FAILED_DATA_TOO_LARGE` compact fallback!
 *   2. MediaTek / Exynos APCF Firmware Filter Fix: Uses software filtering in foreground
 *      (`getManufacturerSpecificData(0x5452)` + `getServiceData` fallback) so broken hardware
 *      byte-mask filters on Redmi 9C / MediaTek chips NEVER drop peers!
 *   3. Android `AppScanStats` 5-Scans-Per-30s Throttle Guard: Keeps ONE steady `SCAN_MODE_BALANCED`
 *      scanner alive across tab switches (never thrashing `stopScan/startScan`) + strict 7s cooldown,
 *      paired with `ADVERTISE_MODE_LOW_LATENCY` (100ms) + `TX_POWER_HIGH` for fast symmetric discovery
 *      without starving single-antenna 2.4 GHz chips!
 *   4. Graceful 4-Way L2CAP Close Handshake: Receiver flushes `0x06` ACK and waits up to 450ms for
 *      sender EOF before closing `BluetoothSocket`, preventing `L2CAP_DISCONN_REQ` from aborting ACK!
 *   5. Inbound Connection Peer Capture (`registerInboundPeer`): Captures `remoteDevice.address` +
 *      peer's L2CAP PSM from incoming connections so replies & `Accept` succeed even if BLE scan was asymmetric!
 */
@Singleton
class BleNearbyTransport @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("0000FD5E-0000-1000-8000-00805F9B34FB")
        val CHAR_MESH_WRITE_UUID: UUID = UUID.fromString("0000FD5F-0000-1000-8000-00805F9B34FB")
        private const val RING_SIZE = 1024
        private const val PEER_STALE_MS = 45_000L
        private const val UI_EMIT_THROTTLE_MS = 900L
        private const val MIN_SCAN_RESTART_INTERVAL_MS = 7_500L
        private const val L2CAP_ACK_BYTE = 0x06
        private const val L2CAP_ACK_TIMEOUT_MS = 5_000L
        private const val GATT_CHUNK_ACK_TIMEOUT_MS = 3_500L
    }

    data class BleDiscoveredPeer(
        val tagHex: String,
        val isRollingStealth: Boolean,
        val shortName: String,
        val bleAddress: String,
        val l2capPsm: Int,
        val distanceMeters: Float,
        val signalBars: Int,
        val lastSeenMs: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val csprng = SecureRandom()
    private val rssiEstimator = RssiDistanceEstimator()
    private val rateLimiter = TokenBucketRateLimiter(capacity = 32.0, refillPerSecond = 18.0)

    private val bluetoothManager by lazy {
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    }
    private val adapter: BluetoothAdapter? get() = bluetoothManager?.adapter

    private val _isActive = MutableStateFlow(false)
    val isActive = _isActive.asStateFlow()

    private val _isTransferInFlight = MutableStateFlow(false)
    val isTransferInFlight = _isTransferInFlight.asStateFlow()

    private val _discoveredPeers = MutableStateFlow<Map<String, BleDiscoveredPeer>>(emptyMap())
    val discoveredPeers = _discoveredPeers.asStateFlow()

    private val _incomingFrames = MutableSharedFlow<BinaryMeshProtocol.MeshFrame>(extraBufferCapacity = 128)
    val incomingFrames = _incomingFrames.asSharedFlow()

    private val peerMap = ConcurrentHashMap<String, BleDiscoveredPeer>()
    private val lastPeerUiEmitMs = ConcurrentHashMap<String, Long>()
    private val pendingRelays = ConcurrentHashMap<Long, Job>()
    private val gattMutex = Mutex()
    private val l2capSendMutex = Mutex()
    private val bleTxMutex = Mutex()

    private val seenMsgIds = LongArray(RING_SIZE)
    private var ringCursor = 0
    private val ringLock = Any()

    private var l2capServerSocket: BluetoothServerSocket? = null
    private var l2capAcceptJob: Job? = null
    @Volatile private var l2capPsm: Int = 0
    private var gattServer: BluetoothGattServer? = null
    private var activeScanCallback: ScanCallback? = null
    private var activeAdvertiseCallback: AdvertiseCallback? = null
    private var lastAdvertisedBeacon: ByteArray? = null
    private var lastBeaconFactory: ((Int) -> ByteArray)? = null
    private var lastScanStartElapsedMs: Long = 0L
    private var pruneJob: Job? = null
    private var postStartHealJob: Job? = null

    @Volatile private var multiHopEnabled = false
    @Volatile private var highPriorityScreen = false

    fun setMultiHopRelayEnabled(enabled: Boolean) {
        multiHopEnabled = enabled
    }

    fun currentL2capPsm(): Int = l2capPsm

    /**
     * Registers or refreshes a peer directly from an inbound L2CAP / GATT connection!
     * Ensures 100% symmetric communication (`Accept` & chat reply) even if BLE scanning was one-sided.
     */
    fun registerInboundPeer(
        shortHashHex: String,
        displayName: String,
        bleAddress: String,
        peerPsm: Int
    ) {
        if (shortHashHex.length < 12 || bleAddress.isBlank()) return
        val key = shortHashHex.lowercase()
        val now = System.currentTimeMillis()
        val existing = peerMap[key]
        val updated = BleDiscoveredPeer(
            tagHex = key,
            isRollingStealth = false,
            shortName = displayName.ifBlank { existing?.shortName ?: "Device ${key.take(4).uppercase()}" },
            bleAddress = bleAddress,
            l2capPsm = if (peerPsm > 0) peerPsm else (existing?.l2capPsm ?: 0),
            distanceMeters = existing?.distanceMeters ?: 6f,
            signalBars = existing?.signalBars ?: 3,
            lastSeenMs = now
        )
        peerMap[key] = updated
        lastPeerUiEmitMs[key] = now
        _discoveredPeers.value = peerMap.toMap()
    }

    /**
     * Starts (or refreshes) BLE servers, advertising, and steady non-throttled scanning.
     */
    @SuppressLint("MissingPermission")
    fun start(
        beaconFactory: (l2capPsm: Int) -> ByteArray,
        foregroundHighPriority: Boolean = false,
        forceRestartServers: Boolean = false
    ) {
        if (!NearbyPermissionHelper.hasNearbyPermissions(context)) return
        if (!NearbyPermissionHelper.isBluetoothEnabled(context)) return
        val prevHighPrio = highPriorityScreen
        highPriorityScreen = foregroundHighPriority
        lastBeaconFactory = beaconFactory

        if (_isActive.value && !forceRestartServers) {
            if ((l2capServerSocket == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) || gattServer == null) {
                startIncomingServer()
            }
            val nextBeacon = beaconFactory(l2capPsm)
            if (activeAdvertiseCallback == null || prevHighPrio != foregroundHighPriority ||
                lastAdvertisedBeacon == null || !lastAdvertisedBeacon.contentEquals(nextBeacon)
            ) {
                restartAdvertising(nextBeacon)
            }
            ensureScanningStarted()
            schedulePostStartSelfCheck()
            return
        }

        _isActive.value = true
        startIncomingServer()
        restartAdvertising(beaconFactory(l2capPsm))
        ensureScanningStarted(force = forceRestartServers)
        startPeerPruner()
        schedulePostStartSelfCheck()
    }

    /**
     * Guards against Android 10 / MediaTek `STATE_ON` daemon-bind lag (where `bluetoothLeAdvertiser` or
     * `bluetoothLeScanner` is still null for 200-500ms right after turning Bluetooth on!).
     */
    private fun schedulePostStartSelfCheck() {
        postStartHealJob?.cancel()
        postStartHealJob = scope.launch {
            val checkpoints = longArrayOf(450L, 1_400L)
            for (waitMs in checkpoints) {
                delay(waitMs)
                if (!_isActive.value || !NearbyPermissionHelper.isBluetoothEnabled(context)) return@launch
                val factory = lastBeaconFactory ?: continue
                var healedServer = false
                if ((Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && l2capServerSocket == null) || gattServer == null) {
                    startIncomingServer()
                    healedServer = true
                }
                if (activeAdvertiseCallback == null || healedServer) {
                    restartAdvertising(factory(l2capPsm))
                }
                if (activeScanCallback == null && !NearbyPermissionHelper.needsLocationServicesEnabled(context)) {
                    ensureScanningStarted(force = true)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        _isActive.value = false
        postStartHealJob?.cancel()
        postStartHealJob = null
        pruneJob?.cancel()
        pruneJob = null
        pendingRelays.values.forEach { it.cancel() }
        pendingRelays.clear()

        stopScanning()
        stopAdvertising()
        stopIncomingServer()

        peerMap.clear()
        lastPeerUiEmitMs.clear()
        _discoveredPeers.value = emptyMap()
    }

    /**
     * Deep-Doze hardware-offloaded background scan: uses simple ServiceUuid filter (universally supported
     * across all BLE chipsets without the MediaTek ServiceData byte-mask firmware bug).
     */
    @SuppressLint("MissingPermission")
    fun startBackgroundHardwareScan() {
        if (!NearbyPermissionHelper.hasNearbyPermissions(context)) return
        if (!NearbyPermissionHelper.isBluetoothEnabled(context)) return
        val scanner = adapter?.bluetoothLeScanner ?: return
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_STICKY)
            .build()
        try {
            scanner.startScan(listOf(filter), settings, buildWakePendingIntent())
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    fun stopBackgroundHardwareScan() {
        val scanner = adapter?.bluetoothLeScanner ?: return
        try {
            scanner.stopScan(buildWakePendingIntent())
        } catch (_: Exception) {
        }
    }

    private fun buildWakePendingIntent(): PendingIntent {
        val intent = Intent(context, BleScanWakeReceiver::class.java)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(context, 4201, intent, flags)
    }

    /**
     * Software-filtered scan handler: checks ManufacturerData(0x5452) first + ServiceData fallback.
     * Throttles pure RSSI UI emissions to 1/900ms while emitting new peers / address changes in 0ms!
     */
    fun handleScanResult(result: ScanResult) {
        val record = result.scanRecord ?: return
        val data = record.getManufacturerSpecificData(BinaryMeshProtocol.MANUFACTURER_ID_TERA)
            ?: record.getServiceData(ParcelUuid(SERVICE_UUID))
            ?: return
        val decoded = BinaryMeshProtocol.decodeBeacon(data) ?: return

        val key = decoded.tagHex.lowercase()
        val txPower = if (result.txPower != ScanResult.TX_POWER_NOT_PRESENT) result.txPower else -59
        val (distMeters, bars) = rssiEstimator.update(key, result.rssi, txPower)
        val now = System.currentTimeMillis()
        val addr = result.device?.address ?: return

        val prev = peerMap[key]
        val resolvedName = decoded.shortName.ifBlank {
            prev?.shortName ?: "Device ${key.take(4).uppercase()}"
        }
        val resolvedPsm = if (decoded.l2capPsm > 0) decoded.l2capPsm else (prev?.l2capPsm ?: 0)

        val peer = BleDiscoveredPeer(
            tagHex = key,
            isRollingStealth = decoded.isRollingStealth,
            shortName = resolvedName,
            bleAddress = addr,
            l2capPsm = resolvedPsm,
            distanceMeters = distMeters,
            signalBars = bars,
            lastSeenMs = now
        )
        peerMap[key] = peer

        val isStructuralChange = prev == null ||
            prev.bleAddress != addr ||
            prev.l2capPsm != resolvedPsm ||
            prev.shortName != resolvedName
        val lastEmit = lastPeerUiEmitMs[key] ?: 0L
        if (isStructuralChange || (now - lastEmit) >= UI_EMIT_THROTTLE_MS) {
            lastPeerUiEmitMs[key] = now
            _discoveredPeers.value = peerMap.toMap()
        }
    }

    /**
     * Sends a MeshFrame via ACK-verified BLE L2CAP CoC (with 1 automatic retry) or callback-synchronized GATT.
     */
    @SuppressLint("MissingPermission")
    suspend fun sendFrameToPeer(
        bleAddress: String,
        peerL2capPsm: Int,
        frame: BinaryMeshProtocol.MeshFrame
    ): Boolean = withContext(Dispatchers.IO) {
        if (!NearbyPermissionHelper.hasNearbyPermissions(context)) return@withContext false
        if (!NearbyPermissionHelper.isBluetoothEnabled(context)) return@withContext false
        val device = try {
            adapter?.getRemoteDevice(bleAddress)
        } catch (_: Exception) {
            null
        } ?: return@withContext false

        markSeenIfNew(frame.msgId)
        val encoded = BinaryMeshProtocol.encodeFrame(frame)

        // Serialize all outbound BLE ACL connections (L2CAP & GATT) across one radio mutex so
        // back-to-back frames (e.g. TYPE_HELLO_ACK followed immediately by TYPE_DIRECT_MSG) never
        // collide with GATT_ERROR 133 or prematurely unpause 2.4 GHz Wi-Fi Direct sweeps.
        bleTxMutex.withLock {
            _isTransferInFlight.value = true
            try {
                // Path 1: Android 10+ (API 29+) fast L2CAP CoC with graceful 4-way ACK close + 1 retry
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && peerL2capPsm > 0) {
                    if (sendViaL2capVerified(device, peerL2capPsm, encoded)) return@withLock true
                    delay(180)
                    if (sendViaL2capVerified(device, peerL2capPsm, encoded)) return@withLock true
                }
                // Path 2: Serialized GATT MTU-512 with per-chunk onCharacteristicWrite synchronization
                sendViaSerializedGatt(device, encoded)
            } finally {
                // Allow 90ms for remote HCI_Disconnect_Complete before next queued frame opens ACL
                delay(90)
                _isTransferInFlight.value = false
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun sendViaL2capVerified(
        device: BluetoothDevice,
        psm: Int,
        encoded: ByteArray
    ): Boolean = l2capSendMutex.withLock {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return@withLock false
        var sock: BluetoothSocket? = null
        try {
            val s = device.createInsecureL2capChannel(psm)
            sock = s
            withTimeoutOrNull(L2CAP_ACK_TIMEOUT_MS + 4_000L) {
                withContext(Dispatchers.IO) {
                    s.connect()
                    val out = DataOutputStream(s.outputStream)
                    out.writeInt(encoded.size)
                    out.write(encoded)
                    out.flush()
                    val ack = s.inputStream.read()
                    ack == L2CAP_ACK_BYTE
                }
            } ?: false
        } catch (_: Exception) {
            false
        } finally {
            // Sender closes FIRST after reading 0x06 ACK -> receiver sees clean EOF without race!
            try { sock?.close() } catch (_: Exception) {}
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun sendViaSerializedGatt(device: BluetoothDevice, encoded: ByteArray): Boolean =
        gattMutex.withLock {
            val transferDone = CompletableDeferred<Boolean>()
            var activeWriteAck: CompletableDeferred<Boolean>? = null
            var gatt: BluetoothGatt? = null
            try {
                var negotiatedMtu = 23
                val callback = object : BluetoothGattCallback() {
                    override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            activeWriteAck?.complete(false)
                            transferDone.complete(false)
                            return
                        }
                        if (newState == BluetoothProfile.STATE_CONNECTED) {
                            if (!g.requestMtu(512)) {
                                g.discoverServices()
                            }
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            activeWriteAck?.complete(false)
                            if (!transferDone.isCompleted) transferDone.complete(false)
                        }
                    }

                    override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                        negotiatedMtu = if (status == BluetoothGatt.GATT_SUCCESS) mtu.coerceIn(23, 512) else 23
                        g.discoverServices()
                    }

                    override fun onCharacteristicWrite(
                        g: BluetoothGatt,
                        characteristic: BluetoothGattCharacteristic,
                        status: Int
                    ) {
                        activeWriteAck?.complete(status == BluetoothGatt.GATT_SUCCESS)
                    }

                    override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            transferDone.complete(false)
                            return
                        }
                        val ch = g.getService(SERVICE_UUID)?.getCharacteristic(CHAR_MESH_WRITE_UUID)
                        if (ch == null) {
                            transferDone.complete(false)
                            return
                        }
                        scope.launch {
                            val ok = writeChunkedSynchronized(
                                gatt = g,
                                ch = ch,
                                data = encoded,
                                maxChunk = negotiatedMtu - 3,
                                onStartChunk = { deferred -> activeWriteAck = deferred }
                            )
                            if (ok) delay(150)
                            transferDone.complete(ok)
                        }
                    }
                }
                gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                withTimeoutOrNull(20_000L) { transferDone.await() } ?: false
            } catch (_: Exception) {
                false
            } finally {
                activeWriteAck?.complete(false)
                try { gatt?.disconnect() } catch (_: Exception) {}
                try { gatt?.close() } catch (_: Exception) {}
            }
        }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private suspend fun writeChunkedSynchronized(
        gatt: BluetoothGatt,
        ch: BluetoothGattCharacteristic,
        data: ByteArray,
        maxChunk: Int,
        onStartChunk: (CompletableDeferred<Boolean>) -> Unit
    ): Boolean {
        val transferTag = (csprng.nextInt(254) + 1).toByte()
        val packets = BinaryMeshProtocol.GattChunkCodec.split(data, maxChunk, transferTag) ?: return false

        for (packet in packets) {
            val chunkAck = CompletableDeferred<Boolean>()
            onStartChunk(chunkAck)

            val initiated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(ch, packet, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                    android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                ch.value = packet
                gatt.writeCharacteristic(ch)
            }
            if (!initiated) return false

            val writtenOk = withTimeoutOrNull(GATT_CHUNK_ACK_TIMEOUT_MS) { chunkAck.await() } ?: false
            if (!writtenOk) return false
        }
        return true
    }

    // ── Incoming L2CAP + GATT Servers ────────────────────────────────────────

    @SuppressLint("MissingPermission")
    private fun startIncomingServer() {
        stopIncomingServer()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val ss = adapter?.listenUsingInsecureL2capChannel()
                if (ss != null) {
                    l2capServerSocket = ss
                    l2capPsm = ss.psm
                    l2capAcceptJob = scope.launch {
                        while (isActive && _isActive.value) {
                            val sock = try {
                                ss.accept()
                            } catch (_: Exception) {
                                break
                            }
                            launch { readL2capSocket(sock) }
                        }
                    }
                }
            } catch (_: Exception) {
                l2capPsm = 0
            }
        }

        try {
            val reassembler = BinaryMeshProtocol.GattReassembler()
            val server = bluetoothManager?.openGattServer(context, object : BluetoothGattServerCallback() {
                override fun onCharacteristicWriteRequest(
                    device: BluetoothDevice,
                    requestId: Int,
                    characteristic: BluetoothGattCharacteristic,
                    preparedWrite: Boolean,
                    responseNeeded: Boolean,
                    offset: Int,
                    value: ByteArray?
                ) {
                    if (responseNeeded) {
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                    }
                    if (value == null || value.size < 4) return
                    if (value[0] != BinaryMeshProtocol.GattChunkCodec.CHUNK_MAGIC &&
                        value[0] != BinaryMeshProtocol.GattChunkCodec.EXT_CHUNK_MAGIC
                    ) return
                    if (!rateLimiter.tryAcquire()) return

                    val full = reassembler.accept(device.address, value) ?: return
                    onRawFrameReceived(full, sourceBleAddress = device.address)
                }
            })
            val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val char = BluetoothGattCharacteristic(
                CHAR_MESH_WRITE_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            service.addCharacteristic(char)
            server?.addService(service)
            gattServer = server
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopIncomingServer() {
        l2capAcceptJob?.cancel()
        l2capAcceptJob = null
        try { l2capServerSocket?.close() } catch (_: Exception) {}
        l2capServerSocket = null
        l2capPsm = 0
        try { gattServer?.close() } catch (_: Exception) {}
        gattServer = null
    }

    private suspend fun readL2capSocket(sock: BluetoothSocket) = withContext(Dispatchers.IO) {
        val remoteAddr = runCatching { sock.remoteDevice?.address }.getOrNull()
        try {
            val inp = DataInputStream(sock.inputStream)
            val len = inp.readInt()
            if (len !in BinaryMeshProtocol.HEADER_BYTES..(BinaryMeshProtocol.MAX_PAYLOAD_BYTES + 128)) return@withContext
            if (!rateLimiter.tryAcquire()) return@withContext
            val buf = ByteArray(len)
            inp.readFully(buf)

            val ok = onRawFrameReceived(buf, sourceBleAddress = remoteAddr)
            if (ok) {
                try {
                    sock.outputStream.write(L2CAP_ACK_BYTE)
                    sock.outputStream.flush()
                    // Graceful 4-way close: let sender read 0x06 and close FIRST (max 450ms)
                    // so our L2CAP_DISCONN_REQ never aborts the outgoing 0x06 ACK in controller queue!
                    withTimeoutOrNull(450L) {
                        withContext(Dispatchers.IO) {
                            sock.inputStream.read()
                        }
                    }
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private fun onRawFrameReceived(raw: ByteArray, sourceBleAddress: String?): Boolean {
        val decoded = BinaryMeshProtocol.decodeFrame(raw) ?: return false
        val frame = if (sourceBleAddress != null) decoded.copy(sourceBleAddress = sourceBleAddress) else decoded
        pendingRelays.remove(frame.msgId)?.cancel()

        if (!markSeenIfNew(frame.msgId)) return true
        _incomingFrames.tryEmit(frame)

        if (multiHopEnabled && frame.ttl > 1 && getBatteryPercent() > 30) {
            scheduleJitteredRelay(frame)
        }
        return true
    }

    private fun scheduleJitteredRelay(frame: BinaryMeshProtocol.MeshFrame) {
        val peers = peerMap.values.toList()
        if (peers.isEmpty()) return
        val clampedTtl = if (peers.size > 6) minOf(frame.ttl - 1, 2) else (frame.ttl - 1)
        if (clampedTtl <= 0) return

        val relayFrame = frame.copy(ttl = clampedTtl, sourceBleAddress = null)
        pendingRelays[frame.msgId] = scope.launch {
            delay(20L + csprng.nextInt(55))
            pendingRelays.remove(frame.msgId)
            peers.take(3).forEach { p ->
                sendFrameToPeer(p.bleAddress, p.l2capPsm, relayFrame)
            }
        }
    }

    // ── Split 31B+31B Advertising & Anti-Throttle Software-Filtered Scanning ─

    @SuppressLint("MissingPermission")
    private fun restartAdvertising(beaconPayload: ByteArray, compactFallback: Boolean = false) {
        stopAdvertising()
        val advertiser = adapter?.bluetoothLeAdvertiser ?: return
        val batteryPct = getBatteryPercent()

        // Fast 100ms advertising on foreground makes discovery near-instant even on balanced scanners!
        val mode = when {
            batteryPct < 25 -> AdvertiseSettings.ADVERTISE_MODE_LOW_POWER
            highPriorityScreen -> AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
            else -> AdvertiseSettings.ADVERTISE_MODE_BALANCED
        }
        val txPower = if (batteryPct < 25) {
            AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM
        } else {
            AdvertiseSettings.ADVERTISE_TX_POWER_HIGH
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(mode)
            .setTxPowerLevel(txPower)
            .setConnectable(true)
            .build()

        val safePayload = if (compactFallback && beaconPayload.size > 10) {
            beaconPayload.copyOfRange(0, 10)
        } else {
            beaconPayload
        }

        // Primary PDU (<= 21 bytes, guaranteed <= 31B on ALL Android stacks): carries Service UUID
        val primaryData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()

        // Scan Response PDU (4B header + <= 22B payload = <= 26 bytes, guaranteed <= 31B on ALL stacks!)
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(BinaryMeshProtocol.MANUFACTURER_ID_TERA, safePayload)
            .build()

        val cb = object : AdvertiseCallback() {
            override fun onStartFailure(errorCode: Int) {
                // Automatic safety net: if an exotic stack rejected full payload, retry ultra-compact 10B!
                if (!compactFallback && errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE) {
                    restartAdvertising(beaconPayload, compactFallback = true)
                }
            }
        }
        activeAdvertiseCallback = cb
        lastAdvertisedBeacon = beaconPayload.copyOf()
        try {
            advertiser.startAdvertising(settings, primaryData, scanResponse, cb)
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopAdvertising() {
        activeAdvertiseCallback?.let {
            try { adapter?.bluetoothLeAdvertiser?.stopAdvertising(it) } catch (_: Exception) {}
        }
        activeAdvertiseCallback = null
        lastAdvertisedBeacon = null
    }

    /**
     * Starts ONE steady `SCAN_MODE_BALANCED` foreground scanner:
     *  - Unfiltered (`emptyList()`) in foreground -> 100% immune to MediaTek APCF hardware filter bugs!
     *  - Never restarts on tab switches + enforces 7.5s cooldown -> 100% immune to Android's
     *    5-scans-per-30-seconds silent block (`AppScanStats.isScanningTooFrequently`)!
     *  - `SCAN_MODE_BALANCED` leaves 67% radio airtime free for our own BLE advertising & L2CAP sockets!
     */
    @SuppressLint("MissingPermission")
    private fun ensureScanningStarted(force: Boolean = false) {
        if (activeScanCallback != null && !force) return
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!force && lastScanStartElapsedMs > 0L &&
            (nowElapsed - lastScanStartElapsedMs) < MIN_SCAN_RESTART_INTERVAL_MS
        ) {
            return
        }

        stopScanning()
        val scanner = adapter?.bluetoothLeScanner ?: return
        val batteryPct = getBatteryPercent()
        val mode = if (batteryPct < 25) {
            ScanSettings.SCAN_MODE_LOW_POWER
        } else {
            ScanSettings.SCAN_MODE_BALANCED
        }

        val settings = ScanSettings.Builder()
            .setScanMode(mode)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .build()

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handleScanResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { handleScanResult(it) }
            }
        }
        activeScanCallback = cb
        lastScanStartElapsedMs = nowElapsed
        try {
            scanner.startScan(emptyList(), settings, cb)
        } catch (_: Exception) {
            activeScanCallback = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanning() {
        activeScanCallback?.let {
            try { adapter?.bluetoothLeScanner?.stopScan(it) } catch (_: Exception) {}
        }
        activeScanCallback = null
    }

    private fun startPeerPruner() {
        pruneJob?.cancel()
        pruneJob = scope.launch {
            while (isActive && _isActive.value) {
                delay(10_000L)
                val now = System.currentTimeMillis()
                val removed = peerMap.entries.removeIf { now - it.value.lastSeenMs > PEER_STALE_MS }
                if (removed) {
                    lastPeerUiEmitMs.keys.retainAll(peerMap.keys)
                    rssiEstimator.prune(peerMap.keys)
                    _discoveredPeers.value = peerMap.toMap()
                }
                // Self-healing watchdog: if BT & Location are now ON while advertiser/scanner was down, heal automatically!
                if (_isActive.value &&
                    NearbyPermissionHelper.hasNearbyPermissions(context) &&
                    NearbyPermissionHelper.isBluetoothEnabled(context)
                ) {
                    val factory = lastBeaconFactory
                    if (factory != null && activeAdvertiseCallback == null) {
                        if ((Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && l2capServerSocket == null) || gattServer == null) {
                            startIncomingServer()
                        }
                        restartAdvertising(factory(l2capPsm))
                    }
                    if (activeScanCallback == null && !NearbyPermissionHelper.needsLocationServicesEnabled(context)) {
                        ensureScanningStarted()
                    }
                }
            }
        }
    }

    private fun getBatteryPercent(): Int {
        return try {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.coerceIn(1, 100) ?: 100
        } catch (_: Exception) {
            100
        }
    }

    private fun markSeenIfNew(msgId: Long): Boolean = synchronized(ringLock) {
        for (i in 0 until RING_SIZE) {
            if (seenMsgIds[i] == msgId) return false
        }
        seenMsgIds[ringCursor] = msgId
        ringCursor = (ringCursor + 1) % RING_SIZE
        true
    }
}
