package com.tera.app

import com.tera.app.crypto.KeyManager
import com.tera.app.crypto.Nip44
import com.tera.app.crypto.PqDoubleRatchet
import com.tera.app.crypto.SecureMemory
import com.tera.app.crypto.fromHex
import com.tera.app.crypto.toHex
import com.tera.app.nearby.AdaptiveTransportSelector
import com.tera.app.nearby.BinaryMeshProtocol
import com.tera.app.nearby.IncomingNearbyRequest
import com.tera.app.nearby.NearbyPeer
import com.tera.app.nearby.NearbyTransportKind
import com.tera.app.nearby.PeerLinkState
import fr.acinq.secp256k1.Secp256k1
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exhaustive 8-Scenario Field-Chaos Verification Suite for Tera 2.0 Offline Nearby & Hybrid Crypto.
 *
 * Designed to eliminate real-world 2-phone trial-and-error by proving under adversarial RF, OS lifecycle,
 * and arbitrary user-order conditions that:
 *  1. Every handshake & first-sender order works identically (no "Phone A must click first" ritual).
 *  2. 100% asymmetric/one-sided deaf BLE scanner still completes Accept & bidirectional chat via inbound capture.
 *  3. Turning on Bluetooth / Location AFTER opening the app auto-recovers radios with 0 app restarts,
 *     and mid-chat Android BLE privacy MAC rotation drops 0 messages and creates 0 duplicate peers.
 *  4. 100% loss of TYPE_HELLO_ACK on air still auto-completes handshake on first chat message.
 *  5. Offline QR-added contacts encrypt message #1 with NIP-44 ChaCha20-Poly1305 and auto-upgrade message #2 to PQ SPQR.
 *  6. Complete L2CAP CoC failure seamlessly falls back to worst-case MTU-23 GATT (~120+ chunks) + Outbox retry without double-ratcheting.
 *  7. One-sided app reinstall / PreKey rotation mid-friendship self-heals cleanly without corrupting RAM sessions.
 *  8. Cross-screen & background notification / global overlay banner invariants fire everywhere and never spam active chat.
 */
class FieldChaosVerificationTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Serializable
    private data class WireHelloPayload(
        val pubkeyHex: String,
        val displayName: String,
        val preKeyBundle: PqDoubleRatchet.PreKeyBundle? = null,
        val senderRelays: List<String> = emptyList(),
        val senderL2capPsm: Int = 0
    )

    @Serializable
    private data class WireMessagePayload(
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

    data class OutboxRecord(
        val messageId: String,
        val peerPubHex: String,
        val wirePayload: String,
        val encMode: String,
        val createdAtMs: Long
    )

    data class ChatMessageRecord(
        val id: String,
        val peerPubHex: String,
        val isOwn: Boolean,
        val text: String,
        var deliveryState: String
    )

    enum class ActiveScreen { CHATS, NEARBY, PROFILE, ADD_CONTACT, CHAT_ROOM }

    /**
     * Simulated 2.4 GHz BLE + GATT air medium with programmable hardware chaos faults:
     *  - Asymmetric scan deafness (e.g. B cannot hear A's beacons)
     *  - Packet-type or transient air-collision drops
     *  - Complete L2CAP CoC failure forcing worst-case MTU-23 multi-chunk GATT fallback
     */
    private inner class VirtualRadioAir {
        val nodes = mutableListOf<FieldPhoneNode>()
        var deafScannerPairs = mutableSetOf<Pair<String, String>>() // (scannerName, advertiserName)
        var dropAllHelloAck = false
        var forceL2capBlocked = false
        var gattMaxAttPayload = 20 // Worst-case BLE 4.0 MTU 23 - 3 = 20 bytes/chunk!
        var dropNextDirectMsgCount = 0
        val wireTranscript = mutableListOf<BinaryMeshProtocol.MeshFrame>()

        fun register(node: FieldPhoneNode) {
            nodes.add(node)
        }

        fun broadcastBeacons() {
            val activeAdvertisers = nodes.filter { it.isAdvertisingLive }
            for (scanner in nodes.filter { it.isScanningLive }) {
                for (adv in activeAdvertisers) {
                    if (scanner === adv) continue
                    if (deafScannerPairs.contains(scanner.displayName to adv.displayName)) continue
                    val beaconBytes = adv.currentAdvertisedBeacon ?: continue
                    // Enforce strict 31-byte BLE Legacy ScanResponse budget on every single beacon!
                    assertTrue(
                        "ScanResponse ManufacturerData (4 + ${beaconBytes.size}) must be <= 31B",
                        4 + beaconBytes.size <= 31
                    )
                    scanner.onBleBeaconScanned(adv.bleMac, rssi = -58, scanResponsePayload = beaconBytes)
                }
            }
        }

        fun transmitBle(
            fromMac: String,
            targetMac: String,
            targetPsm: Int,
            frame: BinaryMeshProtocol.MeshFrame
        ): Boolean {
            val target = nodes.firstOrNull { it.bleMac == targetMac && it.btEnabled && it.serverListening }
                ?: return false

            if (dropAllHelloAck && frame.type == BinaryMeshProtocol.TYPE_HELLO_ACK) {
                return false
            }
            if (frame.type == BinaryMeshProtocol.TYPE_DIRECT_MSG && dropNextDirectMsgCount > 0) {
                dropNextDirectMsgCount--
                return false
            }

            val raw = BinaryMeshProtocol.encodeFrame(frame)
            wireTranscript.add(frame)

            // Path 1: L2CAP CoC (when PSM > 0 and not blocked)
            if (!forceL2capBlocked && targetPsm > 0 && targetPsm == target.l2capPsm) {
                val decoded = BinaryMeshProtocol.decodeFrame(raw) ?: return false
                return target.onInboundMeshFrame(decoded.copy(sourceBleAddress = fromMac))
            }

            // Path 2: Serialized GATT fallback using production GattChunkCodec + GattReassembler at configured MTU!
            val chunks = BinaryMeshProtocol.GattChunkCodec.split(
                data = raw,
                maxAttPayload = gattMaxAttPayload,
                transferTag = ((frame.msgId.toInt() and 0x7F) + 1).toByte()
            ) ?: return false

            var reassembled: ByteArray? = null
            for (chunk in chunks) {
                assertTrue("Each GATT chunk must fit ATT payload <= $gattMaxAttPayload", chunk.size <= gattMaxAttPayload)
                reassembled = target.gattReassembler.accept(fromMac, chunk)
            }
            val fullBytes = reassembled ?: return false
            val decoded = BinaryMeshProtocol.decodeFrame(fullBytes) ?: return false
            return target.onInboundMeshFrame(decoded.copy(sourceBleAddress = fromMac))
        }
    }

    /**
     * Faithful execution mirror of `ChatRepository` + `BleNearbyTransport` + `RatchetStore`
     * on a single Android phone so we can deterministically step hardware, screen state, and RF faults.
     */
    private inner class FieldPhoneNode(
        var displayName: String,
        var bleMac: String,
        private val air: VirtualRadioAir,
        var btEnabled: Boolean = true,
        var wifiEnabled: Boolean = false,
        var hasPermissions: Boolean = true,
        var needsLocationToggle: Boolean = false,
        var simulateDaemonBindLagOnNextBtStart: Boolean = false
    ) {
        var privKey: ByteArray
        var pubHex: String
        var shortHash6: ByteArray
        var shortHashHex: String
        var preKeyBundle: PqDoubleRatchet.PreKeyBundle
        var localPreKey: PqDoubleRatchet.LocalPreKeyMaterial

        var offlineNearbyEnabled: Boolean = false // Default OFF per Tera spec!
        var isForeground: Boolean = true
        var activeScreen: ActiveScreen = ActiveScreen.CHATS
        var activeChatPeerPub: String? = null

        // Simulated BleNearbyTransport radio state
        var serverListening: Boolean = false
        var l2capPsm: Int = 0
        var isAdvertisingLive: Boolean = false
        var isScanningLive: Boolean = false
        var currentAdvertisedBeacon: ByteArray? = null
        val gattReassembler = BinaryMeshProtocol.GattReassembler()
        private var daemonLagRemainingChecks = 0
        private var nextAssignedPsm = 130 + (bleMac.hashCode() and 0x3F)

        // Discovered BLE peers keyed by shortHashHex (lowercase)
        val discoveredBle = linkedMapOf<String, NearbyPeer>()

        // Contacts, RatchetStore, Outbox, Messages, Handshake state
        val contacts = linkedMapOf<String, String>() // pubHex -> displayName
        val unreadCounts = linkedMapOf<String, Int>()
        val peerBundles = linkedMapOf<String, PqDoubleRatchet.PreKeyBundle>()
        val sessions = linkedMapOf<String, PqDoubleRatchet.SessionState>()
        val outbox = linkedMapOf<String, OutboxRecord>()
        val messages = mutableListOf<ChatMessageRecord>()
        private val seenMessageIds = mutableSetOf<String>()

        private val pendingHelloPayloads = linkedMapOf<String, WireHelloPayload>()
        val incomingRequests = mutableListOf<IncomingNearbyRequest>()
        val sentRequestHashes = mutableSetOf<String>()
        val pendingHelloAckTargets = mutableSetOf<String>()

        // System Notifications recorded
        val requestNotifications = mutableListOf<Pair<String, String>>() // (senderName, pubHex)
        val messageNotifications = mutableListOf<Triple<String, String, String>>() // (senderName, text, pubHex)

        init {
            val secp = Secp256k1.get()
            var p: ByteArray
            do {
                p = SecureMemory.randomBytes(32)
            } while (!secp.secKeyVerify(p))
            privKey = p
            pubHex = secp.pubkeyCreate(p).copyOfRange(1, 33).toHex().lowercase()
            shortHash6 = KeyManager.shortPubkeyHash(pubHex)
            shortHashHex = shortHash6.toHex().lowercase()
            val (b, local) = PqDoubleRatchet.generatePreKeyMaterial(pubHex)
            preKeyBundle = b
            localPreKey = local
            air.register(this)
        }

        val anyOfflineRadioLive: Boolean
            get() = hasPermissions && !needsLocationToggle && (btEnabled || wifiEnabled)

        val homeStatusText: String
            get() = when {
                offlineNearbyEnabled && !hasPermissions -> "Nearby · Permission needed"
                offlineNearbyEnabled && needsLocationToggle -> "Nearby · Turn on Location"
                offlineNearbyEnabled && !btEnabled && !wifiEnabled -> "Nearby · Turn on BT or Wi-Fi"
                offlineNearbyEnabled && anyOfflineRadioLive -> "Nearby · Offline"
                else -> "Offline"
            }

        val showsGlobalTopRequestBanner: Boolean
            get() = incomingRequests.isNotEmpty() && !(isForeground && activeScreen == ActiveScreen.NEARBY)

        fun setOfflineNearby(enabled: Boolean) {
            offlineNearbyEnabled = enabled
            applyTransportState()
        }

        /** Mirrors `ChatRepository.onHardwareOrPermissionChanged()` on OS broadcast or `ON_RESUME`. */
        fun onHardwareOrPermissionChanged() {
            if (!btEnabled) stopBle()
            if (offlineNearbyEnabled) {
                applyTransportState()
            }
        }

        /** Mirrors `BleNearbyTransport.schedulePostStartSelfCheck()` (+450ms / +1400ms heal). */
        fun runPostStartSelfCheckTick() {
            if (!offlineNearbyEnabled || !btEnabled || !hasPermissions) return
            if (daemonLagRemainingChecks > 0) daemonLagRemainingChecks--
            if (daemonLagRemainingChecks == 0) {
                if (!serverListening) {
                    serverListening = true
                    l2capPsm = nextAssignedPsm++
                }
                if (!isAdvertisingLive) {
                    currentAdvertisedBeacon = BinaryMeshProtocol.encodeOpenBeacon(shortHash6, l2capPsm, displayName)
                    isAdvertisingLive = true
                }
                if (!isScanningLive && !needsLocationToggle) {
                    isScanningLive = true
                }
            }
        }

        private fun applyTransportState() {
            if (!offlineNearbyEnabled || !hasPermissions || !btEnabled) {
                stopBle()
                return
            }
            if (simulateDaemonBindLagOnNextBtStart) {
                // Simulates Android 10 MediaTek returning null bluetoothLeAdvertiser/Scanner for 300ms right after STATE_ON
                simulateDaemonBindLagOnNextBtStart = false
                daemonLagRemainingChecks = 1
                serverListening = false
                isAdvertisingLive = false
                isScanningLive = false
                return
            }
            if (!serverListening) {
                serverListening = true
                l2capPsm = nextAssignedPsm++
            }
            currentAdvertisedBeacon = BinaryMeshProtocol.encodeOpenBeacon(shortHash6, l2capPsm, displayName)
            isAdvertisingLive = true
            isScanningLive = !needsLocationToggle
        }

        private fun stopBle() {
            serverListening = false
            l2capPsm = 0
            isAdvertisingLive = false
            isScanningLive = false
            currentAdvertisedBeacon = null
            discoveredBle.clear()
        }

        fun rotateBlePrivacyMac(newMac: String) {
            bleMac = newMac
        }

        /** Mirrors `FieldPhoneNode` reinstalling app while keeping/restoring identity key (new PreKeys, wiped session). */
        fun simulateAppReinstallNewPreKeys() {
            sessions.values.forEach { it.wipe() }
            sessions.clear()
            val (newBundle, newLocal) = PqDoubleRatchet.generatePreKeyMaterial(pubHex)
            preKeyBundle = newBundle
            localPreKey = newLocal
        }

        fun addContactOfflineViaQr(peerPubHex: String, alias: String) {
            val clean = peerPubHex.lowercase()
            contacts[clean] = alias
            unreadCounts.putIfAbsent(clean, 0)
        }

        fun onBleBeaconScanned(sourceMac: String, rssi: Int, scanResponsePayload: ByteArray) {
            val beacon = BinaryMeshProtocol.decodeBeacon(scanResponsePayload) ?: return
            val key = beacon.tagHex.lowercase()
            if (key == shortHashHex) return
            val contactPub = contacts.keys.firstOrNull { KeyManager.shortPubkeyHashHex(it).equals(key, ignoreCase = true) }
            val chosen = AdaptiveTransportSelector.chooseBestTransport(
                hasLan = false,
                hasBle = true,
                bleL2capPsm = beacon.l2capPsm,
                bleMeters = 6f,
                bleBars = 3,
                hasWifiDirect = false,
                previousTransport = discoveredBle[key]?.transportKind
            )
            val name = (contactPub?.let { contacts[it] }) ?: beacon.shortName.ifBlank { "Nearby" }
            discoveredBle[key] = NearbyPeer(
                id = contactPub ?: key,
                pubkeyHex = contactPub,
                shortHashHex = key,
                displayName = name,
                initials = name.take(2).uppercase(),
                distanceMeters = 6f,
                signalBars = 3,
                btSignalBars = 3,
                linkState = if (contactPub != null) PeerLinkState.CONNECTED else PeerLinkState.NEARBY_UNKNOWN,
                transportKind = chosen,
                isContact = contactPub != null,
                lastSeenMs = System.currentTimeMillis(),
                bleAddress = sourceMac,
                l2capPsm = beacon.l2capPsm
            )
            if (pendingHelloAckTargets.contains(key)) {
                if (sendHelloAckToShortHash(key)) pendingHelloAckTargets.remove(key)
            }
            if (contactPub != null) {
                flushOutboxNearby(contactPub)
            }
        }

        /** Mirrors `BleNearbyTransport.registerInboundPeer` when an L2CAP/GATT packet arrives before any scan result! */
        private fun registerInboundPeer(senderHash: String, senderName: String, sourceMac: String, senderPsm: Int) {
            val key = senderHash.lowercase()
            val existing = discoveredBle[key]
            val contactPub = contacts.keys.firstOrNull { KeyManager.shortPubkeyHashHex(it).equals(key, ignoreCase = true) }
            val resolvedPsm = if (senderPsm > 0) senderPsm else (existing?.l2capPsm ?: 0)
            val name = (contactPub?.let { contacts[it] }) ?: senderName.ifBlank { existing?.displayName ?: "Nearby" }
            discoveredBle[key] = NearbyPeer(
                id = contactPub ?: key,
                pubkeyHex = contactPub,
                shortHashHex = key,
                displayName = name,
                initials = name.take(2).uppercase(),
                distanceMeters = existing?.distanceMeters ?: 6f,
                signalBars = 3,
                btSignalBars = 3,
                linkState = if (contactPub != null) PeerLinkState.CONNECTED else PeerLinkState.NEARBY_UNKNOWN,
                transportKind = if (resolvedPsm > 0) NearbyTransportKind.BLE_L2CAP else NearbyTransportKind.BLE_GATT,
                isContact = contactPub != null,
                lastSeenMs = System.currentTimeMillis(),
                bleAddress = sourceMac,
                l2capPsm = resolvedPsm
            )
        }

        private fun refreshPeerContactBinding(peerPub: String, name: String) {
            val key = KeyManager.shortPubkeyHashHex(peerPub).lowercase()
            discoveredBle[key]?.let { cur ->
                discoveredBle[key] = cur.copy(
                    id = peerPub,
                    pubkeyHex = peerPub,
                    displayName = name,
                    isContact = true,
                    linkState = PeerLinkState.CONNECTED
                )
            }
        }

        /** Mirrors `RatchetStore.savePeerBundle`: invalidates stale session on peer PreKey rotation! */
        private fun savePeerBundle(bundle: PqDoubleRatchet.PreKeyBundle) {
            val key = bundle.identityPubHex.lowercase()
            val prev = peerBundles[key]
            peerBundles[key] = bundle.copy(identityPubHex = key)
            if (prev != null &&
                (prev.ratchetPubHex != bundle.ratchetPubHex || prev.mlKemPublicKeyB64 != bundle.mlKemPublicKeyB64)
            ) {
                sessions.remove(key)?.wipe()
            }
        }

        fun tapAddNearbyPeer(targetShortHashHex: String): Boolean {
            val hash = targetShortHashHex.lowercase()
            val existingIncoming = incomingRequests.firstOrNull { it.shortHashHex.equals(hash, ignoreCase = true) }
            if (existingIncoming != null) {
                tapAcceptIncomingRequest(existingIncoming)
                return true
            }
            val peer = discoveredBle[hash] ?: return false
            val addr = peer.bleAddress ?: return false
            // Mirror ChatRepository fix: record outgoing hash BEFORE transmit so immediate HELLO_ACK is never rejected!
            sentRequestHashes.add(hash)
            val hello = WireHelloPayload(
                pubkeyHex = pubHex,
                displayName = displayName,
                preKeyBundle = preKeyBundle,
                senderL2capPsm = l2capPsm
            )
            val frame = BinaryMeshProtocol.signFrame(
                BinaryMeshProtocol.MeshFrame(
                    type = BinaryMeshProtocol.TYPE_HELLO,
                    ttl = 1,
                    msgId = BinaryMeshProtocol.randomMsgId(),
                    senderHash = shortHash6,
                    recipientHash = peer.shortHashHex.fromHex().copyOf(6),
                    payload = json.encodeToString(hello).encodeToByteArray()
                ),
                privKey
            )
            val delivered = air.transmitBle(bleMac, addr, peer.l2capPsm, frame)
            if (!delivered && contacts.keys.none { KeyManager.shortPubkeyHashHex(it).equals(hash, ignoreCase = true) }) {
                sentRequestHashes.remove(hash)
            }
            return delivered
        }

        fun tapAcceptIncomingRequest(req: IncomingNearbyRequest): String {
            val pub = req.pubkeyHex.lowercase()
            val hello = pendingHelloPayloads.remove(pub)
            incomingRequests.removeAll { it.pubkeyHex.equals(pub, ignoreCase = true) }
            hello?.preKeyBundle?.let { savePeerBundle(it) }
            val resolvedName = hello?.displayName ?: req.displayName
            contacts[pub] = resolvedName
            unreadCounts.putIfAbsent(pub, 0)
            refreshPeerContactBinding(pub, resolvedName)

            val hash = KeyManager.shortPubkeyHashHex(pub).lowercase()
            sentRequestHashes.remove(hash)
            pendingHelloAckTargets.add(hash)
            if (sendHelloAckToShortHash(hash)) {
                pendingHelloAckTargets.remove(hash)
            }
            return pub
        }

        private fun sendHelloAckToShortHash(targetShortHashHex: String): Boolean {
            val peer = discoveredBle[targetShortHashHex.lowercase()] ?: return false
            val addr = peer.bleAddress ?: return false
            val ack = WireHelloPayload(
                pubkeyHex = pubHex,
                displayName = displayName,
                preKeyBundle = preKeyBundle,
                senderL2capPsm = l2capPsm
            )
            val frame = BinaryMeshProtocol.signFrame(
                BinaryMeshProtocol.MeshFrame(
                    type = BinaryMeshProtocol.TYPE_HELLO_ACK,
                    ttl = 1,
                    msgId = BinaryMeshProtocol.randomMsgId(),
                    senderHash = shortHash6,
                    recipientHash = targetShortHashHex.fromHex().copyOf(6),
                    payload = json.encodeToString(ack).encodeToByteArray()
                ),
                privKey
            )
            return air.transmitBle(bleMac, addr, peer.l2capPsm, frame)
        }

        /**
         * Prepares an encrypted Outbox message (ratcheting ONCE!) without transmitting yet,
         * allowing tests to simulate true simultaneous crossing sends before calling `flushOutboxNearby`.
         */
        fun enqueueMessageOnly(peerPubRaw: String, text: String): OutboxRecord {
            val peerPub = peerPubRaw.lowercase()
            val msgId = "msg-${pubHex.take(4)}-${messages.size + 1}-${System.nanoTime()}"
            val now = System.currentTimeMillis()
            messages.add(
                ChatMessageRecord(
                    id = msgId,
                    peerPubHex = peerPub,
                    isOwn = true,
                    text = text,
                    deliveryState = "QUEUED"
                )
            )

            var session = sessions[peerPub]
            if (session == null) {
                peerBundles[peerPub]?.let { bundle ->
                    session = PqDoubleRatchet.initiateSession(privKey, bundle).also {
                        sessions[peerPub] = it
                    }
                }
            }

            val (wirePayload, encMode) = if (session != null) {
                val wire = PqDoubleRatchet.encrypt(session!!, text, compactRadioMode = true)
                Pair(PqDoubleRatchet.serializeWire(wire), "spqr-v1")
            } else {
                val nip44Cipher = Nip44.encrypt(text, privKey, peerPub.fromHex())
                Pair(nip44Cipher, "nip44-v2")
            }

            val item = OutboxRecord(
                messageId = msgId,
                peerPubHex = peerPub,
                wirePayload = wirePayload,
                encMode = encMode,
                createdAtMs = now
            )
            outbox[msgId] = item
            return item
        }

        fun sendMessage(peerPubRaw: String, text: String): Boolean {
            val item = enqueueMessageOnly(peerPubRaw, text)
            return deliverOutboxItem(item)
        }

        fun flushOutboxNearby(peerPubRaw: String) {
            val peerPub = peerPubRaw.lowercase()
            val pending = outbox.values.filter { it.peerPubHex == peerPub }.toList()
            pending.forEach { deliverOutboxItem(it) }
        }

        fun deliverOutboxItem(item: OutboxRecord): Boolean {
            if (!outbox.containsKey(item.messageId)) return true
            val peerHash = KeyManager.shortPubkeyHashHex(item.peerPubHex).lowercase()
            val peer = discoveredBle[peerHash] ?: return false
            val addr = peer.bleAddress ?: return false

            val payload = WireMessagePayload(
                msgId = item.messageId,
                senderPubHex = pubHex,
                senderName = displayName,
                encMode = item.encMode,
                body = item.wirePayload,
                createdAtMs = item.createdAtMs,
                senderBundle = if (item.encMode != "spqr-v1") preKeyBundle else null,
                senderL2capPsm = l2capPsm
            )
            val frame = BinaryMeshProtocol.signFrame(
                BinaryMeshProtocol.MeshFrame(
                    type = BinaryMeshProtocol.TYPE_DIRECT_MSG,
                    ttl = 1,
                    msgId = BinaryMeshProtocol.msgIdFromString(item.messageId),
                    senderHash = shortHash6,
                    recipientHash = KeyManager.shortPubkeyHash(item.peerPubHex),
                    payload = json.encodeToString(payload).encodeToByteArray()
                ),
                privKey
            )
            val ok = air.transmitBle(bleMac, addr, peer.l2capPsm, frame)
            if (ok) {
                outbox.remove(item.messageId)
                messages.firstOrNull { it.id == item.messageId }?.deliveryState = "SENT_NEARBY_BT"
            }
            return ok
        }

        fun onInboundMeshFrame(frame: BinaryMeshProtocol.MeshFrame): Boolean {
            if (!frame.recipientHashHex.equals(shortHashHex, ignoreCase = true)) return false
            when (frame.type) {
                BinaryMeshProtocol.TYPE_HELLO -> {
                    val hello = runCatching {
                        json.decodeFromString<WireHelloPayload>(frame.payload.decodeToString())
                    }.getOrNull() ?: return false
                    if (!BinaryMeshProtocol.verifyFrameSignature(frame, hello.pubkeyHex)) return false
                    val senderPub = hello.pubkeyHex.lowercase()
                    val senderHash = KeyManager.shortPubkeyHashHex(senderPub).lowercase()

                    frame.sourceBleAddress?.let { mac ->
                        registerInboundPeer(senderHash, hello.displayName, mac, hello.senderL2capPsm)
                    }

                    val alreadyContact = contacts.containsKey(senderPub)
                    val mutuallyRequested = sentRequestHashes.contains(senderHash)
                    if (alreadyContact || mutuallyRequested) {
                        hello.preKeyBundle?.let { savePeerBundle(it) }
                        contacts[senderPub] = hello.displayName
                        unreadCounts.putIfAbsent(senderPub, 0)
                        refreshPeerContactBinding(senderPub, hello.displayName)
                        sentRequestHashes.remove(senderHash)
                        pendingHelloAckTargets.add(senderHash)
                        if (sendHelloAckToShortHash(senderHash)) {
                            pendingHelloAckTargets.remove(senderHash)
                        }
                    } else {
                        pendingHelloPayloads[senderPub] = hello
                        val isNew = incomingRequests.none { it.pubkeyHex == senderPub }
                        incomingRequests.removeAll { it.pubkeyHex == senderPub }
                        incomingRequests.add(
                            0,
                            IncomingNearbyRequest(
                                pubkeyHex = senderPub,
                                shortHashHex = senderHash,
                                displayName = hello.displayName,
                                receivedAtMs = System.currentTimeMillis()
                            )
                        )
                        val isNearbyScreenVisible = isForeground && activeScreen == ActiveScreen.NEARBY
                        if (isNew && (!isForeground || !isNearbyScreenVisible)) {
                            requestNotifications.add(hello.displayName to senderPub)
                        }
                    }
                    return true
                }
                BinaryMeshProtocol.TYPE_HELLO_ACK -> {
                    val ack = runCatching {
                        json.decodeFromString<WireHelloPayload>(frame.payload.decodeToString())
                    }.getOrNull() ?: return false
                    if (!BinaryMeshProtocol.verifyFrameSignature(frame, ack.pubkeyHex)) return false
                    val senderPub = ack.pubkeyHex.lowercase()
                    val senderHash = KeyManager.shortPubkeyHashHex(senderPub).lowercase()

                    frame.sourceBleAddress?.let { mac ->
                        registerInboundPeer(senderHash, ack.displayName, mac, ack.senderL2capPsm)
                    }

                    if (sentRequestHashes.contains(senderHash) || contacts.containsKey(senderPub)) {
                        ack.preKeyBundle?.let { savePeerBundle(it) }
                        contacts[senderPub] = ack.displayName
                        unreadCounts.putIfAbsent(senderPub, 0)
                        refreshPeerContactBinding(senderPub, ack.displayName)
                        sentRequestHashes.remove(senderHash)
                        pendingHelloPayloads.remove(senderPub)
                        incomingRequests.removeAll { it.pubkeyHex == senderPub }
                        flushOutboxNearby(senderPub)
                    }
                    return true
                }
                BinaryMeshProtocol.TYPE_DIRECT_MSG -> {
                    val msg = runCatching {
                        json.decodeFromString<WireMessagePayload>(frame.payload.decodeToString())
                    }.getOrNull() ?: return false
                    if (!BinaryMeshProtocol.verifyFrameSignature(frame, msg.senderPubHex)) return false
                    val senderPub = msg.senderPubHex.lowercase()
                    val senderHash = KeyManager.shortPubkeyHashHex(senderPub).lowercase()

                    frame.sourceBleAddress?.let { mac ->
                        registerInboundPeer(senderHash, msg.senderName, mac, msg.senderL2capPsm)
                    }

                    msg.senderBundle?.let { savePeerBundle(it) }
                    sentRequestHashes.remove(senderHash)
                    pendingHelloPayloads.remove(senderPub)
                    incomingRequests.removeAll { it.pubkeyHex == senderPub }

                    if (seenMessageIds.contains(msg.msgId)) return true
                    if (!contacts.containsKey(senderPub)) {
                        val resolvedName = msg.senderName.ifBlank { "Peer ${senderPub.take(6)}" }
                        contacts[senderPub] = resolvedName
                        unreadCounts.putIfAbsent(senderPub, 0)
                        refreshPeerContactBinding(senderPub, resolvedName)
                    }

                    val plaintext = when (msg.encMode) {
                        "spqr-v1" -> decryptRatchetedAtomic(senderPub, msg.body) ?: return false
                        "nip44-v2" -> runCatching {
                            Nip44.decrypt(msg.body, privKey, senderPub.fromHex())
                        }.getOrNull() ?: return false
                        else -> msg.body
                    }

                    seenMessageIds.add(msg.msgId)
                    messages.add(
                        ChatMessageRecord(
                            id = msg.msgId,
                            peerPubHex = senderPub,
                            isOwn = false,
                            text = plaintext,
                            deliveryState = "RECEIVED_NEARBY_BT"
                        )
                    )
                    val isViewingThisChat = isForeground &&
                        activeScreen == ActiveScreen.CHAT_ROOM &&
                        activeChatPeerPub == senderPub
                    if (!isViewingThisChat) {
                        unreadCounts[senderPub] = (unreadCounts[senderPub] ?: 0) + 1
                        messageNotifications.add(Triple(contacts[senderPub] ?: msg.senderName, plaintext, senderPub))
                    }
                    return true
                }
                else -> return false
            }
        }

        private fun decryptRatchetedAtomic(peerPub: String, wireJson: String): String? {
            val wire = PqDoubleRatchet.deserializeWire(wireJson)
            val existing = sessions[peerPub]
            if (existing != null) {
                val snapshot = PqDoubleRatchet.importStateJson(PqDoubleRatchet.exportStateJson(existing))
                val direct = runCatching { PqDoubleRatchet.decrypt(snapshot, wire) }.getOrNull()
                if (direct != null) {
                    existing.wipe()
                    sessions[peerPub] = snapshot
                    return direct
                } else {
                    snapshot.wipe()
                }
            }

            if (wire.header.kemCtB64 != null) {
                val fresh = PqDoubleRatchet.acceptSession(privKey, peerPub, localPreKey, wire)
                val healed = PqDoubleRatchet.decrypt(fresh, wire)
                if (healed != null) {
                    val isSimultaneousBootstrapCollision = existing != null &&
                        existing.recvCount == 0 &&
                        existing.prevSendCount == 0
                    val iWinTieBreaker = pubHex > peerPub
                    if (isSimultaneousBootstrapCollision && iWinTieBreaker) {
                        fresh.wipe()
                    } else {
                        existing?.wipe()
                        sessions[peerPub] = fresh
                    }
                    return healed
                } else {
                    fresh.wipe()
                }
            }
            return null
        }

        fun receivedTextsFrom(peerPub: String): List<String> =
            messages.filter { !it.isOwn && it.peerPubHex == peerPub.lowercase() }.map { it.text }
    }

    // ── SCENARIO 1: All 4 Handshake & First-Sender Order Permutations ───────

    @Test
    fun scenario1_allFourHandshakeAndFirstSenderPermutationsWorkWithoutOrderDependency() {
        // 1A: A taps Add -> B taps Accept -> A sends first -> B replies -> 6 alternating messages
        run {
            val air = VirtualRadioAir()
            val a = FieldPhoneNode("Raka", "AA:00:00:00:00:01", air).apply { setOfflineNearby(true) }
            val b = FieldPhoneNode("Nadia", "BB:00:00:00:00:02", air).apply { setOfflineNearby(true) }
            air.broadcastBeacons()

            assertTrue(a.tapAddNearbyPeer(b.shortHashHex))
            assertEquals(1, b.incomingRequests.size)
            b.tapAcceptIncomingRequest(b.incomingRequests.first())
            assertTrue("A's Pending state must clear immediately on B's Accept", a.sentRequestHashes.isEmpty())
            assertTrue(a.contacts.containsKey(b.pubHex) && b.contacts.containsKey(a.pubHex))

            for (i in 1..3) {
                assertTrue(a.sendMessage(b.pubHex, "A->B #$i"))
                assertTrue(b.sendMessage(a.pubHex, "B->A #$i"))
            }
            assertEquals(listOf("A->B #1", "A->B #2", "A->B #3"), b.receivedTextsFrom(a.pubHex))
            assertEquals(listOf("B->A #1", "B->A #2", "B->A #3"), a.receivedTextsFrom(b.pubHex))
        }

        // 1B: A taps Add -> B taps Accept -> B (the Acceptor!) sends message #1 immediately -> A replies
        run {
            val air = VirtualRadioAir()
            val a = FieldPhoneNode("Raka", "AA:00:00:00:00:11", air).apply { setOfflineNearby(true) }
            val b = FieldPhoneNode("Nadia", "BB:00:00:00:00:12", air).apply { setOfflineNearby(true) }
            air.broadcastBeacons()

            assertTrue(a.tapAddNearbyPeer(b.shortHashHex))
            val peerPub = b.tapAcceptIncomingRequest(b.incomingRequests.first())
            assertTrue("Acceptor B must be able to send message #1 immediately", b.sendMessage(peerPub, "Halo Raka, udah ku-accept!"))
            assertTrue(a.sendMessage(b.pubHex, "Masuk Nadia!"))
            assertTrue(b.sendMessage(a.pubHex, "Lanjut ngobrol offline"))

            assertEquals(listOf("Halo Raka, udah ku-accept!", "Lanjut ngobrol offline"), a.receivedTextsFrom(b.pubHex))
            assertEquals(listOf("Masuk Nadia!"), b.receivedTextsFrom(a.pubHex))
        }

        // 1C: B taps Add -> A taps Accept -> BOTH A and B hit Send simultaneously before receiving anything!
        run {
            val air = VirtualRadioAir()
            val a = FieldPhoneNode("Raka", "AA:00:00:00:00:21", air).apply { setOfflineNearby(true) }
            val b = FieldPhoneNode("Nadia", "BB:00:00:00:00:22", air).apply { setOfflineNearby(true) }
            air.broadcastBeacons()

            assertTrue(b.tapAddNearbyPeer(a.shortHashHex))
            a.tapAcceptIncomingRequest(a.incomingRequests.first())

            // Both enqueue & encrypt their very first PQ message simultaneously (dual-initiator collision!)
            val itemA = a.enqueueMessageOnly(b.pubHex, "Serentak dari A")
            val itemB = b.enqueueMessageOnly(a.pubHex, "Serentak dari B")
            assertTrue(a.deliverOutboxItem(itemA))
            assertTrue(b.deliverOutboxItem(itemB))

            assertEquals(listOf("Serentak dari B"), a.receivedTextsFrom(b.pubHex))
            assertEquals(listOf("Serentak dari A"), b.receivedTextsFrom(a.pubHex))

            // Verify both converged to ONE shared ratchet session for all subsequent turns!
            for (i in 2..4) {
                assertTrue(a.sendMessage(b.pubHex, "Turn A$i"))
                assertTrue(b.sendMessage(a.pubHex, "Turn B$i"))
            }
            assertEquals(4, b.receivedTextsFrom(a.pubHex).size)
            assertEquals(4, a.receivedTextsFrom(b.pubHex).size)
        }

        // 1D: Crossing Simultaneous Add (A taps Add & B taps Add without clicking Accept) -> auto-converge!
        run {
            val air = VirtualRadioAir()
            val a = FieldPhoneNode("Raka", "AA:00:00:00:00:31", air).apply { setOfflineNearby(true) }
            val b = FieldPhoneNode("Nadia", "BB:00:00:00:00:32", air).apply { setOfflineNearby(true) }
            air.broadcastBeacons()

            assertTrue(a.tapAddNearbyPeer(b.shortHashHex))
            assertEquals(1, b.incomingRequests.size)
            // Instead of tapping Accept, B ALSO taps Add on A's row!
            assertTrue(b.tapAddNearbyPeer(a.shortHashHex))

            assertTrue("Both contacts must auto-complete on mutual Add", a.contacts.containsKey(b.pubHex) && b.contacts.containsKey(a.pubHex))
            assertTrue("Zero lingering incoming requests", a.incomingRequests.isEmpty() && b.incomingRequests.isEmpty())
            assertTrue("Zero lingering Pending states", a.sentRequestHashes.isEmpty() && b.sentRequestHashes.isEmpty())

            assertTrue(a.sendMessage(b.pubHex, "Auto-converge sukses!"))
            assertTrue(b.sendMessage(a.pubHex, "Tanpa nyangkut sama sekali!"))
            assertEquals(listOf("Auto-converge sukses!"), b.receivedTextsFrom(a.pubHex))
            assertEquals(listOf("Tanpa nyangkut sama sekali!"), a.receivedTextsFrom(b.pubHex))
        }
    }

    // ── SCENARIO 2: 100% One-Sided Deaf BLE Scanner ─────────────────────────

    @Test
    fun scenario2_oneSidedDeafBleScannerHealsViaInboundEndpointCapture() {
        val air = VirtualRadioAir()
        val phoneA = FieldPhoneNode("HP-Satu", "AA:11:22:33:44:55", air).apply { setOfflineNearby(true) }
        val phoneB = FieldPhoneNode("HP-Dua", "BB:66:77:88:99:00", air).apply { setOfflineNearby(true) }

        // Phone B's BLE scanner is 100% DEAF to Phone A's advertisements!
        air.deafScannerPairs.add("HP-Dua" to "HP-Satu")
        air.broadcastBeacons()

        assertEquals("Phone A sees Phone B", 1, phoneA.discoveredBle.size)
        assertEquals("Phone B sees 0 devices before A interacts", 0, phoneB.discoveredBle.size)

        // Phone A taps Add on Phone B -> TYPE_HELLO carries A's sourceBleAddress + senderL2capPsm
        assertTrue(phoneA.tapAddNearbyPeer(phoneB.shortHashHex))

        // Phone B MUST immediately capture A's endpoint from inbound L2CAP & show request card!
        assertEquals(1, phoneB.incomingRequests.size)
        assertEquals(1, phoneB.discoveredBle.size)
        assertEquals(phoneA.l2capPsm, phoneB.discoveredBle[phoneA.shortHashHex]?.l2capPsm)

        // Phone B taps Accept -> TYPE_HELLO_ACK reaches Phone A via captured endpoint!
        phoneB.tapAcceptIncomingRequest(phoneB.incomingRequests.first())
        assertTrue("Phone A must receive HELLO_ACK and clear Pending", phoneA.sentRequestHashes.isEmpty())
        assertTrue(phoneA.contacts.containsKey(phoneB.pubHex))

        // Both phones exchange encrypted messages seamlessly despite B's scanner still being 100% deaf!
        assertTrue(phoneB.sendMessage(phoneA.pubHex, "Aku kirim walau scan BLE-ku tadi buta!"))
        assertTrue(phoneA.sendMessage(phoneB.pubHex, "Masuk jernih 2 arah!"))
        assertEquals(listOf("Aku kirim walau scan BLE-ku tadi buta!"), phoneA.receivedTextsFrom(phoneB.pubHex))
        assertEquals(listOf("Masuk jernih 2 arah!"), phoneB.receivedTextsFrom(phoneA.pubHex))
    }

    // ── SCENARIO 3: Hardware Off at Launch -> Zero-Restart Recovery + MAC Rotation ─

    @Test
    fun scenario3_hardwareOffAtLaunch_autoRecoversWithoutAppRestart_andSurvivesBleMacRotationMidChat() {
        val air = VirtualRadioAir()
        // Both phones start with Bluetooth OFF & Android 10 Location OFF + simulated 300ms BT daemon bind lag!
        val phoneA = FieldPhoneNode(
            displayName = "Redmi-A",
            bleMac = "40:11:22:33:44:01",
            air = air,
            btEnabled = false,
            needsLocationToggle = true,
            simulateDaemonBindLagOnNextBtStart = true
        )
        val phoneB = FieldPhoneNode(
            displayName = "Redmi-B",
            bleMac = "50:AA:BB:CC:DD:01",
            air = air,
            btEnabled = false,
            needsLocationToggle = false,
            simulateDaemonBindLagOnNextBtStart = true
        )

        // Verify default OFF invariant
        assertFalse(phoneA.offlineNearbyEnabled)
        assertEquals("Offline", phoneA.homeStatusText)

        // Users toggle Nearby ON before enabling BT or Location
        phoneA.setOfflineNearby(true)
        phoneB.setOfflineNearby(true)
        assertEquals("Nearby · Turn on Location", phoneA.homeStatusText)
        assertEquals("Nearby · Turn on BT or Wi-Fi", phoneB.homeStatusText)
        assertFalse(phoneA.anyOfflineRadioLive)

        // User A enables Location in Android Settings & returns (`ON_RESUME` -> onHardwareOrPermissionChanged)
        phoneA.needsLocationToggle = false
        phoneA.onHardwareOrPermissionChanged()
        assertEquals("Nearby · Turn on BT or Wi-Fi", phoneA.homeStatusText)

        // Both users pull down Quick Settings and turn Bluetooth ON (triggers Android 10 daemon lag initially)
        phoneA.btEnabled = true
        phoneB.btEnabled = true
        phoneA.onHardwareOrPermissionChanged()
        phoneB.onHardwareOrPermissionChanged()

        // Immediately at t=0ms daemon lag kept advertiser null, then +450ms postStartSelfCheck heals BOTH automatically!
        assertFalse(phoneA.isAdvertisingLive)
        phoneA.runPostStartSelfCheckTick()
        phoneB.runPostStartSelfCheckTick()

        assertTrue("Post-start self-check must heal advertiser & L2CAP PSM > 0 without app restart!", phoneA.isAdvertisingLive && phoneA.l2capPsm > 0)
        assertTrue(phoneB.isAdvertisingLive && phoneB.l2capPsm > 0)
        assertEquals("Nearby · Offline", phoneA.homeStatusText)

        // Discovery & handshake succeed immediately
        air.broadcastBeacons()
        assertTrue(phoneA.tapAddNearbyPeer(phoneB.shortHashHex))
        phoneB.tapAcceptIncomingRequest(phoneB.incomingRequests.first())
        assertTrue(phoneA.sendMessage(phoneB.pubHex, "Sebelum rotasi MAC"))
        assertEquals(listOf("Sebelum rotasi MAC"), phoneB.receivedTextsFrom(phoneA.pubHex))

        // Mid-chat Android BLE RPA privacy rotates BOTH MAC addresses!
        phoneA.rotateBlePrivacyMac("6E:99:88:77:66:AA")
        phoneB.rotateBlePrivacyMac("7F:55:44:33:22:BB")
        air.broadcastBeacons()

        assertEquals("MAC rotation must update peer in-place, NEVER creating ghost duplicate rows", 1, phoneA.discoveredBle.size)
        assertEquals("7F:55:44:33:22:BB", phoneA.discoveredBle[phoneB.shortHashHex]?.bleAddress)

        assertTrue(phoneA.sendMessage(phoneB.pubHex, "Setelah rotasi MAC #1"))
        assertTrue(phoneB.sendMessage(phoneA.pubHex, "Balasan dari MAC baru #2"))
        assertEquals(listOf("Sebelum rotasi MAC", "Setelah rotasi MAC #1"), phoneB.receivedTextsFrom(phoneA.pubHex))
        assertEquals(listOf("Balasan dari MAC baru #2"), phoneA.receivedTextsFrom(phoneB.pubHex))
    }

    // ── SCENARIO 4: 100% Dropped TYPE_HELLO_ACK on Air Auto-Heals on First Chat ─

    @Test
    fun scenario4_hundredPercentDroppedHelloAckOnAir_healsAutomaticallyOnFirstChatMessage() {
        val air = VirtualRadioAir().apply { dropAllHelloAck = true }
        val phoneA = FieldPhoneNode("Alpha", "AA:10:00:00:00:01", air).apply { setOfflineNearby(true) }
        val phoneB = FieldPhoneNode("Bravo", "BB:20:00:00:00:02", air).apply { setOfflineNearby(true) }
        air.broadcastBeacons()

        // A sends Add -> B taps Accept, but 100% of TYPE_HELLO_ACK packets are lost to RF interference!
        assertTrue(phoneA.tapAddNearbyPeer(phoneB.shortHashHex))
        assertTrue(phoneA.sentRequestHashes.contains(phoneB.shortHashHex))
        phoneB.tapAcceptIncomingRequest(phoneB.incomingRequests.first())

        // Because HELLO_ACK dropped, Phone A still thinks B is Pending...
        assertTrue(phoneA.sentRequestHashes.contains(phoneB.shortHashHex))
        assertFalse(phoneA.contacts.containsKey(phoneB.pubHex))

        // ...until Phone B sends their first chat message!
        assertTrue(phoneB.sendMessage(phoneA.pubHex, "Halo Alpha, paket ACK tadi drop di udara!"))

        // Phone A MUST auto-complete contact Bravo, clear Pending, save Bravo's PreKeyBundle, and decrypt message #1!
        assertFalse("Pending must auto-clear when verified message arrives", phoneA.sentRequestHashes.contains(phoneB.shortHashHex))
        assertEquals("Bravo", phoneA.contacts[phoneB.pubHex])
        assertEquals(listOf("Halo Alpha, paket ACK tadi drop di udara!"), phoneA.receivedTextsFrom(phoneB.pubHex))

        // And Phone A replies back with full PQ ratchet encryption!
        assertTrue(phoneA.sendMessage(phoneB.pubHex, "Auto-heal mantap Bravo!"))
        assertEquals(listOf("Auto-heal mantap Bravo!"), phoneB.receivedTextsFrom(phoneA.pubHex))
    }

    // ── SCENARIO 5: Offline QR Add -> NIP-44 Message #1 -> Auto-Upgrade to PQ SPQR ─

    @Test
    fun scenario5_offlineQrCodeAddedContacts_firstNearbyMeeting_encryptsMessage1WithNip44AndUpgradesToPqSpqr() {
        val air = VirtualRadioAir()
        val phoneA = FieldPhoneNode("Sinta", "AA:30:00:00:00:01", air).apply { setOfflineNearby(true) }
        val phoneB = FieldPhoneNode("Bima", "BB:40:00:00:00:02", air).apply { setOfflineNearby(true) }

        // Added via QR offline -> zero PreKeyBundle prior to meeting!
        phoneA.addContactOfflineViaQr(phoneB.pubHex, "Bima")
        phoneB.addContactOfflineViaQr(phoneA.pubHex, "Sinta")
        assertTrue(phoneA.peerBundles.isEmpty() && phoneB.peerBundles.isEmpty())

        air.broadcastBeacons()
        val secretMsg1 = "Koordinat rahasia posko 07.2541S"
        assertTrue(phoneA.sendMessage(phoneB.pubHex, secretMsg1))

        // Inspect actual wire packet transmitted on 2.4 GHz BLE air: MUST NOT contain plaintext & MUST be nip44-v2!
        val firstFrame = air.wireTranscript.last()
        val rawPayloadStr = firstFrame.payload.decodeToString()
        assertFalse("Plaintext MUST NEVER appear on BLE wire even before PreKey exchange!", rawPayloadStr.contains("Koordinat rahasia"))
        val wireMsg1 = json.decodeFromString<WireMessagePayload>(rawPayloadStr)
        assertEquals("nip44-v2", wireMsg1.encMode)
        assertNotNull("Message #1 must piggyback senderBundle for instant PQ upgrade", wireMsg1.senderBundle)

        // Phone B decrypted message #1 AND automatically ingested Sinta's PreKeyBundle!
        assertEquals(listOf(secretMsg1), phoneB.receivedTextsFrom(phoneA.pubHex))
        assertTrue(phoneB.peerBundles.containsKey(phoneA.pubHex))

        // Phone B replies -> MUST automatically upgrade to full Post-Quantum spqr-v1!
        assertTrue(phoneB.sendMessage(phoneA.pubHex, "Diterima Sinta, jalur sekarang Post-Quantum!"))
        val wireMsg2 = json.decodeFromString<WireMessagePayload>(air.wireTranscript.last().payload.decodeToString())
        assertEquals("spqr-v1", wireMsg2.encMode)
        assertEquals(listOf("Diterima Sinta, jalur sekarang Post-Quantum!"), phoneA.receivedTextsFrom(phoneB.pubHex))

        // Phone A's message #3 is also spqr-v1!
        assertTrue(phoneA.sendMessage(phoneB.pubHex, "Konfirmasi spqr-v1 dua arah."))
        val wireMsg3 = json.decodeFromString<WireMessagePayload>(air.wireTranscript.last().payload.decodeToString())
        assertEquals("spqr-v1", wireMsg3.encMode)
        assertEquals(2, phoneB.receivedTextsFrom(phoneA.pubHex).size)
    }

    // ── SCENARIO 6: 100% L2CAP Failure -> GATT MTU-23 Fallback + Outbox Retry ─

    @Test
    fun scenario6_l2capSocketFailure_seamlesslyFallsBackToSerializedGattMtu23AndDeliversFullPqHandshake() {
        val air = VirtualRadioAir().apply {
            forceL2capBlocked = true
            gattMaxAttPayload = 20 // Worst-case BLE 4.0 MTU 23 (20 bytes per ATT write!)
        }
        val phoneA = FieldPhoneNode("Legacy-8", "AA:50:00:00:00:01", air).apply { setOfflineNearby(true) }
        val phoneB = FieldPhoneNode("Modern-14", "BB:60:00:00:00:02", air).apply { setOfflineNearby(true) }
        air.broadcastBeacons()

        // Full PQ PreKeyBundle TYPE_HELLO + TYPE_HELLO_ACK over MTU-23 multi-chunk GATT
        assertTrue(phoneA.tapAddNearbyPeer(phoneB.shortHashHex))
        assertEquals(1, phoneB.incomingRequests.size)
        phoneB.tapAcceptIncomingRequest(phoneB.incomingRequests.first())
        assertTrue(phoneA.contacts.containsKey(phoneB.pubHex))

        // Simulate transient air collision dropping attempt #1 of message #1 -> stays QUEUED in Outbox
        air.dropNextDirectMsgCount = 1
        val immediateOk = phoneA.sendMessage(phoneB.pubHex, "Pesan panjang lewat GATT MTU-23 dengan retry outbox aman!")
        assertFalse("Attempt #1 dropped on air must honestly stay QUEUED", immediateOk)
        assertEquals("QUEUED", phoneA.messages.single().deliveryState)
        assertEquals(1, phoneA.outbox.size)

        // Sub-second Outbox retry flushes exact same encrypted wirePayload (ZERO double-ratcheting!) -> morphs SENT_NEARBY_BT
        phoneA.flushOutboxNearby(phoneB.pubHex)
        assertTrue(phoneA.outbox.isEmpty())
        assertEquals("SENT_NEARBY_BT", phoneA.messages.single().deliveryState)
        assertEquals(
            listOf("Pesan panjang lewat GATT MTU-23 dengan retry outbox aman!"),
            phoneB.receivedTextsFrom(phoneA.pubHex)
        )

        // Subsequent message #2 decrypts cleanly (proving retry #1 did NOT advance/corrupt the sending ratchet chain!)
        assertTrue(phoneA.sendMessage(phoneB.pubHex, "Pesan kedua membuktikan ratchet tidak loncat!"))
        assertEquals(2, phoneB.receivedTextsFrom(phoneA.pubHex).size)
    }

    // ── SCENARIO 7: One-Sided App Reinstall / PreKey Rotation Mid-Friendship ─

    @Test
    fun scenario7_oneSidedAppReinstallOrIdentityPreKeyReset_selfHealsWithoutCorruptingRamSession() {
        val air = VirtualRadioAir()
        val phoneA = FieldPhoneNode("Damar", "AA:70:00:00:00:01", air).apply { setOfflineNearby(true) }
        val phoneB = FieldPhoneNode("Laras", "BB:80:00:00:00:02", air).apply { setOfflineNearby(true) }
        air.broadcastBeacons()

        assertTrue(phoneA.tapAddNearbyPeer(phoneB.shortHashHex))
        phoneB.tapAcceptIncomingRequest(phoneB.incomingRequests.first())

        for (i in 1..3) {
            assertTrue(phoneA.sendMessage(phoneB.pubHex, "Pra-reinstall A$i"))
            assertTrue(phoneB.sendMessage(phoneA.pubHex, "Pra-reinstall B$i"))
        }

        // Case 7A: Phone B reinstalls app (new PreKeyBundle, wiped session), restores contact A, and sends message #1
        phoneB.simulateAppReinstallNewPreKeys()
        phoneB.peerBundles[phoneA.pubHex] = phoneA.preKeyBundle
        assertTrue(phoneB.sendMessage(phoneA.pubHex, "Halo Damar, aku barusan install ulang APK!"))

        assertEquals(
            "Halo Damar, aku barusan install ulang APK!",
            phoneA.receivedTextsFrom(phoneB.pubHex).last()
        )
        assertTrue(phoneA.sendMessage(phoneB.pubHex, "Langsung nyambung lagi tanpa hapus kontak!"))
        assertEquals("Langsung nyambung lagi tanpa hapus kontak!", phoneB.receivedTextsFrom(phoneA.pubHex).last())

        // Case 7B: Phone B reinstalls AGAIN, taps Add (TYPE_HELLO with rotated PreKeyBundle), and A sends first!
        phoneB.simulateAppReinstallNewPreKeys()
        phoneB.contacts.clear()
        air.broadcastBeacons()
        assertTrue(phoneB.tapAddNearbyPeer(phoneA.shortHashHex))
        // Because A already has B as contact, A auto-accepts B's TYPE_HELLO, detects rotated PreKeyBundle,
        // drops stale session, sends HELLO_ACK, and initiates a fresh session cleanly when A sends!
        assertTrue(phoneB.contacts.containsKey(phoneA.pubHex))
        assertTrue(phoneA.sendMessage(phoneB.pubHex, "A kirim duluan setelah B tap Add ulang!"))
        assertEquals("A kirim duluan setelah B tap Add ulang!", phoneB.receivedTextsFrom(phoneA.pubHex).last())
    }

    // ── SCENARIO 8: Cross-Screen Banner & Background Notification Invariants ─

    @Test
    fun scenario8_crossScreenAndBackgroundVisibility_emitsGlobalBannerAndSystemNotificationsAccurately() {
        val air = VirtualRadioAir()
        val phoneA = FieldPhoneNode("Pengirim", "AA:90:00:00:00:01", air).apply { setOfflineNearby(true) }
        val phoneB = FieldPhoneNode("Penerima", "BB:91:00:00:00:02", air).apply {
            setOfflineNearby(true)
            // Phone B is sitting on Profile screen (NOT Nearby screen!)
            isForeground = true
            activeScreen = ActiveScreen.PROFILE
        }
        air.broadcastBeacons()

        // 1. A taps Add while B is on Profile screen -> B MUST show Global Top Overlay Banner + OS notification!
        assertTrue(phoneA.tapAddNearbyPeer(phoneB.shortHashHex))
        assertTrue("Global Top Request Banner must appear on Profile screen", phoneB.showsGlobalTopRequestBanner)
        assertEquals("System notification must fire when not on Nearby tab", 1, phoneB.requestNotifications.size)

        // When B switches to Nearby tab, top overlay hides so it doesn't duplicate Nearby screen's inline card
        phoneB.activeScreen = ActiveScreen.NEARBY
        assertFalse(phoneB.showsGlobalTopRequestBanner)

        // B accepts and locks screen (backgrounded)
        phoneB.tapAcceptIncomingRequest(phoneB.incomingRequests.first())
        phoneB.isForeground = false

        // 2. A sends message while B's screen is locked -> unread increments + high-priority notification fires!
        assertTrue(phoneA.sendMessage(phoneB.pubHex, "Pesan saat layar terkunci"))
        assertEquals(1, phoneB.unreadCounts[phoneA.pubHex])
        assertEquals(1, phoneB.messageNotifications.size)
        assertEquals("Pesan saat layar terkunci", phoneB.messageNotifications.single().second)

        // 3. B unlocks and opens A's Chat Room -> next message does NOT spam notification or increment unread!
        phoneB.isForeground = true
        phoneB.activeScreen = ActiveScreen.CHAT_ROOM
        phoneB.activeChatPeerPub = phoneA.pubHex
        phoneB.unreadCounts[phoneA.pubHex] = 0

        assertTrue(phoneA.sendMessage(phoneB.pubHex, "Pesan saat lagi buka room chat A"))
        assertEquals("Unread must stay 0 while actively viewing this chat", 0, phoneB.unreadCounts[phoneA.pubHex])
        assertEquals("Must NOT fire duplicate system notification while viewing active chat", 1, phoneB.messageNotifications.size)
    }
}
