package com.tera.app.viewmodel

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tera.app.crypto.AppSettings
import com.tera.app.crypto.AppSettingsStore
import com.tera.app.crypto.KeyManager
import com.tera.app.crypto.PinManager
import com.tera.app.crypto.UserProfile
import com.tera.app.data.ChatRepository
import com.tera.app.nostr.NostrClient
import com.tera.app.nostr.RelayHealth
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import javax.inject.Inject

@Immutable
data class RelayItemUi(
    val url: String,
    val isCustom: Boolean,
    val enabled: Boolean,
    val health: RelayHealth
)

@Immutable
data class ProfileUiState(
    val profile: UserProfile = UserProfile(),
    val shortNpub: String = "",
    val settings: AppSettings = AppSettings(),
    val connectedRelayCount: Int = 0,
    val relays: List<RelayItemUi> = emptyList(),
    val totalActivePoolSize: Int = 0
)

@HiltViewModel
class ProfileViewModel @Inject constructor(
    private val keyManager: KeyManager,
    private val pinManager: PinManager,
    private val settingsStore: AppSettingsStore,
    private val chatRepository: ChatRepository
) : ViewModel() {

    private var cachedShortNpub: String? = null

    val uiState: StateFlow<ProfileUiState> = combine(
        keyManager.profile,
        settingsStore.settings,
        chatRepository.connectedRelayCount,
        chatRepository.relayHealthMap
    ) { profile, settings, connectedCount, healthMap ->
        val shortNpub = cachedShortNpub ?: (keyManager.loadKeypair()?.let {
            KeyManager.formatShortNpub(it.npub)
        } ?: "").also { if (it.isNotEmpty()) cachedShortNpub = it }

        val customItems = settings.customRelays.map { url ->
            RelayItemUi(
                url = url,
                isCustom = true,
                enabled = true,
                health = healthMap[url.lowercase()] ?: RelayHealth.OFFLINE
            )
        }
        val defaultItems = NostrClient.DEFAULT_RELAY_POOL
            .filterNot { d -> settings.customRelays.any { it.equals(d, ignoreCase = true) } }
            .map { url ->
                val enabled = !settings.disabledDefaultRelays.contains(url.lowercase())
                RelayItemUi(
                    url = url,
                    isCustom = false,
                    enabled = enabled,
                    health = if (enabled) (healthMap[url.lowercase()] ?: RelayHealth.STANDBY) else RelayHealth.OFFLINE
                )
            }

        val allRelays = customItems + defaultItems
        val enabledCount = allRelays.count { it.enabled }

        ProfileUiState(
            profile = profile,
            shortNpub = shortNpub,
            settings = settings,
            connectedRelayCount = connectedCount,
            relays = allRelays,
            totalActivePoolSize = enabledCount
        )
    }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ProfileUiState())

    fun updateDisplayName(newName: String) {
        val clean = newName.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val cur = keyManager.loadProfile()
            keyManager.saveProfile(clean, cur.avatarColorHex, markOnboarded = true)
        }
    }

    fun setOnlineRelays(enabled: Boolean) {
        settingsStore.setOnlineRelays(enabled)
    }

    fun setOfflineNearby(enabled: Boolean) {
        settingsStore.setOfflineNearby(enabled)
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.onHardwareOrPermissionChanged()
        }
    }

    fun onPermissionsUpdated() {
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.onHardwareOrPermissionChanged()
            chatRepository.refreshNearbyRadios()
        }
    }

    fun setMultiHopRelay(enabled: Boolean) {
        settingsStore.setMultiHopRelay(enabled)
    }

    fun addCustomRelay(rawUrl: String): Boolean {
        return settingsStore.addCustomRelay(rawUrl) != null
    }

    fun removeCustomRelay(url: String) {
        settingsStore.removeCustomRelay(url)
    }

    fun setDefaultRelayEnabled(url: String, enabled: Boolean) {
        settingsStore.setDefaultRelayEnabled(url, enabled)
    }

    fun resetRelaysToDefault() {
        settingsStore.resetRelaysToDefault()
    }

    fun reconnectRelays() {
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.refreshRelays()
        }
    }

    fun enableAppLockWithPin(pin: String) {
        viewModelScope.launch(Dispatchers.IO) {
            pinManager.setPin(pin)
            settingsStore.setAppLock(true)
        }
    }

    fun disableAppLock() {
        viewModelScope.launch(Dispatchers.IO) {
            pinManager.clearPin()
            settingsStore.setAppLock(false)
        }
    }

    fun exportBackup(passphrase: String, output: OutputStream, onResult: (Result<Unit>) -> Unit) {
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { chatRepository.exportBackupToStream(passphrase, output) }
            }
            onResult(res)
        }
    }

    fun restoreBackup(passphrase: String, input: InputStream, onResult: (Result<Unit>) -> Unit) {
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { chatRepository.restoreBackupFromStream(input, passphrase) }
            }
            onResult(res)
        }
    }
}
