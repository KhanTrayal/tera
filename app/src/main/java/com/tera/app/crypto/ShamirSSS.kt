package com.tera.app.crypto

/**
 * Shamir's Secret Sharing over exact Galois Field GF(2^8)
 * (irreducible polynomial x^8 + x^4 + x^3 + x + 1, 0x11B — AES Rijndael field).
 *
 * Fixes the critical bug in the legacy GF(257) implementation where y == 256
 * overflowed Byte (truncating to 0 and corrupting ~46% of 32-byte key splits).
 * Every share coordinate y in GF(2^8) fits losslessly in 0..255 (1 byte per secret byte),
 * addition/subtraction is bitwise XOR, and multiplication/inversion use constant-time
 * Russian peasant multiplication and Fermat's Little Theorem (a^254 in GF(2^8)).
 */
object ShamirSSS {

    private const val IRREDUCIBLE_POLY = 0x11B

    data class Share(val index: Int, val data: ByteArray) {
        init {
            require(index in 1..255) { "Share index must be in 1..255 (got $index)" }
        }
    }

    fun split(secret: ByteArray, total: Int = 5, threshold: Int = 3): List<Share> {
        require(secret.isNotEmpty()) { "Secret must not be empty" }
        require(total in 2..255) { "Total shares must be between 2 and 255" }
        require(threshold in 2..total) { "Threshold must be between 2 and total members ($total)" }

        val shareBuffers = Array(total) { ByteArray(secret.size) }
        val coeffs = ByteArray(threshold - 1)

        try {
            for (byteIdx in secret.indices) {
                val intercept = secret[byteIdx].toInt() and 0xFF
                // Draw random polynomial coefficients a_1 .. a_{k-1} in GF(2^8); ensure leading degree != 0
                val randBytes = SecureMemory.randomBytes(threshold - 1)
                randBytes.copyInto(coeffs)
                SecureMemory.wipe(randBytes)
                if ((coeffs[coeffs.lastIndex].toInt() and 0xFF) == 0) {
                    coeffs[coeffs.lastIndex] = 1
                }

                for (sIdx in 0 until total) {
                    val x = sIdx + 1 // distinct non-zero evaluation point x in 1..255
                    // Horner's method: f(x) = (...((a_{k-1}*x + a_{k-2})*x + ...)*x + a_0
                    var y = 0
                    for (cIdx in coeffs.indices.reversed()) {
                        y = gfMul(y, x) xor (coeffs[cIdx].toInt() and 0xFF)
                    }
                    y = gfMul(y, x) xor intercept
                    shareBuffers[sIdx][byteIdx] = y.toByte()
                }
            }
        } finally {
            SecureMemory.wipe(coeffs)
        }

        return List(total) { idx -> Share(index = idx + 1, data = shareBuffers[idx]) }
    }

    fun combine(shares: List<Share>, threshold: Int = shares.size): ByteArray {
        require(threshold >= 2) { "Threshold must be >= 2" }
        require(shares.size >= threshold) { "Need at least $threshold shares to reconstruct secret" }

        val active = shares.distinctBy { it.index }.take(threshold)
        require(active.size == threshold) { "Duplicate share indices detected" }

        val secretLen = active[0].data.size
        require(secretLen > 0 && active.all { it.data.size == secretLen }) {
            "All shares must have identical non-zero byte length"
        }

        // Precompute Lagrange basis scalars L_i(0) = prod_{j != i} (x_j / (x_j + x_i)) in GF(2^8)
        val lagrangeWeights = IntArray(threshold)
        for (i in 0 until threshold) {
            val xi = active[i].index
            var num = 1
            var den = 1
            for (j in 0 until threshold) {
                if (i != j) {
                    val xj = active[j].index
                    num = gfMul(num, xj)
                    den = gfMul(den, xj xor xi) // in GF(2^8), x_j - x_i == x_j xor x_i
                }
            }
            lagrangeWeights[i] = gfMul(num, gfInv(den))
        }

        val secret = ByteArray(secretLen)
        for (byteIdx in 0 until secretLen) {
            var acc = 0
            for (i in 0 until threshold) {
                val yi = active[i].data[byteIdx].toInt() and 0xFF
                acc = acc xor gfMul(yi, lagrangeWeights[i])
            }
            secret[byteIdx] = acc.toByte()
        }
        return secret
    }

    /**
     * Constant-time 8-iteration Russian peasant multiplication in GF(2^8) mod 0x11B.
     * Avoids lookup-table cache-timing side channels.
     */
    internal fun gfMul(aInput: Int, bInput: Int): Int {
        var a = aInput and 0xFF
        var b = bInput and 0xFF
        var p = 0
        for (bit in 0 until 8) {
            val mask = -(b and 1) // 0xFFFFFFFF if LSB == 1, else 0x00000000
            p = p xor (a and mask)
            val hiBit = -((a ushr 7) and 1)
            a = ((a shl 1) xor (IRREDUCIBLE_POLY and hiBit)) and 0xFF
            b = b ushr 1
        }
        return p and 0xFF
    }

    /**
     * Multiplicative inverse in GF(2^8) via Fermat's Little Theorem: a^{-1} = a^{254}.
     * Fixed addition chain (7 squarings + 6 multiplications), branchless & constant-time.
     */
    internal fun gfInv(a: Int): Int {
        require((a and 0xFF) != 0) { "Zero has no multiplicative inverse in GF(2^8)" }
        val a2 = gfMul(a, a)
        val a3 = gfMul(a2, a)
        val a6 = gfMul(a3, a3)
        val a12 = gfMul(a6, a6)
        val a15 = gfMul(a12, a3)
        val a30 = gfMul(a15, a15)
        val a60 = gfMul(a30, a30)
        val a120 = gfMul(a60, a60)
        val a127 = gfMul(a120, a6).let { gfMul(it, a) }
        return gfMul(a127, a127) // a^254
    }
}
