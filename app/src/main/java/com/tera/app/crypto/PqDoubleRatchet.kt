package com.tera.app.crypto

import fr.acinq.secp256k1.Secp256k1
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Post-Quantum Hybrid PQXDH + Amortized SPQR-V1 Double Ratchet Protocol.
 *
 * Optimizations for Tera 2.0:
 *  - Zero-reflection kotlinx.serialization (R8 Full Mode safe)
 *  - Adaptive padding block size: 4096B for Online Nostr relays, 64B compact for BLE Nearby
 *  - Selective Deflate compression (> 100 bytes) with strict decompression-bomb guard
 *  - Amortized ML-KEM-768 rotation (classical DH every turn, PQ KEM every turn on Online or
 *    every PQ_AMORTIZE_TURNS on BLE to slash BLE radio airtime by > 90% while preserving PQXDH)
 */
object PqDoubleRatchet {

    const val PROTOCOL_VERSION = 1
    const val MAX_SKIP = 64
    const val COMPACT_PAD_BLOCK = 64
    private const val COMPRESS_THRESHOLD = 100
    private const val MAX_DECOMPRESSED_BYTES = 64 * 1024
    private const val COMPRESS_FLAG_RAW: Byte = 0x00
    private const val COMPRESS_FLAG_DEFLATE: Byte = 0x01

    private val DOMAIN_PQXDH = "TERA-PQXDH-ROOT-V1".encodeToByteArray()
    private val DOMAIN_RATCHET = "TERA-DR-ROOT-V1".encodeToByteArray()
    private val DOMAIN_MSG_AEAD = "TERA-DR-AEAD-V1".encodeToByteArray()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    @Serializable
    data class PreKeyBundle(
        val identityPubHex: String,
        val ratchetPubHex: String,
        val mlKemPublicKeyB64: String
    )

    @Serializable
    data class LocalPreKeyMaterial(
        val ratchetPrivHex: String,
        val ratchetPubHex: String,
        val mlKemPubB64: String,
        val mlKemPrivB64: String
    )

    @Serializable
    data class RatchetHeader(
        val v: Int = PROTOCOL_VERSION,
        val dhPubHex: String,
        val pn: Int,
        val n: Int,
        val kemCtB64: String? = null,
        val kemTargetId: String? = null,
        val nextKemPubB64: String? = null
    ) {
        fun toCanonicalAad(): ByteArray =
            "v=$v|dh=$dhPubHex|pn=$pn|n=$n|kct=${kemCtB64.orEmpty()}|kid=${kemTargetId.orEmpty()}|nkem=${nextKemPubB64.orEmpty()}"
                .encodeToByteArray()
    }

    @Serializable
    data class RatchetWireMessage(
        val header: RatchetHeader,
        val ivB64: String,
        val ciphertextB64: String
    )

    class SessionState(
        var peerIdentityPubHex: String,
        var rootKey: ByteArray,
        var sendChainKey: ByteArray?,
        var recvChainKey: ByteArray?,
        var myRatchetPriv: ByteArray,
        var myRatchetPub: ByteArray,
        var peerRatchetPub: ByteArray?,
        var sendCount: Int = 0,
        var recvCount: Int = 0,
        var prevSendCount: Int = 0,
        var bootstrapKemCtB64: String? = null,
        var bootstrapKemTargetId: String? = null,
        var peerNextKemPub: ByteArray? = null,
        var myNextKemPriv: ByteArray? = null,
        var myNextKemPub: ByteArray? = null,
        var turnsSincePqHeal: Int = 0,
        val skippedMessageKeys: LinkedHashMap<String, ByteArray> = LinkedHashMap()
    ) {
        fun wipe() {
            SecureMemory.wipe(rootKey)
            SecureMemory.wipe(sendChainKey)
            SecureMemory.wipe(recvChainKey)
            SecureMemory.wipe(myRatchetPriv)
            SecureMemory.wipe(myNextKemPriv)
            skippedMessageKeys.values.forEach { SecureMemory.wipe(it) }
            skippedMessageKeys.clear()
        }
    }

    @Serializable
    private data class PersistedStateDto(
        val peerIdentityPubHex: String,
        val rootKeyHex: String,
        val sendChainKeyHex: String? = null,
        val recvChainKeyHex: String? = null,
        val myRatchetPrivHex: String,
        val myRatchetPubHex: String,
        val peerRatchetPubHex: String? = null,
        val sendCount: Int = 0,
        val recvCount: Int = 0,
        val prevSendCount: Int = 0,
        val bootstrapKemCtB64: String? = null,
        val bootstrapKemTargetId: String? = null,
        val peerNextKemPubB64: String? = null,
        val myNextKemPrivB64: String? = null,
        val myNextKemPubB64: String? = null,
        val turnsSincePqHeal: Int = 0,
        val skipped: Map<String, String> = emptyMap()
    )

    fun generatePreKeyMaterial(identityPubHex: String): Pair<PreKeyBundle, LocalPreKeyMaterial> {
        val (ratchetPriv, ratchetPub) = generateSecpKeypair()
        val kemKp = MlKem768.generateKeyPair()
        val pubB64 = SecureMemory.base64Encode(kemKp.publicKey)
        val privB64 = SecureMemory.base64Encode(kemKp.privateKey)
        kemKp.wipePrivate()

        val bundle = PreKeyBundle(
            identityPubHex = identityPubHex,
            ratchetPubHex = ratchetPub.toHex(),
            mlKemPublicKeyB64 = pubB64
        )
        val local = LocalPreKeyMaterial(
            ratchetPrivHex = ratchetPriv.toHex(),
            ratchetPubHex = ratchetPub.toHex(),
            mlKemPubB64 = pubB64,
            mlKemPrivB64 = privB64
        )
        SecureMemory.wipe(ratchetPriv)
        return Pair(bundle, local)
    }

    fun initiateSession(
        myIdentityPriv: ByteArray,
        peerBundle: PreKeyBundle
    ): SessionState {
        val peerIdPub = peerBundle.identityPubHex.fromHex()
        val peerRatchetPub = peerBundle.ratchetPubHex.fromHex()
        val peerKemPub = SecureMemory.base64Decode(peerBundle.mlKemPublicKeyB64)

        val (myEphPriv, myEphPub) = generateSecpKeypair()
        val dhIdentity = secpEcdh(myIdentityPriv, peerIdPub)
        val dhEphemeral = secpEcdh(myEphPriv, peerRatchetPub)
        val kemEnc = MlKem768.encapsulate(peerKemPub)

        val hybridIkm = dhIdentity + dhEphemeral + kemEnc.sharedSecret
        val initialRoot = hkdfExpandPair(salt = DOMAIN_PQXDH, ikm = hybridIkm).first

        val dhRatchetOut = secpEcdh(myEphPriv, peerRatchetPub)
        val (rootKey, sendChainKey) = kdfRootKey(initialRoot, dhRatchetOut)

        val nextKem = MlKem768.generateKeyPair()

        SecureMemory.wipe(dhIdentity)
        SecureMemory.wipe(dhEphemeral)
        SecureMemory.wipe(kemEnc.sharedSecret)
        SecureMemory.wipe(hybridIkm)
        SecureMemory.wipe(initialRoot)
        SecureMemory.wipe(dhRatchetOut)

        return SessionState(
            peerIdentityPubHex = peerBundle.identityPubHex,
            rootKey = rootKey,
            sendChainKey = sendChainKey,
            recvChainKey = null,
            myRatchetPriv = myEphPriv,
            myRatchetPub = myEphPub,
            peerRatchetPub = peerRatchetPub,
            bootstrapKemCtB64 = SecureMemory.base64Encode(kemEnc.ciphertext),
            bootstrapKemTargetId = kemKeyId(peerKemPub),
            myNextKemPriv = nextKem.privateKey,
            myNextKemPub = nextKem.publicKey
        )
    }

    fun acceptSession(
        myIdentityPriv: ByteArray,
        peerIdentityPubHex: String,
        myPreKey: LocalPreKeyMaterial,
        firstMessage: RatchetWireMessage
    ): SessionState {
        val kemCtB64 = requireNotNull(firstMessage.header.kemCtB64) {
            "Initial PQXDH message missing ML-KEM-768 encapsulation ciphertext"
        }
        val peerIdPub = peerIdentityPubHex.fromHex()
        val aliceEphPub = firstMessage.header.dhPubHex.fromHex()
        val mySpkPriv = myPreKey.ratchetPrivHex.fromHex()
        val mySpkPub = myPreKey.ratchetPubHex.fromHex()
        val myKemPriv = SecureMemory.base64Decode(myPreKey.mlKemPrivB64)

        val dhIdentity = secpEcdh(myIdentityPriv, peerIdPub)
        val dhEphemeral = secpEcdh(mySpkPriv, aliceEphPub)
        val kemShared = MlKem768.decapsulate(myKemPriv, SecureMemory.base64Decode(kemCtB64))

        val hybridIkm = dhIdentity + dhEphemeral + kemShared
        val initialRoot = hkdfExpandPair(salt = DOMAIN_PQXDH, ikm = hybridIkm).first

        SecureMemory.wipe(dhIdentity)
        SecureMemory.wipe(dhEphemeral)
        SecureMemory.wipe(kemShared)
        SecureMemory.wipe(hybridIkm)
        SecureMemory.wipe(myKemPriv)

        return SessionState(
            peerIdentityPubHex = peerIdentityPubHex,
            rootKey = initialRoot,
            sendChainKey = null,
            recvChainKey = null,
            myRatchetPriv = mySpkPriv,
            myRatchetPub = mySpkPub,
            peerRatchetPub = null
        )
    }

    fun encrypt(
        state: SessionState,
        plaintext: String,
        isChaff: Boolean = false,
        padBlockSize: Int = EnvelopePadder.BLOCK_SIZE,
        compactRadioMode: Boolean = false
    ): RatchetWireMessage {
        if (state.sendChainKey == null) {
            val peerPub = requireNotNull(state.peerRatchetPub) { "Cannot send without peer ratchet pubkey" }
            val (newPriv, newPub) = generateSecpKeypair()
            SecureMemory.wipe(state.myRatchetPriv)
            state.myRatchetPriv = newPriv
            state.myRatchetPub = newPub
            val dhOut = secpEcdh(state.myRatchetPriv, peerPub)
            val (newRk, newCk) = kdfRootKey(state.rootKey, dhOut)
            SecureMemory.wipe(state.rootKey)
            SecureMemory.wipe(dhOut)
            state.rootKey = newRk
            state.sendChainKey = newCk
        }

        var headerKemCt: String? = null
        var headerKemId: String? = null
        val shouldHealPq = !compactRadioMode || state.turnsSincePqHeal >= 6

        if (state.bootstrapKemCtB64 != null) {
            headerKemCt = state.bootstrapKemCtB64
            headerKemId = state.bootstrapKemTargetId
        } else if (state.sendCount == 0 && state.peerNextKemPub != null && shouldHealPq) {
            val targetKemPub = requireNotNull(state.peerNextKemPub)
            val enc = MlKem768.encapsulate(targetKemPub)
            val (healedRk, healedSendCk) = kdfRootKey(state.rootKey, enc.sharedSecret)
            SecureMemory.wipe(state.rootKey)
            SecureMemory.wipe(state.sendChainKey)
            SecureMemory.wipe(enc.sharedSecret)
            state.rootKey = healedRk
            state.sendChainKey = healedSendCk
            state.peerNextKemPub = null
            state.turnsSincePqHeal = 0
            headerKemCt = SecureMemory.base64Encode(enc.ciphertext)
            headerKemId = kemKeyId(targetKemPub)
        } else if (state.sendCount == 0) {
            state.turnsSincePqHeal += 1
        }

        val activeCk = requireNotNull(state.sendChainKey)
        val (nextCk, messageKey) = kdfChainKey(activeCk)
        SecureMemory.wipe(activeCk)
        state.sendChainKey = nextCk

        // In compact BLE radio mode, omit redundant 1.58 KB nextKemPubB64 on turn 0 (which already carries
        // 1.45 KB bootstrapKemCtB64) and advertise it when due for periodic PQ forward-healing.
        val advertisedKem = if (!compactRadioMode || state.turnsSincePqHeal >= 5) {
            state.myNextKemPub?.let { SecureMemory.base64Encode(it) }
        } else null

        val header = RatchetHeader(
            dhPubHex = state.myRatchetPub.toHex(),
            pn = state.prevSendCount,
            n = state.sendCount,
            kemCtB64 = headerKemCt,
            kemTargetId = headerKemId,
            nextKemPubB64 = advertisedKem
        )
        state.sendCount += 1

        val encodedBody = encodeWithOptionalCompression(plaintext)
        val paddedPlaintext = EnvelopePadder.pad(
            payload = encodedBody,
            isChaff = isChaff,
            blockSize = if (compactRadioMode) COMPACT_PAD_BLOCK else padBlockSize
        )
        return try {
            val (iv, ciphertext) = aeadEncrypt(messageKey, paddedPlaintext, header.toCanonicalAad())
            RatchetWireMessage(
                header = header,
                ivB64 = SecureMemory.base64Encode(iv),
                ciphertextB64 = SecureMemory.base64Encode(ciphertext)
            )
        } finally {
            SecureMemory.wipe(encodedBody)
            SecureMemory.wipe(messageKey)
            SecureMemory.wipe(paddedPlaintext)
        }
    }

    fun decrypt(state: SessionState, message: RatchetWireMessage): String? {
        val header = message.header
        require(header.v == PROTOCOL_VERSION) { "Unsupported ratchet version: ${header.v}" }

        val aad = header.toCanonicalAad()
        val iv = SecureMemory.base64Decode(message.ivB64)
        val ciphertext = SecureMemory.base64Decode(message.ciphertextB64)

        val skipId = "${header.dhPubHex}:${header.n}"
        val skippedMk = state.skippedMessageKeys.remove(skipId)
        if (skippedMk != null) {
            return try {
                val padded = aeadDecrypt(skippedMk, iv, ciphertext, aad)
                val unpadded = EnvelopePadder.unpad(padded)
                SecureMemory.wipe(padded)
                if (unpadded.isChaff) null else decodeWithOptionalDecompression(unpadded.payload)
            } finally {
                SecureMemory.wipe(skippedMk)
            }
        }

        val incomingDhPub = header.dhPubHex.fromHex()
        val currentPeerPub = state.peerRatchetPub

        if (currentPeerPub == null || !SecureMemory.constantTimeEquals(currentPeerPub, incomingDhPub)) {
            if (currentPeerPub != null) {
                state.bootstrapKemCtB64 = null
                state.bootstrapKemTargetId = null
            }
            skipMessageKeys(state, header.pn)
            performDhAndPqRatchetStep(state, incomingDhPub, header)
        }

        if (header.nextKemPubB64 != null) {
            state.peerNextKemPub = SecureMemory.base64Decode(header.nextKemPubB64)
        }

        skipMessageKeys(state, header.n)
        val recvCk = requireNotNull(state.recvChainKey) { "Receiving chain key not initialized" }
        val (nextRecvCk, messageKey) = kdfChainKey(recvCk)
        SecureMemory.wipe(recvCk)
        state.recvChainKey = nextRecvCk
        state.recvCount += 1

        return try {
            val padded = aeadDecrypt(messageKey, iv, ciphertext, aad)
            val unpadded = EnvelopePadder.unpad(padded)
            SecureMemory.wipe(padded)
            if (unpadded.isChaff) null else decodeWithOptionalDecompression(unpadded.payload)
        } finally {
            SecureMemory.wipe(messageKey)
        }
    }

    fun serializeWire(msg: RatchetWireMessage): String = json.encodeToString(msg)

    fun deserializeWire(rawJson: String): RatchetWireMessage =
        json.decodeFromString(rawJson)

    fun serializePreKeyBundle(bundle: PreKeyBundle): String = json.encodeToString(bundle)

    fun deserializePreKeyBundle(rawJson: String): PreKeyBundle =
        json.decodeFromString(rawJson)

    fun exportStateJson(state: SessionState): String {
        val dto = PersistedStateDto(
            peerIdentityPubHex = state.peerIdentityPubHex,
            rootKeyHex = state.rootKey.toHex(),
            sendChainKeyHex = state.sendChainKey?.toHex(),
            recvChainKeyHex = state.recvChainKey?.toHex(),
            myRatchetPrivHex = state.myRatchetPriv.toHex(),
            myRatchetPubHex = state.myRatchetPub.toHex(),
            peerRatchetPubHex = state.peerRatchetPub?.toHex(),
            sendCount = state.sendCount,
            recvCount = state.recvCount,
            prevSendCount = state.prevSendCount,
            bootstrapKemCtB64 = state.bootstrapKemCtB64,
            bootstrapKemTargetId = state.bootstrapKemTargetId,
            peerNextKemPubB64 = state.peerNextKemPub?.let { SecureMemory.base64Encode(it) },
            myNextKemPrivB64 = state.myNextKemPriv?.let { SecureMemory.base64Encode(it) },
            myNextKemPubB64 = state.myNextKemPub?.let { SecureMemory.base64Encode(it) },
            turnsSincePqHeal = state.turnsSincePqHeal,
            skipped = state.skippedMessageKeys.mapValues { it.value.toHex() }
        )
        return json.encodeToString(dto)
    }

    fun importStateJson(rawJson: String): SessionState {
        val dto = json.decodeFromString<PersistedStateDto>(rawJson)
        val skippedMap = LinkedHashMap<String, ByteArray>()
        dto.skipped.forEach { (k, v) -> skippedMap[k] = v.fromHex() }
        return SessionState(
            peerIdentityPubHex = dto.peerIdentityPubHex,
            rootKey = dto.rootKeyHex.fromHex(),
            sendChainKey = dto.sendChainKeyHex?.fromHex(),
            recvChainKey = dto.recvChainKeyHex?.fromHex(),
            myRatchetPriv = dto.myRatchetPrivHex.fromHex(),
            myRatchetPub = dto.myRatchetPubHex.fromHex(),
            peerRatchetPub = dto.peerRatchetPubHex?.fromHex(),
            sendCount = dto.sendCount,
            recvCount = dto.recvCount,
            prevSendCount = dto.prevSendCount,
            bootstrapKemCtB64 = dto.bootstrapKemCtB64,
            bootstrapKemTargetId = dto.bootstrapKemTargetId,
            peerNextKemPub = dto.peerNextKemPubB64?.let { SecureMemory.base64Decode(it) },
            myNextKemPriv = dto.myNextKemPrivB64?.let { SecureMemory.base64Decode(it) },
            myNextKemPub = dto.myNextKemPubB64?.let { SecureMemory.base64Decode(it) },
            turnsSincePqHeal = dto.turnsSincePqHeal,
            skippedMessageKeys = skippedMap
        )
    }

    // ── Compression with Strict Decompression-Bomb Guard ─────────────────────

    private fun encodeWithOptionalCompression(text: String): ByteArray {
        val utf8 = text.encodeToByteArray()
        if (utf8.size <= COMPRESS_THRESHOLD) {
            val out = ByteArray(1 + utf8.size)
            out[0] = COMPRESS_FLAG_RAW
            utf8.copyInto(out, 1)
            SecureMemory.wipe(utf8)
            return out
        }
        val deflater = Deflater(Deflater.BEST_SPEED, true)
        return try {
            deflater.setInput(utf8)
            deflater.finish()
            val baos = ByteArrayOutputStream(utf8.size)
            baos.write(COMPRESS_FLAG_DEFLATE.toInt())
            val buf = ByteArray(512)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n <= 0) break
                baos.write(buf, 0, n)
            }
            val compressed = baos.toByteArray()
            if (compressed.size < utf8.size + 1) {
                compressed
            } else {
                val raw = ByteArray(1 + utf8.size)
                raw[0] = COMPRESS_FLAG_RAW
                utf8.copyInto(raw, 1)
                raw
            }
        } finally {
            deflater.end()
            SecureMemory.wipe(utf8)
        }
    }

    private fun decodeWithOptionalDecompression(payload: ByteArray): String {
        if (payload.isEmpty()) return ""
        return when (payload[0]) {
            COMPRESS_FLAG_RAW -> payload.copyOfRange(1, payload.size).decodeToString()
            COMPRESS_FLAG_DEFLATE -> {
                val inflater = Inflater(true)
                try {
                    inflater.setInput(payload, 1, payload.size - 1)
                    val baos = ByteArrayOutputStream()
                    val buf = ByteArray(512)
                    var total = 0
                    while (!inflater.finished()) {
                        val n = inflater.inflate(buf)
                        if (n <= 0) break
                        total += n
                        require(total <= MAX_DECOMPRESSED_BYTES) {
                            "Decompression bomb rejected (> $MAX_DECOMPRESSED_BYTES bytes)"
                        }
                        baos.write(buf, 0, n)
                    }
                    baos.toByteArray().decodeToString()
                } finally {
                    inflater.end()
                }
            }
            // Legacy raw UTF-8 payload compatibility (no compression prefix byte)
            else -> payload.decodeToString()
        }
    }

    // ── Internal Ratchet Mechanics ───────────────────────────────────────────

    private fun performDhAndPqRatchetStep(
        state: SessionState,
        newPeerPub: ByteArray,
        header: RatchetHeader
    ) {
        state.prevSendCount = state.sendCount
        state.sendCount = 0
        state.recvCount = 0
        state.peerRatchetPub = newPeerPub

        val dhRecv = secpEcdh(state.myRatchetPriv, newPeerPub)
        var (nextRk, nextRecvCk) = kdfRootKey(state.rootKey, dhRecv)
        SecureMemory.wipe(state.rootKey)
        SecureMemory.wipe(state.recvChainKey)
        SecureMemory.wipe(dhRecv)

        val myKemPub = state.myNextKemPub
        val myKemPriv = state.myNextKemPriv
        if (
            header.kemCtB64 != null &&
            header.kemTargetId != null &&
            myKemPub != null &&
            myKemPriv != null &&
            header.kemTargetId == kemKeyId(myKemPub)
        ) {
            try {
                val kemSs = MlKem768.decapsulate(myKemPriv, SecureMemory.base64Decode(header.kemCtB64))
                val (healedRk, healedRecvCk) = kdfRootKey(nextRk, kemSs)
                SecureMemory.wipe(nextRk)
                SecureMemory.wipe(nextRecvCk)
                SecureMemory.wipe(kemSs)
                nextRk = healedRk
                nextRecvCk = healedRecvCk
                state.turnsSincePqHeal = 0
            } finally {
                SecureMemory.wipe(myKemPriv)
                state.myNextKemPriv = null
                state.myNextKemPub = null
            }
        }

        state.rootKey = nextRk
        state.recvChainKey = nextRecvCk

        val (freshPriv, freshPub) = generateSecpKeypair()
        SecureMemory.wipe(state.myRatchetPriv)
        state.myRatchetPriv = freshPriv
        state.myRatchetPub = freshPub

        val dhSend = secpEcdh(state.myRatchetPriv, newPeerPub)
        val (rkAfterSend, sendCk) = kdfRootKey(state.rootKey, dhSend)
        SecureMemory.wipe(state.rootKey)
        SecureMemory.wipe(state.sendChainKey)
        SecureMemory.wipe(dhSend)
        state.rootKey = rkAfterSend
        state.sendChainKey = sendCk

        if (state.myNextKemPriv == null) {
            val nextKem = MlKem768.generateKeyPair()
            state.myNextKemPriv = nextKem.privateKey
            state.myNextKemPub = nextKem.publicKey
        }
    }

    private fun skipMessageKeys(state: SessionState, untilIndex: Int) {
        val recvCkInitial = state.recvChainKey ?: return
        val peerPubHex = state.peerRatchetPub?.toHex() ?: return
        require(untilIndex - state.recvCount <= MAX_SKIP) {
            "Skipped message count (${untilIndex - state.recvCount}) exceeds MAX_SKIP ($MAX_SKIP)"
        }
        var ck = recvCkInitial
        while (state.recvCount < untilIndex) {
            val (nextCk, mk) = kdfChainKey(ck)
            if (ck !== recvCkInitial) SecureMemory.wipe(ck)
            ck = nextCk
            if (state.skippedMessageKeys.size >= MAX_SKIP) {
                val oldestKey = state.skippedMessageKeys.entries.first().key
                SecureMemory.wipe(state.skippedMessageKeys.remove(oldestKey))
            }
            state.skippedMessageKeys["$peerPubHex:${state.recvCount}"] = mk
            state.recvCount += 1
        }
        if (ck !== recvCkInitial) {
            SecureMemory.wipe(recvCkInitial)
            state.recvChainKey = ck
        }
    }

    private fun kemKeyId(kemPub: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(kemPub).copyOfRange(0, 8).toHex()

    private fun kdfRootKey(rootKey: ByteArray, dhOrKemInput: ByteArray): Pair<ByteArray, ByteArray> =
        hkdfExpandPair(salt = rootKey, ikm = DOMAIN_RATCHET + dhOrKemInput)

    private fun kdfChainKey(chainKey: ByteArray): Pair<ByteArray, ByteArray> {
        val nextChainKey = hmacSha256(chainKey, byteArrayOf(0x02))
        val messageKey = hmacSha256(chainKey, byteArrayOf(0x01))
        return Pair(nextChainKey, messageKey)
    }

    private fun hkdfExpandPair(salt: ByteArray, ikm: ByteArray): Pair<ByteArray, ByteArray> {
        val prk = hmacSha256(salt, ikm)
        return try {
            val okm1 = hmacSha256(prk, byteArrayOf(0x01))
            val okm2 = hmacSha256(prk, okm1 + byteArrayOf(0x02))
            Pair(okm1, okm2)
        } finally {
            SecureMemory.wipe(prk)
        }
    }

    private fun aeadEncrypt(
        messageKey: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray
    ): Pair<ByteArray, ByteArray> {
        val (aesKey, ivSeed) = hkdfExpandPair(salt = DOMAIN_MSG_AEAD, ikm = messageKey)
        val iv = ivSeed.copyOfRange(0, 12)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            Pair(iv, cipher.doFinal(plaintext))
        } finally {
            SecureMemory.wipe(aesKey)
            SecureMemory.wipe(ivSeed)
        }
    }

    private fun aeadDecrypt(
        messageKey: ByteArray,
        iv: ByteArray,
        ciphertext: ByteArray,
        aad: ByteArray
    ): ByteArray {
        require(iv.size == 12) { "Invalid AES-GCM IV size: ${iv.size}" }
        val (aesKey, ivSeed) = hkdfExpandPair(salt = DOMAIN_MSG_AEAD, ikm = messageKey)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            cipher.doFinal(ciphertext)
        } finally {
            SecureMemory.wipe(aesKey)
            SecureMemory.wipe(ivSeed)
        }
    }

    private fun generateSecpKeypair(): Pair<ByteArray, ByteArray> {
        val secp = Secp256k1.get()
        var priv: ByteArray
        do {
            priv = SecureMemory.randomBytes(32)
        } while (!secp.secKeyVerify(priv))
        val pub65 = secp.pubkeyCreate(priv)
        val xOnly = pub65.copyOfRange(1, 33)
        return Pair(priv, xOnly)
    }

    private fun secpEcdh(privKey32: ByteArray, peerXOnlyPub32: ByteArray): ByteArray {
        val secp = Secp256k1.get()
        val compressed = byteArrayOf(0x02) + peerXOnlyPub32
        val uncompressed = secp.pubkeyParse(compressed)
        val point = secp.pubKeyTweakMul(uncompressed, privKey32)
        val rawX = point.copyOfRange(1, 33)
        SecureMemory.wipe(point)
        return rawX
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }
}
