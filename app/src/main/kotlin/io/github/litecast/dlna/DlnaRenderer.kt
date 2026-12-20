/*
 * Copyright (C) 2026 小狗便利店投屏 contributors
 * Copyright (C) 2026 LiteCast contributors
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * DLNA MediaRenderer: binds the UPnP HTTP/SSDP endpoints to the current Wi-Fi/Ethernet address
 * (re-binding when the network changes, as puppy-store-cast's ReceiverService does) and answers
 * RenderingControl / ConnectionManager. AVTransport lives in [AvTransport]; playback is delegated
 * to the shared URL player owned by the service.
 */

package io.github.litecast.dlna

import android.os.Build
import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

class DlnaRenderer internal constructor(
    private val context: Context,
    host: AvTransport.Host,
    private val log: (String) -> Unit,
    private val findLan: DlnaRenderer.() -> Lan?,
    private val openHttp: (InetAddress, Int, Dlna.Controller) -> HttpServer,
    private val openSsdp: (InetAddress, String) -> SsdpServer,
) : Dlna.Controller {

    constructor(
        context: Context,
        uuid: String,
        friendlyName: () -> String,
        version: String,
        host: AvTransport.Host,
        log: (String) -> Unit,
    ) : this(
        context, host, log, { selectLan() },
        { ip, port, controller -> HttpServer(ip, port, uuid, friendlyName, version, controller, log) },
        { ip, url -> SsdpServer(ip, uuid, url, log) },
    )

    enum class Status { STOPPED, STARTING, READY, ERROR }

    private val main = Handler(Looper.getMainLooper())
    private val network = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger()
    private val stateLock = Any()
    private val refreshTask = Runnable { refreshNetwork() }
    private var retryTask: Runnable? = null
    private var retryCount = 0
    private var readySince = 0L
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var multicastLock: WifiManager.MulticastLock? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var http: HttpServer? = null
    @Volatile private var ssdp: SsdpServer? = null
    @Volatile private var started = false

    // A new Wi-Fi or Ethernet network can reuse the old IPv4 address.
    internal data class Lan(val network: Network, val ip: InetAddress)
    @Volatile private var currentLan: Lan? = null
    val address: String get() = currentLan?.ip?.hostAddress.orEmpty()
    @Volatile var status: Status = Status.STOPPED
        private set
    var onStatusChanged: ((Status) -> Unit)? = null

    internal data class Description(val loadId: Long, val mediaUri: String, val tags: DlnaTrackMetadata)
    private val _description = MutableStateFlow<Description?>(null)
    internal val description = _description.asStateFlow()

    val transport = AvTransport(
        host = host,
        scheduler = object : AvTransport.Scheduler {
            override fun schedule(delayMs: Long, task: Runnable) { main.postDelayed(task, delayMs) }
            override fun cancel(task: Runnable) { main.removeCallbacks(task) }
        },
        clock = SystemClock::elapsedRealtime,
        log = log,
        onChanged = ::publishTransportChange,
    )

    private fun publishTransportChange() {
        http?.publish(Dlna.AV)
        // This existing notification runs under the transport lock, including same-URI metadata updates.
        _description.value = if (transport.active)
            Description(transport.currentLoadId(), transport.currentUri, transport.trackMetadata) else null
    }

    // ---------------------------------------------------------------- lifecycle

    @Synchronized fun start() {
        synchronized(stateLock) {
            if (started || network.isShutdown) return
            started = true
            setStatusLocked(Status.STARTING)
        }
        runCatching {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifi?.createMulticastLock("LiteCast.dlna")?.apply { setReferenceCounted(false); acquire() }
        }.onFailure { log("DLNA multicast lock failed: $it") }
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { main.postDelayed(refreshTask, 500) }
            override fun onLost(network: Network) { main.post(refreshTask) }
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) { main.post(refreshTask) }
        }
        callback = cb
        runCatching {
            connectivity.registerNetworkCallback(
                NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), cb
            )
        }.onFailure { log("DLNA network callback registration failed: $it") }
        main.post(refreshTask)
    }

    @Synchronized fun stop() {
        synchronized(stateLock) {
            if (!started) return
            started = false
            generation.incrementAndGet()
            resetRetriesLocked()
            currentLan = null
            setStatusLocked(Status.STOPPED)
        }
        main.removeCallbacks(refreshTask)
        transport.onInactive()
        callback?.let { runCatching { connectivity.unregisterNetworkCallback(it) }
            .onFailure { error -> log("DLNA network callback removal failed: $error") } }
        callback = null
        try { network.execute { closeServers() } } catch (e: RejectedExecutionException) { log("DLNA close failed: $e") }
        runCatching { multicastLock?.takeIf { it.isHeld }?.release() }.onFailure { log("DLNA multicast release failed: $it") }
        multicastLock = null
    }

    @Synchronized fun release() {
        stop()
        network.shutdown()
    }

    private fun setStatusLocked(value: Status) {
        if (status == value) return
        status = value
        log("DLNA service status=$value")
        main.post { onStatusChanged?.invoke(value) }
    }

    private fun resetRetriesLocked() {
        retryTask?.let(main::removeCallbacks)
        retryTask = null
        retryCount = 0
    }

    private fun failed(ticket: Int, reason: String) {
        synchronized(stateLock) {
            if (!started || ticket != generation.get()) return
            // Invalidate both listeners together. Only the first failure may enqueue a rebuild.
            val retryTicket = generation.incrementAndGet()
            network.execute { closeServers() }
            // A successful bind alone must not reset the budget for sockets that die immediately.
            if (status == Status.READY && SystemClock.elapsedRealtime() - readySince >= STABLE_MS) retryCount = 0
            setStatusLocked(Status.ERROR)
            if (retryCount >= MAX_RETRIES) {
                log("DLNA $reason; retry limit reached, waiting for a network change")
                return
            }
            val delay = 1_000L shl retryCount++
            retryTask = Runnable { refreshNetwork(retryTicket) }.also { main.postDelayed(it, delay) }
            log("DLNA $reason; retry $retryCount/$MAX_RETRIES in ${delay}ms")
        }
    }

    internal fun refreshNetwork() = refreshNetwork(null)

    private fun refreshNetwork(retryTicket: Int?) {
        if (!started) return
        val next = findLan()
        val ticket = synchronized(stateLock) {
            if (!started || (retryTicket != null && retryTicket != generation.get())) return
            if (next != currentLan) {
                resetRetriesLocked()
            } else if (next == null) {
                if (status == Status.ERROR) return
            } else if (retryTicket == null) {
                // Ignore duplicate network notifications during a bind or a scheduled backoff.
                if (status == Status.READY && (http?.isAlive != true || ssdp?.isAlive != true)) {
                    failed(generation.get(), "listener stopped")
                }
                return
            }
            retryTask = null
            currentLan = next
            setStatusLocked(if (next == null) Status.ERROR else Status.STARTING)
            generation.incrementAndGet()
        }
        try {
            network.execute {
                if (!started || ticket != generation.get()) return@execute
                closeServers()
                if (next == null) {
                    log("DLNA: no Wi-Fi or Ethernet address")
                    return@execute
                }
                var newHttp: HttpServer? = null
                var newSsdp: SsdpServer? = null
                try {
                    newHttp = try {
                        openHttp(next.ip, PREFERRED_PORT, this)
                    } catch (busy: java.io.IOException) {
                        log("DLNA port $PREFERRED_PORT unavailable: $busy")
                        openHttp(next.ip, 0, this)
                    }
                    newSsdp = openSsdp(next.ip, newHttp.base() + "/description.xml")
                    val commit = synchronized(stateLock) {
                        if (!started || ticket != generation.get()) false
                        else {
                            newHttp.start { failed(ticket, "HTTP listener stopped") }
                            newSsdp.start { failed(ticket, "SSDP listener stopped") }
                            http = newHttp
                            ssdp = newSsdp
                            readySince = SystemClock.elapsedRealtime()
                            setStatusLocked(Status.READY)
                            true
                        }
                    }
                    if (!commit) {
                        newSsdp.close(); newHttp.close(); return@execute
                    }
                    log("DLNA ready on ${newHttp.base()}" + if (newSsdp.isListening) "" else " (announce-only)")
                } catch (e: Exception) {
                    newSsdp?.close()
                    newHttp?.close()
                    failed(ticket, "start failed: $e")
                }
            }
        } catch (e: RejectedExecutionException) { log("DLNA network refresh failed: $e") }
    }

    private fun closeServers() {
        ssdp?.close(); ssdp = null
        http?.close(); http = null
    }

    private fun selectLan(): Lan? {
        val networks = connectivity.allNetworks.toMutableList()
        // activeNetwork needs Android 6.0; on 5.x the order of allNetworks has to do
        if (Build.VERSION.SDK_INT >= 23) connectivity.activeNetwork?.let { active -> networks.remove(active); networks.add(0, active) }
        for (n in networks) {
            val caps = connectivity.getNetworkCapabilities(n) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
            val links = connectivity.getLinkProperties(n) ?: continue
            for (link in links.linkAddresses) {
                val a = link.address
                if (a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) return Lan(n, a)
            }
        }
        return null
    }

    // ---------------------------------------------------------------- SOAP

    override fun action(service: String, action: String, args: Map<String, String>): Map<String, String> = when (service) {
        Dlna.CM -> connectionManager(action, args)
        Dlna.RC -> renderingControl(action, args)
        else -> transport.action(action, args)
    }

    override fun event(service: String): Map<String, String> = when (service) {
        Dlna.AV -> transport.eventValues()
        Dlna.RC -> Dlna.values("Volume", volume().toString(), "Mute", if (isMuted()) "1" else "0")
        else -> Dlna.values("SourceProtocolInfo", "", "SinkProtocolInfo", Dlna.PROTOCOLS, "CurrentConnectionIDs", "0")
    }

    private fun connectionManager(action: String, args: Map<String, String>): Map<String, String> = when (action) {
        "GetProtocolInfo" -> Dlna.values("Source", "", "Sink", Dlna.PROTOCOLS)
        "GetCurrentConnectionIDs" -> Dlna.values("ConnectionIDs", "0")
        "GetCurrentConnectionInfo" -> {
            if (args["ConnectionID"]?.trim() != "0") throw Dlna.Fault(706, "No such connection")
            Dlna.values("RcsID", "0", "AVTransportID", "0", "ProtocolInfo", "http-get:*:*:*", "PeerConnectionManager", "",
                "PeerConnectionID", "-1", "Direction", "Input", "Status", "OK")
        }
        else -> throw Dlna.Fault(401, "Invalid Action")
    }

    private fun renderingControl(action: String, args: Map<String, String>): Map<String, String> {
        when (action) {
            "GetVolume" -> return Dlna.values("CurrentVolume", volume().toString())
            "SetVolume" -> {
                val v = args["DesiredVolume"]?.trim()?.toIntOrNull()?.coerceIn(0, 100) ?: throw Dlna.Fault(402, "Invalid volume")
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(v * max / 100f), 0)
            }
            "GetMute" -> return Dlna.values("CurrentMute", if (isMuted()) "1" else "0")
            "SetMute" -> {
                val mute = args["DesiredMute"]?.trim()?.lowercase(Locale.ROOT)
                if (mute !in setOf("0", "1", "true", "false", "yes", "no")) throw Dlna.Fault(402, "Invalid mute value")
                val on = mute == "1" || mute == "true" || mute == "yes"
                if (Build.VERSION.SDK_INT >= 23) {
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (on) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0)
                } else {
                    muteByVolume(on)
                }
            }
            "ListPresets" -> return Dlna.values("CurrentPresetNameList", "FactoryDefaults")
            "SelectPreset" -> Unit
            else -> throw Dlna.Fault(401, "Invalid Action")
        }
        return emptyMap()
    }

    private fun volume(): Int {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        return if (max == 0) 0 else Math.round(100f * audio.getStreamVolume(AudioManager.STREAM_MUSIC) / max)
    }

    // Android 5.x has no ADJUST_MUTE, and setStreamMute stacks every call (two mutes need two
    // unmutes), so mute by turning the volume to 0 and back
    @Volatile private var volumeBeforeMute = -1

    private fun muteByVolume(on: Boolean) {
        val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (on && current > 0) {
            volumeBeforeMute = current
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        } else if (!on && current == 0) {
            val restore = volumeBeforeMute.takeIf { it > 0 } ?: (audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 2)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, restore, 0)
            volumeBeforeMute = -1
        }
    }

    private fun isMuted() = runCatching {
        if (Build.VERSION.SDK_INT >= 23) audio.isStreamMute(AudioManager.STREAM_MUSIC)
        else audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
    }.onFailure { log("DLNA GetMute failed: $it") }.getOrDefault(false)

    companion object {
        const val PREFERRED_PORT = 49595
        private const val MAX_RETRIES = 5
        private const val STABLE_MS = 60_000L
    }
}
