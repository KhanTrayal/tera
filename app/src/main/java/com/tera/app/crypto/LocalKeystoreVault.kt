package com.tera.app.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.LruCache
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Modern replacement for deprecated androidx.security:security-crypto (EncryptedSharedPreferences).
 *
 * Uses direct hardware-backed AndroidKeyStore AES-256-GCM keys with atomic temp-file replacement
 * inside Context.noBackupFilesDir. Eliminates main-thread SharedPreferences blocking I/O,
 * Keyset corruption bugs on OEM devices, and Google Tink overhead.
 */
@Singleton
class LocalKeystoreVault @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val MASTER_ALIAS = "tera_master_aes_gcm"
        private const val IV_SIZE = 12
        private const val TAG_BITS = 128
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }

    private val stores = ConcurrentHashMap<String, EncryptedKvStore>()
    private val keyLock = Any()

    // Cached hardware SecretKey handle: avoids 15-40ms MediaTek/Qualcomm TEE IPC on every single encrypt/decrypt!
    @Volatile
    private var cachedMasterKey: SecretKey? = null

    // In-memory LRU cache for decrypted message bodies/previews so LazyColumn scrolls at 60fps with 0 crypto stalls
    private val decryptCache = LruCache<String, String>(512)

    // Single-threaded background persistence queue so UI switch toggles never stall on disk/crypto I/O
    private val persistExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tera-vault-io").apply { isDaemon = true }
    }

    fun clearDecryptCache() {
        decryptCache.evictAll()
    }

    private fun getOrCreateMasterKey(): SecretKey {
        cachedMasterKey?.let { return it }
        synchronized(keyLock) {
            cachedMasterKey?.let { return it }
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existing = ks.getEntry(MASTER_ALIAS, null) as? KeyStore.SecretKeyEntry
            if (existing != null) {
                cachedMasterKey = existing.secretKey
                return existing.secretKey
            }

            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                MASTER_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
            gen.init(spec)
            val created = gen.generateKey()
            cachedMasterKey = created
            return created
        }
    }

    fun encryptBytes(plaintext: ByteArray, aad: ByteArray? = null): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateMasterKey())
        if (aad != null && aad.isNotEmpty()) cipher.updateAAD(aad)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        val out = ByteArray(iv.size + ciphertext.size)
        iv.copyInto(out, 0)
        ciphertext.copyInto(out, iv.size)
        return out
    }

    fun decryptBytes(blob: ByteArray, aad: ByteArray? = null): ByteArray {
        require(blob.size > IV_SIZE + 16) { "Encrypted blob too short" }
        val iv = blob.copyOfRange(0, IV_SIZE)
        val ciphertext = blob.copyOfRange(IV_SIZE, blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateMasterKey(), GCMParameterSpec(TAG_BITS, iv))
        if (aad != null && aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }

    /** Encrypts a UTF-8 string (e.g., Room message text at rest) into compact Base64. */
    fun encryptString(plaintext: String, aad: String = "msg"): String {
        val bytes = plaintext.encodeToByteArray()
        return try {
            SecureMemory.base64Encode(encryptBytes(bytes, aad.encodeToByteArray()))
        } finally {
            SecureMemory.wipe(bytes)
        }
    }

    /** Decrypts a Base64 at-rest string (with LRU memoization); returns null on tamper or corruption. */
    fun decryptString(encodedB64: String, aad: String = "msg"): String? {
        if (encodedB64.isEmpty()) return ""
        val cacheKey = "$aad:$encodedB64"
        decryptCache.get(cacheKey)?.let { return it }
        return try {
            val raw = SecureMemory.base64Decode(encodedB64)
            val plain = decryptBytes(raw, aad.encodeToByteArray())
            try {
                val decoded = plain.decodeToString()
                decryptCache.put(cacheKey, decoded)
                decoded
            } finally {
                SecureMemory.wipe(plain)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun openStore(storeName: String): EncryptedKvStore =
        stores.computeIfAbsent(storeName) { name ->
            val dir = File(context.noBackupFilesDir, "tera_vault").apply { mkdirs() }
            EncryptedKvStore(File(dir, "$name.bin"), name, this)
        }

    class EncryptedKvStore(
        private val file: File,
        private val storeName: String,
        private val vault: LocalKeystoreVault
    ) {
        private val lock = Any()
        private var cache: MutableMap<String, String>? = null

        private fun ensureLoaded(): MutableMap<String, String> {
            cache?.let { return it }
            val loaded = if (file.exists() && file.length() > IV_SIZE + 16) {
                try {
                    val plain = vault.decryptBytes(file.readBytes(), storeName.encodeToByteArray())
                    try {
                        json.decodeFromString<Map<String, String>>(plain.decodeToString()).toMutableMap()
                    } finally {
                        SecureMemory.wipe(plain)
                    }
                } catch (_: Exception) {
                    mutableMapOf()
                }
            } else {
                mutableMapOf()
            }
            cache = loaded
            return loaded
        }

        private fun persistAsyncLocked(map: Map<String, String>) {
            val snapshot = HashMap(map)
            vault.persistExecutor.execute {
                val rawJson = json.encodeToString(snapshot).encodeToByteArray()
                try {
                    val encrypted = vault.encryptBytes(rawJson, storeName.encodeToByteArray())
                    synchronized(file) {
                        val tmp = File(file.parentFile, "${file.name}.tmp")
                        tmp.writeBytes(encrypted)
                        if (!tmp.renameTo(file)) {
                            file.writeBytes(encrypted)
                            tmp.delete()
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    SecureMemory.wipe(rawJson)
                }
            }
        }

        fun getString(key: String, default: String? = null): String? = synchronized(lock) {
            ensureLoaded()[key] ?: default
        }

        fun getBoolean(key: String, default: Boolean = false): Boolean = synchronized(lock) {
            ensureLoaded()[key]?.toBooleanStrictOrNull() ?: default
        }

        fun getInt(key: String, default: Int = 0): Int = synchronized(lock) {
            ensureLoaded()[key]?.toIntOrNull() ?: default
        }

        fun contains(key: String): Boolean = synchronized(lock) {
            ensureLoaded().containsKey(key)
        }

        fun keys(): Set<String> = synchronized(lock) {
            ensureLoaded().keys.toSet()
        }

        fun putString(key: String, value: String) = synchronized(lock) {
            val map = ensureLoaded()
            map[key] = value
            persistAsyncLocked(map)
        }

        fun putBoolean(key: String, value: Boolean) = putString(key, value.toString())
        fun putInt(key: String, value: Int) = putString(key, value.toString())

        fun edit(block: MutableMap<String, String>.() -> Unit) = synchronized(lock) {
            val map = ensureLoaded()
            map.block()
            persistAsyncLocked(map)
        }

        fun remove(key: String) = synchronized(lock) {
            val map = ensureLoaded()
            if (map.remove(key) != null) persistAsyncLocked(map)
        }

        fun clear() = synchronized(lock) {
            cache?.clear()
            cache = mutableMapOf()
            vault.persistExecutor.execute {
                synchronized(file) {
                    if (file.exists()) file.delete()
                }
            }
        }
    }
}
