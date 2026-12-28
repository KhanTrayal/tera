package com.tera.app

import com.tera.app.crypto.*
import com.tera.app.nearby.BinaryMeshProtocol
import com.tera.app.nearby.RssiDistanceEstimator
import com.tera.app.nearby.TokenBucketRateLimiter
import com.tera.app.nostr.EventBuilder
import com.tera.app.nostr.Nip59GiftWrap
import com.tera.app.nostr.NostrKind
import com.tera.app.nostr.RelayMessage
import fr.acinq.secp256k1.Secp256k1
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class CryptoTest {

    private fun randomIdentity(): Pair<ByteArray, String> {
        val secp = Secp256k1.get()
        var priv: ByteArray
        do {
            priv = SecureMemory.randomBytes(32)
        } while (!secp.secKeyVerify(priv))
        val pubHex = secp.pubkeyCreate(priv).copyOfRange(1, 33).toHex()
        return Pair(priv, pubHex)
    }

    @Test
    fun testDeterministicChaCha20Nip44AcrossAllAndroidApis() {
        val (privA, pubAxHex) = randomIdentity()
        val (privB, pubBxHex) = randomIdentity()

        val msg = "No signal on floor 2, nearby works = 100%!"
        val ct = Nip44.encrypt(msg, privA, pubBxHex.fromHex())
        val pt = Nip44.decrypt(ct, privB, pubAxHex.fromHex())
        assertEquals(msg, pt)
    }

    @Test
    fun testNostrEventCanonicalJsonWithoutHtmlEscaping() {
        val (priv, pubHex) = randomIdentity()
        // Base64 strings ending with '=' previously broke under default Gson HTML escaping (\u003d)
        val base64Content = "YWJjZA==<tag>&test"
        val evt = EventBuilder.buildAndSign(
            kind = NostrKind.GIFT_WRAP,
            content = base64Content,
            tags = listOf(listOf("p", pubHex)),
            privKeyBytes = priv,
            pubKeyHex = pubHex
        )
        assertTrue(EventBuilder.verifySignature(evt))

        val wire = EventBuilder.toWirePublish(evt)
        assertFalse("Wire JSON must never HTML-escape '=' as \\u003d", wire.contains("\\u003d"))
        assertTrue(wire.contains("YWJjZA=="))

        // Verify RelayMessage.Ok ACK parsing
        val okParsed = EventBuilder.parseRelayMessage("""["OK","${evt.id}",true,""]""")
        assertTrue(okParsed is RelayMessage.Ok && okParsed.accepted && okParsed.eventId == evt.id)
    }

    @Test
    fun testMlKem768EncapsulationAndImplicitRejection() {
        val kp = MlKem768.generateKeyPair()
        assertEquals(MlKem768.PUBLIC_KEY_BYTES, kp.publicKey.size)

        val enc = MlKem768.encapsulate(kp.publicKey)
        assertEquals(MlKem768.CIPHERTEXT_BYTES, enc.ciphertext.size)
        assertEquals(MlKem768.SHARED_SECRET_BYTES, enc.sharedSecret.size)

        val dec = MlKem768.decapsulate(kp.privateKey, enc.ciphertext)
        assertArrayEquals(enc.sharedSecret, dec)

        val tamperedCt = enc.ciphertext.copyOf()
        tamperedCt[42] = (tamperedCt[42].toInt() xor 0x5A).toByte()
        val rejectedSecret = MlKem768.decapsulate(kp.privateKey, tamperedCt)
        assertFalse(SecureMemory.constantTimeEquals(enc.sharedSecret, rejectedSecret))
        kp.wipePrivate()
    }

    @Test
    fun testHybridPqDoubleRatchetCompactBleAndCompressionAndReplayDefense() {
        val (aliceIdPriv, aliceIdPubHex) = randomIdentity()
        val (bobIdPriv, bobIdPubHex) = randomIdentity()
        val (bobBundle, bobLocalPreKey) = PqDoubleRatchet.generatePreKeyMaterial(bobIdPubHex)

        // 1. Alice initiates PQXDH + Double Ratchet session (compact BLE mode + long compressible message)
        val aliceState = PqDoubleRatchet.initiateSession(aliceIdPriv, bobBundle)
        val longText = "Mesh connection is super smooth even in airplane mode! ".repeat(8)
        val m0 = PqDoubleRatchet.encrypt(aliceState, "Burst-0: Initial PQXDH", compactRadioMode = true)
        val m1 = PqDoubleRatchet.encrypt(aliceState, longText, compactRadioMode = true)
        val m2 = PqDoubleRatchet.encrypt(aliceState, "Burst-2: Out of order", compactRadioMode = true)

        // Compact radio ciphertext should be dramatically smaller than 4096B
        assertTrue(
            "Compact BLE ciphertext must stay tiny (< 350B B64)",
            m0.ciphertextB64.length < 350
        )

        val bobState = PqDoubleRatchet.acceptSession(bobIdPriv, aliceIdPubHex, bobLocalPreKey, m0)
        assertEquals("Burst-0: Initial PQXDH", PqDoubleRatchet.decrypt(bobState, m0))
        assertEquals("Burst-2: Out of order", PqDoubleRatchet.decrypt(bobState, m2))
        assertEquals(longText, PqDoubleRatchet.decrypt(bobState, m1))

        // Replay of m1 must deterministically fail
        assertThrows(Exception::class.java) {
            PqDoubleRatchet.decrypt(bobState, m1)
        }

        // State serialization round-trip (kotlinx.serialization zero reflection)
        val bobRestored = PqDoubleRatchet.importStateJson(PqDoubleRatchet.exportStateJson(bobState))
        val reply0 = PqDoubleRatchet.encrypt(bobRestored, "Bob reply with PQ healing")
        assertEquals("Bob reply with PQ healing", PqDoubleRatchet.decrypt(aliceState, reply0))

        val aliceTurn2 = PqDoubleRatchet.encrypt(aliceState, "Alice turn-2 continuous ML-KEM heal")
        assertNotNull(aliceTurn2.header.kemCtB64)
        assertEquals("Alice turn-2 continuous ML-KEM heal", PqDoubleRatchet.decrypt(bobRestored, aliceTurn2))
    }

    @Test
    fun testNip59GiftWrapMetadataHidingAndConstant4KiBPadding() {
        val (alicePriv, alicePubHex) = randomIdentity()
        val (bobPriv, bobPubHex) = randomIdentity()
        val fixedNow = 1_760_000_000L

        val shortWrap = Nip59GiftWrap.wrap(
            innerKind = NostrKind.DIRECT_MESSAGE,
            innerContent = "Hi",
            innerTags = listOf(listOf("enc", "spqr-v1")),
            senderPrivKey = alicePriv,
            senderPubHex = alicePubHex,
            recipientPubHex = bobPubHex,
            realTimestampSec = fixedNow
        )
        val mediumWrap = Nip59GiftWrap.wrap(
            innerKind = NostrKind.DIRECT_MESSAGE,
            innerContent = "A".repeat(1200),
            innerTags = listOf(listOf("enc", "spqr-v1")),
            senderPrivKey = alicePriv,
            senderPubHex = alicePubHex,
            recipientPubHex = bobPubHex,
            realTimestampSec = fixedNow
        )

        assertEquals(NostrKind.GIFT_WRAP, shortWrap.kind)
        assertNotEquals(alicePubHex, shortWrap.pubkey)
        assertEquals(shortWrap.content.length, mediumWrap.content.length)

        val unwrapped = Nip59GiftWrap.unwrap(shortWrap, bobPriv)
        assertNotNull(unwrapped)
        assertEquals(alicePubHex, unwrapped!!.senderPubHex)
        assertEquals("Hi", unwrapped.content)
        assertEquals(fixedNow, unwrapped.createdAt)
    }

    @Test
    fun testBinaryMeshProtocolBeaconsBloomAndRateLimiter() {
        val (privA, pubA) = randomIdentity()
        val (_, pubB) = randomIdentity()

        val hashA = KeyManager.shortPubkeyHash(pubA)
        val hashB = KeyManager.shortPubkeyHash(pubB)

        // 1. Signed binary frame round-trip
        val frame = BinaryMeshProtocol.signFrame(
            BinaryMeshProtocol.MeshFrame(
                type = BinaryMeshProtocol.TYPE_DIRECT_MSG,
                ttl = 5,
                msgId = BinaryMeshProtocol.randomMsgId(),
                senderHash = hashA,
                recipientHash = hashB,
                payload = "Encrypted payload".encodeToByteArray()
            ),
            privA
        )
        val wire = BinaryMeshProtocol.encodeFrame(frame)
        val decoded = BinaryMeshProtocol.decodeFrame(wire)
        assertNotNull(decoded)
        assertEquals(5, decoded!!.ttl)
        assertTrue(BinaryMeshProtocol.verifyFrameSignature(decoded, pubA))
        assertFalse(BinaryMeshProtocol.verifyFrameSignature(decoded, pubB))

        // 2. Open & Stealth Rolling 24-byte BLE Beacon codecs
        val openBeacon = BinaryMeshProtocol.encodeOpenBeacon(hashA, l2capPsm = 135, displayName = "Nadia")
        assertTrue("BLE Service Data beacon must fit <= 24 bytes", openBeacon.size <= 24)
        val decOpen = BinaryMeshProtocol.decodeBeacon(openBeacon)
        assertNotNull(decOpen)
        assertFalse(decOpen!!.isRollingStealth)
        assertEquals(135, decOpen.l2capPsm)
        assertEquals("Nadia", decOpen.shortName)

        val stealthBeacon = BinaryMeshProtocol.encodeStealthRollingBeacon(hashA, l2capPsm = 140)
        val decStealth = BinaryMeshProtocol.decodeBeacon(stealthBeacon)
        assertNotNull(decStealth)
        assertTrue(decStealth!!.isRollingStealth)
        assertEquals(140, decStealth.l2capPsm)

        // 3. Compact 64-byte Bloom filter
        val bloom = BinaryMeshProtocol.CompactBloomFilter()
        val ids = List(20) { BinaryMeshProtocol.randomMsgId() }
        ids.forEach { bloom.add(it) }
        ids.forEach { assertTrue(bloom.mightContain(it)) }

        // 4. EWMA RSSI estimator & TokenBucketRateLimiter
        val est = RssiDistanceEstimator()
        val (d1, bars1) = est.update("peer1", rawRssi = -60)
        assertTrue(d1 in 1.0f..10.0f)
        assertEquals(3, bars1)

        val limiter = TokenBucketRateLimiter(capacity = 3.0, refillPerSecond = 0.0)
        assertTrue(limiter.tryAcquire())
        assertTrue(limiter.tryAcquire())
        assertTrue(limiter.tryAcquire())
        assertFalse("Rate limiter must drop flood packets", limiter.tryAcquire())
    }

    @Test
    fun testStreamingBackupV2Argon2idAndAadTamperRejection() {
        val payload = TeraBackupPayload(
            keypair = NostrKeypair("11".repeat(32), "22".repeat(32), "nsec1test", "npub1test"),
            profile = UserProfile(displayName = "Raka", avatarColorHex = "#121211", onboarded = true),
            contacts = listOf(BackupContactDto("33".repeat(32), "Nadia", "#DC3E26", 1700000000000L))
        )

        val baos = ByteArrayOutputStream()
        BackupManager.exportToStream(payload, "strong-passphrase", baos, Argon2Kdf.TEST_PROFILE)
        val raw = baos.toByteArray()
        assertEquals("TERA_BK_V2", raw.copyOfRange(0, 10).decodeToString())

        val restored = BackupManager.restoreFromStream(ByteArrayInputStream(raw), "strong-passphrase")
        assertEquals("Raka", restored.profile?.displayName)
        assertEquals("Nadia", restored.contacts.single().displayName)

        // Tamper header parameter -> GCM AAD rejects
        val tampered = raw.copyOf()
        tampered[21] = 2
        assertThrows(Exception::class.java) {
            BackupManager.restoreFromStream(ByteArrayInputStream(tampered), "strong-passphrase")
        }
    }

    @Test
    fun testCustomRelayUrlNormalizationAndInviteRelayHints() {
        // Relay URL sanitizer: wss:// accepted, bare domain upgraded to wss://, non-local ws:// rejected
        assertEquals("wss://relay.example.com", com.tera.app.crypto.AppSettingsStore.normalizeRelayUrl("relay.example.com/"))
        assertEquals("wss://my.relay.io", com.tera.app.crypto.AppSettingsStore.normalizeRelayUrl("WSS://MY.RELAY.IO/"))
        assertEquals("ws://192.168.1.10:8080", com.tera.app.crypto.AppSettingsStore.normalizeRelayUrl("ws://192.168.1.10:8080"))
        assertEquals(null, com.tera.app.crypto.AppSettingsStore.normalizeRelayUrl("ws://public-insecure.com"))
        assertEquals(null, com.tera.app.crypto.AppSettingsStore.normalizeRelayUrl("http://bad.com"))

        // Cross-relay invite code round-trip
        val (_, pubHex) = randomIdentity()
        val npub = Bech32.encode("npub", pubHex.fromHex())
        assertEquals(npub, KeyManager.buildInviteCode(npub, emptyList()))

        val inviteWithRelays = KeyManager.buildInviteCode(
            npub,
            listOf("wss://relay-a.example.org", "wss://relay-b.example.org")
        )
        assertTrue(inviteWithRelays.startsWith("tera://$npub?"))

        val parsed = KeyManager.parseInviteCode(inviteWithRelays)
        assertEquals(pubHex, parsed.pubkeyHex)
        assertEquals(listOf("wss://relay-a.example.org", "wss://relay-b.example.org"), parsed.relayHints)

        val parsedPlain = KeyManager.parseInviteCode(npub)
        assertEquals(pubHex, parsedPlain.pubkeyHex)
        assertTrue(parsedPlain.relayHints.isEmpty())
    }

    @Test
    fun testAdaptiveTransportSelectorHysteresis() {
        val sel = com.tera.app.nearby.AdaptiveTransportSelector
        // Same LAN always wins
        assertEquals(
            com.tera.app.nearby.NearbyTransportKind.LAN_WIFI,
            sel.chooseBestTransport(true, true, 128, 5f, 3, true, null)
        )
        // Close range (8m, 3 bars) chooses BLE even when Wi-Fi Direct is present
        assertEquals(
            com.tera.app.nearby.NearbyTransportKind.BLE_L2CAP,
            sel.chooseBestTransport(false, true, 128, 8f, 3, true, null)
        )
        // Beyond 22m upgrades to Wi-Fi Direct
        assertEquals(
            com.tera.app.nearby.NearbyTransportKind.WIFI_DIRECT,
            sel.chooseBestTransport(false, true, 128, 28f, 2, true, com.tera.app.nearby.NearbyTransportKind.BLE_L2CAP)
        )
        // Hysteresis holds Wi-Fi Direct at 18m (doesn't flap until <= 15m)
        assertEquals(
            com.tera.app.nearby.NearbyTransportKind.WIFI_DIRECT,
            sel.chooseBestTransport(false, true, 128, 18f, 2, true, com.tera.app.nearby.NearbyTransportKind.WIFI_DIRECT)
        )
        // Drops back to Bluetooth once <= 15m with strong signal
        assertEquals(
            com.tera.app.nearby.NearbyTransportKind.BLE_L2CAP,
            sel.chooseBestTransport(false, true, 128, 12f, 3, true, com.tera.app.nearby.NearbyTransportKind.WIFI_DIRECT)
        )

        // 2-way HELLO_ACK frame sign & verify round-trip
        val (privB, pubB) = randomIdentity()
        val (_, pubA) = randomIdentity()
        val ackFrame = BinaryMeshProtocol.signFrame(
            BinaryMeshProtocol.MeshFrame(
                type = BinaryMeshProtocol.TYPE_HELLO_ACK,
                ttl = 1,
                msgId = BinaryMeshProtocol.randomMsgId(),
                senderHash = KeyManager.shortPubkeyHash(pubB),
                recipientHash = KeyManager.shortPubkeyHash(pubA),
                payload = """{"pubkeyHex":"$pubB","displayName":"k"}""".encodeToByteArray()
            ),
            privB
        )
        val decAck = BinaryMeshProtocol.decodeFrame(BinaryMeshProtocol.encodeFrame(ackFrame))
        assertNotNull(decAck)
        assertEquals(BinaryMeshProtocol.TYPE_HELLO_ACK, decAck!!.type)
        assertTrue(BinaryMeshProtocol.verifyFrameSignature(decAck, pubB))
    }
}
