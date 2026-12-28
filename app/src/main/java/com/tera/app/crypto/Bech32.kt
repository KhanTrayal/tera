package com.tera.app.crypto

object Bech32 {
    private const val CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    private val GENERATOR = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)

    private fun polymod(values: ByteArray): Int {
        var chk = 1
        for (v in values) {
            val top = chk ushr 25
            chk = ((chk and 0x1ffffff) shl 5) xor (v.toInt() and 0xff)
            for (i in 0..4) if ((top ushr i) and 1 != 0) chk = chk xor GENERATOR[i]
        }
        return chk
    }

    private fun hrpExpand(hrp: String): ByteArray {
        val result = ByteArray(hrp.length * 2 + 1)
        for (i in hrp.indices) {
            result[i] = (hrp[i].code ushr 5).toByte()
            result[i + hrp.length + 1] = (hrp[i].code and 31).toByte()
        }
        return result
    }

    private fun convertBits(data: ByteArray, fromBits: Int, toBits: Int, pad: Boolean): ByteArray {
        var acc = 0; var bits = 0
        val ret = mutableListOf<Byte>()
        val maxv = (1 shl toBits) - 1
        for (b in data) {
            acc = (acc shl fromBits) or (b.toInt() and ((1 shl fromBits) - 1))
            bits += fromBits
            while (bits >= toBits) { bits -= toBits; ret.add(((acc ushr bits) and maxv).toByte()) }
        }
        if (pad && bits > 0) ret.add(((acc shl (toBits - bits)) and maxv).toByte())
        return ret.toByteArray()
    }

    fun encode(hrp: String, data: ByteArray): String {
        val converted = convertBits(data, 8, 5, true)
        val combined = hrpExpand(hrp) + converted + ByteArray(6)
        val checksum = polymod(combined) xor 1
        val result = StringBuilder(hrp).append('1')
        for (b in converted) result.append(CHARSET[b.toInt() and 0x1f])
        for (i in 0..5) result.append(CHARSET[(checksum ushr (5 * (5 - i))) and 0x1f])
        return result.toString()
    }

    fun decode(bech32: String): Pair<String, ByteArray> {
        val lower = bech32.lowercase()
        val pos = lower.lastIndexOf('1')
        val hrp = lower.substring(0, pos)
        val data = ByteArray(lower.length - pos - 7) { CHARSET.indexOf(lower[pos + 1 + it]).toByte() }
        return Pair(hrp, convertBits(data, 5, 8, false))
    }
}
