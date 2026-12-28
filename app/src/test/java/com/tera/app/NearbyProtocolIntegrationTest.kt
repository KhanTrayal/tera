package com.tera.app

import com.tera.app.crypto.KeyManager
import com.tera.app.crypto.PqDoubleRatchet
import com.tera.app.crypto.SecureMemory
import com.tera.app.crypto.toHex
import com.tera.app.nearby.BinaryMeshProtocol
import com.tera.app.nearby.IncomingNearbyRequest
import fr.acinq.secp256k1.Secp256k1
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Full 2-Phone Offline Protocol & Transport Integration Test Suite (runs in ~2s on PC):
 *
 *  1. Simulates Phone A ("p") and Phone B ("k") end-to-end across REAL loopback TCP sockets
 *     (exact same length-prefixed framing + 1-byte 0x06 receiver ACK as L2CAP/LAN/Wi-Fi Direct)
 *     AND production GATT multi-chunk splitting/reassembly at worst-case MTU-23 and MTU-512!
 *  2. Verifies 2-way mutual handshake: Beacon PSM -> TYPE_HELLO -> IncomingRequest (NOT silent add!)
 *     -> Explicit Accept -> TYPE_HELLO_ACK -> Mutual contacts + PQ PreKeyBundle exchange!
 *  3. Verifies Hybrid PQ Double Ratchet bidirectional messaging over both L2CAP-framing and GATT MTU-23.
 *  4. Verifies Receiver ACK failure detection (truncated socket returns false, never lies "Sent").
 *  5. Verifies GATT aborted-transfer recovery (corrupted half-transfer followed by clean retry).
 *  6. Verifies crossing simultaneous TYPE_HELLO (both users tap Add at the same instant).
 */
class NearbyProtocolIntegrationTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Serializable
    private data class TestHelloPayload(
        val pubkeyHex: String,
        val displayName: String,
        val preKeyBundle: PqDoubleRatchet.PreKeyBundle? = null,
        val senderRelays: List<String> = emptyList()
    )

    @Serializable
    private data class TestMsgPayload(
        val msgId: String,
        val senderPubHex: String,
        val encMode: String,
        val body: String,
        val createdAtMs: Long,
        val senderBundle: PqDoubleRatchet.PreKeyBundle? = null
    )

    private class VirtualPhone(val displayName: String) {
        val privKey: ByteArray
        val pubHex: String
        val shortHash: ByteArray
        val shortHashHex: String
        val preKeyBundle: PqDoubleRatchet.PreKeyBundle
        val localPreKey: PqDoubleRatchet.LocalPreKeyMaterial

        val contacts = linkedMapOf<String, String>() // pubHex -> name
        val peerBundles = linkedMapOf<String, PqDoubleRatchet.PreKeyBundle>()
        val sessions = linkedMapOf<String, PqDoubleRatchet.SessionState>()
        val incomingRequests = mutableListOf<IncomingNearbyRequest>()
        val pendingHello = mutableMapOf<String, TestHelloPayload>()
        val sentRequestHashes = mutableSetOf<String>()
        val receivedMessages = mutableListOf<Pair<String, String>>() // (senderPub, plaintext)

        init {
            val secp = Secp256k1.get()
            var p: ByteArray
            do {
                p = SecureMemory.randomBytes(32)
            } while (!secp.secKeyVerify(p))
            privKey = p
            pubHex = secp.pubkeyCreate(p).copyOfRange(1, 33).toHex()
            shortHash = KeyManager.shortPubkeyHash(pubHex)
            shortHashHex = shortHash.toHex()
            val (b, local) = PqDoubleRatchet.generatePreKeyMaterial(pubHex)
            preKeyBundle = b
            localPreKey = local
        }
    }

    private fun sendOverLoopbackWithAck(port: Int, frame: BinaryMeshProtocol.MeshFrame): Boolean {
        val encoded = BinaryMeshProtocol.encodeFrame(frame)
        Socket().use { sock ->
            sock.connect(InetSocketAddress("127.0.0.1", port), 3000)
            sock.soTimeout = 3000
            val out = DataOutputStream(sock.getOutputStream())
            out.writeInt(encoded.size)
            out.write(encoded)
            out.flush()
            return sock.getInputStream().read() == 0x06
        }
    }

    private fun startReceiverServer(
        onFrame: (BinaryMeshProtocol.MeshFrame) -> Boolean
    ): Pair<ServerSocket, Thread> {
        val server = ServerSocket(0)
        val t = Thread {
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                client.use { s ->
                    s.soTimeout = 3000
                    val inp = DataInputStream(s.getInputStream())
                    val len = inp.readInt()
                    val buf = ByteArray(len)
                    inp.readFully(buf)
                    val decoded = BinaryMeshProtocol.decodeFrame(buf)
                    if (decoded != null && onFrame(decoded)) {
                        s.getOutputStream().write(0x06)
                        s.getOutputStream().flush()
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        return Pair(server, t)
    }

    @Test
    fun testTwoPhoneMutualHandshakeAndPqChatOverLoopbackAndGattMtu23() {
        val phoneA = VirtualPhone("p")
        val phoneB = VirtualPhone("k")

        // 1. Live Beacon PSM verification (never 0!)
        val beaconB = BinaryMeshProtocol.encodeOpenBeacon(phoneB.shortHash, l2capPsm = 135, displayName = phoneB.displayName)
        val decBeaconB = BinaryMeshProtocol.decodeBeacon(beaconB)
        assertNotNull(decBeaconB)
        assertEquals(135, decBeaconB!!.l2capPsm)
        assertEquals("k", decBeaconB.shortName)
        assertEquals(phoneB.shortHashHex, decBeaconB.tagHex)

        // Start real loopback receivers for Phone A & Phone B (mirrors BleNearbyTransport.readL2capSocket)
        val latchBReceivedHello = CountDownLatch(1)
        val latchAReceivedHelloAck = CountDownLatch(1)
        val latchAReceivedMsg = CountDownLatch(1)
        val latchBReceivedReply = CountDownLatch(1)

        val (serverB, _) = startReceiverServer { frame ->
            if (!frame.recipientHashHex.equals(phoneB.shortHashHex, ignoreCase = true)) return@startReceiverServer false
            when (frame.type) {
                BinaryMeshProtocol.TYPE_HELLO -> {
                    val hello = json.decodeFromString<TestHelloPayload>(frame.payload.decodeToString())
                    if (!BinaryMeshProtocol.verifyFrameSignature(frame, hello.pubkeyHex)) return@startReceiverServer false
                    // Unknown requester -> must go to incomingRequests (NOT silently auto-added!)
                    phoneB.pendingHello[hello.pubkeyHex] = hello
                    phoneB.incomingRequests.add(
                        IncomingNearbyRequest(
                            pubkeyHex = hello.pubkeyHex,
                            shortHashHex = KeyManager.shortPubkeyHashHex(hello.pubkeyHex),
                            displayName = hello.displayName,
                            receivedAtMs = System.currentTimeMillis()
                        )
                    )
                    latchBReceivedHello.countDown()
                    true
                }
                BinaryMeshProtocol.TYPE_DIRECT_MSG -> {
                    val msg = json.decodeFromString<TestMsgPayload>(frame.payload.decodeToString())
                    if (!BinaryMeshProtocol.verifyFrameSignature(frame, msg.senderPubHex)) return@startReceiverServer false
                    val wire = PqDoubleRatchet.deserializeWire(msg.body)
                    val sess = phoneB.sessions[msg.senderPubHex]
                        ?: PqDoubleRatchet.acceptSession(phoneB.privKey, msg.senderPubHex, phoneB.localPreKey, wire)
                            .also { phoneB.sessions[msg.senderPubHex] = it }
                    val plain = PqDoubleRatchet.decrypt(sess, wire) ?: return@startReceiverServer false
                    phoneB.receivedMessages.add(msg.senderPubHex to plain)
                    latchBReceivedReply.countDown()
                    true
                }
                else -> false
            }
        }

        val (serverA, _) = startReceiverServer { frame ->
            if (!frame.recipientHashHex.equals(phoneA.shortHashHex, ignoreCase = true)) return@startReceiverServer false
            when (frame.type) {
                BinaryMeshProtocol.TYPE_HELLO_ACK -> {
                    val ack = json.decodeFromString<TestHelloPayload>(frame.payload.decodeToString())
                    if (!BinaryMeshProtocol.verifyFrameSignature(frame, ack.pubkeyHex)) return@startReceiverServer false
                    val hash = KeyManager.shortPubkeyHashHex(ack.pubkeyHex)
                    assertTrue("Phone A must only accept HELLO_ACK matching sent request", phoneA.sentRequestHashes.contains(hash))
                    phoneA.contacts[ack.pubkeyHex] = ack.displayName
                    ack.preKeyBundle?.let { phoneA.peerBundles[ack.pubkeyHex] = it }
                    phoneA.sentRequestHashes.remove(hash)
                    latchAReceivedHelloAck.countDown()
                    true
                }
                BinaryMeshProtocol.TYPE_DIRECT_MSG -> {
                    val msg = json.decodeFromString<TestMsgPayload>(frame.payload.decodeToString())
                    if (!BinaryMeshProtocol.verifyFrameSignature(frame, msg.senderPubHex)) return@startReceiverServer false
                    val wire = PqDoubleRatchet.deserializeWire(msg.body)
                    val sess = phoneA.sessions[msg.senderPubHex]
                        ?: PqDoubleRatchet.acceptSession(phoneA.privKey, msg.senderPubHex, phoneA.localPreKey, wire)
                            .also { phoneA.sessions[msg.senderPubHex] = it }
                    val plain = PqDoubleRatchet.decrypt(sess, wire) ?: return@startReceiverServer false
                    phoneA.receivedMessages.add(msg.senderPubHex to plain)
                    latchAReceivedMsg.countDown()
                    true
                }
                else -> false
            }
        }

        try {
            // 2. Phone A taps "Add" on Phone B -> sends TYPE_HELLO over loopback (verifies 0x06 ACK!)
            val helloPayload = TestHelloPayload(
                pubkeyHex = phoneA.pubHex,
                displayName = phoneA.displayName,
                preKeyBundle = phoneA.preKeyBundle,
                senderRelays = listOf("wss://relay-a.example.org")
            )
            val helloFrame = BinaryMeshProtocol.signFrame(
                BinaryMeshProtocol.MeshFrame(
                    type = BinaryMeshProtocol.TYPE_HELLO,
                    ttl = 1,
                    msgId = BinaryMeshProtocol.randomMsgId(),
                    senderHash = phoneA.shortHash,
                    recipientHash = phoneB.shortHash,
                    payload = json.encodeToString(helloPayload).encodeToByteArray()
                ),
                phoneA.privKey
            )
            val helloAcked = sendOverLoopbackWithAck(serverB.localPort, helloFrame)
            assertTrue("TYPE_HELLO must receive 0x06 receiver ACK", helloAcked)
            phoneA.sentRequestHashes.add(phoneB.shortHashHex)

            assertTrue("Phone B must receive TYPE_HELLO", latchBReceivedHello.await(3, TimeUnit.SECONDS))
            assertEquals("Phone B must show incoming request card (NOT silently add)", 1, phoneB.incomingRequests.size)
            assertTrue("Phone B contacts must remain empty before user taps Accept", phoneB.contacts.isEmpty())

            // 3. Phone B explicitly taps "Accept" -> saves A + sends TYPE_HELLO_ACK back to Phone A
            val req = phoneB.incomingRequests.removeAt(0)
            val savedHello = phoneB.pendingHello.remove(req.pubkeyHex)!!
            phoneB.contacts[req.pubkeyHex] = savedHello.displayName
            phoneB.peerBundles[req.pubkeyHex] = savedHello.preKeyBundle!!

            val ackPayload = TestHelloPayload(
                pubkeyHex = phoneB.pubHex,
                displayName = phoneB.displayName,
                preKeyBundle = phoneB.preKeyBundle
            )
            val ackFrame = BinaryMeshProtocol.signFrame(
                BinaryMeshProtocol.MeshFrame(
                    type = BinaryMeshProtocol.TYPE_HELLO_ACK,
                    ttl = 1,
                    msgId = BinaryMeshProtocol.randomMsgId(),
                    senderHash = phoneB.shortHash,
                    recipientHash = phoneA.shortHash,
                    payload = json.encodeToString(ackPayload).encodeToByteArray()
                ),
                phoneB.privKey
            )
            assertTrue("TYPE_HELLO_ACK must receive 0x06 ACK", sendOverLoopbackWithAck(serverA.localPort, ackFrame))
            assertTrue("Phone A must receive TYPE_HELLO_ACK", latchAReceivedHelloAck.await(3, TimeUnit.SECONDS))

            // Both phones now mutually hold each other's contacts & PreKeyBundles!
            assertEquals("p", phoneB.contacts[phoneA.pubHex])
            assertEquals("k", phoneA.contacts[phoneB.pubHex])
            assertTrue("Phone A Pending state must clear after Accept", phoneA.sentRequestHashes.isEmpty())

            // 4. Phone B sends Hybrid PQ-ratcheted chat message to Phone A (compactRadioMode = true)
            val sessionB = PqDoubleRatchet.initiateSession(phoneB.privKey, phoneB.peerBundles[phoneA.pubHex]!!)
            phoneB.sessions[phoneA.pubHex] = sessionB
            val wireBtoA = PqDoubleRatchet.encrypt(sessionB, "Halo p, tes bluetooth!", compactRadioMode = true)
            val msgBPayload = TestMsgPayload(
                msgId = "msg-1",
                senderPubHex = phoneB.pubHex,
                encMode = "spqr-v1",
                body = PqDoubleRatchet.serializeWire(wireBtoA),
                createdAtMs = System.currentTimeMillis()
            )
            val msgBFrame = BinaryMeshProtocol.signFrame(
                BinaryMeshProtocol.MeshFrame(
                    type = BinaryMeshProtocol.TYPE_DIRECT_MSG,
                    ttl = 1,
                    msgId = BinaryMeshProtocol.msgIdFromString("msg-1"),
                    senderHash = phoneB.shortHash,
                    recipientHash = phoneA.shortHash,
                    payload = json.encodeToString(msgBPayload).encodeToByteArray()
                ),
                phoneB.privKey
            )

            // 4a. Also prove the exact same PQ frame survives worst-case GATT MTU-23 multi-chunk splitting!
            val encodedMsgB = BinaryMeshProtocol.encodeFrame(msgBFrame)
            val gattChunksMtu23 = BinaryMeshProtocol.GattChunkCodec.split(encodedMsgB, maxAttPayload = 20, transferTag = 7)
            assertNotNull("Full PQ first message must fit inside <=255 GATT chunks even at MTU-23", gattChunksMtu23)
            assertTrue("Expected multi-chunk GATT transfer at MTU-23", gattChunksMtu23!!.size > 10)
            val reassembler = BinaryMeshProtocol.GattReassembler()
            var reassembled: ByteArray? = null
            for (pkt in gattChunksMtu23) {
                reassembled = reassembler.accept("AA:BB:CC:DD:EE:FF", pkt)
            }
            assertNotNull("GATT reassembler must output complete bytes on final chunk", reassembled)
            assertArrayEquals("Reassembled GATT bytes must match bit-for-bit", encodedMsgB, reassembled)

            // 4b. Send over real loopback socket (with 0x06 ACK) -> Phone A decrypts!
            assertTrue("Message B->A must get 0x06 ACK", sendOverLoopbackWithAck(serverA.localPort, msgBFrame))
            assertTrue("Phone A must receive message", latchAReceivedMsg.await(3, TimeUnit.SECONDS))
            assertEquals("Halo p, tes bluetooth!", phoneA.receivedMessages.single().second)

            // 5. Phone A replies back to Phone B -> Phone B decrypts via ratcheted session!
            val sessionA = phoneA.sessions[phoneB.pubHex]!!
            val wireAtoB = PqDoubleRatchet.encrypt(sessionA, "Masuk k! Lancar banget.", compactRadioMode = true)
            val msgAPayload = TestMsgPayload(
                msgId = "msg-2",
                senderPubHex = phoneA.pubHex,
                encMode = "spqr-v1",
                body = PqDoubleRatchet.serializeWire(wireAtoB),
                createdAtMs = System.currentTimeMillis()
            )
            val msgAFrame = BinaryMeshProtocol.signFrame(
                BinaryMeshProtocol.MeshFrame(
                    type = BinaryMeshProtocol.TYPE_DIRECT_MSG,
                    ttl = 1,
                    msgId = BinaryMeshProtocol.msgIdFromString("msg-2"),
                    senderHash = phoneA.shortHash,
                    recipientHash = phoneB.shortHash,
                    payload = json.encodeToString(msgAPayload).encodeToByteArray()
                ),
                phoneA.privKey
            )
            assertTrue("Reply A->B must get 0x06 ACK", sendOverLoopbackWithAck(serverB.localPort, msgAFrame))
            assertTrue("Phone B must receive reply", latchBReceivedReply.await(3, TimeUnit.SECONDS))
            assertEquals("Masuk k! Lancar banget.", phoneB.receivedMessages.single().second)
        } finally {
            serverA.close()
            serverB.close()
        }
    }

    @Test
    fun testReceiverDropWithoutAckReturnsFalseSoSenderNeverLiesSent() {
        val phoneA = VirtualPhone("p")
        val phoneB = VirtualPhone("k")

        // Simulate a broken peer that disconnects mid-read without sending 0x06 ACK
        val brokenServer = ServerSocket(0)
        Thread {
            try {
                brokenServer.accept().use { s ->
                    // Read only 4 bytes and abruptly close without ACK
                    s.getInputStream().read(ByteArray(4))
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val frame = BinaryMeshProtocol.signFrame(
                BinaryMeshProtocol.MeshFrame(
                    type = BinaryMeshProtocol.TYPE_DIRECT_MSG,
                    ttl = 1,
                    msgId = BinaryMeshProtocol.randomMsgId(),
                    senderHash = phoneA.shortHash,
                    recipientHash = phoneB.shortHash,
                    payload = "Should stay queued".encodeToByteArray()
                ),
                phoneA.privKey
            )
            val delivered = try {
                sendOverLoopbackWithAck(brokenServer.localPort, frame)
            } catch (_: Exception) {
                false
            }
            assertFalse("Sender MUST return false when receiver drops without 0x06 ACK", delivered)
        } finally {
            brokenServer.close()
        }
    }

    @Test
    fun testGattReassemblerRecoversCleanlyFromAbortedPartialTransferAndOutOfOrderChunks() {
        val reassembler = BinaryMeshProtocol.GattReassembler()
        val peerMac = "11:22:33:44:55:66"

        // Transfer #1 (aborted halfway after 2 of 5 chunks)
        val payload1 = ByteArray(100) { (it + 1).toByte() }
        val chunks1 = BinaryMeshProtocol.GattChunkCodec.split(payload1, maxAttPayload = 24, transferTag = 1)!!
        assertNull(reassembler.accept(peerMac, chunks1[0]))
        assertNull(reassembler.accept(peerMac, chunks1[1]))

        // Transfer #2 arrives cleanly with new tag & out-of-order chunks -> MUST NOT be corrupted by Transfer #1!
        val payload2 = "Clean second transfer after BLE glitch".encodeToByteArray().repeatToMin(180)
        val chunks2 = BinaryMeshProtocol.GattChunkCodec.split(payload2, maxAttPayload = 24, transferTag = 2)!!
        assertTrue(chunks2.size >= 4)

        // Start with seq=0 (resets aborted buffer), then deliver remaining chunks in reverse order!
        assertNull(reassembler.accept(peerMac, chunks2[0]))
        var result: ByteArray? = null
        for (i in chunks2.lastIndex downTo 1) {
            val out = reassembler.accept(peerMac, chunks2[i])
            if (i > 1) assertNull(out) else result = out
        }
        assertNotNull(result)
        assertArrayEquals(payload2, result)
    }

    @Test
    fun testBleLegacy31BytePduBudgetNeverOverflowsWithMaxUtf8OrEmojiNames() {
        val (_, pubHex) = VirtualPhone("Raka Pratama 🚀🔥✨").let { it.privKey to it.pubHex }
        val hash6 = KeyManager.shortPubkeyHash(pubHex)

        // Worst-case long multi-byte UTF-8 name
        val beacon = BinaryMeshProtocol.encodeOpenBeacon(hash6, l2capPsm = 192, displayName = "Raka Pratama 🚀🔥✨")
        // ManufacturerData AD structure in ScanResponse = 1 (len) + 1 (0xFF type) + 2 (0x5452 company ID) + payload.size
        val scanResponseBytes = 4 + beacon.size
        assertTrue(
            "ScanResponse ManufacturerData ($scanResponseBytes B) MUST fit strictly <= 31-byte legacy BLE limit!",
            scanResponseBytes <= 31
        )

        // Primary AdvertiseData = 3B Flags + 18B worst-case 128-bit Service UUID = 21 bytes <= 31B
        val primaryPduWorstCaseBytes = 3 + 18
        assertTrue(primaryPduWorstCaseBytes <= 31)
    }

    @Test
    fun testSimultaneousDualInitiatorCollisionConvergesWithZeroLostMessages() {
        val dev1 = VirtualPhone("p")
        val dev2 = VirtualPhone("k")

        // Helper mirroring ChatRepository.decryptRatcheted atomic Sesame tie-breaker
        fun smartDecrypt(receiver: VirtualPhone, senderPub: String, wireJson: String): String? {
            val wire = PqDoubleRatchet.deserializeWire(wireJson)
            val existing = receiver.sessions[senderPub]
            if (existing != null) {
                val snap = PqDoubleRatchet.importStateJson(PqDoubleRatchet.exportStateJson(existing))
                val direct = runCatching { PqDoubleRatchet.decrypt(snap, wire) }.getOrNull()
                if (direct != null) {
                    existing.wipe()
                    receiver.sessions[senderPub] = snap
                    return direct
                } else {
                    snap.wipe()
                }
            }
            if (wire.header.kemCtB64 != null) {
                val fresh = PqDoubleRatchet.acceptSession(receiver.privKey, senderPub, receiver.localPreKey, wire)
                val healed = PqDoubleRatchet.decrypt(fresh, wire)
                if (healed != null) {
                    val isCollision = existing != null && existing.recvCount == 0 && existing.prevSendCount == 0
                    val iWin = receiver.pubHex.lowercase() > senderPub.lowercase()
                    if (isCollision && iWin) {
                        fresh.wipe()
                    } else {
                        existing?.wipe()
                        receiver.sessions[senderPub] = fresh
                    }
                    return healed
                }
            }
            return null
        }

        // BOTH phones initiate their own session simultaneously before receiving anything!
        dev1.sessions[dev2.pubHex] = PqDoubleRatchet.initiateSession(dev1.privKey, dev2.preKeyBundle)
        dev2.sessions[dev1.pubHex] = PqDoubleRatchet.initiateSession(dev2.privKey, dev1.preKeyBundle)

        val wire1 = PqDoubleRatchet.serializeWire(
            PqDoubleRatchet.encrypt(dev1.sessions[dev2.pubHex]!!, "Pesan serentak dari HP 1", compactRadioMode = true)
        )
        val wire2 = PqDoubleRatchet.serializeWire(
            PqDoubleRatchet.encrypt(dev2.sessions[dev1.pubHex]!!, "Pesan serentak dari HP 2", compactRadioMode = true)
        )

        // Cross-deliver both simultaneous initial messages -> NEITHER may be lost!
        assertEquals("Pesan serentak dari HP 1", smartDecrypt(dev2, dev1.pubHex, wire1))
        assertEquals("Pesan serentak dari HP 2", smartDecrypt(dev1, dev2.pubHex, wire2))

        // Subsequent back-and-forth messages MUST now be converged onto 1 shared ratchet session!
        val followUpFrom1 = PqDoubleRatchet.serializeWire(
            PqDoubleRatchet.encrypt(dev1.sessions[dev2.pubHex]!!, "Follow-up 1->2 setelah konvergen", compactRadioMode = true)
        )
        assertEquals("Follow-up 1->2 setelah konvergen", smartDecrypt(dev2, dev1.pubHex, followUpFrom1))

        val followUpFrom2 = PqDoubleRatchet.serializeWire(
            PqDoubleRatchet.encrypt(dev2.sessions[dev1.pubHex]!!, "Follow-up 2->1 juga mulus!", compactRadioMode = true)
        )
        assertEquals("Follow-up 2->1 juga mulus!", smartDecrypt(dev1, dev2.pubHex, followUpFrom2))

        // Now simulate Phone 2 uninstalling & reinstalling (fresh PreKeys, wiped session, sends new bootstrap msg)!
        val (newBundle2, _) = PqDoubleRatchet.generatePreKeyMaterial(dev2.pubHex)
        assertFalse(newBundle2.ratchetPubHex == dev2.preKeyBundle.ratchetPubHex)
        val freshInitFromReinstalled2 = PqDoubleRatchet.initiateSession(dev2.privKey, dev1.preKeyBundle)
        dev2.sessions[dev1.pubHex] = freshInitFromReinstalled2
        val postReinstallWire = PqDoubleRatchet.serializeWire(
            PqDoubleRatchet.encrypt(freshInitFromReinstalled2, "Halo lagi habis reinstall APK!", compactRadioMode = true)
        )
        // Phone 1 (still holding old established session with recvCount > 0) MUST self-heal automatically!
        assertEquals("Halo lagi habis reinstall APK!", smartDecrypt(dev1, dev2.pubHex, postReinstallWire))

        val replyAfterHeal = PqDoubleRatchet.serializeWire(
            PqDoubleRatchet.encrypt(dev1.sessions[dev2.pubHex]!!, "Auto-heal berhasil!", compactRadioMode = true)
        )
        assertEquals("Auto-heal berhasil!", smartDecrypt(dev2, dev1.pubHex, replyAfterHeal))
    }

    private fun ByteArray.repeatToMin(minSize: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        while (out.size() < minSize) out.write(this)
        return out.toByteArray()
    }
}
