package com.tera.app.crypto

import java.nio.ByteBuffer

/**
 * Constant-Size Traffic-Analysis Resistant Envelope Padder.
 *
 * Pads arbitrary UTF-8 or binary payloads into fixed 4096-byte (4 KiB) quanta
 * (or exact multiples of 4096 bytes for oversized payloads) filled with CSPRNG
 * noise so Nostr relays and ISP passive observers cannot infer message length,
 * media/text type, or distinguish real messages from chaff cover traffic.
 *
 * Wire layout (exact multiple of BLOCK_SIZE = 4096):
 *   [MAGIC: 2 bytes (0x53, 0x50 = "SP")]
 *   [FLAGS: 1 byte  (0x01 = real payload, 0x02 = chaff/cover traffic)]
 *   [LEN:   4 bytes big-endian unsigned payload length]
 *   [DATA:  LEN bytes]
 *   [PAD:   CSPRNG random bytes to next multiple of 4096]
 */
object EnvelopePadder {

    const val BLOCK_SIZE = 4096
    private const val HEADER_LEN = 7
    private const val MAGIC_0: Byte = 0x53 // 'S'
    private const val MAGIC_1: Byte = 0x50 // 'P'

    const val FLAG_REAL: Byte = 0x01
    const val FLAG_CHAFF: Byte = 0x02

    data class UnpaddedEnvelope(
        val isChaff: Boolean,
        val payload: ByteArray
    )

    fun pad(payload: ByteArray, isChaff: Boolean = false, blockSize: Int = BLOCK_SIZE): ByteArray {
        require(blockSize >= 64 && blockSize % 64 == 0) { "Invalid blockSize: $blockSize" }
        val rawNeeded = HEADER_LEN + payload.size
        val totalLen = ((rawNeeded + blockSize - 1) / blockSize) * blockSize

        // Fill entire buffer with CSPRNG noise first so trailing pad is indistinguishable from ciphertext
        val out = SecureMemory.randomBytes(totalLen)
        out[0] = MAGIC_0
        out[1] = MAGIC_1
        out[2] = if (isChaff) FLAG_CHAFF else FLAG_REAL
        ByteBuffer.wrap(out, 3, 4).putInt(payload.size)
        payload.copyInto(out, destinationOffset = HEADER_LEN)
        return out
    }

    fun padUtf8(text: String, isChaff: Boolean = false, blockSize: Int = BLOCK_SIZE): ByteArray {
        val bytes = text.encodeToByteArray()
        return SecureMemory.useZeroized(bytes) {
            pad(bytes, isChaff = isChaff, blockSize = blockSize)
        }
    }

    fun unpad(envelope: ByteArray): UnpaddedEnvelope {
        require(envelope.size >= HEADER_LEN) { "Envelope too short (${envelope.size} bytes)" }
        require(envelope[0] == MAGIC_0 && envelope[1] == MAGIC_1) { "Invalid envelope magic" }

        val flag = envelope[2]
        require(flag == FLAG_REAL || flag == FLAG_CHAFF) { "Unknown envelope flag: $flag" }

        val len = ByteBuffer.wrap(envelope, 3, 4).int
        require(len >= 0 && HEADER_LEN + len <= envelope.size) { "Corrupted envelope payload length: $len" }

        val data = envelope.copyOfRange(HEADER_LEN, HEADER_LEN + len)
        return UnpaddedEnvelope(isChaff = (flag == FLAG_CHAFF), payload = data)
    }
}
