package io.github.jqssun.airplay.discovery

import android.content.SharedPreferences
import androidx.core.content.edit
import io.github.jqssun.airplay.Prefs
import java.security.SecureRandom
import java.util.Locale

/**
 * Generates and persists a LiteCast-exclusive Locally Administered Unicast MAC (LAA: bit1=1, bit0=0)
 * so AirPlay's `deviceid` and `_raop._tcp` hwAddr prefix never collide with a TV's built-in AirPlay
 * receiver (which on Android 5.x/API 22 shares the same real `wlan0`/`eth0` hardware MAC).
 */
internal object AirPlayIdentity {

    private val FALLBACK_LAA_MAC = byteArrayOf(
        0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(),
        0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte(),
    )

    fun isLocallyAdministeredUnicast(mac: ByteArray?): Boolean =
        mac != null && mac.size == 6 && ((mac[0].toInt() and 0x03) == 0x02)

    fun isUsableIdentityMac(mac: ByteArray?): Boolean =
        isLocallyAdministeredUnicast(mac) &&
            mac!!.any { it != 0.toByte() } &&
            !(mac[0] == 0x02.toByte() && mac.drop(1).all { it == 0.toByte() })

    /** Random locally-administered unicast MAC in the AAI SLAP quadrant (low nibble 0xA => bit1=1, bit0=0). */
    fun randomLaaMac(random: SecureRandom = SecureRandom()): ByteArray {
        val mac = ByteArray(6).also { random.nextBytes(it) }
        mac[0] = ((mac[0].toInt() and 0xF0) or 0x0A).toByte()
        return mac
    }

    fun loadOrCreateMac(prefs: SharedPreferences, random: SecureRandom = SecureRandom()): ByteArray {
        macFromString(prefs.getString(Prefs.FALLBACK_MAC_ADDRESS, null))
            ?.takeIf { isUsableIdentityMac(it) }
            ?.let { return it }

        repeat(10) {
            val mac = randomLaaMac(random)
            if (isUsableIdentityMac(mac)) {
                prefs.edit { putString(Prefs.FALLBACK_MAC_ADDRESS, macToString(mac)) }
                return mac
            }
        }
        val fallback = FALLBACK_LAA_MAC.copyOf()
        prefs.edit { putString(Prefs.FALLBACK_MAC_ADDRESS, macToString(fallback)) }
        return fallback
    }

    fun macToString(mac: ByteArray): String =
        mac.joinToString(":") { "%02x".format(Locale.ROOT, it) }

    fun formatDeviceId(mac: ByteArray): String =
        mac.joinToString(":") { "%02X".format(Locale.ROOT, it) }

    fun macFromString(s: String?): ByteArray? {
        if (s.isNullOrBlank()) return null
        val parts = s.split(":")
        if (parts.size != 6) return null
        return try {
            parts.map { part ->
                val v = part.toInt(16)
                if (v !in 0..0xFF) return null
                v.toByte()
            }.toByteArray()
        } catch (_: Exception) {
            null
        }
    }
}

enum class AirPlayDiscoveryState {
    STOPPED,
    NO_NETWORK,
    REGISTERING,
    READY,
    FAILED,
}

/**
 * Pure state machine tracking AirPlay mDNS registration readiness for a single server generation.
 * Never reports [AirPlayDiscoveryState.READY] unless a valid LAN IP exists and every required
 * mDNS service type (at minimum `_airplay._tcp`, plus `_raop._tcp` when enabled) has succeeded.
 */
internal class AirPlayMdnsTracker {
    private var generation = 0L
    private var requiredTypes: Set<String> = emptySet()
    private val registeredTypes = mutableSetOf<String>()
    private val failedTypes = mutableSetOf<String>()
    private var hasValidIp = false

    var state: AirPlayDiscoveryState = AirPlayDiscoveryState.STOPPED
        private set

    fun resetStopped(): AirPlayDiscoveryState {
        generation++
        requiredTypes = emptySet()
        registeredTypes.clear()
        failedTypes.clear()
        hasValidIp = false
        state = AirPlayDiscoveryState.STOPPED
        return state
    }

    fun onNoNetwork(): AirPlayDiscoveryState {
        generation++
        registeredTypes.clear()
        failedTypes.clear()
        hasValidIp = false
        state = AirPlayDiscoveryState.NO_NETWORK
        return state
    }

    fun beginRegistration(required: Set<String>): Long {
        generation++
        requiredTypes = required.toSet()
        registeredTypes.clear()
        failedTypes.clear()
        hasValidIp = true
        state = if (requiredTypes.isEmpty()) AirPlayDiscoveryState.FAILED else AirPlayDiscoveryState.REGISTERING
        return generation
    }

    fun onRegistered(gen: Long, serviceType: String): AirPlayDiscoveryState? {
        if (gen != generation || !hasValidIp) return null
        registeredTypes.add(serviceType)
        failedTypes.remove(serviceType)
        state = computeState()
        return state
    }

    fun onFailed(gen: Long, serviceType: String): AirPlayDiscoveryState? {
        if (gen != generation || !hasValidIp) return null
        registeredTypes.remove(serviceType)
        failedTypes.add(serviceType)
        state = computeState()
        return state
    }

    fun currentGeneration(): Long = generation

    private fun computeState(): AirPlayDiscoveryState = when {
        !hasValidIp -> AirPlayDiscoveryState.NO_NETWORK
        failedTypes.isNotEmpty() -> AirPlayDiscoveryState.FAILED
        requiredTypes.isNotEmpty() && registeredTypes.containsAll(requiredTypes) -> AirPlayDiscoveryState.READY
        else -> AirPlayDiscoveryState.REGISTERING
    }
}
