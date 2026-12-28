package com.tera.app.crypto

import fr.acinq.secp256k1.Secp256k1
import org.bouncycastle.crypto.engines.ChaCha7539Engine
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.ParametersWithIV
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * NIP-44 v2 & 4 KiB Padded Envelope Mode (v3):
 *  - Deterministic RFC 8439 ChaCha20 via BouncyCastle ChaCha7539Engine across ALL Android APIs
 *    (fixes Android 8.0/8.1 API 26-27 JCA ChaCha20 unavailability & cross-version incompatibility).
 *  - Constant-time MAC verification & anti-DSE RAM zeroization.
 */
object Nip44 {

    private const val VERSION: Byte = 2
    private const val VERSION_PADDED_4K: Byte = 3

    fun encrypt(plaintext: String, senderPrivKey: ByteArray, recipientPubKey: ByteArray): String {
        val padded = pad(plaintext)
        return try {
            encryptRawPadded(VERSION, padded, senderPrivKey, recipientPubKey)
        } finally {
            SecureMemory.wipe(padded)
        }
    }

    /** Traffic-analysis resistant NIP-44 variant that pads plaintext to fixed 4096-byte blocks. */
    fun encryptPadded4K(
        plaintext: String,
        senderPrivKey: ByteArray,
        recipientPubKey: ByteArray,
        isChaff: Boolean = false
    ): String {
        val padded4k = EnvelopePadder.padUtf8(plaintext, isChaff = isChaff)
        return try {
            encryptRawPadded(VERSION_PADDED_4K, padded4k, senderPrivKey, recipientPubKey)
        } finally {
            SecureMemory.wipe(padded4k)
        }
    }

    fun decrypt(payload: String, recipientPrivKey: ByteArray, senderPubKey: ByteArray): String {
        val (version, plainBytes) = decryptRawPadded(payload, recipientPrivKey, senderPubKey)
        return try {
            when (version) {
                VERSION -> unpad(plainBytes)
                VERSION_PADDED_4K -> {
                    val env = EnvelopePadder.unpad(plainBytes)
                    if (env.isChaff) "" else env.payload.decodeToString()
                }
                else -> error("Unsupported NIP-44 version: $version")
            }
        } finally {
            SecureMemory.wipe(plainBytes)
        }
    }

    fun decryptOrNullIfChaff(payload: String, recipientPrivKey: ByteArray, senderPubKey: ByteArray): String? {
        val (version, plainBytes) = decryptRawPadded(payload, recipientPrivKey, senderPubKey)
        return try {
            when (version) {
                VERSION -> unpad(plainBytes)
                VERSION_PADDED_4K -> {
                    val env = EnvelopePadder.unpad(plainBytes)
                    if (env.isChaff) null else env.payload.decodeToString()
                }
                else -> error("Unsupported NIP-44 version: $version")
            }
        } finally {
            SecureMemory.wipe(plainBytes)
        }
    }

    private fun encryptRawPadded(
        version: Byte,
        paddedBytes: ByteArray,
        senderPrivKey: ByteArray,
        recipientPubKey: ByteArray
    ): String {
        val sharedSecret = getSharedSecret(senderPrivKey, recipientPubKey)
        val nonce = SecureMemory.randomBytes(32)
        val (encKey, authKey) = hkdfKeys(sharedSecret, nonce)
        return try {
            val ciphertext = chacha20(paddedBytes, encKey, nonce.copyOfRange(0, 12))
            val macData = if (version == VERSION) (nonce + ciphertext) else (byteArrayOf(version) + nonce + ciphertext)
            val mac = hmacSha256(authKey, macData)
            val wire = byteArrayOf(version) + nonce + ciphertext + mac
            SecureMemory.base64Encode(wire)
        } finally {
            SecureMemory.wipe(sharedSecret)
            SecureMemory.wipe(encKey)
            SecureMemory.wipe(authKey)
        }
    }

    private fun decryptRawPadded(
        payload: String,
        recipientPrivKey: ByteArray,
        senderPubKey: ByteArray
    ): Pair<Byte, ByteArray> {
        val bytes = SecureMemory.base64Decode(payload)
        require(bytes.size > 65) { "NIP-44 payload too short" }
        val version = bytes[0]
        require(version == VERSION || version == VERSION_PADDED_4K) {
            "Unsupported NIP-44 version: $version"
        }

        val nonce = bytes.copyOfRange(1, 33)
        val mac = bytes.copyOfRange(bytes.size - 32, bytes.size)
        val ciphertext = bytes.copyOfRange(33, bytes.size - 32)

        val sharedSecret = getSharedSecret(recipientPrivKey, senderPubKey)
        val (encKey, authKey) = hkdfKeys(sharedSecret, nonce)
        try {
            val macData = if (version == VERSION) (nonce + ciphertext) else (byteArrayOf(version) + nonce + ciphertext)
            val expectedMac = hmacSha256(authKey, macData)
            val ok = SecureMemory.constantTimeEquals(expectedMac, mac)
            SecureMemory.wipe(expectedMac)
            require(ok) { "MAC verification failed" }

            val decrypted = chacha20(ciphertext, encKey, nonce.copyOfRange(0, 12))
            return Pair(version, decrypted)
        } finally {
            SecureMemory.wipe(sharedSecret)
            SecureMemory.wipe(encKey)
            SecureMemory.wipe(authKey)
        }
    }

    fun encryptGroupMessage(plaintext: String, masterKey: ByteArray): String {
        val iv = SecureMemory.randomBytes(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(masterKey, "AES"), GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(plaintext.encodeToByteArray())
        return SecureMemory.base64Encode(iv + ciphertext)
    }

    fun decryptGroupMessage(payload: String, masterKey: ByteArray): String {
        val bytes = SecureMemory.base64Decode(payload)
        require(bytes.size > 12) { "Group ciphertext too short" }
        val iv = bytes.copyOfRange(0, 12)
        val ciphertext = bytes.copyOfRange(12, bytes.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(masterKey, "AES"), GCMParameterSpec(128, iv))
        return cipher.doFinal(ciphertext).decodeToString()
    }

    private fun getSharedSecret(privKey: ByteArray, xOnlyPubKey: ByteArray): ByteArray {
        val compressedPub = byteArrayOf(0x02) + xOnlyPubKey
        val secp = Secp256k1.get()
        val uncompressedPub = secp.pubkeyParse(compressedPub)
        val ecdhPoint = secp.pubKeyTweakMul(uncompressedPub, privKey)
        val shared = ecdhPoint.copyOfRange(1, 33)
        SecureMemory.wipe(ecdhPoint)
        return shared
    }

    private fun hkdfKeys(ikm: ByteArray, salt: ByteArray): Pair<ByteArray, ByteArray> {
        val prk = hmacSha256(salt, ikm)
        return try {
            val encKey = hmacSha256(prk, byteArrayOf(0x01))
            val authKey = hmacSha256(prk, encKey + byteArrayOf(0x02))
            Pair(encKey, authKey)
        } finally {
            SecureMemory.wipe(prk)
        }
    }

    /**
     * Deterministic RFC 8439 ChaCha20 (32-byte key, 12-byte nonce) via BouncyCastle.
     * Identical across Android 8.0 (API 26) through Android 16 (API 36) & JVM unit tests.
     */
    private fun chacha20(data: ByteArray, key: ByteArray, nonce12: ByteArray): ByteArray {
        require(key.size == 32) { "ChaCha20 key must be 32 bytes" }
        require(nonce12.size == 12) { "ChaCha20 nonce must be 12 bytes" }
        val engine = ChaCha7539Engine()
        engine.init(true, ParametersWithIV(KeyParameter(key), nonce12))
        val out = ByteArray(data.size)
        engine.processBytes(data, 0, data.size, out, 0)
        return out
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun pad(plaintext: String): ByteArray {
        val bytes = plaintext.encodeToByteArray()
        val len = bytes.size
        val chunkSize = maxOf(32, nextPow2(len + 2))
        val padded = ByteArray(chunkSize)
        padded[0] = (len ushr 8).toByte()
        padded[1] = (len and 0xff).toByte()
        bytes.copyInto(padded, 2)
        SecureMemory.wipe(bytes)
        return padded
    }

    private fun unpad(padded: ByteArray): String {
        val len = ((padded[0].toInt() and 0xff) shl 8) or (padded[1].toInt() and 0xff)
        require(len >= 0 && 2 + len <= padded.size) { "Invalid NIP-44 padding length: $len" }
        return padded.copyOfRange(2, 2 + len).decodeToString()
    }

    private fun nextPow2(n: Int): Int {
        var p = 32
        while (p < n) p = p shl 1
        return p
    }
}
