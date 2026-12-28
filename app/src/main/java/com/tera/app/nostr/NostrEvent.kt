package com.tera.app.nostr

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class NostrEvent(
    val id: String = "",
    val pubkey: String = "",
    @SerialName("created_at") val createdAt: Long = System.currentTimeMillis() / 1000,
    val kind: Int = 1059,
    val tags: List<List<String>> = emptyList(),
    val content: String = "",
    val sig: String = ""
)

object NostrKind {
    const val SET_METADATA = 0
    const val TEXT_NOTE = 1
    const val SEAL = 13             // NIP-59 cryptographic sender seal
    const val DIRECT_MESSAGE = 14   // NIP-17 sealed inner rumor / 1-on-1 message
    const val GIFT_WRAP = 1059      // NIP-59 ephemeral metadata-hiding outer envelope
    const val PQ_PREKEY_BUNDLE = 30081
}

sealed class RelayMessage {
    data class Event(val subscriptionId: String, val event: NostrEvent) : RelayMessage()
    data class Ok(val eventId: String, val accepted: Boolean, val message: String) : RelayMessage()
    data class Eose(val subscriptionId: String) : RelayMessage()
    data class Notice(val message: String) : RelayMessage()
    data class Closed(val subscriptionId: String, val message: String) : RelayMessage()
}

@Serializable
data class Filter(
    val ids: List<String>? = null,
    val authors: List<String>? = null,
    val kinds: List<Int>? = null,
    @SerialName("#p") val pTags: List<String>? = null,
    @SerialName("#e") val eTags: List<String>? = null,
    val since: Long? = null,
    val until: Long? = null,
    val limit: Int? = null
)
