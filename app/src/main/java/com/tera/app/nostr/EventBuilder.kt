package com.tera.app.nostr

import com.tera.app.crypto.fromHex
import com.tera.app.crypto.toHex
import fr.acinq.secp256k1.Secp256k1
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest

/**
 * Zero-Reflection NIP-01 Event Builder & Canonical SHA-256 Serializer.
 *
 * Fixes the critical legacy Gson HTML-escaping bug where Base64 '=' padding was serialized
 * as '\u003d', causing compliant Nostr relays to reject events with mismatched event IDs.
 */
object EventBuilder {

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    fun buildAndSign(
        kind: Int,
        content: String,
        tags: List<List<String>>,
        privKeyBytes: ByteArray,
        pubKeyHex: String,
        customCreatedAt: Long? = null
    ): NostrEvent {
        val createdAt = customCreatedAt ?: (System.currentTimeMillis() / 1000)
        val id = computeId(pubKeyHex, createdAt, kind, tags, content)
        val sig = schnorrSign(id.fromHex(), privKeyBytes)

        return NostrEvent(
            id = id,
            pubkey = pubKeyHex,
            createdAt = createdAt,
            kind = kind,
            tags = tags,
            content = content,
            sig = sig.toHex()
        )
    }

    fun computeUnsignedId(
        pubkey: String,
        createdAt: Long,
        kind: Int,
        tags: List<List<String>>,
        content: String
    ): String = computeId(pubkey, createdAt, kind, tags, content)

    fun verifySignature(event: NostrEvent): Boolean {
        return try {
            if (event.id.isBlank() || event.pubkey.isBlank() || event.sig.isBlank()) return false
            val computedId = computeId(event.pubkey, event.createdAt, event.kind, event.tags, event.content)
            if (!computedId.equals(event.id, ignoreCase = true)) return false
            val secp = Secp256k1.get()
            secp.verifySchnorr(event.sig.fromHex(), event.id.fromHex(), event.pubkey.fromHex())
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Exact NIP-01 canonical JSON serialization without HTML character escaping:
     * [0,"<pubkey>",<created_at>,<kind>,<tags>,"<content>"]
     */
    private fun computeId(
        pubkey: String,
        createdAt: Long,
        kind: Int,
        tags: List<List<String>>,
        content: String
    ): String {
        val arr = buildJsonArray {
            add(JsonPrimitive(0))
            add(JsonPrimitive(pubkey))
            add(JsonPrimitive(createdAt))
            add(JsonPrimitive(kind))
            add(buildJsonArray {
                tags.forEach { tag ->
                    add(buildJsonArray {
                        tag.forEach { add(JsonPrimitive(it)) }
                    })
                }
            })
            add(JsonPrimitive(content))
        }
        val serialized = json.encodeToString(JsonArray.serializer(), arr)
        return MessageDigest.getInstance("SHA-256")
            .digest(serialized.encodeToByteArray()).toHex()
    }

    private fun schnorrSign(msgHash: ByteArray, privKey: ByteArray): ByteArray {
        val secp = Secp256k1.get()
        return secp.signSchnorr(msgHash, privKey, null)
    }

    fun toWirePublish(event: NostrEvent): String {
        val arr = buildJsonArray {
            add(JsonPrimitive("EVENT"))
            add(json.encodeToJsonElement(event))
        }
        return json.encodeToString(JsonArray.serializer(), arr)
    }

    fun toWireSubscribe(subId: String, vararg filters: Filter): String {
        val arr = buildJsonArray {
            add(JsonPrimitive("REQ"))
            add(JsonPrimitive(subId))
            filters.forEach { add(json.encodeToJsonElement(it)) }
        }
        return json.encodeToString(JsonArray.serializer(), arr)
    }

    fun toWireClose(subId: String): String {
        val arr = buildJsonArray {
            add(JsonPrimitive("CLOSE"))
            add(JsonPrimitive(subId))
        }
        return json.encodeToString(JsonArray.serializer(), arr)
    }

    fun parseRelayMessage(raw: String): RelayMessage? {
        return try {
            val arr = json.parseToJsonElement(raw).jsonArray
            if (arr.isEmpty()) return null
            when (arr[0].jsonPrimitive.contentOrNull) {
                "EVENT" -> {
                    if (arr.size < 3) return null
                    val subId = arr[1].jsonPrimitive.content
                    val event = json.decodeFromJsonElement<NostrEvent>(arr[2])
                    RelayMessage.Event(subId, event)
                }
                "OK" -> {
                    if (arr.size < 3) return null
                    val eventId = arr[1].jsonPrimitive.content
                    val accepted = arr[2].jsonPrimitive.booleanOrNull ?: false
                    val msg = arr.getOrNull(3)?.jsonPrimitive?.contentOrNull ?: ""
                    RelayMessage.Ok(eventId, accepted, msg)
                }
                "EOSE" -> RelayMessage.Eose(arr.getOrNull(1)?.jsonPrimitive?.contentOrNull ?: "")
                "NOTICE" -> RelayMessage.Notice(arr.getOrNull(1)?.jsonPrimitive?.contentOrNull ?: "")
                "CLOSED" -> RelayMessage.Closed(
                    arr.getOrNull(1)?.jsonPrimitive?.contentOrNull ?: "",
                    arr.getOrNull(2)?.jsonPrimitive?.contentOrNull ?: ""
                )
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }
}
