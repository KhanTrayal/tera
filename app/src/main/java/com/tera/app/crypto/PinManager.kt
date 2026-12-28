package com.tera.app.crypto

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Optional App Lock PIN Manager (Argon2id + constant-time verification).
 * Stored inside AndroidKeyStore LocalKeystoreVault (zero deprecated EncryptedSharedPreferences).
 */
@Singleton
class PinManager @Inject constructor(
    vault: LocalKeystoreVault
) {
    companion object {
        private const val STORE_NAME = "tera_pin"
        private const val KEY_HASH = "pin_hash"
        private const val KEY_SALT = "pin_salt"
    }

    private val store = vault.openStore(STORE_NAME)

    fun hasPin(): Boolean = store.contains(KEY_HASH) && store.contains(KEY_SALT)

    fun setPin(pin: String) {
        require(pin.length in 4..8) { "PIN must be 4 to 8 digits" }
        val salt = SecureMemory.randomBytes(16)
        val hash = Argon2Kdf.deriveKey(
            passphrase = pin,
            salt = salt,
            outputLengthBytes = 32,
            profile = Argon2Kdf.PIN_PROFILE
        )
        try {
            store.edit {
                put(KEY_HASH, hash.toHex())
                put(KEY_SALT, salt.toHex())
            }
        } finally {
            SecureMemory.wipe(hash)
        }
    }

    fun verify(pin: String): Boolean {
        val storedHashHex = store.getString(KEY_HASH) ?: return false
        val storedSaltHex = store.getString(KEY_SALT) ?: return false
        val storedHash = storedHashHex.fromHex()
        val candidate = Argon2Kdf.deriveKey(
            passphrase = pin,
            salt = storedSaltHex.fromHex(),
            outputLengthBytes = 32,
            profile = Argon2Kdf.PIN_PROFILE
        )
        return try {
            SecureMemory.constantTimeEquals(candidate, storedHash)
        } finally {
            SecureMemory.wipe(candidate)
            SecureMemory.wipe(storedHash)
        }
    }

    fun clearPin() = store.clear()
}
