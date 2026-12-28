package com.tera.app.nearby

import androidx.compose.runtime.Immutable
import kotlin.math.pow

enum class PeerLinkState { CONNECTED, IN_RANGE, NEARBY_UNKNOWN }

enum class NearbyTransportKind { BLE_L2CAP, BLE_GATT, WIFI_DIRECT, LAN_WIFI }

@Immutable
data class IncomingNearbyRequest(
    val pubkeyHex: String,
    val shortHashHex: String,
    val displayName: String,
    val receivedAtMs: Long
)

@Immutable
data class NearbyPeer(
    val id: String,                // shortHashHex or pubkeyHex
    val pubkeyHex: String? = null,
    val shortHashHex: String,
    val displayName: String,
    val initials: String,
    val avatarColorHex: String = "#EBE9E3",
    val distanceMeters: Float,
    val signalBars: Int,           // Overall best signal bars 1..3
    val btSignalBars: Int = 0,     // 0 = BT not detected, 1..3 = BLE signal strength
    val wifiSignalBars: Int = 0,   // 0 = Wi-Fi not detected, 1..3 = Wi-Fi LAN / Direct strength
    val linkState: PeerLinkState,
    val transportKind: NearbyTransportKind, // Single recommended active transport!
    val peerHasInternet: Boolean = false,
    val isContact: Boolean,
    val lastSeenMs: Long,
    val bleAddress: String? = null,
    val l2capPsm: Int = 0,
    val lanHost: String? = null,
    val lanPort: Int = 0,
    val wifiDirectAddress: String? = null,
    val wifiDirectPort: Int = 0
) {
    val isWifiPreferred: Boolean
        get() = transportKind == NearbyTransportKind.LAN_WIFI || transportKind == NearbyTransportKind.WIFI_DIRECT

    val isBluetoothPreferred: Boolean
        get() = transportKind == NearbyTransportKind.BLE_L2CAP || transportKind == NearbyTransportKind.BLE_GATT

    val distanceLabel: String
        get() = when (transportKind) {
            NearbyTransportKind.LAN_WIFI -> if (btSignalBars > 0) "${distanceMeters.toInt().coerceIn(1, 150)}m" else "Local"
            else -> "${distanceMeters.toInt().coerceIn(1, 150)}m"
        }

    val transportLabel: String
        get() = when (transportKind) {
            NearbyTransportKind.LAN_WIFI -> "Wi-Fi LAN"
            NearbyTransportKind.WIFI_DIRECT -> "Wi-Fi Direct"
            NearbyTransportKind.BLE_L2CAP, NearbyTransportKind.BLE_GATT -> "Bluetooth"
        }
}

/**
 * Deterministic Single-Active Transport Selector with Hysteresis (prevents rapid BT <-> Wi-Fi flapping
 * near the 20m boundary across all 5 Wi-Fi/Internet scenarios).
 */
object AdaptiveTransportSelector {
    const val BT_UPGRADE_TO_WIFI_METERS = 22f
    const val WIFI_DOWNGRADE_TO_BT_METERS = 15f

    fun chooseBestTransport(
        hasLan: Boolean,
        hasBle: Boolean,
        bleL2capPsm: Int,
        bleMeters: Float,
        bleBars: Int,
        hasWifiDirect: Boolean,
        previousTransport: NearbyTransportKind?
    ): NearbyTransportKind {
        // 1. Same Wi-Fi router/hotspot (LAN mDNS) is always fastest, 0 disruption to wlan0
        if (hasLan) return NearbyTransportKind.LAN_WIFI

        val bleKind = if (bleL2capPsm > 0) NearbyTransportKind.BLE_L2CAP else NearbyTransportKind.BLE_GATT

        // 2. Both BLE and Wi-Fi Direct detected -> apply hysteresis around 15m..22m boundary
        if (hasBle && hasWifiDirect) {
            val wasWifi = previousTransport == NearbyTransportKind.WIFI_DIRECT
            return if (wasWifi) {
                if (bleMeters <= WIFI_DOWNGRADE_TO_BT_METERS && bleBars >= 2) bleKind
                else NearbyTransportKind.WIFI_DIRECT
            } else {
                if (bleMeters > BT_UPGRADE_TO_WIFI_METERS || bleBars <= 1) NearbyTransportKind.WIFI_DIRECT
                else bleKind
            }
        }

        // 3. Single available radio
        if (hasBle) return bleKind
        if (hasWifiDirect) return NearbyTransportKind.WIFI_DIRECT
        return bleKind
    }
}

/**
 * EWMA-smoothed BLE RSSI -> distance (meters) estimator to prevent jittery jumping on ProximityField.
 */
class RssiDistanceEstimator(
    private val alpha: Double = 0.25,
    private val defaultTxPowerDbm: Int = -59,
    private val pathLossExponent: Double = 2.4
) {
    private val smoothedRssi = mutableMapOf<String, Double>()

    @Synchronized
    fun update(peerKey: String, rawRssi: Int, txPowerDbm: Int = defaultTxPowerDbm): Pair<Float, Int> {
        val clampedRssi = rawRssi.coerceIn(-105, -25).toDouble()
        val prev = smoothedRssi[peerKey]
        val filtered = if (prev == null) clampedRssi else (alpha * clampedRssi + (1.0 - alpha) * prev)
        smoothedRssi[peerKey] = filtered

        val refTx = if (txPowerDbm in -90..-30) txPowerDbm.toDouble() else defaultTxPowerDbm.toDouble()
        val ratio = (refTx - filtered) / (10.0 * pathLossExponent)
        val meters = 10.0.pow(ratio).toFloat().coerceIn(1.5f, 48.0f)

        val bars = when {
            filtered >= -66.0 -> 3
            filtered >= -80.0 -> 2
            else -> 1
        }
        return Pair(meters, bars)
    }

    @Synchronized
    fun prune(activeKeys: Set<String>) {
        smoothedRssi.keys.retainAll(activeKeys)
    }
}

/**
 * Lightweight Token-Bucket Rate Limiter (Anti-DoS / Battery-Exhaustion Guard).
 * Drops spoofed/flooded BLE radio frames in < 1 microsecond before touching Crypto or DB.
 */
class TokenBucketRateLimiter(
    private val capacity: Double = 14.0,
    private val refillPerSecond: Double = 8.0
) {
    private var tokens = capacity
    private var lastRefillNs = System.nanoTime()

    @Synchronized
    fun tryAcquire(cost: Double = 1.0): Boolean {
        val now = System.nanoTime()
        val elapsedSec = (now - lastRefillNs) / 1_000_000_000.0
        if (elapsedSec > 0.0) {
            tokens = minOf(capacity, tokens + elapsedSec * refillPerSecond)
            lastRefillNs = now
        }
        return if (tokens >= cost) {
            tokens -= cost
            true
        } else {
            false
        }
    }
}
