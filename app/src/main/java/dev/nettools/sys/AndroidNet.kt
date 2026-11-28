package dev.nettools.sys

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import dev.nettools.core.SocketBinder

/** Android-specific plumbing: per-Network routing, multicast/Wi-Fi locks, route dump. */
class AndroidNet(private val ctx: Context) {
    private val cm = ctx.getSystemService(ConnectivityManager::class.java)
    private val wifi = ctx.applicationContext.getSystemService(WifiManager::class.java)
    private val power = ctx.getSystemService(PowerManager::class.java)

    @Suppress("DEPRECATION")
    fun networks(): List<Network> = cm.allNetworks.toList()

    fun networkFor(iface: String?): Network? =
        if (iface.isNullOrBlank()) null
        else networks().firstOrNull { cm.getLinkProperties(it)?.interfaceName == iface }

    /**
     * Pins sockets to the Android Network owning [iface]. Without this, when Wi-Fi has
     * no internet Android sends unicast via cellular even if the target is on the LAN.
     */
    fun binderFor(iface: String?): SocketBinder? {
        val net = networkFor(iface) ?: return null
        return { ch -> net.bindSocket(ch.socket()) }
    }

    private var mcLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var cpuLock: PowerManager.WakeLock? = null

    /**
     * Multicast lock: without it most Wi-Fi drivers filter multicast frames in hardware.
     * Low-latency Wi-Fi lock disables power-save (big jitter win: PS-Poll/DTIM adds 100ms+).
     */
    @SuppressLint("WakelockTimeout")
    @Suppress("DEPRECATION")
    fun acquireLocks() {
        if (mcLock == null) mcLock = wifi.createMulticastLock("nettools-mc").apply { setReferenceCounted(false); acquire() }
        if (wifiLock == null) {
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wifi.createWifiLock(mode, "nettools-ll").apply { setReferenceCounted(false); acquire() }
        }
        if (cpuLock == null) cpuLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nettools:hammer").apply { setReferenceCounted(false); acquire() }
    }

    fun releaseLocks() {
        mcLock?.release(); mcLock = null
        wifiLock?.release(); wifiLock = null
        cpuLock?.release(); cpuLock = null
    }

    /** Routes, addresses and DNS from ConnectivityService (works without root). */
    fun describeNetworks(): String = buildString {
        val active = cm.activeNetwork
        for (n in networks()) {
            val lp = cm.getLinkProperties(n) ?: continue
            val caps = cm.getNetworkCapabilities(n)
            val transport = when {
                caps == null -> "?"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                else -> "other"
            }
            val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            appendLine("■ ${lp.interfaceName} [$transport]${if (n == active) " (default)" else ""}${if (validated) " validated" else ""}")
            if (Build.VERSION.SDK_INT >= 29) appendLine("  mtu ${lp.mtu}")
            lp.linkAddresses.forEach { appendLine("  addr ${it.address.hostAddress}/${it.prefixLength}") }
            lp.routes.forEach { r ->
                val gw = r.gateway?.hostAddress?.takeUnless { it == "0.0.0.0" || it == "::" }
                appendLine("  route ${r.destination}${gw?.let { " via $it" } ?: ""} dev ${r.`interface`}")
            }
            if (lp.dnsServers.isNotEmpty()) appendLine("  dns ${lp.dnsServers.joinToString { it.hostAddress ?: "" }}")
            lp.domains?.let { appendLine("  search $it") }
            appendLine()
        }
    }
}
