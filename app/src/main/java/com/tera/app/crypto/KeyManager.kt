package com.tera.app.crypto

import fr.acinq.secp256k1.Secp256k1
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

data class ParsedInvite(
    val pubkeyHex: String,
    val relayHints: List<String> = emptyList()
)

@Serializable
data class NostrKeypair(
    val privateKeyHex: String,
    val publicKeyHex: String,
    val nsec: String,
    val npub: String
)

@Serializable
data class UserProfile(
    val displayName: String = "",
    val avatarColorHex: String = "#121211",
    val onboarded: Boolean = false
) {
    val initials: String
        get() {
            val parts = displayName.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            return when {
                parts.isEmpty() -> "TR"
                parts.size == 1 -> parts[0].take(2).uppercase()
                else -> "${parts[0].first()}${parts[1].first()}".uppercase()
            }
        }
}

/**
 * Hardware-Keystore-Backed Identity & Profile Manager.
 * Also computes 6-byte shortPubkeyHash & 15-minute rolling HMAC tags for anti-tracking BLE beacons.
 */
@Singleton
class KeyManager @Inject constructor(
    vault: LocalKeystoreVault
) {
    companion object {
        private const val STORE_NAME = "tera_identity"
        private const val KEY_PRIVKEY = "privkey_hex"
        private const val KEY_PUBKEY = "pubkey_hex"
        private const val KEY_NAME = "display_name"
        private const val KEY_AVATAR = "avatar_color"
        private const val KEY_ONBOARDED = "onboarded"
        const val BEACON_WINDOW_MS = 15L * 60L * 1000L // 15 min aligned with Android BLE MAC rotation

        fun shortPubkeyHash(pubkeyHex: String): ByteArray =
            MessageDigest.getInstance("SHA-256")
                .digest(pubkeyHex.lowercase().fromHex())
                .copyOfRange(0, 6)

        fun shortPubkeyHashHex(pubkeyHex: String): String =
            shortPubkeyHash(pubkeyHex).toHex()

        fun formatShortNpub(npub: String): String =
            if (npub.length > 22) "${npub.take(12)}...${npub.takeLast(6)}" else npub

        /**
         * Builds a shareable invite code:
         *  - Standard npub1... when using default relays
         *  - tera://npub1...?r=wss://... when the user has custom inbox relays (enables cross-relay messaging)
         */
        fun buildInviteCode(npub: String, customRelays: List<String>): String {
            val cleanRelays = customRelays.mapNotNull { AppSettingsStore.normalizeRelayUrl(it) }.distinct().take(3)
            if (cleanRelays.isEmpty()) return npub
            val query = cleanRelays.joinToString("&") { "r=${URLEncoder.encode(it, "UTF-8")}" }
            return "tera://$npub?$query"
        }

        /**
         * Parses npub1..., nostr:npub1..., tera://npub1...?r=wss://..., or 64-char hex + optional relay hints.
         */
        fun parseInviteCode(input: String): ParsedInvite {
            val raw = input.trim()
                .removePrefix("tera://")
                .removePrefix("tera:")
                .removePrefix("nostr:")

            val parts = raw.split("?", limit = 2)
            val keyPart = parts[0].trim()
            val relays = mutableListOf<String>()
            if (parts.size == 2) {
                parts[1].split("&").forEach { kv ->
                    val pair = kv.split("=", limit = 2)
                    if (pair.size == 2 && (pair[0] == "r" || pair[0] == "relay")) {
                        val decoded = runCatching { URLDecoder.decode(pair[1], "UTF-8") }.getOrDefault(pair[1])
                        AppSettingsStore.normalizeRelayUrl(decoded)?.let { relays.add(it) }
                    }
                }
            }
            return ParsedInvite(
                pubkeyHex = parsePubkeyHex(keyPart),
                relayHints = relays.distinct().take(4)
            )
        }

        fun parsePubkeyHex(input: String): String {
            val clean = input.trim()
                .removePrefix("tera://")
                .removePrefix("tera:")
                .removePrefix("nostr:")
                .substringBefore("?")
            return when {
                clean.startsWith("npub1", ignoreCase = true) -> {
                    val (_, pubBytes) = Bech32.decode(clean.lowercase())
                    require(pubBytes.size == 32) { "Invalid npub key length" }
                    pubBytes.toHex()
                }
                clean.length == 64 && clean.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' } -> {
                    clean.lowercase()
                }
                else -> error("Invalid invite code (expected npub1... or 64-char hex)")
            }
        }
    }

    private val store = vault.openStore(STORE_NAME)

    private val _profile = MutableStateFlow(loadProfile())
    val profile = _profile.asStateFlow()

    fun hasKeypair(): Boolean = store.contains(KEY_PRIVKEY)
    fun isOnboarded(): Boolean = store.getBoolean(KEY_ONBOARDED, false) && hasKeypair()

    fun loadProfile(): UserProfile = UserProfile(
        displayName = store.getString(KEY_NAME, "") ?: "",
        avatarColorHex = store.getString(KEY_AVATAR, "#121211") ?: "#121211",
        onboarded = store.getBoolean(KEY_ONBOARDED, false)
    )

    fun saveProfile(displayName: String, avatarColorHex: String, markOnboarded: Boolean = true) {
        val cleanName = displayName.trim().ifEmpty { "Anonymous" }
        store.edit {
            put(KEY_NAME, cleanName)
            put(KEY_AVATAR, avatarColorHex)
            if (markOnboarded) put(KEY_ONBOARDED, "true")
        }
        _profile.value = loadProfile()
    }

    fun generateAndStore(): NostrKeypair {
        val secp = Secp256k1.get()
        var privKeyBytes: ByteArray
        do {
            privKeyBytes = SecureMemory.randomBytes(32)
        } while (!secp.secKeyVerify(privKeyBytes))

        val pubKeyBytes = secp.pubkeyCreate(privKeyBytes)
        val xOnlyPub = pubKeyBytes.copyOfRange(1, 33)
        val privHex = privKeyBytes.toHex()
        val pubHex = xOnlyPub.toHex()

        store.edit {
            put(KEY_PRIVKEY, privHex)
            put(KEY_PUBKEY, pubHex)
        }

        val kp = NostrKeypair(
            privateKeyHex = privHex,
            publicKeyHex = pubHex,
            nsec = Bech32.encode("nsec", privKeyBytes),
            npub = Bech32.encode("npub", xOnlyPub)
        )
        SecureMemory.wipe(privKeyBytes)
        return kp
    }

    fun loadKeypair(): NostrKeypair? {
        val priv = store.getString(KEY_PRIVKEY) ?: return null
        val pub = store.getString(KEY_PUBKEY) ?: return null
        val privBytes = priv.fromHex()
        val pubBytes = pub.fromHex()
        return try {
            NostrKeypair(
                privateKeyHex = priv,
                publicKeyHex = pub,
                nsec = Bech32.encode("nsec", privBytes),
                npub = Bech32.encode("npub", pubBytes)
            )
        } finally {
            SecureMemory.wipe(privBytes)
        }
    }

    fun getOrCreateKeypair(): NostrKeypair = loadKeypair() ?: generateAndStore()

    fun importKeypair(keypair: NostrKeypair) {
        val privBytes = keypair.privateKeyHex.fromHex()
        try {
            require(privBytes.size == 32) { "Invalid private key length" }
            val secp = Secp256k1.get()
            require(secp.secKeyVerify(privBytes)) { "Invalid secp256k1 private key scalar" }
            val derivedXOnly = secp.pubkeyCreate(privBytes).copyOfRange(1, 33)
            store.edit {
                put(KEY_PRIVKEY, privBytes.toHex())
                put(KEY_PUBKEY, derivedXOnly.toHex())
                put(KEY_ONBOARDED, "true")
            }
            _profile.value = loadProfile()
        } finally {
            SecureMemory.wipe(privBytes)
        }
    }

    fun getPrivKeyBytes(): ByteArray? = store.getString(KEY_PRIVKEY)?.fromHex()
    fun getPubKeyHex(): String? = store.getString(KEY_PUBKEY)

    /**
     * Computes a 6-byte rolling HMAC tag shared between self and a known contact for
     * anti-tracking background BLE beacons (rotates every 15 minutes with OS MAC rotation).
     */
    fun computeRollingBeaconTag(
        peerPubHex: String,
        windowIndex: Long = System.currentTimeMillis() / BEACON_WINDOW_MS
    ): ByteArray? {
        val priv = getPrivKeyBytes() ?: return null
        return try {
            val secp = Secp256k1.get()
            val uncompressed = secp.pubkeyParse(byteArrayOf(0x02) + peerPubHex.fromHex())
            val shared = secp.pubKeyTweakMul(uncompressed, priv)
            val secret = shared.copyOfRange(1, 33)
            try {
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(secret, "HmacSHA256"))
                val winBytes = ByteBuffer.allocate(8).putLong(windowIndex).array()
                mac.doFinal("TERA-BEACON-V2".encodeToByteArray() + winBytes).copyOfRange(0, 6)
            } finally {
                SecureMemory.wipe(shared)
                SecureMemory.wipe(secret)
            }
        } catch (_: Exception) {
            null
        } finally {
            SecureMemory.wipe(priv)
        }
    }

    fun wipeKeys() {
        store.clear()
        _profile.value = UserProfile()
    }
}

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
fun String.fromHex(): ByteArray {
    check(length % 2 == 0) { "Odd hex length: $length" }
    return ByteArray(length / 2) { i -> Integer.parseInt(substring(i * 2, i * 2 + 2), 16).toByte() }
}
