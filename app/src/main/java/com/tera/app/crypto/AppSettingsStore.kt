package com.tera.app.crypto

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

data class AppSettings(
    val onlineRelaysEnabled: Boolean = true,
    val offlineNearbyEnabled: Boolean = false, // Default OFF: zero background radio & privacy-first
    val multiHopRelayEnabled: Boolean = false, // Default OFF per user spec
    val appLockEnabled: Boolean = false,
    val customRelays: List<String> = emptyList(),
    val disabledDefaultRelays: Set<String> = emptySet()
)

@Singleton
class AppSettingsStore @Inject constructor(
    vault: LocalKeystoreVault
) {
    companion object {
        private const val STORE_NAME = "tera_settings"
        private const val KEY_ONLINE = "online_relays"
        private const val KEY_NEARBY = "offline_nearby"
        private const val KEY_MULTIHOP = "multihop_relay"
        private const val KEY_APPLOCK = "app_lock"
        private const val KEY_CUSTOM_RELAYS = "custom_relays_json"
        private const val KEY_DISABLED_DEFAULTS = "disabled_defaults_json"

        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Normalizes and validates a user-entered Nostr relay URL (wss:// only for production security;
         * ws:// allowed only for local RFC1918 / localhost testing relays).
         */
        fun normalizeRelayUrl(raw: String): String? {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return null
            val withScheme = when {
                trimmed.startsWith("wss://", ignoreCase = true) -> "wss://${trimmed.substring(6)}"
                trimmed.startsWith("ws://", ignoreCase = true) -> {
                    val host = trimmed.substring(5).substringBefore('/').substringBefore(':').lowercase()
                    val isLocal = host == "localhost" || host == "127.0.0.1" ||
                        host.startsWith("192.168.") || host.startsWith("10.") || host.endsWith(".local")
                    if (!isLocal) return null
                    "ws://${trimmed.substring(5)}"
                }
                !trimmed.contains("://") -> "wss://$trimmed"
                else -> return null
            }
            val hostPart = withScheme.substringAfter("://").substringBefore('/').substringBefore(':')
            if (hostPart.isBlank() || hostPart.contains(' ') || (!hostPart.contains('.') && hostPart != "localhost")) {
                return null
            }
            return withScheme.lowercase()
        }
    }

    private val store = vault.openStore(STORE_NAME)

    private val _settings = MutableStateFlow(load())
    val settings = _settings.asStateFlow()

    private fun load(): AppSettings {
        val custom = runCatching {
            store.getString(KEY_CUSTOM_RELAYS)?.let { json.decodeFromString<List<String>>(it) }
        }.getOrNull().orEmpty()
        val disabled = runCatching {
            store.getString(KEY_DISABLED_DEFAULTS)?.let { json.decodeFromString<List<String>>(it).toSet() }
        }.getOrNull().orEmpty()
        return AppSettings(
            onlineRelaysEnabled = store.getBoolean(KEY_ONLINE, true),
            offlineNearbyEnabled = store.getBoolean(KEY_NEARBY, false),
            multiHopRelayEnabled = store.getBoolean(KEY_MULTIHOP, false),
            appLockEnabled = store.getBoolean(KEY_APPLOCK, false),
            customRelays = custom,
            disabledDefaultRelays = disabled
        )
    }

    fun setOnlineRelays(enabled: Boolean) {
        store.putBoolean(KEY_ONLINE, enabled)
        _settings.value = _settings.value.copy(onlineRelaysEnabled = enabled)
    }

    fun setOfflineNearby(enabled: Boolean) {
        store.putBoolean(KEY_NEARBY, enabled)
        _settings.value = _settings.value.copy(offlineNearbyEnabled = enabled)
    }

    fun setMultiHopRelay(enabled: Boolean) {
        store.putBoolean(KEY_MULTIHOP, enabled)
        _settings.value = _settings.value.copy(multiHopRelayEnabled = enabled)
    }

    fun setAppLock(enabled: Boolean) {
        store.putBoolean(KEY_APPLOCK, enabled)
        _settings.value = _settings.value.copy(appLockEnabled = enabled)
    }

    /** Adds a validated custom relay URL at highest priority; returns normalized URL or null if invalid. */
    fun addCustomRelay(rawUrl: String): String? {
        val normalized = normalizeRelayUrl(rawUrl) ?: return null
        val cur = _settings.value.customRelays
        if (cur.contains(normalized)) return normalized
        val next = (listOf(normalized) + cur).take(12)
        store.putString(KEY_CUSTOM_RELAYS, json.encodeToString(next))
        _settings.value = _settings.value.copy(customRelays = next)
        return normalized
    }

    fun removeCustomRelay(url: String) {
        val next = _settings.value.customRelays.filterNot { it.equals(url, ignoreCase = true) }
        store.putString(KEY_CUSTOM_RELAYS, json.encodeToString(next))
        _settings.value = _settings.value.copy(customRelays = next)
    }

    fun setDefaultRelayEnabled(url: String, enabled: Boolean) {
        val norm = url.lowercase()
        val next = if (enabled) {
            _settings.value.disabledDefaultRelays - norm
        } else {
            _settings.value.disabledDefaultRelays + norm
        }
        store.putString(KEY_DISABLED_DEFAULTS, json.encodeToString(next.toList()))
        _settings.value = _settings.value.copy(disabledDefaultRelays = next)
    }

    fun resetRelaysToDefault() {
        store.edit {
            remove(KEY_CUSTOM_RELAYS)
            remove(KEY_DISABLED_DEFAULTS)
        }
        _settings.value = _settings.value.copy(
            customRelays = emptyList(),
            disabledDefaultRelays = emptySet()
        )
    }
}
