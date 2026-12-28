package com.tera.app.crypto

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Concurrency-Safe Persistence & Lifecycle Manager for Hybrid PQ Double Ratchet Sessions.
 *
 * Uses AndroidKeyStore LocalKeystoreVault + per-peer Mutex locks so concurrent encrypt/decrypt
 * coroutines can NEVER race or corrupt Ratchet SessionState.
 */
@Singleton
class RatchetStore @Inject constructor(
    vault: LocalKeystoreVault
) {
    companion object {
        private const val STORE_NAME = "tera_pq_ratchet"
        private const val KEY_LOCAL_PREKEY = "local_prekey_v2"
        private const val PREFIX_PEER_BUNDLE = "bundle_"
        private const val PREFIX_SESSION = "session_"
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }

    private val store = vault.openStore(STORE_NAME)
    private val activeSessions = ConcurrentHashMap<String, PqDoubleRatchet.SessionState>()
    private val peerLocks = ConcurrentHashMap<String, Mutex>()

    suspend fun <T> withPeerLock(peerPubHex: String, block: suspend () -> T): T {
        val mutex = peerLocks.computeIfAbsent(peerPubHex.lowercase()) { Mutex() }
        return mutex.withLock { block() }
    }

    @Synchronized
    fun getOrCreatePreKeyBundle(myIdentityPubHex: String): PqDoubleRatchet.PreKeyBundle {
        val existingJson = store.getString(KEY_LOCAL_PREKEY)
        if (existingJson != null) {
            val local = json.decodeFromString<PqDoubleRatchet.LocalPreKeyMaterial>(existingJson)
            return PqDoubleRatchet.PreKeyBundle(
                identityPubHex = myIdentityPubHex,
                ratchetPubHex = local.ratchetPubHex,
                mlKemPublicKeyB64 = local.mlKemPubB64
            )
        }
        val (bundle, local) = PqDoubleRatchet.generatePreKeyMaterial(myIdentityPubHex)
        store.putString(KEY_LOCAL_PREKEY, json.encodeToString(local))
        return bundle
    }

    fun loadLocalPreKey(): PqDoubleRatchet.LocalPreKeyMaterial? =
        store.getString(KEY_LOCAL_PREKEY)?.let {
            runCatching { json.decodeFromString<PqDoubleRatchet.LocalPreKeyMaterial>(it) }.getOrNull()
        }

    @Synchronized
    fun savePeerBundle(bundle: PqDoubleRatchet.PreKeyBundle) {
        val key = bundle.identityPubHex.lowercase()
        val prev = getPeerBundle(key)
        store.putString(
            PREFIX_PEER_BUNDLE + key,
            json.encodeToString(bundle)
        )
        // Self-heal on peer reinstall / identity key reset: if peer's prekey material rotated,
        // drop any stale ratchet session so the next turn cleanly negotiates a fresh PQXDH session!
        if (prev != null &&
            (prev.ratchetPubHex != bundle.ratchetPubHex || prev.mlKemPublicKeyB64 != bundle.mlKemPublicKeyB64)
        ) {
            activeSessions.remove(key)?.wipe()
            store.remove(PREFIX_SESSION + key)
        }
    }

    fun getPeerBundle(peerPubHex: String): PqDoubleRatchet.PreKeyBundle? =
        store.getString(PREFIX_PEER_BUNDLE + peerPubHex.lowercase())?.let {
            runCatching { json.decodeFromString<PqDoubleRatchet.PreKeyBundle>(it) }.getOrNull()
        }

    @Synchronized
    fun getSession(peerPubHex: String): PqDoubleRatchet.SessionState? {
        val key = peerPubHex.lowercase()
        activeSessions[key]?.let { return it }
        val raw = store.getString(PREFIX_SESSION + key) ?: return null
        return runCatching { PqDoubleRatchet.importStateJson(raw) }.getOrNull()?.also {
            activeSessions[key] = it
        }
    }

    @Synchronized
    fun saveSession(state: PqDoubleRatchet.SessionState) {
        val key = state.peerIdentityPubHex.lowercase()
        activeSessions[key] = state
        store.putString(PREFIX_SESSION + key, PqDoubleRatchet.exportStateJson(state))
    }

    fun activeSessionCount(): Int =
        store.keys().count { it.startsWith(PREFIX_SESSION) }

    @Synchronized
    fun deletePeer(peerPubHex: String) {
        val key = peerPubHex.lowercase()
        activeSessions.remove(key)?.wipe()
        store.edit {
            remove(PREFIX_SESSION + key)
            remove(PREFIX_PEER_BUNDLE + key)
        }
    }

    @Synchronized
    fun wipeAll() {
        activeSessions.values.forEach { it.wipe() }
        activeSessions.clear()
        store.clear()
    }
}
