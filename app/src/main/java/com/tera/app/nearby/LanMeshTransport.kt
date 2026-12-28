package com.tera.app.nearby

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Local Wi-Fi LAN Offline Transport (Android NsdManager mDNS + Framed TCP Socket).
 *
 * Works across floors on the same router/hotspot with ZERO internet quota, ZERO Location permission,
 * and near-zero battery drain. Automatically complements BLE when both devices share a Wi-Fi AP.
 */
@Singleton
class LanMeshTransport @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val SERVICE_TYPE = "_tera._tcp."
        private const val CONNECT_TIMEOUT_MS = 4000
    }

    data class LanPeer(
        val shortHashHex: String,
        val displayName: String,
        val host: String,
        val port: Int,
        val lastSeenMs: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nsdManager by lazy {
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    }

    private val _lanPeers = MutableStateFlow<Map<String, LanPeer>>(emptyMap())
    val lanPeers = _lanPeers.asStateFlow()

    private val _incomingFrames = MutableSharedFlow<BinaryMeshProtocol.MeshFrame>(extraBufferCapacity = 64)
    val incomingFrames = _incomingFrames.asSharedFlow()

    private val peerMap = ConcurrentHashMap<String, LanPeer>()
    private val rateLimiter = TokenBucketRateLimiter(capacity = 30.0, refillPerSecond = 20.0)

    private var serverSocket: ServerSocket? = null
    private var serverJob: Job? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var myShortHashHex: String = ""
    @Volatile
    private var running = false

    fun start(myShortHashHex: String, myDisplayName: String) {
        if (running) return
        this.myShortHashHex = myShortHashHex
        running = true

        serverJob = scope.launch {
            try {
                val ss = ServerSocket(0)
                serverSocket = ss
                registerNsdService(ss.localPort, myShortHashHex, myDisplayName)
                startNsdDiscovery()

                while (isActive && running) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    launch { handleIncomingSocket(client) }
                }
            } catch (_: Exception) {
                running = false
            }
        }
    }

    fun stop() {
        running = false
        serverJob?.cancel()
        serverJob = null
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null

        registrationListener?.let {
            try { nsdManager?.unregisterService(it) } catch (_: Exception) {}
        }
        registrationListener = null

        discoveryListener?.let {
            try { nsdManager?.stopServiceDiscovery(it) } catch (_: Exception) {}
        }
        discoveryListener = null
        peerMap.clear()
        _lanPeers.value = emptyMap()
    }

    suspend fun sendFrame(peer: LanPeer, frame: BinaryMeshProtocol.MeshFrame): Boolean =
        withContext(Dispatchers.IO) {
            val encoded = BinaryMeshProtocol.encodeFrame(frame)
            var sock: Socket? = null
            try {
                sock = Socket()
                sock.connect(InetSocketAddress(peer.host, peer.port), CONNECT_TIMEOUT_MS)
                sock.soTimeout = CONNECT_TIMEOUT_MS
                val out = DataOutputStream(sock.getOutputStream())
                out.writeInt(encoded.size)
                out.write(encoded)
                out.flush()
                // Wait for receiver 1-byte ACK (0x06) before closing socket
                sock.getInputStream().read() == 0x06
            } catch (_: Exception) {
                false
            } finally {
                try { sock?.close() } catch (_: Exception) {}
            }
        }

    private fun handleIncomingSocket(client: Socket) {
        try {
            client.soTimeout = 5000
            val inp = DataInputStream(client.getInputStream())
            val len = inp.readInt()
            if (len !in BinaryMeshProtocol.HEADER_BYTES..(BinaryMeshProtocol.MAX_PAYLOAD_BYTES + 128)) return
            if (!rateLimiter.tryAcquire()) return
            val buf = ByteArray(len)
            inp.readFully(buf)
            val frame = BinaryMeshProtocol.decodeFrame(buf) ?: return
            _incomingFrames.tryEmit(frame)
            try {
                client.getOutputStream().write(0x06)
                client.getOutputStream().flush()
                // Graceful close: wait briefly for sender to read 0x06 and close first
                client.soTimeout = 350
                client.getInputStream().read()
            } catch (_: Exception) {
            }
        } catch (_: Exception) {
        } finally {
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun registerNsdService(port: Int, shortHashHex: String, displayName: String) {
        val safeName = displayName.replace(Regex("[^A-Za-z0-9 ]"), "").take(12).ifBlank { "Node" }
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "SP_${shortHashHex.take(12)}_$safeName"
            serviceType = SERVICE_TYPE
            setPort(port)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        registrationListener = listener
        try {
            nsdManager?.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
        }
    }

    private fun startNsdDiscovery() {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceName.startsWith("SP_")) return
                if (service.serviceName.contains(myShortHashHex.take(12), ignoreCase = true)) return
                try {
                    @Suppress("DEPRECATION")
                    nsdManager?.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit
                        override fun onServiceResolved(info: NsdServiceInfo) {
                            val parts = info.serviceName.split("_", limit = 3)
                            if (parts.size < 2) return
                            val hash = parts[1].lowercase()
                            val name = parts.getOrNull(2)?.ifBlank { "Device ${hash.take(4).uppercase()}" }
                                ?: "Device ${hash.take(4).uppercase()}"
                            val host = info.host?.hostAddress ?: return
                            val lp = LanPeer(hash, name, host, info.port, System.currentTimeMillis())
                            peerMap[hash] = lp
                            _lanPeers.value = peerMap.toMap()
                        }
                    })
                } catch (_: Exception) {
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                val parts = service.serviceName.split("_", limit = 3)
                if (parts.size >= 2) {
                    peerMap.remove(parts[1].lowercase())
                    _lanPeers.value = peerMap.toMap()
                }
            }

            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        discoveryListener = listener
        try {
            nsdManager?.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
        }
    }
}
