package io.github.jqssun.airplay.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log

data class MdnsService(val name: String, val type: String, val port: Int, val txt: Map<String, String>)

class NsdServiceManager(private val ctx: Context) {

    interface Listener {
        fun onRegisterBegin(service: MdnsService) {}
        fun onRegistered(service: MdnsService, registeredName: String) {}
        fun onRegisterFailed(service: MdnsService, errorCode: Int, error: Throwable? = null) {}
        fun onUnregistered(service: MdnsService) {}
    }

    private val nsdManager by lazy {
        checkNotNull(ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager) { "NSD unavailable" }
    }
    private val lock = Any()
    private var multicastLock: WifiManager.MulticastLock? = null
    // Value is true once onServiceRegistered has fired so release() only unregisters active listeners.
    private val registrations = LinkedHashMap<NsdManager.RegistrationListener, Boolean>()
    private var released = false

    fun acquireMulticastLock(): Boolean {
        return runCatching {
            val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return false
            val existing = multicastLock
            if (existing != null && existing.isHeld) return true
            multicastLock = wifi.createMulticastLock("airplay_mdns").apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock?.isHeld == true
        }.onFailure {
            Log.w(TAG, "Multicast lock unavailable", it)
        }.getOrDefault(false)
    }

    fun register(services: List<MdnsService>, callback: Listener? = null) {
        services.forEach { _register(it, callback) }
    }

    private fun _register(s: MdnsService, callback: Listener?) {
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(regInfo: NsdServiceInfo) {
                val shouldUnregister = synchronized(lock) {
                    if (released) {
                        registrations.remove(this)
                        true
                    } else {
                        registrations[this] = true
                        false
                    }
                }
                if (shouldUnregister) {
                    try { nsdManager.unregisterService(this) } catch (_: Exception) {}
                    return
                }
                val registeredName = regInfo.serviceName ?: s.name
                Log.i(TAG, "${s.type} registered: $registeredName (port=${s.port})")
                callback?.onRegistered(s, registeredName)
            }

            override fun onRegistrationFailed(regInfo: NsdServiceInfo, code: Int) {
                val wasReleased = synchronized(lock) {
                    registrations.remove(this)
                    released
                }
                Log.e(TAG, "${s.type} registration failed: ${errorName(code)} ($code)")
                if (!wasReleased) {
                    callback?.onRegisterFailed(s, code, null)
                }
            }

            override fun onServiceUnregistered(regInfo: NsdServiceInfo) {
                synchronized(lock) { registrations.remove(this) }
                Log.i(TAG, "${s.type} unregistered")
                callback?.onUnregistered(s)
            }

            override fun onUnregistrationFailed(regInfo: NsdServiceInfo, code: Int) {
                synchronized(lock) { registrations.remove(this) }
                Log.e(TAG, "${s.type} unregister failed: ${errorName(code)} ($code)")
            }
        }
        synchronized(lock) {
            if (released) return
            registrations[listener] = false
        }
        callback?.onRegisterBegin(s)
        try {
            val info = NsdServiceInfo().apply {
                serviceName = s.name
                serviceType = s.type
                port = s.port
                s.txt.forEach { (k, v) -> setAttribute(k, v) }
            }
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            val wasReleased = synchronized(lock) {
                registrations.remove(listener)
                released
            }
            Log.e(TAG, "${s.type} registerService threw", e)
            if (!wasReleased) {
                callback?.onRegisterFailed(s, -1, e)
            }
        }
    }

    fun release() {
        val toUnregister = synchronized(lock) {
            released = true
            registrations.entries.filter { it.value }.map { it.key }.also {
                registrations.clear()
            }
        }
        toUnregister.forEach {
            try { nsdManager.unregisterService(it) } catch (_: Exception) {}
        }
        runCatching { multicastLock?.takeIf { it.isHeld }?.release() }
        multicastLock = null
    }

    companion object {
        private const val TAG = "NsdServiceManager"

        fun errorName(code: Int): String = when (code) {
            NsdManager.FAILURE_INTERNAL_ERROR -> "FAILURE_INTERNAL_ERROR"
            NsdManager.FAILURE_ALREADY_ACTIVE -> "FAILURE_ALREADY_ACTIVE"
            NsdManager.FAILURE_MAX_LIMIT -> "FAILURE_MAX_LIMIT"
            else -> "ERROR_$code"
        }
    }
}
