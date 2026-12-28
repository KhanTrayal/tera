package com.tera.app.nearby

import com.tera.app.crypto.SecureMemory
import com.tera.app.crypto.fromHex
import com.tera.app.crypto.toHex
import fr.acinq.secp256k1.Secp256k1
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Compact Binary Protocol for Offline BLE (L2CAP / GATT) and Local Wi-Fi LAN Mesh.
 *
 * Frame layout (28-byte fixed header + variable payload + optional 64-byte Schnorr sig):
 *   [MAGIC: 2B ('T','M')]
 *   [VER: 1B (0x02)]
 *   [TYPE: 1B]
 *   [TTL: 1B (1..7)]
 *   [FLAGS: 1B (bit0 = HAS_SIG)]
 *   [MSG_ID: 8B]
 *   [SENDER_HASH: 6B]
 *   [RECIPIENT_HASH: 6B]
 *   [PAYLOAD_LEN: 2B unsigned]
 *   [PAYLOAD: N bytes]
 *   [SIG: 0 or 64 bytes]
 *
 * Also encodes 24-byte BLE Service Data beacons (Open Discovery vs 15-min Rolling Stealth mode)
 * and a 64-byte CompactBloomFilter for zero-duplicate sync when peers pass each other.
 */
object BinaryMeshProtocol {

    private const val MAGIC_0: Byte = 0x54 // 'T'
    private const val MAGIC_1: Byte = 0x4D // 'M'
    const val PROTO_VERSION: Byte = 0x02
    const val HEADER_BYTES = 28
    const val MAX_PAYLOAD_BYTES = 24 * 1024 // 24 KiB safety ceiling
    const val MAX_TTL = 7

    const val TYPE_HELLO: Byte = 0x01
    const val TYPE_DIRECT_MSG: Byte = 0x02
    const val TYPE_DELIVERY_ACK: Byte = 0x03
    const val TYPE_PREKEY_BUNDLE: Byte = 0x04
    const val TYPE_BLOOM_SYNC: Byte = 0x05
    const val TYPE_HELLO_ACK: Byte = 0x06

    const val FLAG_SIGNED: Byte = 0x01

    const val BEACON_OPEN: Byte = 0x01
    const val BEACON_STEALTH_ROLLING: Byte = 0x02

    /** 16-bit Manufacturer ID ('T','R' = 0x5452) — guaranteed 4-byte AD header on ALL Android 8-16 stacks! */
    const val MANUFACTURER_ID_TERA: Int = 0x5452

    data class MeshFrame(
        val type: Byte,
        val ttl: Int,
        val msgId: Long,
        val senderHash: ByteArray,    // 6 bytes
        val recipientHash: ByteArray, // 6 bytes
        val payload: ByteArray,
        val signature: ByteArray? = null,
        val sourceBleAddress: String? = null
    ) {
        val senderHashHex: String get() = senderHash.toHex()
        val recipientHashHex: String get() = recipientHash.toHex()
    }

    data class DecodedBeacon(
        val isRollingStealth: Boolean,
        val tag6Bytes: ByteArray,
        val l2capPsm: Int,
        val shortName: String
    ) {
        val tagHex: String get() = tag6Bytes.toHex()
    }

    fun encodeFrame(frame: MeshFrame): ByteArray {
        require(frame.senderHash.size == 6) { "senderHash must be 6 bytes" }
        require(frame.recipientHash.size == 6) { "recipientHash must be 6 bytes" }
        require(frame.payload.size <= MAX_PAYLOAD_BYTES) { "Payload exceeds max mesh frame size" }
        val sig = frame.signature
        val hasSig = sig != null && sig.size == 64
        val total = HEADER_BYTES + frame.payload.size + if (hasSig) 64 else 0

        val buf = ByteBuffer.allocate(total)
        buf.put(MAGIC_0)
        buf.put(MAGIC_1)
        buf.put(PROTO_VERSION)
        buf.put(frame.type)
        buf.put(frame.ttl.coerceIn(0, MAX_TTL).toByte())
        buf.put(if (hasSig) FLAG_SIGNED else 0)
        buf.putLong(frame.msgId)
        buf.put(frame.senderHash)
        buf.put(frame.recipientHash)
        buf.putShort(frame.payload.size.toShort())
        buf.put(frame.payload)
        if (hasSig) buf.put(sig)
        return buf.array()
    }

    fun decodeFrame(bytes: ByteArray): MeshFrame? {
        if (bytes.size < HEADER_BYTES) return null
        if (bytes[0] != MAGIC_0 || bytes[1] != MAGIC_1) return null
        if (bytes[2] != PROTO_VERSION) return null

        val buf = ByteBuffer.wrap(bytes)
        buf.position(3)
        val type = buf.get()
        val ttl = buf.get().toInt() and 0xFF
        val flags = buf.get().toInt() and 0xFF
        val msgId = buf.long
        val senderHash = ByteArray(6).also { buf.get(it) }
        val recipientHash = ByteArray(6).also { buf.get(it) }
        val payloadLen = buf.short.toInt() and 0xFFFF
        if (payloadLen > MAX_PAYLOAD_BYTES) return null

        val hasSig = (flags and FLAG_SIGNED.toInt()) != 0
        val expectedLen = HEADER_BYTES + payloadLen + if (hasSig) 64 else 0
        if (bytes.size != expectedLen) return null

        val payload = ByteArray(payloadLen).also { buf.get(it) }
        val sig = if (hasSig) ByteArray(64).also { buf.get(it) } else null

        return MeshFrame(
            type = type,
            ttl = ttl.coerceIn(0, MAX_TTL),
            msgId = msgId,
            senderHash = senderHash,
            recipientHash = recipientHash,
            payload = payload,
            signature = sig
        )
    }

    fun signFrame(frame: MeshFrame, privKey32: ByteArray): MeshFrame {
        val digest = computeSignHash(frame)
        val sig = Secp256k1.get().signSchnorr(digest, privKey32, null)
        return frame.copy(signature = sig)
    }

    fun verifyFrameSignature(frame: MeshFrame, senderPubHex: String): Boolean {
        val sig = frame.signature ?: return false
        if (sig.size != 64) return false
        return try {
            val digest = computeSignHash(frame)
            Secp256k1.get().verifySchnorr(sig, digest, senderPubHex.fromHex())
        } catch (_: Exception) {
            false
        }
    }

    private fun computeSignHash(frame: MeshFrame): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(byteArrayOf(PROTO_VERSION, frame.type))
        md.update(ByteBuffer.allocate(8).putLong(frame.msgId).array())
        md.update(frame.senderHash)
        md.update(frame.recipientHash)
        md.update(frame.payload)
        return md.digest()
    }

    fun encodeOpenBeacon(shortHash6: ByteArray, l2capPsm: Int, displayName: String): ByteArray {
        val rawUtf8 = displayName.trim().encodeToByteArray()
        val nameBytes = if (rawUtf8.size <= 12) {
            rawUtf8
        } else {
            // Trim cleanly at UTF-8 codepoint boundary so multi-byte characters never tear
            var cut = 12
            while (cut > 0 && (rawUtf8[cut].toInt() and 0xC0) == 0x80) cut--
            rawUtf8.copyOfRange(0, cut)
        }
        val buf = ByteBuffer.allocate(10 + nameBytes.size)
        buf.put(PROTO_VERSION)
        buf.put(BEACON_OPEN)
        buf.put(shortHash6.copyOf(6))
        buf.putShort((l2capPsm and 0xFFFF).toShort())
        buf.put(nameBytes)
        return buf.array()
    }

    fun encodeStealthRollingBeacon(rollingTag6: ByteArray, l2capPsm: Int): ByteArray {
        val buf = ByteBuffer.allocate(10)
        buf.put(PROTO_VERSION)
        buf.put(BEACON_STEALTH_ROLLING)
        buf.put(rollingTag6.copyOf(6))
        buf.putShort((l2capPsm and 0xFFFF).toShort())
        return buf.array()
    }

    fun decodeBeacon(data: ByteArray): DecodedBeacon? {
        if (data.size < 10 || data[0] != PROTO_VERSION) return null
        val mode = data[1]
        if (mode != BEACON_OPEN && mode != BEACON_STEALTH_ROLLING) return null
        val tag = data.copyOfRange(2, 8)
        val psm = ((data[8].toInt() and 0xFF) shl 8) or (data[9].toInt() and 0xFF)
        val name = if (mode == BEACON_OPEN && data.size > 10) {
            data.copyOfRange(10, data.size).decodeToString().trim()
        } else ""
        return DecodedBeacon(
            isRollingStealth = (mode == BEACON_STEALTH_ROLLING),
            tag6Bytes = tag,
            l2capPsm = psm,
            shortName = name
        )
    }

    fun msgIdFromString(id: String): Long {
        val digest = MessageDigest.getInstance("SHA-256").digest(id.encodeToByteArray())
        return ByteBuffer.wrap(digest, 0, 8).long
    }

    fun randomMsgId(): Long = ByteBuffer.wrap(SecureMemory.randomBytes(8)).long

    /**
     * 64-byte (512-bit) Compact Bloom Filter for zero-duplicate peer sync upon reconnection.
     */
    class CompactBloomFilter(val bits: ByteArray = ByteArray(64)) {
        init {
            require(bits.size == 64) { "Bloom filter must be 64 bytes" }
        }

        fun add(id: Long) {
            for (seed in 0 until 3) {
                val bitIdx = probeBit(id, seed)
                bits[bitIdx ushr 3] = (bits[bitIdx ushr 3].toInt() or (1 shl (bitIdx and 7))).toByte()
            }
        }

        fun mightContain(id: Long): Boolean {
            for (seed in 0 until 3) {
                val bitIdx = probeBit(id, seed)
                if ((bits[bitIdx ushr 3].toInt() and (1 shl (bitIdx and 7))) == 0) return false
            }
            return true
        }

        private fun probeBit(id: Long, seed: Int): Int {
            var x = id xor (seed.toLong() * -7046029254386353131L)
            x = (x xor (x ushr 30)) * -4658895280553007687L
            x = (x xor (x ushr 27)) * -7723592293110705685L
            x = x xor (x ushr 31)
            return (x and 511L).toInt()
        }
    }

    /**
     * Production GATT MTU Chunk Splitter & Reassembler (shared by BleNearbyTransport and JUnit tests).
     *  - Standard <=255 chunks: [0x53 magic][seq 0..254][total 1..255][transferTag][chunk bytes...]
     *  - Extended >255 chunks:  [0x54 magic][seqHi][seqLo][totalHi][totalLo][transferTag][chunk bytes...]
     */
    object GattChunkCodec {
        const val CHUNK_MAGIC: Byte = 0x53
        const val EXT_CHUNK_MAGIC: Byte = 0x54

        fun split(data: ByteArray, maxAttPayload: Int, transferTag: Byte): List<ByteArray>? {
            if (data.isEmpty()) return null
            val stdPayloadChunk = maxOf(12, maxAttPayload - 4)
            val stdTotal = (data.size + stdPayloadChunk - 1) / stdPayloadChunk
            if (stdTotal in 1..255) {
                return List(stdTotal) { seq ->
                    val start = seq * stdPayloadChunk
                    val end = minOf(data.size, start + stdPayloadChunk)
                    ByteArray(4 + (end - start)).apply {
                        this[0] = CHUNK_MAGIC
                        this[1] = seq.toByte()
                        this[2] = stdTotal.toByte()
                        this[3] = transferTag
                        data.copyInto(this, 4, start, end)
                    }
                }
            }
            val extPayloadChunk = maxOf(10, maxAttPayload - 6)
            val extTotal = (data.size + extPayloadChunk - 1) / extPayloadChunk
            if (extTotal !in 1..4096) return null
            return List(extTotal) { seq ->
                val start = seq * extPayloadChunk
                val end = minOf(data.size, start + extPayloadChunk)
                ByteArray(6 + (end - start)).apply {
                    this[0] = EXT_CHUNK_MAGIC
                    this[1] = ((seq ushr 8) and 0xFF).toByte()
                    this[2] = (seq and 0xFF).toByte()
                    this[3] = ((extTotal ushr 8) and 0xFF).toByte()
                    this[4] = (extTotal and 0xFF).toByte()
                    this[5] = transferTag
                    data.copyInto(this, 6, start, end)
                }
            }
        }
    }

    class GattReassembler {
        private data class ChunkBuf(
            val tag: Byte,
            val total: Int,
            val parts: java.util.concurrent.ConcurrentHashMap<Int, ByteArray>
        )

        private val buffers = java.util.concurrent.ConcurrentHashMap<String, ChunkBuf>()

        /**
         * Ingests one GATT write packet from `senderKey`. Returns the complete reassembled frame
         * bytes once all chunks `0 until total` arrive, or `null` while still accumulating.
         * Automatically resets cleanly whenever `seq == 0` or `transferTag` changes (recovers from aborted transfers).
         */
        fun accept(senderKey: String, packet: ByteArray): ByteArray? {
            if (packet.size < 4) return null
            val magic = packet[0]
            val seq: Int
            val total: Int
            val tag: Byte
            val headerLen: Int
            when (magic) {
                GattChunkCodec.CHUNK_MAGIC -> {
                    seq = packet[1].toInt() and 0xFF
                    total = packet[2].toInt() and 0xFF
                    tag = packet[3]
                    headerLen = 4
                    if (total !in 1..255 || seq >= total) return null
                }
                GattChunkCodec.EXT_CHUNK_MAGIC -> {
                    if (packet.size < 6) return null
                    seq = ((packet[1].toInt() and 0xFF) shl 8) or (packet[2].toInt() and 0xFF)
                    total = ((packet[3].toInt() and 0xFF) shl 8) or (packet[4].toInt() and 0xFF)
                    tag = packet[5]
                    headerLen = 6
                    if (total !in 1..4096 || seq >= total) return null
                }
                else -> return null
            }

            val cur = buffers.compute(senderKey) { _, existing ->
                if (existing == null || seq == 0 || existing.tag != tag || existing.total != total) {
                    ChunkBuf(tag, total, java.util.concurrent.ConcurrentHashMap())
                } else {
                    existing
                }
            } ?: return null

            cur.parts[seq] = packet.copyOfRange(headerLen, packet.size)
            if (cur.parts.size != total) return null

            buffers.remove(senderKey)
            val totalBytes = (0 until total).sumOf { cur.parts[it]?.size ?: 0 }
            val full = ByteArray(totalBytes)
            var pos = 0
            for (i in 0 until total) {
                val c = cur.parts[i] ?: return null
                c.copyInto(full, pos)
                pos += c.size
            }
            return full
        }

        fun clear() = buffers.clear()
    }
}
