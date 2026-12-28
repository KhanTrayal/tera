package com.tera.app.data

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.net.wifi.WifiManager
import androidx.core.content.ContextCompat
import com.tera.app.crypto.AppSettingsStore
import com.tera.app.crypto.BackupContactDto
import com.tera.app.crypto.BackupManager
import com.tera.app.crypto.KeyManager
import com.tera.app.crypto.LocalKeystoreVault
import com.tera.app.crypto.Nip44
import com.tera.app.crypto.PqDoubleRatchet
import com.tera.app.crypto.RatchetStore
import com.tera.app.crypto.SecureMemory
import com.tera.app.crypto.TeraBackupPayload
import com.tera.app.crypto.fromHex
import com.tera.app.nearby.AdaptiveTransportSelector
import com.tera.app.nearby.BinaryMeshProtocol
import com.tera.app.nearby.BleNearbyTransport
import com.tera.app.nearby.IncomingNearbyRequest
import com.tera.app.nearby.LanMeshTransport
import com.tera.app.nearby.NearbyPeer
import com.tera.app.nearby.NearbyPermissionHelper
import com.tera.app.nearby.NearbyTransportKind
import com.tera.app.nearby.PeerLinkState
import com.tera.app.nearby.TeraBackgroundService
import com.tera.app.nearby.TeraNotificationHelper
import com.tera.app.nearby.WifiDirectTransport
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import com.tera.app.nostr.EventBuilder
import com.tera.app.nostr.Filter
import com.tera.app.nostr.Nip59GiftWrap
import com.tera.app.nostr.NostrClient
import com.tera.app.nostr.NostrEvent
import com.tera.app.nostr.NostrKind
import com.tera.app.nostr.RelayMessage
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Unified Hybrid Messaging & Proximity Orchestrator for Tera 2.0.
 *
 * Bridges:
 *  - Local Room DB (WAL mode + AndroidKeyStore at-rest message encryption)
 *  - Per-peer Mutex Hybrid PQ Double Ratchet (Amortized SPQR)
 *  - Outbox Store-and-Forward (encrypts ONCE, safely retries across Online + Nearby without double-ratcheting)
 *  - Online Nostr NIP-59 Relays (with real RelayMessage.Ok ACK delivery morphing)
 *  - Offline Native BLE L2CAP/GATT + Local Wi-Fi LAN mDNS Mesh
 */
@Singleton
class ChatRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val contactDao: ContactDao,
    private val messageDao: MessageDao,
    private val outboxDao: OutboxDao,
    private val vault: LocalKeystoreVault,
    private val keyManager: KeyManager,
    private val ratchetStore: RatchetStore,
    private val settingsStore: AppSettingsStore,
    private val nostrClient: NostrClient,
    private val bleTransport: BleNearbyTransport,
    private val lanTransport: LanMeshTransport,
    private val wifiDirectTransport: WifiDirectTransport,
    private val notificationHelper: TeraNotificationHelper
) {
    companion object {
        private const val TAG_ENC = "enc"
        private const val TAG_MSG_ID = "mid"
        private const val TAG_BUNDLE = "pqbundle"
        private const val TAG_RELAY = "r"
        private const val ENC_SPQR = "spqr-v1"
        private const val ENC_NIP44 = "nip44-v2"
        private const val ENC_DIRECT = "nip59-direct"
        private val AVATAR_PALETTE = listOf("#121211", "#5E5D59", "#DC3E26", "#EBE9E3")
    }

    data class RadioReadiness(
        val hasPermissions: Boolean = false,
        val btEnabled: Boolean = false,
        val wifiEnabled: Boolean = false,
        val needsLocationToggle: Boolean = false
    ) {
        val anyOfflineRadioLive: Boolean
            get() = hasPermissions && !needsLocationToggle && (btEnabled || wifiEnabled)
    }

    @Serializable
    private data class NearbyHelloPayload(
        val pubkeyHex: String,
        val displayName: String,
        val preKeyBundle: PqDoubleRatchet.PreKeyBundle? = null,
        val senderRelays: List<String> = emptyList(),
        val senderL2capPsm: Int = 0
    )

    @Serializable
    private data class NearbyMessagePayload(
        val msgId: String,
        val senderPubHex: String,
        val senderName: String = "",
        val encMode: String,
        val body: String,
        val createdAtMs: Long,
        val senderBundle: PqDoubleRatchet.PreKeyBundle? = null,
        val senderRelays: List<String> = emptyList(),
        val senderL2capPsm: Int = 0
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = EventBuilder.json
    private val subId = "tera_dm_${System.currentTimeMillis()}"

    private val _isForeground = MutableStateFlow(true)
    private val _isNearbyScreenVisible = MutableStateFlow(false)
    private val _activeChatPeerPub = MutableStateFlow<String?>(null)
    private val lastSelectedTransport = ConcurrentHashMap<String, NearbyTransportKind>()
    private val peerFlushMutexes = ConcurrentHashMap<String, Mutex>()
    private val lastMessageAttemptMs = ConcurrentHashMap<String, Long>()
    private val pendingHelloAckTargets = ConcurrentHashMap.newKeySet<String>()

    // 2-Way Mutual Nearby Handshake state (Incoming Accept/Decline requests + Outgoing Pending hashes)
    private val pendingHelloPayloads = ConcurrentHashMap<String, NearbyHelloPayload>()
    private val _incomingRequests = MutableStateFlow<List<IncomingNearbyRequest>>(emptyList())
    val incomingRequests: StateFlow<List<IncomingNearbyRequest>> = _incomingRequests.asStateFlow()

    private val _sentRequestHashes = MutableStateFlow<Set<String>>(emptySet())
    val sentRequestHashes: StateFlow<Set<String>> = _sentRequestHashes.asStateFlow()

    private val _radioReadiness = MutableStateFlow(queryCurrentRadioReadiness())
    val radioReadiness: StateFlow<RadioReadiness> = _radioReadiness.asStateFlow()
    private var hardwareReceiverRegistered = false

    private fun queryCurrentRadioReadiness(): RadioReadiness = RadioReadiness(
        hasPermissions = NearbyPermissionHelper.hasNearbyPermissions(context),
        btEnabled = NearbyPermissionHelper.isBluetoothEnabled(context),
        wifiEnabled = NearbyPermissionHelper.isWifiEnabled(context),
        needsLocationToggle = NearbyPermissionHelper.needsLocationServicesEnabled(context)
    )

    private val hardwareStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            onHardwareOrPermissionChanged()
        }
    }

    /**
     * Global OS Hardware & Permission Auto-Recovery:
     * Fires automatically on Bluetooth ON/OFF, Wi-Fi ON/OFF, Location GPS ON/OFF, and Activity ON_RESUME!
     * Eliminates ANY need for the user to restart the app or toggle Nearby OFF/ON after changing settings!
     */
    fun onHardwareOrPermissionChanged() {
        val prev = _radioReadiness.value
        val next = queryCurrentRadioReadiness()
        _radioReadiness.value = next

        val btJustTurnedOn = !prev.btEnabled && next.btEnabled
        val wifiJustTurnedOn = !prev.wifiEnabled && next.wifiEnabled
        val locJustUnlocked = prev.needsLocationToggle && !next.needsLocationToggle
        val permJustGranted = !prev.hasPermissions && next.hasPermissions

        if (!next.btEnabled && prev.btEnabled) {
            bleTransport.stop()
        }
        if (!next.wifiEnabled && prev.wifiEnabled) {
            lanTransport.stop()
            wifiDirectTransport.stopAll()
        }

        if ((btJustTurnedOn || wifiJustTurnedOn || locJustUnlocked || permJustGranted) &&
            settingsStore.settings.value.offlineNearbyEnabled && started
        ) {
            scope.launch {
                // Allow 350ms for Android Bluetooth / Wi-Fi system daemons to bind cleanly after STATE_ON
                if (btJustTurnedOn || wifiJustTurnedOn) delay(350L)
                refreshNearbyRadios()
            }
        }
    }

    private fun registerGlobalHardwareMonitor() {
        if (hardwareReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(LocationManager.PROVIDERS_CHANGED_ACTION)
            addAction(LocationManager.MODE_CHANGED_ACTION)
        }
        runCatching {
            ContextCompat.registerReceiver(
                context,
                hardwareStateReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            hardwareReceiverRegistered = true
        }
    }

    val relayStatus = nostrClient.status
    val connectedRelayCount = nostrClient.connectedRelayCount
    val relayHealthMap = nostrClient.relayHealthMap
    val hasInternet = nostrClient.hasInternet
    val settings = settingsStore.settings
    val userProfile = keyManager.profile

    /**
     * Live fused nearby peers across ALL 3 offline radios:
     *  - BLE RSSI (0-25m primary, ultra-low power)
     *  - Local Wi-Fi LAN mDNS (same router/AP, fastest)
     *  - Wi-Fi Direct P2P DNS-SD (25-150m, works across different SSIDs or no SSID!)
     * Applies AdaptiveTransportSelector hysteresis to choose 1 optimal transport per peer.
     */
    val nearbyPeers: StateFlow<List<NearbyPeer>> = combine(
        bleTransport.discoveredPeers,
        lanTransport.lanPeers,
        wifiDirectTransport.p2pPeers,
        contactDao.observeAll()
    ) { bleMap, lanMap, p2pMap, contacts ->
        val contactByShortHash = contacts.associateBy { it.shortHashHex.lowercase() }
        val rollingToContact = buildRollingTagMap(contacts)

        // Collect all discovered shortHash keys across BLE, LAN, and Wi-Fi Direct
        data class RawAcc(
            var ble: BleNearbyTransport.BleDiscoveredPeer? = null,
            var lan: LanMeshTransport.LanPeer? = null,
            var p2p: WifiDirectTransport.WifiDirectPeer? = null,
            var contact: ContactEntity? = null
        )

        val buckets = linkedMapOf<String, RawAcc>()
        bleMap.values.forEach { bp ->
            val c = if (bp.isRollingStealth) rollingToContact[bp.tagHex.lowercase()] else contactByShortHash[bp.tagHex.lowercase()]
            val key = (c?.shortHashHex ?: bp.tagHex).lowercase()
            val acc = buckets.getOrPut(key) { RawAcc() }
            acc.ble = bp
            if (c != null) acc.contact = c
        }
        lanMap.values.forEach { lp ->
            val key = lp.shortHashHex.lowercase()
            val acc = buckets.getOrPut(key) { RawAcc() }
            acc.lan = lp
            if (acc.contact == null) acc.contact = contactByShortHash[key]
        }
        p2pMap.values.forEach { wp ->
            val key = wp.shortHashHex.lowercase()
            val acc = buckets.getOrPut(key) { RawAcc() }
            acc.p2p = wp
            if (acc.contact == null) acc.contact = contactByShortHash[key]
        }

        buckets.entries.map { (key, acc) ->
            val ble = acc.ble
            val lan = acc.lan
            val p2p = acc.p2p
            val contact = acc.contact

            val chosen = AdaptiveTransportSelector.chooseBestTransport(
                hasLan = lan != null,
                hasBle = ble != null,
                bleL2capPsm = ble?.l2capPsm ?: 0,
                bleMeters = ble?.distanceMeters ?: 999f,
                bleBars = ble?.signalBars ?: 0,
                hasWifiDirect = p2p != null,
                previousTransport = lastSelectedTransport[key]
            )
            lastSelectedTransport[key] = chosen

            val btBars = ble?.signalBars ?: 0
            val wifiBars = when {
                lan != null -> 3
                p2p != null -> p2p.signalBars
                else -> 0
            }
            val meters = when {
                ble != null -> ble.distanceMeters
                lan != null -> 12f
                p2p != null -> p2p.estimatedMeters
                else -> 35f
            }
            val bestBars = maxOf(btBars, wifiBars).coerceAtLeast(1)
            val name = contact?.displayName ?: ble?.shortName ?: lan?.displayName ?: p2p?.displayName ?: "Nearby"
            val linkState = when {
                contact != null && (lan != null || p2p != null || (ble != null && ble.distanceMeters <= 16f)) -> PeerLinkState.CONNECTED
                contact != null -> PeerLinkState.IN_RANGE
                else -> PeerLinkState.NEARBY_UNKNOWN
            }
            val lastSeen = maxOf(ble?.lastSeenMs ?: 0L, lan?.lastSeenMs ?: 0L, p2p?.lastSeenMs ?: 0L)

            NearbyPeer(
                id = contact?.pubkeyHex ?: key,
                pubkeyHex = contact?.pubkeyHex,
                shortHashHex = key,
                displayName = name,
                initials = computeInitials(name),
                avatarColorHex = contact?.avatarColorHex ?: "#EBE9E3",
                distanceMeters = meters,
                signalBars = bestBars,
                btSignalBars = btBars,
                wifiSignalBars = wifiBars,
                linkState = linkState,
                transportKind = chosen,
                peerHasInternet = p2p?.hasInternet ?: false,
                isContact = contact != null,
                lastSeenMs = lastSeen,
                bleAddress = ble?.bleAddress,
                l2capPsm = ble?.l2capPsm ?: 0,
                lanHost = lan?.host,
                lanPort = lan?.port ?: 0,
                wifiDirectAddress = p2p?.deviceAddress,
                wifiDirectPort = p2p?.tcpPort ?: 0
            )
        }.sortedBy { it.distanceMeters }
    }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private var started = false

    fun ensureStarted() {
        if (started || !keyManager.isOnboarded()) return
        started = true
        registerGlobalHardwareMonitor()
        _radioReadiness.value = queryCurrentRadioReadiness()
        val kp = keyManager.getOrCreateKeypair()
        ratchetStore.getOrCreatePreKeyBundle(kp.publicKeyHex)

        // Observe settings changes reactively (including custom relay pool updates)
        scope.launch {
            settingsStore.settings.collect { s ->
                bleTransport.setMultiHopRelayEnabled(s.multiHopRelayEnabled)
                nostrClient.configurePool(s.customRelays, s.disabledDefaultRelays)
                applyTransportState(s.onlineRelaysEnabled, s.offlineNearbyEnabled)
            }
        }

        // Collect incoming Nostr NIP-59 events
        scope.launch {
            nostrClient.events.collect { event ->
                if (event.kind == NostrKind.GIFT_WRAP) {
                    handleIncomingNostrGiftWrap(event)
                }
            }
        }

        // Collect Nostr Relay OK acknowledgments -> morph QUEUED -> SENT_ONLINE
        scope.launch {
            nostrClient.publishAcks.collect { ok ->
                if (ok.accepted) {
                    outboxDao.getByNostrEventId(ok.eventId)?.let { pending ->
                        messageDao.updateDeliveryState(pending.messageId, DeliveryState.SENT_ONLINE)
                        outboxDao.remove(pending.messageId)
                    }
                }
            }
        }

        // Flush Outbox whenever relays connect
        scope.launch {
            nostrClient.connectedRelayCount.collect { count ->
                if (count > 0) flushOutboxOnline()
            }
        }

        // Collect incoming Offline Mesh frames (BLE + Wi-Fi LAN + Wi-Fi Direct)
        scope.launch {
            bleTransport.incomingFrames.collect { handleIncomingMeshFrame(it, isWifi = false) }
        }
        scope.launch {
            lanTransport.incomingFrames.collect { handleIncomingMeshFrame(it, isWifi = true) }
        }
        scope.launch {
            wifiDirectTransport.incomingFrames.collect { handleIncomingMeshFrame(it, isWifi = true) }
        }

        // Yield 2.4 GHz Wi-Fi Direct channel-sweep whenever a BLE transfer is actively in flight!
        scope.launch {
            bleTransport.isTransferInFlight.collect { inFlight ->
                wifiDirectTransport.setBleTransferPaused(inFlight)
            }
        }

        // Keep Wi-Fi Direct net=0/1 TXT flag synchronized with live internet reachability
        scope.launch {
            nostrClient.hasInternet.collect { hasNet ->
                wifiDirectTransport.updateInternetFlag(hasNet)
            }
        }

        // Opportunistically flush Outbox & pending HELLO_ACKs whenever a peer enters Nearby range
        scope.launch {
            nearbyPeers.collect { peers ->
                peers.forEach { peer ->
                    val hash = peer.shortHashHex.lowercase()
                    if (pendingHelloAckTargets.contains(hash)) {
                        if (sendHelloAckToShortHash(hash)) {
                            pendingHelloAckTargets.remove(hash)
                        }
                    }
                    if (peer.pubkeyHex != null) {
                        flushOutboxNearby(peer)
                    }
                }
            }
        }

        // Gentle 6-second periodic Outbox retry sweep while foregrounded & offline nearby is active
        scope.launch {
            while (isActive) {
                delay(6_000L)
                if (_isForeground.value && settingsStore.settings.value.offlineNearbyEnabled) {
                    val peersByPub = nearbyPeers.value
                        .filter { it.pubkeyHex != null }
                        .associateBy { it.pubkeyHex!!.lowercase() }
                    if (peersByPub.isNotEmpty()) {
                        outboxDao.getPendingAll().forEach { item ->
                            peersByPub[item.peerPubkey.lowercase()]?.let { peer ->
                                deliverOutboxViaNearby(item, peer)
                            }
                        }
                    }
                }
            }
        }
    }

    fun onAppForegroundChanged(inForeground: Boolean) {
        _isForeground.value = inForeground
        val s = settingsStore.settings.value
        if (!started && keyManager.isOnboarded()) ensureStarted()
        if (!started) return

        if (inForeground) {
            TeraBackgroundService.stop(context)
            onHardwareOrPermissionChanged()
            nostrClient.resetBackoffsAndReconnect()
            applyTransportState(s.onlineRelaysEnabled, s.offlineNearbyEnabled)
        } else {
            if (s.appLockEnabled) {
                vault.clearDecryptCache()
            }
            // In background: keep zero background cost for Wi-Fi Direct (only hardware BLE standby if enabled)
            wifiDirectTransport.stopAll()
            if (s.offlineNearbyEnabled && NearbyPermissionHelper.hasNearbyPermissions(context)) {
                // Switch BLE beacon to anti-tracking 15-min rolling tag & start compliant standby service
                startBleWithCurrentMode(stealthBackground = true)
                TeraBackgroundService.start(context)
            } else {
                bleTransport.stop()
                lanTransport.stop()
                TeraBackgroundService.stop(context)
            }
            if (!s.onlineRelaysEnabled) {
                nostrClient.disconnect()
            }
        }
    }

    fun setNearbyScreenVisible(visible: Boolean) {
        _isNearbyScreenVisible.value = visible
        updateOnDemandWifiDirect()
        val s = settingsStore.settings.value
        if (s.offlineNearbyEnabled && started) {
            startBleWithCurrentMode(stealthBackground = !_isForeground.value)
        }
    }

    /**
     * Called when entering/leaving a Chat Room: prepares on-demand Wi-Fi Direct discovery if Offline Nearby
     * is enabled so long-range (>22m) or Wi-Fi-only peers auto-switch seamlessly without background drain.
     */
    fun setActiveChatPeer(peerPubkey: String?) {
        _activeChatPeerPub.value = peerPubkey?.lowercase()
        updateOnDemandWifiDirect()
    }

    private fun updateOnDemandWifiDirect() {
        val s = settingsStore.settings.value
        val kp = keyManager.loadKeypair()
        val activeChatPub = _activeChatPeerPub.value
        // In ChatScreen, DO NOT run 2.4 GHz Wi-Fi Direct sweeps if the peer is already within BLE / LAN range!
        val chatPeerNeedsLongRangeWifi = if (activeChatPub != null) {
            val near = findNearbyPeerForPubkey(activeChatPub)
            near == null || (near.btSignalBars == 0 && near.lanHost == null) || near.distanceMeters > 22f
        } else false

        val shouldDiscover = _isForeground.value &&
            s.offlineNearbyEnabled &&
            kp != null &&
            (_isNearbyScreenVisible.value || chatPeerNeedsLongRangeWifi)

        if (shouldDiscover && kp != null) {
            val shortHash = KeyManager.shortPubkeyHashHex(kp.publicKeyHex)
            val name = keyManager.loadProfile().displayName.ifBlank { "Tera" }
            wifiDirectTransport.startDiscovery(shortHash, name, nostrClient.hasInternet.value)
        } else {
            wifiDirectTransport.stopDiscovery()
            if (activeChatPub == null && !_isNearbyScreenVisible.value) {
                wifiDirectTransport.teardownP2pGroup()
            }
        }
    }

    fun refreshRelays() {
        nostrClient.resetBackoffsAndReconnect()
    }

    /** Re-initializes BLE/Wi-Fi transports cleanly right after user enables Bluetooth or Wi-Fi. */
    fun refreshNearbyRadios() {
        val s = settingsStore.settings.value
        if (s.offlineNearbyEnabled && started) {
            val kp = keyManager.loadKeypair() ?: return
            val shortHash = KeyManager.shortPubkeyHashHex(kp.publicKeyHex)
            val name = keyManager.loadProfile().displayName.ifBlank { "Tera" }
            lanTransport.stop()
            lanTransport.start(shortHash, name)
            startBleWithCurrentMode(stealthBackground = !_isForeground.value, forceRestartServers = true)
            updateOnDemandWifiDirect()
        }
    }

    private fun applyTransportState(onlineEnabled: Boolean, nearbyEnabled: Boolean) {
        val kp = keyManager.loadKeypair() ?: return
        if (onlineEnabled) {
            nostrClient.connect()
            nostrClient.subscribe(
                subId,
                Filter(
                    kinds = listOf(NostrKind.GIFT_WRAP),
                    pTags = listOf(kp.publicKeyHex),
                    limit = 200
                )
            )
        } else {
            nostrClient.unsubscribe(subId)
            nostrClient.disconnect()
        }

        if (nearbyEnabled) {
            val shortHash = KeyManager.shortPubkeyHashHex(kp.publicKeyHex)
            val name = keyManager.loadProfile().displayName.ifBlank { "Tera" }
            lanTransport.start(shortHash, name)
            startBleWithCurrentMode(stealthBackground = !_isForeground.value)
            updateOnDemandWifiDirect()
        } else {
            bleTransport.stop()
            lanTransport.stop()
            wifiDirectTransport.stopAll()
            TeraBackgroundService.stop(context)
        }
    }

    private fun startBleWithCurrentMode(stealthBackground: Boolean, forceRestartServers: Boolean = false) {
        val kp = keyManager.loadKeypair() ?: return
        if (!NearbyPermissionHelper.hasNearbyPermissions(context)) return
        val shortHash6 = KeyManager.shortPubkeyHash(kp.publicKeyHex)
        val displayName = keyManager.loadProfile().displayName.ifBlank { "Tera" }
        // Pass beaconFactory(livePsm) so L2CAP server opens FIRST and beacon NEVER advertises psm = 0!
        bleTransport.start(
            beaconFactory = { livePsm ->
                if (stealthBackground) {
                    BinaryMeshProtocol.encodeStealthRollingBeacon(shortHash6, livePsm)
                } else {
                    BinaryMeshProtocol.encodeOpenBeacon(
                        shortHash6 = shortHash6,
                        l2capPsm = livePsm,
                        displayName = displayName
                    )
                }
            },
            foregroundHighPriority = _isNearbyScreenVisible.value && !stealthBackground,
            forceRestartServers = forceRestartServers
        )
    }

    // ── Contacts & Conversations ─────────────────────────────────────────────

    fun observeContacts(): Flow<List<ContactEntity>> = contactDao.observeAll()

    fun observeContact(pubkeyHex: String): Flow<ContactEntity?> =
        contactDao.observeByPubkey(pubkeyHex.lowercase())

    fun observeMessages(peerPubkey: String): Flow<List<DecryptedMessage>> =
        messageDao.observeRecentForPeer(peerPubkey.lowercase(), limit = 200).map { rows ->
            rows.map { row ->
                val text = vault.decryptString(row.bodyEnc, aad = row.id) ?: ""
                DecryptedMessage(
                    id = row.id,
                    peerPubkey = row.peerPubkey,
                    isOwn = row.isOwn,
                    text = text,
                    createdAtMs = row.createdAt,
                    deliveryState = row.deliveryState
                )
            }
        }

    fun decryptPreview(encryptedPreview: String, pubkeyHex: String): String {
        if (encryptedPreview.isBlank()) return ""
        return vault.decryptString(encryptedPreview, aad = "preview_$pubkeyHex") ?: ""
    }

    suspend fun addOrGetContact(inviteTokenOrHex: String, optionalName: String = ""): ContactEntity {
        val parsed = KeyManager.parseInviteCode(inviteTokenOrHex)
        val pubHex = parsed.pubkeyHex
        val relaysCsv = parsed.relayHints.joinToString(",")
        val existing = contactDao.getByPubkey(pubHex)
        if (existing != null) {
            var updated = existing
            if (optionalName.isNotBlank() && optionalName.trim() != existing.displayName) {
                contactDao.updateName(pubHex, optionalName.trim())
                updated = updated.copy(displayName = optionalName.trim())
            }
            if (relaysCsv.isNotBlank() && relaysCsv != existing.preferredRelays) {
                contactDao.updatePreferredRelays(pubHex, relaysCsv)
                updated = updated.copy(preferredRelays = relaysCsv)
            }
            return updated
        }

        val shortHash = KeyManager.shortPubkeyHashHex(pubHex)
        val name = optionalName.trim().ifBlank { "Peer ${pubHex.take(6).uppercase()}" }
        val colorIndex = (pubHex.take(2).toIntOrNull(16) ?: 0) % AVATAR_PALETTE.size
        val entity = ContactEntity(
            pubkeyHex = pubHex,
            shortHashHex = shortHash,
            displayName = name,
            avatarColorHex = AVATAR_PALETTE[colorIndex],
            addedAt = System.currentTimeMillis(),
            preferredRelays = relaysCsv
        )
        contactDao.upsert(entity)
        announcePreKeyBundle(pubHex)
        return entity
    }

    private suspend fun updatePeerRelayHints(peerPubHex: String, relayHints: List<String>) {
        val clean = relayHints.mapNotNull { AppSettingsStore.normalizeRelayUrl(it) }.distinct().take(3)
        if (clean.isEmpty()) return
        val csv = clean.joinToString(",")
        val existing = contactDao.getByPubkey(peerPubHex.lowercase())
        if (existing != null && existing.preferredRelays != csv) {
            contactDao.updatePreferredRelays(peerPubHex.lowercase(), csv)
        }
    }

    private suspend fun getPeerRelayHints(peerPubHex: String): List<String> {
        val csv = contactDao.getByPubkey(peerPubHex.lowercase())?.preferredRelays.orEmpty()
        if (csv.isBlank()) return emptyList()
        return csv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }

    /**
     * Initiates a verified 2-way Nearby connection request (`TYPE_HELLO`).
     * Returns true ONLY if the remote device genuinely ACK'd receiving our request!
     */
    suspend fun sendNearbyConnectionRequest(peer: NearbyPeer): Boolean {
        val hash = peer.shortHashHex.lowercase()
        // Zero-ritual convergence: if this peer ALREADY sent us a request and user taps "Add" on their row,
        // treat it immediately as mutual consent (Accept)!
        val existingIncoming = _incomingRequests.value.firstOrNull {
            it.shortHashHex.equals(hash, ignoreCase = true)
        }
        if (existingIncoming != null) {
            return acceptIncomingNearbyRequest(existingIncoming) != null
        }

        val kp = keyManager.loadKeypair() ?: return false
        val priv = keyManager.getPrivKeyBytes() ?: return false
        // Record outgoing hash BEFORE transmitting so an instantaneous synchronous/loopback TYPE_HELLO_ACK
        // from an already-contact or mutual-Add peer can NEVER arrive before _sentRequestHashes is updated!
        _sentRequestHashes.value = _sentRequestHashes.value + hash
        return try {
            val hello = NearbyHelloPayload(
                pubkeyHex = kp.publicKeyHex,
                displayName = keyManager.loadProfile().displayName.ifBlank { "Tera" },
                preKeyBundle = ratchetStore.getOrCreatePreKeyBundle(kp.publicKeyHex),
                senderRelays = settingsStore.settings.value.customRelays.take(3),
                senderL2capPsm = bleTransport.currentL2capPsm()
            )
            val frame = BinaryMeshProtocol.signFrame(
                BinaryMeshProtocol.MeshFrame(
                    type = BinaryMeshProtocol.TYPE_HELLO,
                    ttl = 1,
                    msgId = BinaryMeshProtocol.randomMsgId(),
                    senderHash = KeyManager.shortPubkeyHash(kp.publicKeyHex),
                    recipientHash = peer.shortHashHex.fromHex().copyOf(6),
                    payload = json.encodeToString(hello).encodeToByteArray()
                ),
                priv
            )
            val delivered = sendMeshFrameDirect(peer, frame)
            if (!delivered) {
                val alreadyAddedByAck = contactDao.getAll().any { it.shortHashHex.equals(hash, ignoreCase = true) }
                if (!alreadyAddedByAck) {
                    _sentRequestHashes.value = _sentRequestHashes.value - hash
                }
            }
            delivered
        } catch (_: Exception) {
            val alreadyAddedByAck = contactDao.getAll().any { it.shortHashHex.equals(hash, ignoreCase = true) }
            if (!alreadyAddedByAck) {
                _sentRequestHashes.value = _sentRequestHashes.value - hash
            }
            false
        } finally {
            SecureMemory.wipe(priv)
        }
    }

    /**
     * User explicitly taps Accept on an incoming Nearby connection request:
     *  1. Saves requester as contact + PreKeyBundle + relay hints
     *  2. Immediately sends `TYPE_HELLO_ACK` back over Nearby so BOTH phones switch to Chat!
     */
    suspend fun acceptIncomingNearbyRequest(req: IncomingNearbyRequest): ContactEntity? {
        val pub = req.pubkeyHex.lowercase()
        notificationHelper.dismissRequestNotification(pub)
        val hello = pendingHelloPayloads.remove(pub)
        _incomingRequests.value = _incomingRequests.value.filterNot { it.pubkeyHex.equals(pub, ignoreCase = true) }

        hello?.preKeyBundle?.let { ratchetStore.savePeerBundle(it) }
        val contact = addOrGetContact(pub, hello?.displayName ?: req.displayName)
        if (!hello?.senderRelays.isNullOrEmpty()) {
            updatePeerRelayHints(pub, hello!!.senderRelays)
        }
        _sentRequestHashes.value = _sentRequestHashes.value - contact.shortHashHex.lowercase()

        // Send TYPE_HELLO_ACK back to requester so their phone ALSO adds us automatically!
        scheduleHelloAckWithRetries(contact.shortHashHex.lowercase())
        return contact
    }

    private fun scheduleHelloAckWithRetries(hashLower: String) {
        pendingHelloAckTargets.add(hashLower)
        scope.launch {
            val delays = longArrayOf(0L, 350L, 1_100L, 2_500L)
            for (waitMs in delays) {
                if (waitMs > 0L) delay(waitMs)
                if (!pendingHelloAckTargets.contains(hashLower)) break
                if (sendHelloAckToShortHash(hashLower)) {
                    pendingHelloAckTargets.remove(hashLower)
                    break
                }
            }
        }
    }

    fun declineIncomingNearbyRequest(pubkeyHex: String) {
        val pub = pubkeyHex.lowercase()
        notificationHelper.dismissRequestNotification(pub)
        pendingHelloPayloads.remove(pub)
        _incomingRequests.value = _incomingRequests.value.filterNot { it.pubkeyHex.equals(pub, ignoreCase = true) }
    }

    private suspend fun sendHelloAckToShortHash(targetShortHashHex: String): Boolean {
        val targetPeer = nearbyPeers.value.firstOrNull {
            it.shortHashHex.equals(targetShortHashHex, ignoreCase = true)
        } ?: return false
        val kp = keyManager.loadKeypair() ?: return false
        val priv = keyManager.getPrivKeyBytes() ?: return false
        return try {
            val ack = NearbyHelloPayload(
                pubkeyHex = kp.publicKeyHex,
                displayName = keyManager.loadProfile().displayName.ifBlank { "Tera" },
                preKeyBundle = ratchetStore.getOrCreatePreKeyBundle(kp.publicKeyHex),
                senderRelays = settingsStore.settings.value.customRelays.take(3),
                senderL2capPsm = bleTransport.currentL2capPsm()
            )
            val frame = BinaryMeshProtocol.signFrame(
                BinaryMeshProtocol.MeshFrame(
                    type = BinaryMeshProtocol.TYPE_HELLO_ACK,
                    ttl = 1,
                    msgId = BinaryMeshProtocol.randomMsgId(),
                    senderHash = KeyManager.shortPubkeyHash(kp.publicKeyHex),
                    recipientHash = targetShortHashHex.fromHex().copyOf(6),
                    payload = json.encodeToString(ack).encodeToByteArray()
                ),
                priv
            )
            sendMeshFrameDirect(targetPeer, frame)
        } catch (_: Exception) {
            false
        } finally {
            SecureMemory.wipe(priv)
        }
    }

    suspend fun markConversationRead(peerPubkey: String) {
        contactDao.clearUnread(peerPubkey.lowercase())
    }

    // ── Hybrid Message Sending (Encrypt Once -> Store-and-Forward Outbox) ────

    suspend fun sendMessage(peerPubkeyRaw: String, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val peerPub = peerPubkeyRaw.lowercase()
        val kp = keyManager.loadKeypair() ?: return
        val nowMs = System.currentTimeMillis()
        val msgId = UUID.randomUUID().toString()

        // 1. Persist immediately as QUEUED (encrypted at rest in AndroidKeyStore)
        val bodyEnc = vault.encryptString(clean, aad = msgId)
        val previewEnc = vault.encryptString(clean.take(120), aad = "preview_$peerPub")
        messageDao.insert(
            MessageEntity(
                id = msgId,
                peerPubkey = peerPub,
                isOwn = true,
                bodyEnc = bodyEnc,
                createdAt = nowMs,
                deliveryState = DeliveryState.QUEUED
            )
        )
        contactDao.updateLastMessage(peerPub, previewEnc, nowMs, unreadDelta = 0)

        // 2. Ratchet ONCE inside per-peer Mutex & write to Outbox (retries NEVER double-ratchet!)
        val peerNearby = findNearbyPeerForPubkey(peerPub)
        val useCompactRadio = peerNearby != null && peerNearby.transportKind != NearbyTransportKind.LAN_WIFI

        val (wirePayload, encMode) = ratchetStore.withPeerLock(peerPub) {
            val privKey = keyManager.getPrivKeyBytes() ?: return@withPeerLock Pair(clean, ENC_DIRECT)
            try {
                var session = ratchetStore.getSession(peerPub)
                if (session == null) {
                    ratchetStore.getPeerBundle(peerPub)?.let { bundle ->
                        session = PqDoubleRatchet.initiateSession(privKey, bundle)
                    }
                }
                if (session != null) {
                    val active = requireNotNull(session)
                    val wire = PqDoubleRatchet.encrypt(
                        state = active,
                        plaintext = clean,
                        compactRadioMode = useCompactRadio
                    )
                    ratchetStore.saveSession(active)
                    Pair(PqDoubleRatchet.serializeWire(wire), ENC_SPQR)
                } else {
                    // Offline QR-added contact before PreKey exchange: still 100% E2E encrypted via NIP-44 ChaCha20-Poly1305!
                    val peerPubBytes = peerPub.fromHex()
                    val nip44Cipher = try {
                        Nip44.encrypt(clean, privKey, peerPubBytes)
                    } finally {
                        SecureMemory.wipe(peerPubBytes)
                    }
                    Pair(nip44Cipher, ENC_NIP44)
                }
            } finally {
                SecureMemory.wipe(privKey)
            }
        }

        val outboxItem = OutboxEntity(
            messageId = msgId,
            peerPubkey = peerPub,
            wirePayload = wirePayload,
            encMode = encMode,
            createdAt = nowMs
        )
        outboxDao.upsert(outboxItem)

        // 3. Dispatch immediately via fastest available route: Nearby first (0 quota), else Online Relay
        if (peerNearby != null) {
            if (deliverOutboxViaNearby(outboxItem, peerNearby, forceImmediate = true)) {
                return
            }
            // Fast sub-second air-collision recovery (+900ms, +2200ms) if immediate BLE attempt collided with inbound packet
            scope.launch {
                val quickRetries = longArrayOf(900L, 1_300L)
                for (waitMs in quickRetries) {
                    delay(waitMs)
                    val pending = outboxDao.getByMessageId(msgId) ?: return@launch
                    val livePeer = findNearbyPeerForPubkey(peerPub) ?: continue
                    if (deliverOutboxViaNearby(pending, livePeer, forceImmediate = true)) return@launch
                }
            }
        }
        val peerRelays = getPeerRelayHints(peerPub)
        if (settingsStore.settings.value.onlineRelaysEnabled &&
            (nostrClient.connectedRelayCount.value > 0 || (nostrClient.hasInternet.value && peerRelays.isNotEmpty()))
        ) {
            deliverOutboxViaOnline(outboxItem, peerRelays)
        }
    }

    private suspend fun deliverOutboxViaNearby(
        item: OutboxEntity,
        peer: NearbyPeer,
        forceImmediate: Boolean = false
    ): Boolean {
        val peerLock = peerFlushMutexes.computeIfAbsent(item.peerPubkey.lowercase()) { Mutex() }
        return peerLock.withLock {
            // Confirm message is still in Outbox (prevents duplicate concurrent transmits!)
            if (outboxDao.getByMessageId(item.messageId) == null) return@withLock true

            val now = System.currentTimeMillis()
            val prevAttempt = lastMessageAttemptMs[item.messageId] ?: 0L
            if (!forceImmediate && (now - prevAttempt) < 3_500L) return@withLock false
            lastMessageAttemptMs[item.messageId] = now

            val kp = keyManager.loadKeypair() ?: return@withLock false
            val priv = keyManager.getPrivKeyBytes() ?: return@withLock false
            try {
                // Omit redundant 1.76 KB PreKeyBundle when session is already ENC_SPQR (cuts BLE airtime by >50%
                // and keeps initial PQ message well under 255 GATT chunks even at worst-case BLE 4.0 MTU-23!)
                val piggybackBundle = if (item.encMode != ENC_SPQR) {
                    ratchetStore.getOrCreatePreKeyBundle(kp.publicKeyHex)
                } else null
                val payload = NearbyMessagePayload(
                    msgId = item.messageId,
                    senderPubHex = kp.publicKeyHex,
                    senderName = keyManager.loadProfile().displayName.ifBlank { "Tera" },
                    encMode = item.encMode,
                    body = item.wirePayload,
                    createdAtMs = item.createdAt,
                    senderBundle = piggybackBundle,
                    senderRelays = settingsStore.settings.value.customRelays.take(3),
                    senderL2capPsm = bleTransport.currentL2capPsm()
                )
                val ttl = if (settingsStore.settings.value.multiHopRelayEnabled) 5 else 1
                val frame = BinaryMeshProtocol.signFrame(
                    BinaryMeshProtocol.MeshFrame(
                        type = BinaryMeshProtocol.TYPE_DIRECT_MSG,
                        ttl = ttl,
                        msgId = BinaryMeshProtocol.msgIdFromString(item.messageId),
                        senderHash = KeyManager.shortPubkeyHash(kp.publicKeyHex),
                        recipientHash = KeyManager.shortPubkeyHash(item.peerPubkey),
                        payload = json.encodeToString(payload).encodeToByteArray()
                    ),
                    priv
                )
                val sentViaKind = sendMeshFrameSmart(peer, frame)
                if (sentViaKind != null) {
                    val deliveryTag = when (sentViaKind) {
                        NearbyTransportKind.LAN_WIFI, NearbyTransportKind.WIFI_DIRECT -> DeliveryState.SENT_NEARBY_WIFI
                        NearbyTransportKind.BLE_L2CAP, NearbyTransportKind.BLE_GATT -> DeliveryState.SENT_NEARBY_BT
                    }
                    messageDao.updateDeliveryState(item.messageId, deliveryTag)
                    outboxDao.remove(item.messageId)
                    lastMessageAttemptMs.remove(item.messageId)
                    true
                } else {
                    false
                }
            } catch (_: Exception) {
                false
            } finally {
                SecureMemory.wipe(priv)
            }
        }
    }

    private suspend fun deliverOutboxViaOnline(item: OutboxEntity, knownPeerRelays: List<String>? = null) {
        val kp = keyManager.loadKeypair() ?: return
        val priv = keyManager.getPrivKeyBytes() ?: return
        try {
            val tags = mutableListOf(
                listOf(TAG_ENC, item.encMode),
                listOf(TAG_MSG_ID, item.messageId)
            )
            if (item.encMode == ENC_DIRECT || item.encMode == ENC_NIP44) {
                val bundleJson = PqDoubleRatchet.serializePreKeyBundle(
                    ratchetStore.getOrCreatePreKeyBundle(kp.publicKeyHex)
                )
                tags.add(listOf(TAG_BUNDLE, bundleJson))
            }
            // Private in-band custom relay sync (encrypted inside NIP-59 rumor, zero public metadata leak)
            settingsStore.settings.value.customRelays.take(3).forEach { relayUrl ->
                tags.add(listOf(TAG_RELAY, relayUrl))
            }
            val giftWrap = Nip59GiftWrap.wrap(
                innerKind = NostrKind.DIRECT_MESSAGE,
                innerContent = item.wirePayload,
                innerTags = tags,
                senderPrivKey = priv,
                senderPubHex = kp.publicKeyHex,
                recipientPubHex = item.peerPubkey,
                realTimestampSec = item.createdAt / 1000L
            )
            outboxDao.markNostrAttempt(item.messageId, giftWrap.id)
            val targetRelays = knownPeerRelays ?: getPeerRelayHints(item.peerPubkey)
            nostrClient.publish(giftWrap, targetPeerRelays = targetRelays)
        } catch (_: Exception) {
        } finally {
            SecureMemory.wipe(priv)
        }
    }

    private suspend fun flushOutboxOnline() {
        if (!settingsStore.settings.value.onlineRelaysEnabled) return
        val pending = outboxDao.getPendingAll()
        pending.forEach { deliverOutboxViaOnline(it) }
    }

    private suspend fun flushOutboxNearby(peer: NearbyPeer) {
        val peerPub = peer.pubkeyHex ?: return
        val pending = outboxDao.getPendingForPeer(peerPub)
        pending.forEach { deliverOutboxViaNearby(it, peer) }
    }

    /**
     * Single-Active Adaptive Dispatch (5 Wi-Fi / Internet Scenarios):
     *  - LAN_WIFI -> Local Wi-Fi LAN TCP (fastest, 0 wlan0 disruption)
     *  - BLE -> Bluetooth L2CAP/GATT (fallback to Wi-Fi Direct only if BLE fails & peer/self offline)
     *  - WIFI_DIRECT ->
     *      If BOTH self and peer have internet AND online relays are enabled -> return null so caller
     *      uses Online Nostr Relay without disturbing home Wi-Fi!
     *      Otherwise (Scenario 1/2/3: either side offline or no SSID) -> send via p2p-bound Wi-Fi Direct!
     */
    private suspend fun sendMeshFrameSmart(
        peer: NearbyPeer,
        frame: BinaryMeshProtocol.MeshFrame
    ): NearbyTransportKind? {
        val myNet = nostrClient.hasInternet.value
        val onlineEnabled = settingsStore.settings.value.onlineRelaysEnabled
        val bothHaveInternet = myNet && peer.peerHasInternet && onlineEnabled && nostrClient.connectedRelayCount.value > 0

        // 1. Local Wi-Fi LAN (same router/hotspot) — always preferred
        if (peer.lanHost != null && peer.lanPort > 0) {
            val lanPeer = LanMeshTransport.LanPeer(
                shortHashHex = peer.shortHashHex,
                displayName = peer.displayName,
                host = peer.lanHost,
                port = peer.lanPort,
                lastSeenMs = peer.lastSeenMs
            )
            if (lanTransport.sendFrame(lanPeer, frame)) return NearbyTransportKind.LAN_WIFI
        }

        // 2. If single selected transport is Bluetooth -> try BLE first; fallback to Wi-Fi Direct if needed
        if (peer.isBluetoothPreferred && peer.bleAddress != null) {
            if (bleTransport.sendFrameToPeer(peer.bleAddress, peer.l2capPsm, frame)) {
                return peer.transportKind
            }
            // BLE failed (e.g., behind thick wall) -> upgrade to Wi-Fi Direct if available & at least one side offline
            if (peer.wifiDirectAddress != null && peer.wifiDirectPort > 0 && !bothHaveInternet) {
                if (wifiDirectTransport.sendFrame(peer.wifiDirectAddress, peer.wifiDirectPort, frame)) {
                    return NearbyTransportKind.WIFI_DIRECT
                }
            }
            return null
        }

        // 3. If single selected transport is Wi-Fi Direct
        if (peer.wifiDirectAddress != null && peer.wifiDirectPort > 0) {
            if (bothHaveInternet) {
                // Scenario 4: Both have internet -> let Online Nostr Relay deliver cleanly without touching wlan0
                return null
            }
            if (wifiDirectTransport.sendFrame(peer.wifiDirectAddress, peer.wifiDirectPort, frame)) {
                return NearbyTransportKind.WIFI_DIRECT
            }
        }

        // 4. Final fallback to BLE if available
        if (peer.bleAddress != null && bleTransport.sendFrameToPeer(peer.bleAddress, peer.l2capPsm, frame)) {
            return if (peer.l2capPsm > 0) NearbyTransportKind.BLE_L2CAP else NearbyTransportKind.BLE_GATT
        }
        return null
    }

    private suspend fun sendMeshFrameDirect(peer: NearbyPeer, frame: BinaryMeshProtocol.MeshFrame): Boolean =
        sendMeshFrameSmart(peer, frame) != null

    // ── Incoming Handlers (Online NIP-59 & Offline Nearby Mesh) ──────────────

    private suspend fun handleIncomingNostrGiftWrap(event: NostrEvent) {
        val priv = keyManager.getPrivKeyBytes() ?: return
        val rumor = try {
            Nip59GiftWrap.unwrap(event, priv)
        } finally {
            SecureMemory.wipe(priv)
        } ?: return

        rumor.tags.firstOrNull { it.size >= 2 && it[0] == TAG_BUNDLE }?.get(1)?.let { bundleJson ->
            ingestPeerBundle(rumor.senderPubHex, bundleJson)
        }
        val inBandRelays = rumor.tags.filter { it.size >= 2 && it[0] == TAG_RELAY }.map { it[1] }
        if (inBandRelays.isNotEmpty()) {
            updatePeerRelayHints(rumor.senderPubHex, inBandRelays)
        }

        when (rumor.kind) {
            NostrKind.PQ_PREKEY_BUNDLE -> ingestPeerBundle(rumor.senderPubHex, rumor.content)
            NostrKind.DIRECT_MESSAGE -> {
                val msgId = rumor.tags.firstOrNull { it.size >= 2 && it[0] == TAG_MSG_ID }?.get(1)
                    ?: rumor.rumorId
                val encMode = rumor.tags.firstOrNull { it.size >= 2 && it[0] == TAG_ENC }?.get(1)
                    ?: ENC_DIRECT
                processIncomingDecrypted(
                    msgId = msgId,
                    senderPubHex = rumor.senderPubHex,
                    encMode = encMode,
                    body = rumor.content,
                    createdAtMs = rumor.createdAt * 1000L,
                    deliveryState = DeliveryState.RECEIVED_ONLINE
                )
            }
        }
    }

    private suspend fun handleIncomingMeshFrame(frame: BinaryMeshProtocol.MeshFrame, isWifi: Boolean) {
        val kp = keyManager.loadKeypair() ?: return
        val myHashHex = KeyManager.shortPubkeyHashHex(kp.publicKeyHex)
        if (!frame.recipientHashHex.equals(myHashHex, ignoreCase = true)) return

        when (frame.type) {
            BinaryMeshProtocol.TYPE_HELLO -> {
                val hello = runCatching {
                    json.decodeFromString<NearbyHelloPayload>(frame.payload.decodeToString())
                }.getOrNull() ?: return
                if (!BinaryMeshProtocol.verifyFrameSignature(frame, hello.pubkeyHex)) return
                val senderPub = hello.pubkeyHex.lowercase()
                val senderHash = KeyManager.shortPubkeyHashHex(senderPub).lowercase()

                // IMMEDIATELY capture sender's live BLE MAC & L2CAP PSM from the inbound connection!
                // Guarantees Accept & bidirectional chat work even if BLE scan hadn't seen them yet!
                frame.sourceBleAddress?.let { bleAddr ->
                    bleTransport.registerInboundPeer(senderHash, hello.displayName, bleAddr, hello.senderL2capPsm)
                }

                val alreadyContact = contactDao.getByPubkey(senderPub) != null
                val mutuallyRequested = _sentRequestHashes.value.contains(senderHash)
                if (alreadyContact || mutuallyRequested) {
                    hello.preKeyBundle?.let { ratchetStore.savePeerBundle(it) }
                    addOrGetContact(senderPub, hello.displayName)
                    if (hello.senderRelays.isNotEmpty()) {
                        updatePeerRelayHints(senderPub, hello.senderRelays)
                    }
                    _sentRequestHashes.value = _sentRequestHashes.value - senderHash
                    scheduleHelloAckWithRetries(senderHash)
                } else {
                    pendingHelloPayloads[senderPub] = hello
                    val cleanSenderName = hello.displayName.ifBlank { "Nearby peer" }
                    val req = IncomingNearbyRequest(
                        pubkeyHex = senderPub,
                        shortHashHex = senderHash,
                        displayName = cleanSenderName,
                        receivedAtMs = System.currentTimeMillis()
                    )
                    val isNewReq = _incomingRequests.value.none { it.pubkeyHex == senderPub }
                    val withoutDup = _incomingRequests.value.filterNot { it.pubkeyHex == senderPub }
                    _incomingRequests.value = listOf(req) + withoutDup
                    if (isNewReq && (!_isForeground.value || !_isNearbyScreenVisible.value)) {
                        notificationHelper.notifyIncomingNearbyRequest(cleanSenderName, senderPub)
                    }
                }
            }
            BinaryMeshProtocol.TYPE_HELLO_ACK -> {
                val ack = runCatching {
                    json.decodeFromString<NearbyHelloPayload>(frame.payload.decodeToString())
                }.getOrNull() ?: return
                if (!BinaryMeshProtocol.verifyFrameSignature(frame, ack.pubkeyHex)) return
                val senderPub = ack.pubkeyHex.lowercase()
                val senderHash = KeyManager.shortPubkeyHashHex(senderPub).lowercase()

                frame.sourceBleAddress?.let { bleAddr ->
                    bleTransport.registerInboundPeer(senderHash, ack.displayName, bleAddr, ack.senderL2capPsm)
                }

                if (_sentRequestHashes.value.contains(senderHash) || contactDao.getByPubkey(senderPub) != null) {
                    ack.preKeyBundle?.let { ratchetStore.savePeerBundle(it) }
                    addOrGetContact(senderPub, ack.displayName)
                    if (ack.senderRelays.isNotEmpty()) {
                        updatePeerRelayHints(senderPub, ack.senderRelays)
                    }
                    _sentRequestHashes.value = _sentRequestHashes.value - senderHash
                    pendingHelloPayloads.remove(senderPub)
                    _incomingRequests.value = _incomingRequests.value.filterNot { it.pubkeyHex == senderPub }
                    scope.launch {
                        delay(180L)
                        findNearbyPeerForPubkey(senderPub)?.let { flushOutboxNearby(it) }
                    }
                }
            }
            BinaryMeshProtocol.TYPE_DIRECT_MSG -> {
                val msg = runCatching {
                    json.decodeFromString<NearbyMessagePayload>(frame.payload.decodeToString())
                }.getOrNull() ?: return
                if (!BinaryMeshProtocol.verifyFrameSignature(frame, msg.senderPubHex)) return
                val senderPub = msg.senderPubHex.lowercase()
                val senderHash = KeyManager.shortPubkeyHashHex(senderPub).lowercase()

                frame.sourceBleAddress?.let { bleAddr ->
                    bleTransport.registerInboundPeer(senderHash, msg.senderName, bleAddr, msg.senderL2capPsm)
                }

                msg.senderBundle?.let { ratchetStore.savePeerBundle(it) }
                if (msg.senderRelays.isNotEmpty()) {
                    updatePeerRelayHints(senderPub, msg.senderRelays)
                }
                // Clear any lingering outgoing request state if peer is already messaging us
                _sentRequestHashes.value = _sentRequestHashes.value - senderHash
                pendingHelloPayloads.remove(senderPub)
                _incomingRequests.value = _incomingRequests.value.filterNot { it.pubkeyHex == senderPub }

                processIncomingDecrypted(
                    msgId = msg.msgId,
                    senderPubHex = senderPub,
                    senderDisplayName = msg.senderName,
                    encMode = msg.encMode,
                    body = msg.body,
                    createdAtMs = msg.createdAtMs,
                    deliveryState = if (isWifi) DeliveryState.RECEIVED_NEARBY_WIFI else DeliveryState.RECEIVED_NEARBY_BT
                )
            }
        }
    }

    private suspend fun processIncomingDecrypted(
        msgId: String,
        senderPubHex: String,
        senderDisplayName: String = "",
        encMode: String,
        body: String,
        createdAtMs: Long,
        deliveryState: String
    ) {
        val peerPub = senderPubHex.lowercase()
        if (messageDao.exists(msgId)) return

        // Auto-add unknown sender who initiated a verified signed message
        if (contactDao.getByPubkey(peerPub) == null) {
            addOrGetContact(peerPub, senderDisplayName)
        }

        val plaintext = when (encMode) {
            ENC_SPQR -> decryptRatcheted(peerPub, body) ?: return
            ENC_NIP44 -> decryptNip44Fallback(peerPub, body) ?: return
            else -> body
        }

        val bodyEnc = vault.encryptString(plaintext, aad = msgId)
        val previewEnc = vault.encryptString(plaintext.take(120), aad = "preview_$peerPub")

        val inserted = messageDao.insert(
            MessageEntity(
                id = msgId,
                peerPubkey = peerPub,
                isOwn = false,
                bodyEnc = bodyEnc,
                createdAt = createdAtMs,
                deliveryState = deliveryState
            )
        )
        if (inserted != -1L) {
            val isActivelyViewingThisChat = _isForeground.value && _activeChatPeerPub.value == peerPub
            val unreadDelta = if (isActivelyViewingThisChat) 0 else 1
            contactDao.updateLastMessage(peerPub, previewEnc, createdAtMs, unreadDelta = unreadDelta)
            if (!isActivelyViewingThisChat) {
                val resolvedName = contactDao.getByPubkey(peerPub)?.displayName
                    ?: senderDisplayName.ifBlank { "Tera" }
                notificationHelper.notifyIncomingMessage(resolvedName, plaintext, peerPub)
            }
        }
    }

    private fun decryptNip44Fallback(peerPub: String, payload: String): String? {
        val priv = keyManager.getPrivKeyBytes() ?: return null
        val peerPubBytes = runCatching { peerPub.fromHex() }.getOrNull() ?: run {
            SecureMemory.wipe(priv)
            return null
        }
        return try {
            Nip44.decrypt(payload, priv, peerPubBytes)
        } catch (_: Exception) {
            null
        } finally {
            SecureMemory.wipe(peerPubBytes)
            SecureMemory.wipe(priv)
        }
    }

    /**
     * Atomic, Self-Healing PQXDH + SPQR Ratchet Decryptor (Sesame-style Tie-Breaker):
     *  1. Evaluates `existing` on an isolated snapshot so a failed AEAD tag NEVER mutates live keys in RAM.
     *  2. Simultaneous Dual-Initiator Collision (`existing.recvCount == 0 && existing.prevSendCount == 0`):
     *     - Higher lexicographic pubkey wins the session tie-breaker:
     *       * Lower-pubkey device adopts `freshSession` from higher-pubkey peer.
     *       * Higher-pubkey device decrypts lower-pubkey peer's initial message via temporary `freshSession`
     *         (0 message loss!) while keeping its winning `existing` session so both converge identically!
     *  3. Peer Reinstall Recovery (`existing` was already established, peer rotated prekeys & sent fresh `kemCtB64`):
     *     - Adopts `freshSession` cleanly once AEAD authentication succeeds.
     */
    private suspend fun decryptRatcheted(peerPub: String, wireJson: String): String? =
        ratchetStore.withPeerLock(peerPub) {
            val kp = keyManager.loadKeypair() ?: return@withPeerLock null
            val myPub = kp.publicKeyHex.lowercase()
            val priv = keyManager.getPrivKeyBytes() ?: return@withPeerLock null
            try {
                val wire = PqDoubleRatchet.deserializeWire(wireJson)
                val existing = ratchetStore.getSession(peerPub)
                if (existing != null) {
                    val snapshot = PqDoubleRatchet.importStateJson(PqDoubleRatchet.exportStateJson(existing))
                    val directPlain = runCatching { PqDoubleRatchet.decrypt(snapshot, wire) }.getOrNull()
                    if (directPlain != null) {
                        existing.wipe()
                        ratchetStore.saveSession(snapshot)
                        return@withPeerLock directPlain
                    } else {
                        snapshot.wipe()
                    }
                }

                if (wire.header.kemCtB64 != null) {
                    val localPreKey = ratchetStore.loadLocalPreKey() ?: return@withPeerLock null
                    val freshSession = PqDoubleRatchet.acceptSession(priv, peerPub, localPreKey, wire)
                    val healedPlain = PqDoubleRatchet.decrypt(freshSession, wire)
                    if (healedPlain != null) {
                        val isSimultaneousBootstrapCollision = existing != null &&
                            existing.recvCount == 0 &&
                            existing.prevSendCount == 0
                        val iWinTieBreaker = myPub > peerPub.lowercase()

                        if (isSimultaneousBootstrapCollision && iWinTieBreaker) {
                            // Deliver peer's message #1 without losing our winning session!
                            freshSession.wipe()
                        } else {
                            existing?.wipe()
                            ratchetStore.saveSession(freshSession)
                        }
                        return@withPeerLock healedPlain
                    } else {
                        freshSession.wipe()
                    }
                }
                null
            } catch (_: Exception) {
                null
            } finally {
                SecureMemory.wipe(priv)
            }
        }

    private fun ingestPeerBundle(senderPubHex: String, bundleJson: String) {
        runCatching {
            val bundle = PqDoubleRatchet.deserializePreKeyBundle(bundleJson)
            if (bundle.identityPubHex.equals(senderPubHex, ignoreCase = true)) {
                ratchetStore.savePeerBundle(bundle.copy(identityPubHex = senderPubHex.lowercase()))
            }
        }
    }

    private suspend fun announcePreKeyBundle(peerPubHex: String) {
        val kp = keyManager.loadKeypair() ?: return
        val priv = keyManager.getPrivKeyBytes() ?: return
        try {
            val bundleJson = PqDoubleRatchet.serializePreKeyBundle(
                ratchetStore.getOrCreatePreKeyBundle(kp.publicKeyHex)
            )
            val peerRelays = getPeerRelayHints(peerPubHex)
            if (settingsStore.settings.value.onlineRelaysEnabled &&
                (nostrClient.connectedRelayCount.value > 0 || (nostrClient.hasInternet.value && peerRelays.isNotEmpty()))
            ) {
                val innerTags = settingsStore.settings.value.customRelays.take(3).map { listOf(TAG_RELAY, it) }
                val wrap = Nip59GiftWrap.wrap(
                    innerKind = NostrKind.PQ_PREKEY_BUNDLE,
                    innerContent = bundleJson,
                    innerTags = innerTags,
                    senderPrivKey = priv,
                    senderPubHex = kp.publicKeyHex,
                    recipientPubHex = peerPubHex
                )
                nostrClient.publish(wrap, targetPeerRelays = peerRelays)
            }
        } catch (_: Exception) {
        } finally {
            SecureMemory.wipe(priv)
        }
    }

    // ── Essential Chat & Contact Utilities ──────────────────────────────────

    suspend fun renameContact(peerPubkey: String, newName: String) {
        val clean = newName.trim()
        if (clean.isEmpty()) return
        contactDao.updateName(peerPubkey.lowercase(), clean)
    }

    suspend fun deleteMessage(peerPubkey: String, messageId: String) {
        val peer = peerPubkey.lowercase()
        messageDao.deleteById(messageId)
        outboxDao.remove(messageId)
        val latest = messageDao.getLatestForPeer(peer)
        if (latest != null) {
            val plain = vault.decryptString(latest.bodyEnc, aad = latest.id) ?: ""
            val previewEnc = vault.encryptString(plain.take(120), aad = "preview_$peer")
            contactDao.updateLastMessage(peer, previewEnc, latest.createdAt, unreadDelta = 0)
        } else {
            contactDao.updateLastMessage(peer, "", 0L, unreadDelta = 0)
        }
    }

    suspend fun retryMessage(messageId: String) {
        val item = outboxDao.getByMessageId(messageId) ?: return
        val peerNearby = findNearbyPeerForPubkey(item.peerPubkey)
        if (peerNearby != null && deliverOutboxViaNearby(item, peerNearby, forceImmediate = true)) {
            return
        }
        val peerRelays = getPeerRelayHints(item.peerPubkey)
        if (settingsStore.settings.value.onlineRelaysEnabled &&
            (nostrClient.connectedRelayCount.value > 0 || (nostrClient.hasInternet.value && peerRelays.isNotEmpty()))
        ) {
            deliverOutboxViaOnline(item, peerRelays)
        }
    }

    suspend fun clearConversation(peerPubkey: String) {
        val peer = peerPubkey.lowercase()
        messageDao.deleteForPeer(peer)
        outboxDao.removeForPeer(peer)
        contactDao.updateLastMessage(peer, "", 0L, unreadDelta = 0)
        contactDao.clearUnread(peer)
    }

    suspend fun deleteContact(peerPubkey: String) {
        val peer = peerPubkey.lowercase()
        messageDao.deleteForPeer(peer)
        outboxDao.removeForPeer(peer)
        ratchetStore.deletePeer(peer)
        contactDao.delete(peer)
    }

    /**
     * Symmetric 12-digit E2E Safety Fingerprint (XXXX-XXXX-XXXX) derived deterministically from both
     * identity public keys so both parties see the exact same code for face-to-face verification.
     */
    fun computeSafetyCode(peerPubkey: String): String {
        val myPub = keyManager.getPubKeyHex()?.lowercase() ?: return "0000-0000-0000"
        val peer = peerPubkey.lowercase()
        val ordered = if (myPub <= peer) "$myPub:$peer" else "$peer:$myPub"
        val digest = MessageDigest.getInstance("SHA-256").digest("TERA-SAFETY-V1:$ordered".encodeToByteArray())
        val sb = StringBuilder(14)
        for (i in 0 until 12) {
            if (i == 4 || i == 8) sb.append('-')
            val digit = (digest[i].toInt() and 0xFF) % 10
            sb.append(digit)
        }
        return sb.toString()
    }

    // ── Encrypted .tera Backup Export / Restore ───────────────────────────

    suspend fun exportBackupToStream(passphrase: String, output: OutputStream) {
        val contacts = contactDao.getAll().map {
            BackupContactDto(
                pubkeyHex = it.pubkeyHex,
                displayName = it.displayName,
                avatarColorHex = it.avatarColorHex,
                addedAt = it.addedAt
            )
        }
        val payload = TeraBackupPayload(
            version = 2,
            keypair = keyManager.loadKeypair(),
            profile = keyManager.loadProfile(),
            contacts = contacts
        )
        val adaptiveProfile = BackupManager.selectAdaptiveProfile(context)
        BackupManager.exportToStream(payload, passphrase, output, adaptiveProfile)
    }

    suspend fun restoreBackupFromStream(input: InputStream, passphrase: String) {
        val payload = BackupManager.restoreFromStream(input, passphrase)
        payload.keypair?.let { keyManager.importKeypair(it) }
        payload.profile?.let {
            keyManager.saveProfile(it.displayName, it.avatarColorHex, markOnboarded = true)
        }
        payload.contacts.forEach { c ->
            contactDao.upsert(
                ContactEntity(
                    pubkeyHex = c.pubkeyHex.lowercase(),
                    shortHashHex = KeyManager.shortPubkeyHashHex(c.pubkeyHex),
                    displayName = c.displayName,
                    avatarColorHex = c.avatarColorHex,
                    addedAt = c.addedAt
                )
            )
        }
        ensureStarted()
    }

    private fun findNearbyPeerForPubkey(peerPub: String): NearbyPeer? =
        nearbyPeers.value.firstOrNull { it.pubkeyHex.equals(peerPub, ignoreCase = true) }

    private fun buildRollingTagMap(contacts: List<ContactEntity>): Map<String, ContactEntity> {
        val window = System.currentTimeMillis() / KeyManager.BEACON_WINDOW_MS
        val map = mutableMapOf<String, ContactEntity>()
        contacts.forEach { c ->
            // Match current and adjacent window for clock skew tolerance
            for (w in (window - 1)..(window + 1)) {
                keyManager.computeRollingBeaconTag(c.pubkeyHex, w)?.let { tag ->
                    map[tag.joinToString("") { "%02x".format(it.toInt() and 0xff) }] = c
                }
            }
        }
        return map
    }

    private fun computeInitials(name: String): String {
        val parts = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return when {
            parts.isEmpty() -> "TR"
            parts.size == 1 -> parts[0].take(2).uppercase()
            else -> "${parts[0].first()}${parts[1].first()}".uppercase()
        }
    }
}

data class DecryptedMessage(
    val id: String,
    val peerPubkey: String,
    val isOwn: Boolean,
    val text: String,
    val createdAtMs: Long,
    val deliveryState: String
)
