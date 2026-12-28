package com.tera.app.viewmodel

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tera.app.data.ChatRepository
import com.tera.app.nearby.IncomingNearbyRequest
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import javax.inject.Inject

@Immutable
data class ChatRowUi(
    val pubkeyHex: String,
    val displayName: String,
    val initials: String,
    val avatarColorHex: String,
    val lastMessagePreview: String,
    val timeLabel: String,
    val unreadCount: Int,
    val isNearby: Boolean,
    val nearbyDistanceLabel: String?,
    val isOnline: Boolean
)

@Immutable
data class HomeUiState(
    val statusText: String = "Offline",
    val isNearbyActive: Boolean = false,
    val isOnlineConnected: Boolean = false,
    val chats: List<ChatRowUi> = emptyList()
)

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val chatRepository: ChatRepository
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery = _searchQuery.asStateFlow()

    private val _isSearchOpen = MutableStateFlow(false)
    val isSearchOpen = _isSearchOpen.asStateFlow()

    val incomingRequests: StateFlow<List<IncomingNearbyRequest>> = chatRepository.incomingRequests

    fun acceptNearbyRequest(req: IncomingNearbyRequest, onOpenChat: (String) -> Unit) {
        viewModelScope.launch {
            val contact = withContext(Dispatchers.IO) {
                chatRepository.acceptIncomingNearbyRequest(req)
            }
            if (contact != null) onOpenChat(contact.pubkeyHex)
        }
    }

    fun declineNearbyRequest(req: IncomingNearbyRequest) {
        chatRepository.declineIncomingNearbyRequest(req.pubkeyHex)
    }

    // Cached formatters confined strictly to Dispatchers.Default flow transform (0 per-row allocation in Compose)
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.US)
    private val dateFmt = SimpleDateFormat("MMM d", Locale.US)

    val uiState: StateFlow<HomeUiState> = combine(
        chatRepository.observeContacts(),
        chatRepository.nearbyPeers,
        chatRepository.connectedRelayCount,
        chatRepository.hasInternet,
        chatRepository.settings,
        chatRepository.radioReadiness,
        _searchQuery
    ) { args ->
        @Suppress("UNCHECKED_CAST")
        val contacts = args[0] as List<com.tera.app.data.ContactEntity>
        @Suppress("UNCHECKED_CAST")
        val nearbyPeers = args[1] as List<com.tera.app.nearby.NearbyPeer>
        val relayCount = args[2] as Int
        val hasInternet = args[3] as Boolean
        val settings = args[4] as com.tera.app.crypto.AppSettings
        val readiness = args[5] as ChatRepository.RadioReadiness
        val query = args[6] as String

        val nearbyByPub = nearbyPeers
            .filter { it.pubkeyHex != null }
            .associateBy { it.pubkeyHex!!.lowercase() }

        val onlineOk = settings.onlineRelaysEnabled && hasInternet && relayCount > 0
        val nearbyToggleOn = settings.offlineNearbyEnabled
        val nearbyLive = nearbyToggleOn && readiness.anyOfflineRadioLive

        val statusText = when {
            nearbyToggleOn && !readiness.hasPermissions -> "Nearby · Permission needed"
            nearbyToggleOn && readiness.needsLocationToggle -> "Nearby · Turn on Location"
            nearbyToggleOn && !readiness.btEnabled && !readiness.wifiEnabled -> "Nearby · Turn on BT or Wi-Fi"
            onlineOk && nearbyLive -> "Online · Nearby active"
            nearbyLive -> "Nearby · Offline"
            onlineOk -> "Online"
            else -> "Offline"
        }

        val cleanQuery = query.trim().lowercase()
        val rows = contacts
            .filter { c ->
                cleanQuery.isEmpty() || c.displayName.lowercase().contains(cleanQuery)
            }
            .map { c ->
                val near = nearbyByPub[c.pubkeyHex.lowercase()]
                val preview = chatRepository.decryptPreview(c.lastMessagePreviewEnc, c.pubkeyHex)
                    .ifBlank { "Encrypted conversation ready" }
                ChatRowUi(
                    pubkeyHex = c.pubkeyHex,
                    displayName = c.displayName,
                    initials = computeInitials(c.displayName),
                    avatarColorHex = c.avatarColorHex,
                    lastMessagePreview = preview,
                    timeLabel = formatRelativeTime(if (c.lastMessageAt > 0L) c.lastMessageAt else c.addedAt),
                    unreadCount = c.unreadCount,
                    isNearby = near != null,
                    nearbyDistanceLabel = near?.distanceLabel,
                    isOnline = onlineOk && near == null
                )
            }

        HomeUiState(
            statusText = statusText,
            isNearbyActive = nearbyLive,
            isOnlineConnected = onlineOk,
            chats = rows
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HomeUiState())

    fun toggleSearch() {
        val next = !_isSearchOpen.value
        _isSearchOpen.value = next
        if (!next) _searchQuery.value = ""
    }

    fun onSearchQueryChange(q: String) {
        _searchQuery.value = q
    }

    fun markRead(pubkeyHex: String) {
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.markConversationRead(pubkeyHex)
        }
    }

    fun clearConversation(pubkeyHex: String) {
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.clearConversation(pubkeyHex)
        }
    }

    fun deleteContact(pubkeyHex: String) {
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.deleteContact(pubkeyHex)
        }
    }

    private fun formatRelativeTime(tsMs: Long): String {
        if (tsMs <= 0L) return ""
        val now = Calendar.getInstance()
        val target = Calendar.getInstance().apply { timeInMillis = tsMs }
        return when {
            now.get(Calendar.YEAR) == target.get(Calendar.YEAR) &&
                now.get(Calendar.DAY_OF_YEAR) == target.get(Calendar.DAY_OF_YEAR) ->
                synchronized(timeFmt) { timeFmt.format(Date(tsMs)) }
            now.get(Calendar.YEAR) == target.get(Calendar.YEAR) &&
                now.get(Calendar.DAY_OF_YEAR) - target.get(Calendar.DAY_OF_YEAR) == 1 ->
                "Yesterday"
            else -> synchronized(dateFmt) { dateFmt.format(Date(tsMs)) }
        }
    }

    private fun computeInitials(name: String): String {
        val parts = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return when {
            parts.isEmpty() -> "TR"
            parts.size == 1 -> parts[0].take(2).uppercase()
            else -> "${parts[0].first()}${parts[1].first()}".uppercase()
        }
    }
}
