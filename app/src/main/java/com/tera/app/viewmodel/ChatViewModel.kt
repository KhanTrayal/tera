package com.tera.app.viewmodel

import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tera.app.crypto.Bech32
import com.tera.app.crypto.fromHex
import com.tera.app.data.ChatRepository
import com.tera.app.nearby.NearbyTransportKind
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

@Immutable
data class ChatMessageUi(
    val id: String,
    val text: String,
    val timeLabel: String,
    val isOwn: Boolean,
    val deliveryState: String
)

@Immutable
data class ChatRoomUiState(
    val peerPubkey: String = "",
    val peerNpub: String = "",
    val safetyCode: String = "",
    val displayName: String = "",
    val initials: String = "SP",
    val avatarColorHex: String = "#121211",
    val routeStatusText: String = "Offline",
    val isNearbyRoute: Boolean = false,
    val activeTransportKind: NearbyTransportKind? = null,
    val isOnlineRoute: Boolean = false,
    val messages: List<ChatMessageUi> = emptyList()
)

@HiltViewModel
class ChatViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val chatRepository: ChatRepository
) : ViewModel() {

    val peerPubkey: String = (savedStateHandle.get<String>("peerPubkey") ?: "").lowercase()
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.US)

    private val peerNpubCached: String = runCatching {
        if (peerPubkey.length == 64) Bech32.encode("npub", peerPubkey.fromHex()) else peerPubkey
    }.getOrDefault(peerPubkey)

    private val safetyCodeCached: String =
        if (peerPubkey.length == 64) chatRepository.computeSafetyCode(peerPubkey) else ""

    val uiState: StateFlow<ChatRoomUiState> = combine(
        chatRepository.observeContact(peerPubkey),
        chatRepository.observeMessages(peerPubkey),
        chatRepository.nearbyPeers,
        chatRepository.connectedRelayCount,
        chatRepository.hasInternet,
        chatRepository.settings
    ) { args ->
        val contact = args[0] as com.tera.app.data.ContactEntity?
        @Suppress("UNCHECKED_CAST")
        val rawMessages = args[1] as List<com.tera.app.data.DecryptedMessage>
        @Suppress("UNCHECKED_CAST")
        val nearbyPeers = args[2] as List<com.tera.app.nearby.NearbyPeer>
        val relayCount = args[3] as Int
        val hasInternet = args[4] as Boolean
        val settings = args[5] as com.tera.app.crypto.AppSettings

        val near = nearbyPeers.firstOrNull { it.pubkeyHex.equals(peerPubkey, ignoreCase = true) }
        val onlineOk = settings.onlineRelaysEnabled && hasInternet && relayCount > 0

        // Single active transport badge in header (either Bluetooth, Wi-Fi Direct/LAN, Online, or Offline)
        val useOnlineInsteadOfWifiDirect = near != null &&
            near.transportKind == NearbyTransportKind.WIFI_DIRECT &&
            onlineOk &&
            near.peerHasInternet

        val activeNearby = if (useOnlineInsteadOfWifiDirect) null else near
        val routeText = when {
            activeNearby != null -> "${activeNearby.transportLabel} · ${activeNearby.distanceLabel}"
            onlineOk -> "Online"
            else -> "Offline"
        }

        val displayName = contact?.displayName ?: "Peer ${peerPubkey.take(6).uppercase()}"
        val uiMessages = rawMessages.map { m ->
            ChatMessageUi(
                id = m.id,
                text = m.text,
                timeLabel = synchronized(timeFmt) { timeFmt.format(Date(m.createdAtMs)) },
                isOwn = m.isOwn,
                deliveryState = m.deliveryState
            )
        }

        ChatRoomUiState(
            peerPubkey = peerPubkey,
            peerNpub = peerNpubCached,
            safetyCode = safetyCodeCached,
            displayName = displayName,
            initials = computeInitials(displayName),
            avatarColorHex = contact?.avatarColorHex ?: "#121211",
            routeStatusText = routeText,
            isNearbyRoute = activeNearby != null,
            activeTransportKind = activeNearby?.transportKind,
            isOnlineRoute = activeNearby == null && onlineOk,
            messages = uiMessages
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            ChatRoomUiState(
                peerPubkey = peerPubkey,
                peerNpub = peerNpubCached,
                safetyCode = safetyCodeCached
            )
        )

    init {
        if (peerPubkey.isNotBlank()) {
            chatRepository.setActiveChatPeer(peerPubkey)
            viewModelScope.launch(Dispatchers.IO) {
                chatRepository.markConversationRead(peerPubkey)
            }
        }
    }

    override fun onCleared() {
        chatRepository.setActiveChatPeer(null)
        super.onCleared()
    }

    fun send(text: String) {
        if (text.isBlank() || peerPubkey.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.sendMessage(peerPubkey, text)
        }
    }

    fun markRead() {
        if (peerPubkey.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.markConversationRead(peerPubkey)
        }
    }

    fun renameContact(newName: String) {
        if (peerPubkey.isBlank() || newName.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.renameContact(peerPubkey, newName)
        }
    }

    fun deleteMessage(messageId: String) {
        if (peerPubkey.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.deleteMessage(peerPubkey, messageId)
        }
    }

    fun retryMessage(messageId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.retryMessage(messageId)
        }
    }

    fun clearConversation() {
        if (peerPubkey.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.clearConversation(peerPubkey)
        }
    }

    fun deleteContact(onDeleted: () -> Unit) {
        if (peerPubkey.isBlank()) return
        viewModelScope.launch {
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                chatRepository.deleteContact(peerPubkey)
            }
            onDeleted()
        }
    }

    private fun computeInitials(name: String): String {
        val parts = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return when {
            parts.isEmpty() -> "SP"
            parts.size == 1 -> parts[0].take(2).uppercase()
            else -> "${parts[0].first()}${parts[1].first()}".uppercase()
        }
    }
}
