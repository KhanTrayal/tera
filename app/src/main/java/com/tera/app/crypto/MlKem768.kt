package com.tera.app.crypto

import org.bouncycastle.pqc.crypto.mlkem.MLKEMExtractor
import org.bouncycastle.pqc.crypto.mlkem.MLKEMGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyPairGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters
import java.security.SecureRandom

/**
 * NIST FIPS 203 ML-KEM-768 (Module-Lattice Key Encapsulation Mechanism, Security Category 3).
 *
 * Protects key exchanges against "Harvest Now, Decrypt Later" quantum adversaries
 * when combined in hybrid mode with secp256k1 ECDH.
 *
 * Sizes (FIPS 203 ML-KEM-768):
 *   - Public encapsulation key (ek):  1,184 bytes
 *   - Private decapsulation key (dk): 2,400 bytes (or 64-byte d||z seed)
 *   - Ciphertext (ct):                1,088 bytes
 *   - Shared secret (K):                 32 bytes
 */
object MlKem768 {

    const val PUBLIC_KEY_BYTES = 1184
    const val CIPHERTEXT_BYTES = 1088
    const val SHARED_SECRET_BYTES = 32

    private val csprng = SecureRandom()

    data class KeyPair(
        val publicKey: ByteArray,
        val privateKey: ByteArray
    ) {
        fun wipePrivate() = SecureMemory.wipe(privateKey)
    }

    data class EncapsulationResult(
        val ciphertext: ByteArray,
        val sharedSecret: ByteArray
    )

    fun generateKeyPair(): KeyPair {
        val kpg = MLKEMKeyPairGenerator()
        kpg.init(MLKEMKeyGenerationParameters(csprng, MLKEMParameters.ml_kem_768))
        val kp = kpg.generateKeyPair()
        val pub = kp.public as MLKEMPublicKeyParameters
        val priv = kp.private as MLKEMPrivateKeyParameters
        return KeyPair(
            publicKey = pub.encoded,
            privateKey = priv.encoded
        )
    }

    fun encapsulate(recipientPublicKeyBytes: ByteArray): EncapsulationResult {
        require(recipientPublicKeyBytes.size == PUBLIC_KEY_BYTES) {
            "Invalid ML-KEM-768 public key size: ${recipientPublicKeyBytes.size} (expected $PUBLIC_KEY_BYTES)"
        }
        val pubParams = MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, recipientPublicKeyBytes)
        val gen = MLKEMGenerator(csprng)
        val secretWithEnc = gen.generateEncapsulated(pubParams)
        val ct = secretWithEnc.encapsulation.copyOf()
        val ss = secretWithEnc.secret.copyOf()
        try {
            secretWithEnc.destroy()
        } catch (_: Exception) {
        }
        return EncapsulationResult(ciphertext = ct, sharedSecret = ss)
    }

    fun decapsulate(privateKeyBytes: ByteArray, ciphertextBytes: ByteArray): ByteArray {
        require(ciphertextBytes.size == CIPHERTEXT_BYTES) {
            "Invalid ML-KEM-768 ciphertext size: ${ciphertextBytes.size} (expected $CIPHERTEXT_BYTES)"
        }
        val privParams = MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_768, privateKeyBytes)
        val extractor = MLKEMExtractor(privParams)
        return extractor.extractSecret(ciphertextBytes)
    }
}
