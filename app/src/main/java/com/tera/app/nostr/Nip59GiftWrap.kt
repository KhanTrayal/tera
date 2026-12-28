package com.tera.app.nostr

import com.tera.app.crypto.Nip44
import com.tera.app.crypto.SecureMemory
import com.tera.app.crypto.fromHex
import com.tera.app.crypto.toHex
import fr.acinq.secp256k1.Secp256k1
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.security.SecureRandom

/**
 * NIP-59 3-Layer Metadata-Resistant Gift Wrap (Rumor -> Seal kind 13 -> GiftWrap kind 1059)
 * using zero-reflection kotlinx.serialization + deterministic BouncyCastle ChaCha20 NIP-44.
 */
object Nip59GiftWrap {

    private const val MAX_JITTER_SECONDS = 48L * 3600L
    private val json = EventBuilder.json
    private val csprng = SecureRandom()

    @Serializable
    data class Rumor(
        val id: String,
        val pubkey: String,
        @SerialName("created_at") val createdAt: Long,
        val kind: Int,
        val tags: List<List<String>> = emptyList(),
        val content: String
    )

    data class UnwrappedRumor(
        val rumorId: String,
        val senderPubHex: String,
        val createdAt: Long,
        val kind: Int,
        val tags: List<List<String>>,
        val content: String
    )

    fun wrap(
        innerKind: Int,
        innerContent: String,
        innerTags: List<List<String>> = emptyList(),
        senderPrivKey: ByteArray,
        senderPubHex: String,
        recipientPubHex: String,
        realTimestampSec: Long = System.currentTimeMillis() / 1000
    ): NostrEvent {
        val recipientPubBytes = recipientPubHex.fromHex()

        val rumorId = EventBuilder.computeUnsignedId(
            pubkey = senderPubHex,
            createdAt = realTimestampSec,
            kind = innerKind,
            tags = innerTags,
            content = innerContent
        )
        val rumor = Rumor(
            id = rumorId,
            pubkey = senderPubHex,
            createdAt = realTimestampSec,
            kind = innerKind,
            tags = innerTags,
            content = innerContent
        )
        val rumorJson = json.encodeToString(rumor)

        val sealEncrypted = Nip44.encrypt(rumorJson, senderPrivKey, recipientPubBytes)
        val sealEvent = EventBuilder.buildAndSign(
            kind = NostrKind.SEAL,
            content = sealEncrypted,
            tags = emptyList(),
            privKeyBytes = senderPrivKey,
            pubKeyHex = senderPubHex,
            customCreatedAt = jitterTimestamp(realTimestampSec)
        )
        val sealJson = json.encodeToString(sealEvent)

        val (ephPriv, ephPubHex) = generateDisposableKeypair()
        return try {
            val outerCiphertext = Nip44.encryptPadded4K(
                plaintext = sealJson,
                senderPrivKey = ephPriv,
                recipientPubKey = recipientPubBytes,
                isChaff = false
            )
            EventBuilder.buildAndSign(
                kind = NostrKind.GIFT_WRAP,
                content = outerCiphertext,
                tags = listOf(listOf("p", recipientPubHex)),
                privKeyBytes = ephPriv,
                pubKeyHex = ephPubHex,
                customCreatedAt = jitterTimestamp(realTimestampSec)
            )
        } finally {
            SecureMemory.wipe(ephPriv)
        }
    }

    fun unwrap(giftWrapEvent: NostrEvent, recipientPrivKey: ByteArray): UnwrappedRumor? {
        if (giftWrapEvent.kind != NostrKind.GIFT_WRAP) return null
        if (!EventBuilder.verifySignature(giftWrapEvent)) return null

        val sealJson = try {
            Nip44.decryptOrNullIfChaff(
                payload = giftWrapEvent.content,
                recipientPrivKey = recipientPrivKey,
                senderPubKey = giftWrapEvent.pubkey.fromHex()
            )
        } catch (_: Exception) {
            return null
        } ?: return null

        val sealEvent = try {
            json.decodeFromString<NostrEvent>(sealJson)
        } catch (_: Exception) {
            return null
        }
        if (sealEvent.kind != NostrKind.SEAL || sealEvent.tags.isNotEmpty()) return null
        if (!EventBuilder.verifySignature(sealEvent)) return null

        val rumorJson = try {
            Nip44.decrypt(
                payload = sealEvent.content,
                recipientPrivKey = recipientPrivKey,
                senderPubKey = sealEvent.pubkey.fromHex()
            )
        } catch (_: Exception) {
            return null
        }
        val rumor = try {
            json.decodeFromString<Rumor>(rumorJson)
        } catch (_: Exception) {
            return null
        }
        if (!rumor.pubkey.equals(sealEvent.pubkey, ignoreCase = true)) return null
        val expectedRumorId = EventBuilder.computeUnsignedId(
            pubkey = rumor.pubkey,
            createdAt = rumor.createdAt,
            kind = rumor.kind,
            tags = rumor.tags,
            content = rumor.content
        )
        if (!expectedRumorId.equals(rumor.id, ignoreCase = true)) return null

        return UnwrappedRumor(
            rumorId = rumor.id,
            senderPubHex = sealEvent.pubkey.lowercase(),
            createdAt = rumor.createdAt,
            kind = rumor.kind,
            tags = rumor.tags,
            content = rumor.content
        )
    }

    private fun jitterTimestamp(nowSec: Long): Long {
        val offset = (csprng.nextDouble() * MAX_JITTER_SECONDS).toLong()
        return maxOf(0L, nowSec - offset)
    }

    private fun generateDisposableKeypair(): Pair<ByteArray, String> {
        val secp = Secp256k1.get()
        var priv: ByteArray
        do {
            priv = SecureMemory.randomBytes(32)
        } while (!secp.secKeyVerify(priv))
        val pub65 = secp.pubkeyCreate(priv)
        val xOnlyHex = pub65.copyOfRange(1, 33).toHex()
        return Pair(priv, xOnlyHex)
    }
}
