package com.tera.app.nostr

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

enum class RelayStatus { CONNECTING, CONNECTED, DISCONNECTED, ERROR }

enum class RelayHealth { CONNECTED, CONNECTING, STANDBY, BACKOFF, OFFLINE }

/**
 * 3-Tier Resilient Low-Power Nostr WebSocket Engine for Tera:
 *
 *  Tier 1 — Priority Pool + Active Socket Cap (MAX 3 persistent sockets):
 *   - 7 diverse public NIP-59 default relays + user Custom Relays prioritized FIRST.
 *   - Keeps at most 3 concurrent persistent WebSockets open for receiving (zero battery bloat).
 *   - Automatically promotes standby relays from the pool if an active slot trips circuit breaker.
 *
 *  Tier 2 — Exponential Backoff + Circuit Breaker per Relay:
 *   - Backoff schedule: 4s -> 12s -> 35s -> 2m -> 10m -> 30m (+ jitter).
 *   - ConnectivityManager.NetworkCallback halts all timers when offline (0% radio wakeups)
 *     and resets backoffs immediately on network recovery or foreground resume.
 *
 *  Tier 3 — Cross-Relay Inbox Routing (Ephemeral Target Publish):
 *   - When peer B uses a different relay than A, publish(event, targetRelays) opens a lightweight
 *     ephemeral socket to B's inbox relay(s), delivers the Gift Wrap + awaits OK ACK, and auto-closes
 *     after 30s idle.
 */
@Singleton
class NostrClient @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        val DEFAULT_RELAY_POOL = listOf(
            "wss://relay.damus.io",
            "wss://nos.lol",
            "wss://relay.primal.net",
            "wss://nostr.bitcoiner.social",
            "wss://relay.snort.social",
            "wss://offchain.pub",
            "wss://nostr.oxtr.dev"
        )
        const val MAX_ACTIVE_RELAYS = 3
        private const val RING_SIZE = 2048
        private val BACKOFF_STEPS_MS = longArrayOf(
            4_000L,
            12_000L,
            35_000L,
            120_000L,
            600_000L,
            1_800_000L
        )
        private const val EPHEMERAL_IDLE_MS = 30_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val csprng = SecureRandom()

    private val okhttp: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val _status = MutableStateFlow(RelayStatus.DISCONNECTED)
    val status = _status.asStateFlow()

    private val _connectedRelayCount = MutableStateFlow(0)
    val connectedRelayCount = _connectedRelayCount.asStateFlow()

    private val _hasInternet = MutableStateFlow(checkInternetNow())
    val hasInternet = _hasInternet.asStateFlow()

    private val _relayHealthMap = MutableStateFlow<Map<String, RelayHealth>>(emptyMap())
    val relayHealthMap = _relayHealthMap.asStateFlow()

    private val _events = MutableSharedFlow<NostrEvent>(extraBufferCapacity = 256)
    val events = _events.asSharedFlow()

    private val _publishAcks = MutableSharedFlow<RelayMessage.Ok>(extraBufferCapacity = 128)
    val publishAcks = _publishAcks.asSharedFlow()

    // Persistent inbox sockets (capped to MAX_ACTIVE_RELAYS)
    private val sockets = ConcurrentHashMap<String, WebSocket>()
    private val connectingUrls = ConcurrentHashMap.newKeySet<String>()
    private val reconnectJobs = ConcurrentHashMap<String, Job>()
    private val failureCounts = ConcurrentHashMap<String, Int>()
    private val activeSubscriptions = ConcurrentHashMap<String, String>()

    // Ephemeral outbox sockets for delivering to foreign peer inbox relays (auto-close after 30s idle)
    private val ephemeralSockets = ConcurrentHashMap<String, WebSocket>()
    private val ephemeralPendingWires = ConcurrentHashMap<String, MutableList<String>>()
    private val ephemeralCloseJobs = ConcurrentHashMap<String, Job>()

    // Flat 16 KB primitive ring-buffer deduplication (2048 x 8 bytes, zero GC allocation)
    private val seenRing = LongArray(RING_SIZE)
    private var ringCursor = 0
    private val ringLock = Any()

    private val poolLock = Any()

    @Volatile
    private var enabled = false

    @Volatile
    private var prioritizedPool: List<String> = DEFAULT_RELAY_POOL

    @Volatile
    private var activeSlotUrls: LinkedHashSet<String> = LinkedHashSet(DEFAULT_RELAY_POOL.take(MAX_ACTIVE_RELAYS))

    private var networkCallbackRegistered = false

    private val connectivityManager by lazy {
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            // NEVER blindly assume true! Verify NET_CAPABILITY_VALIDATED (blocks offline Wi-Fi routers)
            updateInternetState(checkInternetNow())
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            updateInternetState(validated)
        }

        override fun onLost(network: Network) {
            updateInternetState(checkInternetNow())
        }

        override fun onUnavailable() {
            updateInternetState(false)
        }
    }

    private fun checkInternetNow(): Boolean {
        return try {
            val net = connectivityManager.activeNetwork ?: return false
            val caps = connectivityManager.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            false
        }
    }

    private fun ensureNetworkMonitor() {
        if (networkCallbackRegistered) return
        try {
            // registerDefaultNetworkCallback tracks the actual active default route instantly (API 24+)
            // — fires onLost immediately when Airplane Mode turns ON or Wi-Fi loses internet validation!
            connectivityManager.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        } catch (_: Exception) {
            try {
                val req = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                connectivityManager.registerNetworkCallback(req, networkCallback)
                networkCallbackRegistered = true
            } catch (_: Exception) {
            }
        }
    }

    private fun updateInternetState(available: Boolean) {
        val prev = _hasInternet.value
        _hasInternet.value = available
        if (!enabled) return
        if (available && (!prev || sockets.isEmpty())) {
            failureCounts.clear()
            reconcileActiveSlots()
        } else if (!available) {
            closeSocketsInternal()
        }
    }

    /**
     * Updates the prioritized relay pool: user Custom Relays come FIRST, followed by enabled defaults.
     * Dynamically closes removed relays and promotes highest-priority candidates into the 3 active slots.
     */
    fun configurePool(customRelays: List<String>, disabledDefaults: Set<String>) {
        val enabledDefaults = DEFAULT_RELAY_POOL.filterNot { disabledDefaults.contains(it.lowercase()) }
        val merged = (customRelays.map { it.lowercase() } + enabledDefaults).distinct()
        synchronized(poolLock) {
            prioritizedPool = merged
            // Close any open socket that is no longer in the user's pool
            val removed = sockets.keys.filterNot { merged.contains(it) }
            removed.forEach { url ->
                reconnectJobs.remove(url)?.cancel()
                sockets.remove(url)?.close(1000, null)
                connectingUrls.remove(url)
                failureCounts.remove(url)
            }
            // Rebuild desired active slots (custom relays take slots first!)
            val desired = LinkedHashSet<String>()
            for (url in merged) {
                if (desired.size >= MAX_ACTIVE_RELAYS) break
                desired.add(url)
            }
            // Close lower-priority sockets displaced by newly added custom relays
            sockets.keys.filterNot { desired.contains(it) }.forEach { displaced ->
                reconnectJobs.remove(displaced)?.cancel()
                sockets.remove(displaced)?.close(1000, null)
                connectingUrls.remove(displaced)
            }
            activeSlotUrls = desired
        }
        if (enabled && _hasInternet.value) {
            reconcileActiveSlots()
        } else {
            publishHealthSnapshot()
        }
    }

    fun connect() {
        enabled = true
        ensureNetworkMonitor()
        _hasInternet.value = checkInternetNow()
        if (_hasInternet.value) {
            reconcileActiveSlots()
        } else {
            _status.value = RelayStatus.DISCONNECTED
            publishHealthSnapshot()
        }
    }

    fun resetBackoffsAndReconnect() {
        failureCounts.clear()
        if (enabled && _hasInternet.value) {
            reconcileActiveSlots()
        }
    }

    fun disconnect() {
        enabled = false
        closeSocketsInternal()
        closeEphemeralSockets()
    }

    private fun reconcileActiveSlots() {
        if (!enabled || !_hasInternet.value) return
        val toConnect = synchronized(poolLock) {
            // Fill any free active slots up to MAX_ACTIVE_RELAYS using healthiest candidates from pool
            val healthyCandidates = prioritizedPool.sortedBy { failureCounts[it] ?: 0 }
            for (url in healthyCandidates) {
                if (activeSlotUrls.size >= MAX_ACTIVE_RELAYS) break
                activeSlotUrls.add(url)
            }
            activeSlotUrls.filter { !sockets.containsKey(it) && !connectingUrls.contains(it) }
        }
        toConnect.forEach { initWebSocket(it) }
        if (sockets.isEmpty() && toConnect.isNotEmpty()) {
            _status.value = RelayStatus.CONNECTING
        }
        publishHealthSnapshot()
    }

    private fun promoteStandbyIfAvailable(failedUrl: String) {
        if (!enabled || !_hasInternet.value) return
        val promoted: String? = synchronized(poolLock) {
            val fails = failureCounts[failedUrl] ?: 0
            if (fails < 2) return@synchronized null
            val candidate = prioritizedPool.firstOrNull { url ->
                url != failedUrl && !activeSlotUrls.contains(url) && (failureCounts[url] ?: 0) < fails
            } ?: return@synchronized null

            // Demote failing slot to standby backoff and promote healthier candidate
            activeSlotUrls.remove(failedUrl)
            reconnectJobs.remove(failedUrl)?.cancel()
            activeSlotUrls.add(candidate)
            candidate
        }
        if (promoted != null) {
            initWebSocket(promoted)
        }
    }

    private fun closeSocketsInternal() {
        reconnectJobs.values.forEach { it.cancel() }
        reconnectJobs.clear()
        connectingUrls.clear()
        // Forceful cancel() tears down dead TCP sockets immediately (0ms lag on Airplane Mode!)
        sockets.values.forEach { it.cancel() }
        sockets.clear()
        _connectedRelayCount.value = 0
        _status.value = RelayStatus.DISCONNECTED
        publishHealthSnapshot()
    }

    private fun closeEphemeralSockets() {
        ephemeralCloseJobs.values.forEach { it.cancel() }
        ephemeralCloseJobs.clear()
        ephemeralPendingWires.clear()
        ephemeralSockets.values.forEach { it.cancel() }
        ephemeralSockets.clear()
    }

    private fun initWebSocket(url: String) {
        if (!enabled || !_hasInternet.value) return
        if (!connectingUrls.add(url)) return
        reconnectJobs.remove(url)?.cancel()
        publishHealthSnapshot()

        val request = try {
            Request.Builder().url(url).build()
        } catch (_: Exception) {
            connectingUrls.remove(url)
            failureCounts[url] = 99
            publishHealthSnapshot()
            return
        }

        okhttp.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                connectingUrls.remove(url)
                if (!enabled || !activeSlotUrls.contains(url)) {
                    ws.close(1000, null)
                    return
                }
                failureCounts.remove(url)
                sockets[url] = ws
                _connectedRelayCount.value = sockets.size
                _status.value = RelayStatus.CONNECTED
                activeSubscriptions.values.forEach { ws.send(it) }
                publishHealthSnapshot()
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleIncomingRelayText(text)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                connectingUrls.remove(url)
                sockets.remove(url)
                _connectedRelayCount.value = sockets.size
                val fails = (failureCounts[url] ?: 0) + 1
                failureCounts[url] = fails

                if (sockets.isEmpty()) {
                    _status.value = if (_hasInternet.value && enabled) RelayStatus.ERROR else RelayStatus.DISCONNECTED
                }
                if (enabled && _hasInternet.value) {
                    promoteStandbyIfAvailable(url)
                    if (activeSlotUrls.contains(url)) {
                        scheduleReconnectWithBackoff(url, fails)
                    }
                }
                publishHealthSnapshot()
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                connectingUrls.remove(url)
                sockets.remove(url)
                _connectedRelayCount.value = sockets.size
                if (sockets.isEmpty()) {
                    _status.value = RelayStatus.DISCONNECTED
                }
                if (enabled && _hasInternet.value && activeSlotUrls.contains(url)) {
                    val fails = (failureCounts[url] ?: 0) + 1
                    failureCounts[url] = fails
                    scheduleReconnectWithBackoff(url, fails)
                }
                publishHealthSnapshot()
            }
        })
    }

    private fun scheduleReconnectWithBackoff(url: String, failCount: Int) {
        if (!enabled || !_hasInternet.value) return
        val stepIdx = (failCount - 1).coerceIn(0, BACKOFF_STEPS_MS.lastIndex)
        val baseMs = BACKOFF_STEPS_MS[stepIdx]
        val jitterMs = (baseMs * 0.25).toInt().coerceAtLeast(500)
        val waitMs = baseMs + csprng.nextInt(jitterMs)

        reconnectJobs[url]?.cancel()
        reconnectJobs[url] = scope.launch {
            delay(waitMs)
            if (enabled && _hasInternet.value && activeSlotUrls.contains(url) && !sockets.containsKey(url)) {
                initWebSocket(url)
            }
        }
    }

    private fun handleIncomingRelayText(text: String) {
        when (val msg = EventBuilder.parseRelayMessage(text)) {
            is RelayMessage.Event -> {
                val evt = msg.event
                if (evt.id.length >= 16 && markSeenIfNew(evt.id)) {
                    if (EventBuilder.verifySignature(evt)) {
                        _events.tryEmit(evt)
                    }
                }
            }
            is RelayMessage.Ok -> {
                _publishAcks.tryEmit(msg)
            }
            else -> Unit
        }
    }

    private fun publishHealthSnapshot() {
        val map = linkedMapOf<String, RelayHealth>()
        val pool = synchronized(poolLock) { prioritizedPool.toList() }
        val slots = synchronized(poolLock) { activeSlotUrls.toSet() }
        for (url in pool) {
            map[url] = when {
                !enabled || !_hasInternet.value -> RelayHealth.OFFLINE
                sockets.containsKey(url) -> RelayHealth.CONNECTED
                connectingUrls.contains(url) -> RelayHealth.CONNECTING
                (failureCounts[url] ?: 0) > 0 -> RelayHealth.BACKOFF
                slots.contains(url) -> RelayHealth.CONNECTING
                else -> RelayHealth.STANDBY
            }
        }
        _relayHealthMap.value = map
    }

    /**
     * Publishes an event to all open persistent relays AND any foreign peer inbox relays (Cross-Relay Routing).
     * Returns true if dispatched to at least one socket (or queued onto an opening ephemeral peer relay).
     */
    fun publish(event: NostrEvent, targetPeerRelays: List<String> = emptyList()): Boolean {
        if (!enabled || !_hasInternet.value) return false
        val wire = EventBuilder.toWirePublish(event)
        var sentAny = false

        // 1. Send to our own active persistent relays
        sockets.values.forEach { ws ->
            if (ws.send(wire)) sentAny = true
        }

        // 2. Cross-Relay Inbox Routing: deliver directly to recipient's custom relay(s) if not already connected!
        val foreignRelays = targetPeerRelays
            .map { it.trim().lowercase() }
            .filter { it.startsWith("wss://") || it.startsWith("ws://") }
            .distinct()
            .filterNot { sockets.containsKey(it) }
            .take(3)

        for (relayUrl in foreignRelays) {
            if (sendViaEphemeralSocket(relayUrl, wire)) {
                sentAny = true
            }
        }
        return sentAny
    }

    private fun sendViaEphemeralSocket(url: String, wire: String): Boolean {
        ephemeralSockets[url]?.let { existing ->
            refreshEphemeralIdleTimer(url)
            if (existing.send(wire)) return true
        }

        val queue = ephemeralPendingWires.computeIfAbsent(url) { mutableListOf() }
        val shouldOpen = synchronized(queue) {
            val wasEmpty = queue.isEmpty()
            if (queue.size < 16) queue.add(wire)
            wasEmpty
        }
        if (!shouldOpen) return true

        val request = try {
            Request.Builder().url(url).build()
        } catch (_: Exception) {
            ephemeralPendingWires.remove(url)
            return false
        }

        okhttp.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                ephemeralSockets[url] = ws
                val pending = ephemeralPendingWires.remove(url)
                if (pending != null) {
                    val copy = synchronized(pending) { pending.toList() }
                    copy.forEach { ws.send(it) }
                }
                refreshEphemeralIdleTimer(url)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleIncomingRelayText(text)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                ephemeralSockets.remove(url)
                ephemeralPendingWires.remove(url)
                ephemeralCloseJobs.remove(url)?.cancel()
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                ephemeralSockets.remove(url)
                ephemeralCloseJobs.remove(url)?.cancel()
            }
        })
        return true
    }

    private fun refreshEphemeralIdleTimer(url: String) {
        ephemeralCloseJobs[url]?.cancel()
        ephemeralCloseJobs[url] = scope.launch {
            delay(EPHEMERAL_IDLE_MS)
            ephemeralSockets.remove(url)?.close(1000, null)
            ephemeralPendingWires.remove(url)
            ephemeralCloseJobs.remove(url)
        }
    }

    fun subscribe(subId: String, vararg filters: Filter) {
        val wire = EventBuilder.toWireSubscribe(subId, *filters)
        activeSubscriptions[subId] = wire
        sockets.values.forEach { it.send(wire) }
    }

    fun unsubscribe(subId: String) {
        activeSubscriptions.remove(subId)
        val wire = EventBuilder.toWireClose(subId)
        sockets.values.forEach { it.send(wire) }
    }

    private fun markSeenIfNew(hexId: String): Boolean {
        val key = parseHex64(hexId)
        if (key == 0L) return true
        synchronized(ringLock) {
            for (i in 0 until RING_SIZE) {
                if (seenRing[i] == key) return false
            }
            seenRing[ringCursor] = key
            ringCursor = (ringCursor + 1) % RING_SIZE
            return true
        }
    }

    private fun parseHex64(hex: String): Long {
        var acc = 0L
        val len = minOf(16, hex.length)
        for (i in 0 until len) {
            val c = hex[i]
            val v = when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'f' -> c - 'a' + 10
                in 'A'..'F' -> c - 'A' + 10
                else -> 0
            }
            acc = (acc shl 4) or v.toLong()
        }
        return acc
    }
}
