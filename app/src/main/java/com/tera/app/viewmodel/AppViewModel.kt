package com.tera.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tera.app.crypto.AppSettingsStore
import com.tera.app.crypto.KeyManager
import com.tera.app.crypto.PinManager
import com.tera.app.data.ChatRepository
import com.tera.app.nearby.IncomingNearbyRequest
import dagger.Lazy
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

enum class AppEntryState { LOADING, ONBOARDING, LOCKED, READY }

@HiltViewModel
class AppViewModel @Inject constructor(
    private val keyManager: KeyManager,
    private val pinManager: PinManager,
    private val settingsStore: AppSettingsStore,
    private val chatRepositoryLazy: Lazy<ChatRepository>
) : ViewModel() {

    private val _entryState = MutableStateFlow(AppEntryState.LOADING)
    val entryState = _entryState.asStateFlow()

    val appLockEnabled: StateFlow<Boolean> = settingsStore.settings
        .map { it.appLockEnabled }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    @OptIn(ExperimentalCoroutinesApi::class)
    val incomingRequests: StateFlow<List<IncomingNearbyRequest>> = _entryState
        .flatMapLatest { state ->
            if (state == AppEntryState.READY) chatRepositoryLazy.get().incomingRequests
            else flowOf(emptyList())
        }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    @OptIn(ExperimentalCoroutinesApi::class)
    val totalUnreadCount: StateFlow<Int> = _entryState
        .flatMapLatest { state ->
            if (state == AppEntryState.READY) {
                chatRepositoryLazy.get().observeContacts().map { list -> list.sumOf { it.unreadCount } }
            } else {
                flowOf(0)
            }
        }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    init {
        // Strictly off Main Thread so KeyStore / file I/O never drops frames on cold launch
        viewModelScope.launch(Dispatchers.IO) {
            val onboarded = keyManager.isOnboarded()
            val locked = onboarded && settingsStore.settings.value.appLockEnabled && pinManager.hasPin()
            val next = when {
                !onboarded -> AppEntryState.ONBOARDING
                locked -> AppEntryState.LOCKED
                else -> AppEntryState.READY
            }
            _entryState.value = next
            if (next == AppEntryState.READY) {
                chatRepositoryLazy.get().ensureStarted()
            }
        }
    }

    fun onOnboardingComplete() {
        _entryState.value = AppEntryState.READY
        viewModelScope.launch(Dispatchers.IO) {
            chatRepositoryLazy.get().ensureStarted()
        }
    }

    fun verifyAppPin(pin: String): Boolean {
        val ok = pinManager.verify(pin)
        if (ok) {
            _entryState.value = AppEntryState.READY
            viewModelScope.launch(Dispatchers.IO) {
                chatRepositoryLazy.get().ensureStarted()
            }
        }
        return ok
    }

    fun onActivityResumed() {
        if (_entryState.value == AppEntryState.READY) {
            viewModelScope.launch(Dispatchers.IO) {
                val repo = chatRepositoryLazy.get()
                repo.ensureStarted()
                repo.onHardwareOrPermissionChanged()
            }
        }
    }

    fun acceptNearbyRequest(req: IncomingNearbyRequest, onOpenChat: (String) -> Unit) {
        viewModelScope.launch {
            val contact = withContext(Dispatchers.IO) {
                chatRepositoryLazy.get().acceptIncomingNearbyRequest(req)
            }
            if (contact != null) onOpenChat(contact.pubkeyHex)
        }
    }

    fun declineNearbyRequest(req: IncomingNearbyRequest) {
        viewModelScope.launch(Dispatchers.IO) {
            chatRepositoryLazy.get().declineIncomingNearbyRequest(req.pubkeyHex)
        }
    }
}
