package com.tera.app.crypto

import java.security.SecureRandom
import java.util.Base64

/**
 * Memory Hygiene, Constant-Time Comparison & Portable RFC 4648 Base64 Codec.
 *
 * Prevents HotSpot/ART JIT dead-store elimination during buffer zeroization
 * via an observable volatile sink, and ensures constant-time byte comparisons
 * without early-exit timing leaks.
 */
object SecureMemory {

    @Volatile
    private var volatileSink: Int = 0

    private val csprng = SecureRandom()

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also { csprng.nextBytes(it) }

    /**
     * Multi-pass zeroization (0xFF -> 0x00) anchored by a volatile read-accumulate
     * so optimizing JIT compilers cannot elide the stores before GC reclamation.
     */
    fun wipe(buffer: ByteArray?) {
        if (buffer == null || buffer.isEmpty()) return
        var acc = volatileSink
        for (i in buffer.indices) {
            buffer[i] = 0xFF.toByte()
            acc = acc xor buffer[i].toInt()
        }
        volatileSink = acc
        var zeroAcc = 0
        for (i in buffer.indices) {
            buffer[i] = 0
            zeroAcc = zeroAcc or buffer[i].toInt()
        }
        volatileSink = acc xor zeroAcc
    }

    fun wipe(chars: CharArray?) {
        if (chars == null || chars.isEmpty()) return
        var acc = volatileSink
        for (i in chars.indices) {
            chars[i] = '\uFFFF'
            acc = acc xor chars[i].code
        }
        volatileSink = acc
        var zeroAcc = 0
        for (i in chars.indices) {
            chars[i] = '\u0000'
            zeroAcc = zeroAcc or chars[i].code
        }
        volatileSink = acc xor zeroAcc
    }

    inline fun <R> useZeroized(vararg buffers: ByteArray, block: () -> R): R {
        return try {
            block()
        } finally {
            buffers.forEach { wipe(it) }
        }
    }

    /**
     * Constant-time equality over byte arrays. Accumulates XOR differences across
     * the full length without branching on data values.
     */
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        var diff = a.size xor b.size
        val maxLen = maxOf(a.size, b.size)
        for (i in 0 until maxLen) {
            val ai = if (i < a.size) a[i].toInt() and 0xFF else 0
            val bi = if (i < b.size) b[i].toInt() and 0xFF else 0
            diff = diff or (ai xor bi)
        }
        return diff == 0
    }

    fun base64Encode(data: ByteArray): String =
        Base64.getEncoder().encodeToString(data)

    fun base64Decode(encoded: String): ByteArray =
        Base64.getDecoder().decode(encoded.trim())
}
