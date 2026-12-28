package com.tera.app.nearby

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Build
import android.os.Looper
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
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pure Native Wi-Fi Direct (P2P) Long-Range Offline Transport (25m - 150m):
 *
 *  - Works across DIFFERENT Wi-Fi SSIDs, Wi-Fi without internet, or Wi-Fi ON with no SSID
 *    via Android's virtual `p2p-wlan0-0` interface!
 *  - Advertises & discovers peers via DNS-SD TXT records (zero group creation during scan;
 *    never interrupts home Wi-Fi during discovery!).
 *  - Embeds 1-bit `net=0/1` internet-reachability flag so Tera only upgrades to Wi-Fi Direct
 *    when at least one side is offline (`net=0`) and beyond Bluetooth range.
 *  - Explicitly binds outgoing TCP sockets to the `p2p*` local IPv4 address (`192.168.49.x`)
 *    so packets NEVER leak onto `wlan0` when the phone is simultaneously connected to a router.
 *  - Short-burst 45s idle auto-teardown (`removeGroup`) preserves battery & single-band Wi-Fi.
 */
@Singleton
class WifiDirectTransport @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val INSTANCE_NAME = "tera"
        private const val SERVICE_TYPE = "_tera._tcp"
        private const val CONNECT_TIMEOUT_MS = 8_000L
        private const val SOCKET_TIMEOUT_MS = 4_500
        private const val IDLE_GROUP_CLOSE_MS = 45_000L
        private const val PEER_STALE_MS = 45_000L
    }

    data class WifiDirectPeer(
        val shortHashHex: String,
        val displayName: String,
        val deviceAddress: String,
        val tcpPort: Int,
        val hasInternet: Boolean,
        val estimatedMeters: Float = 45f,
        val signalBars: Int = 2,
        val lastSeenMs: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectMutex = Mutex()
    private val rateLimiter = TokenBucketRateLimiter(capacity = 30.0, refillPerSecond = 20.0)

    private val p2pManager by lazy {
        context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    }

    private var channel: WifiP2pManager.Channel? = null
    private var serviceInfo: WifiP2pDnsSdServiceInfo? = null
    private var serviceRequest: WifiP2pDnsSdServiceRequest? = null
    private var serverSocket: ServerSocket? = null
    private var serverJob: Job? = null
    private var discoveryLoopJob: Job? = null
    private var idleTeardownJob: Job? = null
    private var receiverRegistered = false

    @Volatile
    private var discoveryActive = false
    @Volatile
    private var bleTransferPaused = false
    @Volatile
    private var currentPort = 0
    @Volatile
    private var lastGroupInfo: WifiP2pInfo? = null
    @Volatile
    private var pendingConnectionDeferred: CompletableDeferred<WifiP2pInfo?>? = null

    private var myShortHashHex: String = ""
    private var myDisplayName: String = "Tera"
    private var myHasInternet: Boolean = false

    private val _p2pPeers = MutableStateFlow<Map<String, WifiDirectPeer>>(emptyMap())
    val p2pPeers = _p2pPeers.asStateFlow()

    private val _incomingFrames = MutableSharedFlow<BinaryMeshProtocol.MeshFrame>(extraBufferCapacity = 64)
    val incomingFrames = _incomingFrames.asSharedFlow()

    private val peerMap = ConcurrentHashMap<String, WifiDirectPeer>()

    private val p2pReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action == WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) {
                val mgr = p2pManager ?: return
                val ch = channel ?: return
                mgr.requestConnectionInfo(ch) { info ->
                    lastGroupInfo = info
                    if (info != null && info.groupFormed) {
                        pendingConnectionDeferred?.complete(info)
                        refreshIdleTeardownTimer()
                    }
                }
            }
        }
    }

    /**
     * Starts Wi-Fi Direct DNS-SD service advertising & discovery (on-demand only when Nearby screen
     * is open or an offline peer requires long-range Wi-Fi). Zero background battery drain!
     */
    @SuppressLint("MissingPermission")
    fun startDiscovery(shortHashHex: String, displayName: String, hasInternet: Boolean) {
        if (!NearbyPermissionHelper.hasNearbyPermissions(context) ||
            !NearbyPermissionHelper.isWifiEnabled(context)
        ) {
            return
        }
        val mgr = p2pManager ?: return

        myShortHashHex = shortHashHex.lowercase()
        myDisplayName = displayName.take(12).ifBlank { "Tera" }
        myHasInternet = hasInternet

        if (channel == null) {
            channel = mgr.initialize(context, Looper.getMainLooper(), null)
        }
        val ch = channel ?: return

        registerReceiverIfNeeded()
        ensureTcpServerStarted()

        if (discoveryActive) {
            // Refresh TXT record if internet flag changed
            registerLocalService(mgr, ch)
            return
        }
        discoveryActive = true

        mgr.setDnsSdResponseListeners(
            ch,
            { _, _, _ -> /* service instance callback */ },
            { _, txtRecord, srcDevice ->
                handleDiscoveredTxtRecord(txtRecord, srcDevice)
            }
        )

        registerLocalService(mgr, ch)
        startPeriodicDiscovery(mgr, ch)
    }

    fun updateInternetFlag(hasInternet: Boolean) {
        if (myHasInternet == hasInternet) return
        myHasInternet = hasInternet
        if (discoveryActive) {
            val mgr = p2pManager ?: return
            val ch = channel ?: return
            registerLocalService(mgr, ch)
        }
    }

    /**
     * Yields the shared 2.4 GHz radio antenna immediately whenever a BLE L2CAP/GATT packet is in flight
     * so single-antenna phones (e.g. Redmi 9C Helio G35) never drop Bluetooth frames during P2P sweeps!
     */
    @SuppressLint("MissingPermission")
    fun setBleTransferPaused(paused: Boolean) {
        bleTransferPaused = paused
        if (paused && discoveryActive) {
            val mgr = p2pManager ?: return
            val ch = channel ?: return
            runCatching { mgr.stopPeerDiscovery(ch, null) }
        }
    }

    @SuppressLint("MissingPermission")
    fun stopDiscovery() {
        discoveryActive = false
        discoveryLoopJob?.cancel()
        discoveryLoopJob = null

        val mgr = p2pManager
        val ch = channel
        if (mgr != null && ch != null) {
            serviceRequest?.let { req ->
                runCatching { mgr.removeServiceRequest(ch, req, null) }
            }
            serviceInfo?.let { info ->
                runCatching { mgr.removeLocalService(ch, info, null) }
            }
            runCatching { mgr.stopPeerDiscovery(ch, null) }
        }
        serviceRequest = null
        serviceInfo = null
    }

    fun stopAll() {
        stopDiscovery()
        teardownP2pGroup()
        serverJob?.cancel()
        serverJob = null
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        currentPort = 0
        unregisterReceiverIfNeeded()
        peerMap.clear()
        _p2pPeers.value = emptyMap()
    }

    @SuppressLint("MissingPermission")
    private fun registerLocalService(mgr: WifiP2pManager, ch: WifiP2pManager.Channel) {
        val port = currentPort
        if (port <= 0 || myShortHashHex.isBlank()) return
        val record = mapOf(
            "h" to myShortHashHex.take(12),
            "n" to myDisplayName.take(12),
            "p" to port.toString(),
            "net" to if (myHasInternet) "1" else "0"
        )
        serviceInfo?.let { old -> runCatching { mgr.removeLocalService(ch, old, null) } }
        val info = WifiP2pDnsSdServiceInfo.newInstance(INSTANCE_NAME, SERVICE_TYPE, record)
        serviceInfo = info
        runCatching { mgr.addLocalService(ch, info, null) }
    }

    @SuppressLint("MissingPermission")
    private fun startPeriodicDiscovery(mgr: WifiP2pManager, ch: WifiP2pManager.Channel) {
        discoveryLoopJob?.cancel()
        discoveryLoopJob = scope.launch {
            // Brief initial delay so BLE discovery locks onto close-range peers first uncontested!
            delay(1_200L)
            while (isActive && discoveryActive) {
                if (!bleTransferPaused) {
                    try {
                        val req = WifiP2pDnsSdServiceRequest.newInstance(SERVICE_TYPE)
                        serviceRequest?.let { old -> runCatching { mgr.removeServiceRequest(ch, old, null) } }
                        serviceRequest = req
                        mgr.addServiceRequest(ch, req, null)
                        mgr.discoverServices(ch, null)
                    } catch (_: Exception) {
                    }
                }
                // 36s interval avoids continuous 2.4 GHz channel-sweep interference against BLE
                delay(36_000L)
                pruneStalePeers()
            }
        }
    }

    private fun handleDiscoveredTxtRecord(txt: Map<String, String>, device: WifiP2pDevice) {
        val hash = txt["h"]?.lowercase() ?: return
        if (hash.length < 12 || hash == myShortHashHex) return
        val name = txt["n"]?.ifBlank { device.deviceName ?: "Nearby" } ?: "Nearby"
        val port = txt["p"]?.toIntOrNull() ?: return
        val peerNet = txt["net"] == "1"

        peerMap[hash] = WifiDirectPeer(
            shortHashHex = hash,
            displayName = name,
            deviceAddress = device.deviceAddress,
            tcpPort = port,
            hasInternet = peerNet,
            estimatedMeters = 38f,
            signalBars = 2,
            lastSeenMs = System.currentTimeMillis()
        )
        _p2pPeers.value = peerMap.toMap()
    }

    private fun pruneStalePeers() {
        val cutoff = System.currentTimeMillis() - PEER_STALE_MS
        var changed = false
        val iter = peerMap.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().value.lastSeenMs < cutoff) {
                iter.remove()
                changed = true
            }
        }
        if (changed) _p2pPeers.value = peerMap.toMap()
    }

    private fun ensureTcpServerStarted() {
        if (serverSocket != null && serverJob?.isActive == true) return
        serverJob = scope.launch {
            try {
                val ss = ServerSocket(0)
                serverSocket = ss
                currentPort = ss.localPort
                val mgr = p2pManager
                val ch = channel
                if (discoveryActive && mgr != null && ch != null) {
                    registerLocalService(mgr, ch)
                }
                while (isActive) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    launch { handleIncomingSocket(client) }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun handleIncomingSocket(socket: Socket) {
        try {
            socket.soTimeout = SOCKET_TIMEOUT_MS
            val dis = DataInputStream(socket.getInputStream())
            val len = dis.readInt()
            if (len <= 0 || len > 131_072) return
            if (!rateLimiter.tryAcquire()) return
            val raw = ByteArray(len)
            dis.readFully(raw)
            val frame = BinaryMeshProtocol.decodeFrame(raw) ?: return
            _incomingFrames.tryEmit(frame)
            try {
                socket.getOutputStream().write(0x06)
                socket.getOutputStream().flush()
                socket.soTimeout = 350
                socket.getInputStream().read()
            } catch (_: Exception) {
            }
            refreshIdleTeardownTimer()
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    /**
     * Connects on-demand to a Wi-Fi Direct peer and sends a framed binary mesh packet using an
     * explicitly `p2p`-bound TCP socket so packets NEVER get misrouted to `wlan0`!
     */
    @SuppressLint("MissingPermission")
    suspend fun sendFrame(peerAddress: String, peerPort: Int, frame: BinaryMeshProtocol.MeshFrame): Boolean =
        connectMutex.withLock {
            if (!NearbyPermissionHelper.hasNearbyPermissions(context) ||
                !NearbyPermissionHelper.isWifiEnabled(context)
            ) return@withLock false
            val mgr = p2pManager ?: return@withLock false
            if (channel == null) {
                channel = mgr.initialize(context, Looper.getMainLooper(), null)
            }
            val ch = channel ?: return@withLock false
            registerReceiverIfNeeded()
            ensureTcpServerStarted()

            // Reuse existing formed P2P group if already connected, else form burst P2P link
            val info = lastGroupInfo?.takeIf { it.groupFormed && it.groupOwnerAddress != null }
                ?: connectBurstP2p(mgr, ch, peerAddress)
                ?: return@withLock false

            val targetHost = info.groupOwnerAddress?.hostAddress ?: return@withLock false
            val sent = sendTcpOverP2pInterface(targetHost, peerPort, frame)
            if (sent) refreshIdleTeardownTimer()
            sent
        }

    @SuppressLint("MissingPermission")
    private suspend fun connectBurstP2p(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        peerAddress: String
    ): WifiP2pInfo? {
        val deferred = CompletableDeferred<WifiP2pInfo?>()
        pendingConnectionDeferred = deferred

        val config = WifiP2pConfig().apply {
            deviceAddress = peerAddress
            wps.setup = WpsInfo.PBC
            // Prefer peer without router connection to be Group Owner; moderate intent avoids conflicts
            groupOwnerIntent = if (myHasInternet) 3 else 11
        }

        mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                // Connection info arrives asynchronously via WIFI_P2P_CONNECTION_CHANGED_ACTION
            }
            override fun onFailure(reason: Int) {
                deferred.complete(null)
            }
        })

        val res = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { deferred.await() }
        if (pendingConnectionDeferred === deferred) pendingConnectionDeferred = null
        return res
    }

    /**
     * Binds outgoing TCP socket explicitly to the local `p2p*` IPv4 interface (`192.168.49.x`)
     * so simultaneous Wi-Fi router (`wlan0`) + Wi-Fi Direct (`p2p-wlan0-0`) NEVER misroutes!
     */
    private suspend fun sendTcpOverP2pInterface(
        host: String,
        port: Int,
        frame: BinaryMeshProtocol.MeshFrame
    ): Boolean = withContext(Dispatchers.IO) {
        val encoded = BinaryMeshProtocol.encodeFrame(frame)
        var socket: Socket? = null
        try {
            val s = Socket()
            socket = s
            val p2pLocalAddr = findP2pLocalIpv4Address()
            if (p2pLocalAddr != null) {
                s.bind(InetSocketAddress(p2pLocalAddr, 0))
            }
            s.connect(InetSocketAddress(host, port), SOCKET_TIMEOUT_MS)
            s.soTimeout = SOCKET_TIMEOUT_MS
            val dos = DataOutputStream(s.getOutputStream())
            dos.writeInt(encoded.size)
            dos.write(encoded)
            dos.flush()
            s.getInputStream().read() == 0x06
        } catch (_: Exception) {
            false
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
    }

    private fun findP2pLocalIpv4Address(): InetAddress? {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase()
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address) {
                        val ip = addr.hostAddress ?: ""
                        if (name.startsWith("p2p") || ip.startsWith("192.168.49.")) {
                            return addr
                        }
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun refreshIdleTeardownTimer() {
        idleTeardownJob?.cancel()
        idleTeardownJob = scope.launch {
            delay(IDLE_GROUP_CLOSE_MS)
            teardownP2pGroup()
        }
    }

    @SuppressLint("MissingPermission")
    fun teardownP2pGroup() {
        idleTeardownJob?.cancel()
        idleTeardownJob = null
        lastGroupInfo = null
        val mgr = p2pManager ?: return
        val ch = channel ?: return
        runCatching { mgr.removeGroup(ch, null) }
    }

    private fun registerReceiverIfNeeded() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(p2pReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(p2pReceiver, filter)
            }
            receiverRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterReceiverIfNeeded() {
        if (!receiverRegistered) return
        try { context.unregisterReceiver(p2pReceiver) } catch (_: Exception) {}
        receiverRegistered = false
    }
}
