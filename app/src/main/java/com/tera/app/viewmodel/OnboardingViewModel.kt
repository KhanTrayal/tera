package com.tera.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tera.app.crypto.KeyManager
import com.tera.app.data.ChatRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import javax.inject.Inject

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val keyManager: KeyManager,
    private val chatRepository: ChatRepository
) : ViewModel() {

    data class State(
        val displayName: String = "",
        val selectedAvatarHex: String = "#121211",
        val isWorking: Boolean = false,
        val error: String? = null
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

    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()

    fun onNameChange(value: String) {
        if (value.length <= 28) {
            _state.update { it.copy(displayName = value, error = null) }
        }
    }

    fun onSelectAvatar(hex: String) {
        _state.update { it.copy(selectedAvatarHex = hex) }
    }

    fun createAccount(onDone: () -> Unit) {
        val name = _state.value.displayName.trim()
        if (name.isEmpty()) {
            _state.update { it.copy(error = "Enter a display name to continue.") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(isWorking = true, error = null) }
            withContext(Dispatchers.IO) {
                keyManager.getOrCreateKeypair()
                keyManager.saveProfile(name, _state.value.selectedAvatarHex, markOnboarded = true)
                chatRepository.ensureStarted()
            }
            _state.update { it.copy(isWorking = false) }
            onDone()
        }
    }

    fun restoreBackup(input: InputStream, passphrase: String, onDone: () -> Unit) {
        viewModelScope.launch {
            _state.update { it.copy(isWorking = true, error = null) }
            val result = withContext(Dispatchers.IO) {
                runCatching { chatRepository.restoreBackupFromStream(input, passphrase) }
            }
            if (result.isSuccess) {
                _state.update { it.copy(isWorking = false) }
                onDone()
            } else {
                _state.update {
                    it.copy(
                        isWorking = false,
                        error = result.exceptionOrNull()?.message ?: "Invalid passphrase or backup file."
                    )
                }
            }
        }
    }
}
