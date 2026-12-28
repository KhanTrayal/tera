package com.tera.app.crypto

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters

/**
 * RFC 9106 Argon2id Memory-Hard Key Derivation Function.
 *
 * Replaces legacy 10,000-iteration PBKDF2WithHmacSHA256 and single-pass SHA-256 PIN hashing
 * with GPU/ASIC-resistant memory-hard key derivation.
 */
object Argon2Kdf {

    data class Profile(
        val memoryKiB: Int,
        val iterations: Int,
        val parallelism: Int
    ) {
        init {
            require(memoryKiB >= 1024) { "Argon2id memoryKiB must be >= 1024" }
            require(iterations >= 1) { "Argon2id iterations must be >= 1" }
            require(parallelism >= 1) { "Argon2id parallelism must be >= 1" }
        }
    }

    /** 64 MiB, 3 passes, 2 lanes — high resistance for offline .tera V2 backups. */
    val BACKUP_PROFILE = Profile(memoryKiB = 65536, iterations = 3, parallelism = 2)

    /** 19 MiB, 2 passes, 1 lane — OWASP interactive mobile PIN hardening (<250 ms). */
    val PIN_PROFILE = Profile(memoryKiB = 19456, iterations = 2, parallelism = 1)

    /** 4 MiB, 2 passes, 1 lane — fast deterministic profile for unit testing. */
    val TEST_PROFILE = Profile(memoryKiB = 4096, iterations = 2, parallelism = 1)

    fun deriveKey(
        secret: CharArray,
        salt: ByteArray,
        outputLengthBytes: Int = 32,
        profile: Profile = BACKUP_PROFILE,
        associatedData: ByteArray? = null
    ): ByteArray {
        require(salt.size >= 16) { "Argon2id salt must be at least 16 bytes" }
        require(outputLengthBytes in 16..64) { "Output key length must be in 16..64 bytes" }

        val utf8Bytes = Charsets.UTF_8.encode(java.nio.CharBuffer.wrap(secret)).let { buf ->
            ByteArray(buf.remaining()).also { buf.get(it) }
        }
        val builder = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withSalt(salt.copyOf())
            .withMemoryAsKB(profile.memoryKiB)
            .withIterations(profile.iterations)
            .withParallelism(profile.parallelism)

        if (associatedData != null && associatedData.isNotEmpty()) {
            builder.withAdditional(associatedData.copyOf())
        }

        val params = builder.build()
        val out = ByteArray(outputLengthBytes)
        try {
            val generator = Argon2BytesGenerator()
            generator.init(params)
            generator.generateBytes(utf8Bytes, out, 0, outputLengthBytes)
            return out
        } finally {
            params.clear()
            SecureMemory.wipe(utf8Bytes)
        }
    }

    fun deriveKey(
        passphrase: String,
        salt: ByteArray,
        outputLengthBytes: Int = 32,
        profile: Profile = BACKUP_PROFILE,
        associatedData: ByteArray? = null
    ): ByteArray {
        val chars = passphrase.toCharArray()
        return try {
            deriveKey(chars, salt, outputLengthBytes, profile, associatedData)
        } finally {
            SecureMemory.wipe(chars)
        }
    }
}
