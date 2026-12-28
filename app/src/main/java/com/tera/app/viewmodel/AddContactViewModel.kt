package com.tera.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tera.app.crypto.AppSettingsStore
import com.tera.app.crypto.KeyManager
import com.tera.app.data.ChatRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class AddContactViewModel @Inject constructor(
    private val keyManager: KeyManager,
    private val settingsStore: AppSettingsStore,
    private val chatRepository: ChatRepository
) : ViewModel() {

    data class State(
        val myDisplayName: String = "",
        val myNpub: String = "",
        val myShareCode: String = "",
        val myShortNpub: String = "",
        val hasCustomRelayHint: Boolean = false,
        val inviteCodeInput: String = "",
        val nameInput: String = "",
        val error: String? = null,
        val isConnecting: Boolean = false
    )

    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()

    init {
        // Offload KeyStore + Bech32 encoding off Main Thread so screen slide-in stays locked 60fps
        viewModelScope.launch(Dispatchers.IO) {
            val kp = keyManager.getOrCreateKeypair()
            val profile = keyManager.loadProfile()
            val customRelays = settingsStore.settings.value.customRelays
            val shareCode = KeyManager.buildInviteCode(kp.npub, customRelays)
            _state.update {
                it.copy(
                    myDisplayName = profile.displayName.ifBlank { "Tera" },
                    myNpub = kp.npub,
                    myShareCode = shareCode,
                    myShortNpub = KeyManager.formatShortNpub(kp.npub),
                    hasCustomRelayHint = customRelays.isNotEmpty()
                )
            }
        }
    }

    fun onInviteCodeChange(value: String) {
        _state.update { it.copy(inviteCodeInput = value, error = null) }
    }

    fun onNameChange(value: String) {
        if (value.length <= 28) {
            _state.update { it.copy(nameInput = value, error = null) }
        }
    }

    fun onQrScanned(rawValue: String, onConnected: (String) -> Unit) {
        val clean = rawValue.trim()
        if (_state.value.isConnecting) return
        _state.update { it.copy(inviteCodeInput = clean, error = null) }
        connectWithCode(onConnected)
    }

    fun connectWithCode(onConnected: (String) -> Unit) {
        val code = _state.value.inviteCodeInput.trim()
        if (code.isEmpty()) {
            _state.update { it.copy(error = "Enter or scan a valid invite code.") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(isConnecting = true, error = null) }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    chatRepository.addOrGetContact(code, _state.value.nameInput)
                }
            }
            if (result.isSuccess) {
                val contact = result.getOrThrow()
                _state.update { it.copy(isConnecting = false, inviteCodeInput = "", nameInput = "") }
                onConnected(contact.pubkeyHex)
            } else {
                _state.update {
                    it.copy(
                        isConnecting = false,
                        error = result.exceptionOrNull()?.message ?: "Invalid invite code."
                    )
                }
            }
        }
    }
}
