package com.tera.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tera.app.crypto.AppSettingsStore
import com.tera.app.data.ChatRepository
import com.tera.app.nearby.IncomingNearbyRequest
import com.tera.app.nearby.NearbyPeer
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class NearbyViewModel @Inject constructor(
    private val chatRepository: ChatRepository,
    private val settingsStore: AppSettingsStore
) : ViewModel() {

    val nearbyEnabled: StateFlow<Boolean> = settingsStore.settings
        .map { it.offlineNearbyEnabled }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            settingsStore.settings.value.offlineNearbyEnabled
        )

    val peers: StateFlow<List<NearbyPeer>> = chatRepository.nearbyPeers
    val incomingRequests: StateFlow<List<IncomingNearbyRequest>> = chatRepository.incomingRequests
    val sentRequestHashes: StateFlow<Set<String>> = chatRepository.sentRequestHashes
    val radioReadiness: StateFlow<ChatRepository.RadioReadiness> = chatRepository.radioReadiness

    private val _busyPeerHashes = MutableStateFlow<Set<String>>(emptySet())
    val busyPeerHashes: StateFlow<Set<String>> = _busyPeerHashes.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    fun setNearbyEnabled(enabled: Boolean) {
        settingsStore.setOfflineNearby(enabled)
    }

    fun setScreenVisible(visible: Boolean) {
        chatRepository.setNearbyScreenVisible(visible)
    }

    fun refreshRadios() {
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.onHardwareOrPermissionChanged()
            chatRepository.refreshNearbyRadios()
        }
    }

    fun onPermissionsOrHardwareChanged() {
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.onHardwareOrPermissionChanged()
        }
    }

    fun onPeerAction(peer: NearbyPeer, onOpenChat: (String) -> Unit) {
        if (peer.pubkeyHex != null) {
            onOpenChat(peer.pubkeyHex)
            return
        }
        val hash = peer.shortHashHex.lowercase()
        if (_busyPeerHashes.value.contains(hash)) return

        viewModelScope.launch {
            _busyPeerHashes.value = _busyPeerHashes.value + hash
            val delivered = withContext(Dispatchers.IO) {
                chatRepository.sendNearbyConnectionRequest(peer)
            }
            _busyPeerHashes.value = _busyPeerHashes.value - hash
            if (delivered) {
                showBanner("Request sent to ${peer.displayName}. Waiting for them to accept.")
            } else {
                showBanner("Could not reach ${peer.displayName}. Move closer or ensure Bluetooth is on.")
            }
        }
    }

    fun acceptRequest(req: IncomingNearbyRequest, onOpenChat: (String) -> Unit) {
        viewModelScope.launch {
            val contact = withContext(Dispatchers.IO) {
                chatRepository.acceptIncomingNearbyRequest(req)
            }
            if (contact != null) {
                showBanner("Connected with ${contact.displayName}.")
                onOpenChat(contact.pubkeyHex)
            }
        }
    }

    fun declineRequest(req: IncomingNearbyRequest) {
        chatRepository.declineIncomingNearbyRequest(req.pubkeyHex)
    }

    private fun showBanner(message: String) {
        _statusBanner.value = message
        viewModelScope.launch {
            delay(4_500L)
            if (_statusBanner.value == message) {
                _statusBanner.value = null
            }
        }
    }
}
