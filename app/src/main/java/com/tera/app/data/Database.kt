package com.tera.app.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

object DeliveryState {
    const val QUEUED = "QUEUED"
    const val SENT_ONLINE = "SENT_ONLINE"
    const val SENT_NEARBY = "SENT_NEARBY"
    const val SENT_NEARBY_BT = "SENT_NEARBY_BT"
    const val SENT_NEARBY_WIFI = "SENT_NEARBY_WIFI"
    const val RECEIVED_ONLINE = "RECEIVED_ONLINE"
    const val RECEIVED_NEARBY = "RECEIVED_NEARBY"
    const val RECEIVED_NEARBY_BT = "RECEIVED_NEARBY_BT"
    const val RECEIVED_NEARBY_WIFI = "RECEIVED_NEARBY_WIFI"
}

@Entity(
    tableName = "contacts",
    indices = [
        Index(value = ["shortHashHex"]),
        Index(value = ["lastMessageAt"])
    ]
)
data class ContactEntity(
    @PrimaryKey val pubkeyHex: String,
    val shortHashHex: String,
    val displayName: String,
    val avatarColorHex: String = "#121211",
    val lastMessagePreviewEnc: String = "",
    val lastMessageAt: Long = 0L,
    val unreadCount: Int = 0,
    val addedAt: Long = System.currentTimeMillis(),
    val preferredRelays: String = "" // Comma-separated peer inbox wss:// hints for cross-relay delivery
)

@Entity(
    tableName = "messages",
    indices = [
        Index(value = ["peerPubkey", "createdAt"]),
        Index(value = ["deliveryState"])
    ]
)
data class MessageEntity(
    @PrimaryKey val id: String,
    val peerPubkey: String,
    val isOwn: Boolean,
    val bodyEnc: String, // Encrypted at rest via AndroidKeyStore AES-256-GCM
    val createdAt: Long, // Epoch millis
    val deliveryState: String
)

/**
 * Store-and-Forward Outbox: stores the ALREADY-RATCHETED wire payload so network/BLE retries
 * NEVER advance the Double Ratchet twice for the same message.
 */
@Entity(
    tableName = "outbox",
    indices = [Index(value = ["peerPubkey", "createdAt"])]
)
data class OutboxEntity(
    @PrimaryKey val messageId: String,
    val peerPubkey: String,
    val wirePayload: String,
    val encMode: String, // "spqr-v1" or "nip59-direct"
    val nostrEventId: String = "",
    val createdAt: Long,
    val attemptCount: Int = 0
)

@Dao
interface ContactDao {
    @Query("SELECT * FROM contacts ORDER BY CASE WHEN lastMessageAt > 0 THEN lastMessageAt ELSE addedAt END DESC")
    fun observeAll(): Flow<List<ContactEntity>>

    @Query("SELECT * FROM contacts WHERE pubkeyHex = :pubkeyHex LIMIT 1")
    fun observeByPubkey(pubkeyHex: String): Flow<ContactEntity?>

    @Query("SELECT * FROM contacts WHERE pubkeyHex = :pubkeyHex LIMIT 1")
    suspend fun getByPubkey(pubkeyHex: String): ContactEntity?

    @Query("SELECT * FROM contacts WHERE shortHashHex = :shortHashHex LIMIT 1")
    suspend fun getByShortHash(shortHashHex: String): ContactEntity?

    @Query("SELECT * FROM contacts")
    suspend fun getAll(): List<ContactEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(contact: ContactEntity)

    @Query("UPDATE contacts SET displayName = :name WHERE pubkeyHex = :pubkeyHex")
    suspend fun updateName(pubkeyHex: String, name: String)

    @Query("UPDATE contacts SET preferredRelays = :relaysCsv WHERE pubkeyHex = :pubkeyHex")
    suspend fun updatePreferredRelays(pubkeyHex: String, relaysCsv: String)

    @Query("UPDATE contacts SET lastMessagePreviewEnc = :previewEnc, lastMessageAt = :ts, unreadCount = unreadCount + :unreadDelta WHERE pubkeyHex = :pubkeyHex")
    suspend fun updateLastMessage(pubkeyHex: String, previewEnc: String, ts: Long, unreadDelta: Int)

    @Query("UPDATE contacts SET unreadCount = 0 WHERE pubkeyHex = :pubkeyHex")
    suspend fun clearUnread(pubkeyHex: String)

    @Query("DELETE FROM contacts WHERE pubkeyHex = :pubkeyHex")
    suspend fun delete(pubkeyHex: String)

    @Query("DELETE FROM contacts")
    suspend fun wipeAll()
}

@Dao
interface MessageDao {
    /** Bounded window query so large chat histories never bloat heap RAM. */
    @Query("SELECT * FROM (SELECT * FROM messages WHERE peerPubkey = :peerPubkey ORDER BY createdAt DESC LIMIT :limit) ORDER BY createdAt ASC")
    fun observeRecentForPeer(peerPubkey: String, limit: Int = 200): Flow<List<MessageEntity>>

    @Query("SELECT EXISTS(SELECT 1 FROM messages WHERE id = :id)")
    suspend fun exists(id: String): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(msg: MessageEntity): Long

    @Query("UPDATE messages SET deliveryState = :state WHERE id = :id")
    suspend fun updateDeliveryState(id: String, state: String)

    @Query("SELECT id FROM messages WHERE peerPubkey = :peerPubkey ORDER BY createdAt DESC LIMIT 256")
    suspend fun getRecentIdsForPeer(peerPubkey: String): List<String>

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM messages WHERE peerPubkey = :peerPubkey")
    suspend fun deleteForPeer(peerPubkey: String)

    @Query("SELECT * FROM messages WHERE peerPubkey = :peerPubkey ORDER BY createdAt DESC LIMIT 1")
    suspend fun getLatestForPeer(peerPubkey: String): MessageEntity?

    @Query("DELETE FROM messages")
    suspend fun wipeAll()
}

@Dao
interface OutboxDao {
    @Query("SELECT * FROM outbox ORDER BY createdAt ASC LIMIT 64")
    suspend fun getPendingAll(): List<OutboxEntity>

    @Query("SELECT * FROM outbox WHERE peerPubkey = :peerPubkey ORDER BY createdAt ASC LIMIT 64")
    suspend fun getPendingForPeer(peerPubkey: String): List<OutboxEntity>

    @Query("SELECT * FROM outbox WHERE nostrEventId = :eventId LIMIT 1")
    suspend fun getByNostrEventId(eventId: String): OutboxEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: OutboxEntity)

    @Query("UPDATE outbox SET nostrEventId = :eventId, attemptCount = attemptCount + 1 WHERE messageId = :messageId")
    suspend fun markNostrAttempt(messageId: String, eventId: String)

    @Query("DELETE FROM outbox WHERE peerPubkey = :peerPubkey")
    suspend fun removeForPeer(peerPubkey: String)

    @Query("SELECT * FROM outbox WHERE messageId = :messageId LIMIT 1")
    suspend fun getByMessageId(messageId: String): OutboxEntity?

    @Query("DELETE FROM outbox WHERE messageId = :messageId")
    suspend fun remove(messageId: String)

    @Query("DELETE FROM outbox")
    suspend fun wipeAll()
}
