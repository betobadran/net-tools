package dev.nettools.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.nettools.core.HammerReceiver
import dev.nettools.core.HammerSender
import dev.nettools.core.NetUtils
import dev.nettools.core.PingParser
import dev.nettools.core.ReceiverConfig
import dev.nettools.core.SenderConfig
import dev.nettools.core.StreamStats
import dev.nettools.core.TunnelSpec
import dev.nettools.core.TunnelType
import dev.nettools.core.VxlanOptions
import dev.nettools.sys.AndroidNet
import dev.nettools.sys.IcmpPinger
import dev.nettools.sys.Shell
import dev.nettools.sys.Traceroute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.Inet6Address
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Rolling log shown on each screen. */
class LogBuffer(private val max: Int = 400) {
    val lines = mutableStateListOf<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    fun add(s: String) {
        val line = "${fmt.format(Date())}  $s"
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) push(line)
        else android.os.Handler(android.os.Looper.getMainLooper()).post { push(line) }
    }
    private fun push(l: String) { lines.add(l); while (lines.size > max) lines.removeAt(0) }
    fun clear() = lines.clear()
    fun text() = lines.joinToString("\n")
}

data class StreamRow(val snap: StreamStats.Snapshot, val pps: Double, val mbps: Double)
data class RawRow(val key: String, val packets: Long, val pps: Double, val mbps: Double, val maxGapUs: Double)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    val net = AndroidNet(app)

    // ---------------- Hammer TX ----------------
    var txTarget by mutableStateOf("239.1.1.1")
    var txPort by mutableStateOf("5000")
    var txIface by mutableStateOf("")
    var txTtl by mutableStateOf("8")
    var txDscp by mutableStateOf("0")
    var txPps by mutableStateOf("1000")
    var txBurst by mutableStateOf("1")
    var txSize by mutableStateOf("256")
    var txCount by mutableStateOf("0")
    var txStream by mutableStateOf("1")
    var txLoop by mutableStateOf(false)
    var txVxlan by mutableStateOf(false)
    var txVtep by mutableStateOf("")
    var txVtepPort by mutableStateOf("4789")
    var txVni by mutableStateOf("100")
    var txInnerSrc by mutableStateOf("10.0.0.10")
    var txRunning by mutableStateOf(false); private set
    var txStatus by mutableStateOf(""); private set
    val txLog = LogBuffer()
    private var sender: HammerSender? = null

    fun startTx() {
        if (sender?.isRunning == true) return
        val cfg = runCatching {
            SenderConfig(
                target = txTarget.trim(), port = txPort.toInt(), iface = txIface.trim().ifBlank { null },
                ttl = txTtl.toInt(), dscp = txDscp.toInt(), loopback = txLoop,
                pps = txPps.toLong(), burst = txBurst.toInt(), payloadSize = txSize.toInt(),
                count = txCount.toLong(), streamId = txStream.toInt(),
                vxlan = if (txVxlan) VxlanOptions(txVtep.trim(), txVtepPort.toInt(), txVni.toInt(), txInnerSrc.trim()) else null,
            )
        }.getOrElse { txLog.add("invalid config: ${it.message}"); return }
        net.acquireLocks()
        val s = HammerSender(cfg, net.binderFor(cfg.iface), txLog::add)
        sender = s
        s.start()
        txRunning = true
        viewModelScope.launch {
            var lastSent = 0L; var lastBytes = 0L; var lastT = System.nanoTime()
            while (isActive && s.isRunning) {
                delay(500)
                val now = System.nanoTime(); val dt = (now - lastT) / 1e9
                val sent = s.stats.sent.get(); val bytes = s.stats.bytes.get()
                txStatus = "sent %,d  |  %,.0f pps  |  %.2f Mbps  |  errors %,d%s".format(
                    sent, (sent - lastSent) / dt, (bytes - lastBytes) * 8 / dt / 1e6, s.stats.errors.get(),
                    s.stats.lastError?.let { "\nlast error: $it" } ?: "")
                lastSent = sent; lastBytes = bytes; lastT = now
            }
            txRunning = false
            if (rxRunning.not()) net.releaseLocks()
        }
    }

    fun stopTx() { viewModelScope.launch(Dispatchers.IO) { sender?.stop() } }

    // ---------------- Hammer RX ----------------
    var rxGroups by mutableStateOf("239.1.1.1")
    var rxPort by mutableStateOf("5000")
    var rxSource by mutableStateOf("")
    var rxIface by mutableStateOf("")
    var rxBusy by mutableStateOf(false)
    var rxVxlan by mutableStateOf(false)
    var rxVxlanPort by mutableStateOf("4789")
    var rxVni by mutableStateOf("")
    var rxUnderlay by mutableStateOf("")
    var rxRunning by mutableStateOf(false); private set
    val rxRows = mutableStateListOf<StreamRow>()
    val rxRaw = mutableStateListOf<RawRow>()
    val rxLog = LogBuffer()
    private var receiver: HammerReceiver? = null

    fun startRx() {
        if (receiver?.isRunning == true) return
        val cfg = runCatching {
            ReceiverConfig(
                groups = rxGroups.split(',', ' ', ';').map { it.trim() }.filter { it.isNotEmpty() },
                port = rxPort.toInt(), source = rxSource.trim().ifBlank { null },
                iface = rxIface.trim().ifBlank { null }, busyPoll = rxBusy,
                vxlanPort = if (rxVxlan) rxVxlanPort.toInt() else null,
                vniFilter = if (rxVxlan) rxVni.trim().toIntOrNull() else null,
                underlayGroup = if (rxVxlan) rxUnderlay.trim().ifBlank { null } else null,
            )
        }.getOrElse { rxLog.add("invalid config: ${it.message}"); return }
        if (cfg.groups.isEmpty() && cfg.vxlanPort == null) { rxLog.add("no group"); return }
        net.acquireLocks()
        val r = HammerReceiver(cfg, net.binderFor(cfg.iface), rxLog::add)
        receiver = r
        r.start()
        rxRunning = true
        viewModelScope.launch {
            val prev = HashMap<String, Pair<Long, Long>>()
            var lastT = System.nanoTime()
            while (isActive && r.isRunning) {
                delay(500)
                val now = System.nanoTime(); val dt = (now - lastT) / 1e9; lastT = now
                val rows = r.streams.values.map { it.snapshot() }.sortedBy { it.key }.map { s ->
                    val (p0, b0) = prev[s.key] ?: (s.received to s.bytes)
                    prev[s.key] = s.received to s.bytes
                    StreamRow(s, (s.received - p0) / dt, (s.bytes - b0) * 8 / dt / 1e6)
                }
                val raws = r.raw.entries.sortedBy { it.key }.map { (k, v) ->
                    val (n, b, gap) = v.snapshot()
                    val (p0, b0) = prev["raw:$k"] ?: (n to b)
                    prev["raw:$k"] = n to b
                    RawRow(k, n, (n - p0) / dt, (b - b0) * 8 / dt / 1e6, gap / 1e3)
                }
                rxRows.clear(); rxRows.addAll(rows)
                rxRaw.clear(); rxRaw.addAll(raws)
            }
            rxRunning = false
            if (!txRunning) net.releaseLocks()
        }
    }

    fun stopRx() { viewModelScope.launch(Dispatchers.IO) { receiver?.stop() } }
    fun resetRx() { receiver?.reset(); rxRows.clear(); rxRaw.clear() }

    // ---------------- Ping ----------------
    var pingHost by mutableStateOf("8.8.8.8")
    var pingCount by mutableStateOf("10")
    var pingInterval by mutableStateOf("200")
    var pingSize by mutableStateOf("56")
    var pingTtl by mutableStateOf("64")
    var pingDscp by mutableStateOf("0")
    var pingRunning by mutableStateOf(false); private set
    val pingLog = LogBuffer()
    private var pingJob: Job? = null

    fun startPing() {
        if (pingJob?.isActive == true) return
        pingJob = viewModelScope.launch(Dispatchers.IO) {
            pingRunning = true
            try {
                val addr = InetAddress.getByName(pingHost.trim())
                val count = pingCount.toIntOrNull() ?: 10
                val interval = (pingInterval.toLongOrNull() ?: 1000).coerceAtLeast(10)
                pingLog.add("PING ${pingHost.trim()} (${addr.hostAddress}) ${pingSize}B ttl=$pingTtl")
                val rtts = ArrayList<Double>()
                var sent = 0
                IcmpPinger(addr, pingTtl.toInt(), (pingDscp.toIntOrNull() ?: 0) shl 2).use { p ->
                    var seq = 1
                    while (isActive && (count <= 0 || seq <= count)) {
                        val t0 = System.nanoTime()
                        sent++
                        when (val r = p.ping(seq, pingSize.toInt(), 1000)) {
                            is IcmpPinger.Result.Reply -> { rtts += r.rttMs; pingLog.add("%d bytes from %s: seq=%d time=%.3f ms".format(r.bytes, r.from, r.seq, r.rttMs)) }
                            is IcmpPinger.Result.Timeout -> pingLog.add("seq=${r.seq} timeout")
                            is IcmpPinger.Result.Error -> pingLog.add("seq=${r.seq} error: ${r.msg}")
                        }
                        seq++
                        val wait = interval - (System.nanoTime() - t0) / 1_000_000
                        if (wait > 0) delay(wait)
                    }
                }
                val loss = if (sent == 0) 0.0 else (sent - rtts.size) * 100.0 / sent
                if (rtts.isNotEmpty()) {
                    val avg = rtts.average()
                    val mdev = kotlin.math.sqrt(rtts.sumOf { (it - avg) * (it - avg) } / rtts.size)
                    val sorted = rtts.sorted()
                    val p99 = sorted[((sorted.size - 1) * 0.99).toInt()]
                    pingLog.add("--- %d sent, %d received, %.1f%% loss\nrtt min/avg/max/mdev/p99 = %.3f/%.3f/%.3f/%.3f/%.3f ms"
                        .format(sent, rtts.size, loss, sorted.first(), avg, sorted.last(), mdev, p99))
                } else pingLog.add("--- $sent sent, 0 received, 100% loss")
            } catch (e: Exception) {
                pingLog.add("error: $e")
            } finally { pingRunning = false }
        }
    }

    fun stopPing() { pingJob?.cancel() }

    // ---------------- Traceroute ----------------
    var traceHost by mutableStateOf("8.8.8.8")
    var traceMaxHops by mutableStateOf("30")
    var traceTimeout by mutableStateOf("2")
    var traceRunning by mutableStateOf(false); private set
    val traceLog = LogBuffer()
    private var traceJob: Job? = null

    fun startTrace() {
        if (traceJob?.isActive == true) return
        traceJob = viewModelScope.launch(Dispatchers.IO) {
            traceRunning = true
            try {
                val addr = InetAddress.getByName(traceHost.trim())
                val v6 = addr is Inet6Address
                val host = addr.hostAddress!!
                val max = traceMaxHops.toIntOrNull()?.coerceIn(1, 64) ?: 30
                val to = traceTimeout.toIntOrNull()?.coerceIn(1, 10) ?: 2
                traceLog.add("traceroute to ${traceHost.trim()} ($host), $max hops max")
                var ttl = 1
                val batch = 8
                outer@ while (ttl <= max && isActive) {
                    val hops = (ttl until minOf(ttl + batch, max + 1)).map { t ->
                        async { Traceroute.probe(host, t, to, v6) }
                    }.awaitAll()
                    for (h in hops) {
                        val line = when (val p = h.probe) {
                            is PingParser.Probe.Reply -> "%2d  %s  %s ms  (destination)".format(h.ttl, p.from, p.rttMs?.let { "%.3f".format(it) } ?: "?")
                            is PingParser.Probe.TimeExceeded -> "%2d  %s  ~%.1f ms".format(h.ttl, p.from, h.elapsedMs)
                            is PingParser.Probe.Unreachable -> "%2d  %s  !%s".format(h.ttl, p.from, p.reason)
                            PingParser.Probe.Timeout -> "%2d  *".format(h.ttl)
                        }
                        traceLog.add(line)
                        if (h.probe is PingParser.Probe.Reply || h.probe is PingParser.Probe.Unreachable) break@outer
                    }
                    ttl += batch
                }
                traceLog.add("done (intermediate-hop times are process-level approximations)")
            } catch (e: Exception) {
                traceLog.add("error: $e")
            } finally { traceRunning = false }
        }
    }

    fun stopTrace() { traceJob?.cancel() }

    // ---------------- Routes / interfaces / shell ----------------
    var routesText by mutableStateOf("")
    var useRoot by mutableStateOf(false)
    var shellCmd by mutableStateOf("ip -s link")
    val shellLog = LogBuffer()

    fun refreshRoutes() {
        viewModelScope.launch(Dispatchers.IO) {
            val sb = StringBuilder()
            sb.appendLine("== Android networks (ConnectivityService) ==")
            sb.append(net.describeNetworks())
            sb.appendLine("== Interfaces ==")
            NetUtils.interfaces().forEach { i ->
                sb.appendLine("${i.name}  ${if (i.up) "UP" else "DOWN"}  mtu ${i.mtu}${if (i.multicast) " MULTICAST" else ""}${i.mac?.let { "  $it" } ?: ""}")
                i.addrs.forEach { sb.appendLine("    $it") }
            }
            sb.appendLine()
            sb.appendLine("== ip rule / ip route (${if (useRoot) "root" else "app"}) ==")
            for (c in listOf("ip rule show", "ip route show table all", "ip -6 route show table all", "ip maddr show")) {
                val r = Shell.run(c, useRoot)
                sb.appendLine("$ $c").appendLine(r.out.trim().ifEmpty { "(exit ${r.exit})" }).appendLine()
            }
            routesText = sb.toString()
        }
    }

    fun runShell() {
        val cmd = shellCmd
        viewModelScope.launch(Dispatchers.IO) {
            shellLog.add("${if (useRoot) "#" else "$"} $cmd")
            val r = Shell.run(cmd, useRoot, 30)
            shellLog.add(r.out.trimEnd().ifEmpty { "(exit ${r.exit})" })
        }
    }

    // ---------------- Tunnels ----------------
    var tunType by mutableStateOf(TunnelType.VXLAN)
    var tunName by mutableStateOf("vx100")
    var tunLocal by mutableStateOf("")
    var tunRemote by mutableStateOf("")
    var tunDev by mutableStateOf("wlan0")
    var tunVni by mutableStateOf("100")
    var tunDstPort by mutableStateOf("4789")
    var tunGroup by mutableStateOf("")
    var tunTtl by mutableStateOf("64")
    var tunKey by mutableStateOf("")
    var tunMtu by mutableStateOf("1450")
    var tunAddr by mutableStateOf("10.200.0.2/24")
    var tunRoutes by mutableStateOf("")
    var tunRule by mutableStateOf(true)
    val tunLog = LogBuffer()

    fun tunnelSpec(): TunnelSpec = TunnelSpec(
        type = tunType, name = tunName.trim(), local = tunLocal.trim(), remote = tunRemote.trim(),
        underlayDev = tunDev.trim(), vni = tunVni.toIntOrNull() ?: 0, dstPort = tunDstPort.toIntOrNull() ?: 4789,
        group = tunGroup.trim(), ttl = tunTtl.toIntOrNull() ?: 64, greKey = tunKey.trim(),
        mtu = tunMtu.toIntOrNull() ?: 0, address = tunAddr.trim(),
        routes = tunRoutes.split(',', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() },
        policyRule = tunRule,
    )

    fun fillLocalFromDev() {
        val nif = NetUtils.interfaces().firstOrNull { it.name == tunDev.trim() } ?: return
        nif.addrs.firstOrNull { !it.contains(':') }?.let { tunLocal = it.substringBefore('/') }
    }

    fun tunnelUp() = runTunnel(up = true)
    fun tunnelDown() = runTunnel(up = false)

    private fun runTunnel(up: Boolean) {
        val spec = tunnelSpec()
        val errs = if (up) spec.validate() else emptyList()
        if (errs.isNotEmpty()) { errs.forEach { tunLog.add("✗ $it") }; return }
        viewModelScope.launch(Dispatchers.IO) {
            if (!Shell.hasRoot()) {
                tunLog.add("root (su) not available — kernel tunnels need CAP_NET_ADMIN.")
                tunLog.add("Tip: without root use the Hammer's userspace VXLAN mode.")
                return@launch
            }
            for (c in if (up) spec.upCommands() else spec.downCommands()) {
                val r = Shell.run(c, root = true)
                tunLog.add("${if (r.ok) "✓" else "✗"} $c${if (r.out.isNotBlank()) "\n   " + r.out.trim() else ""}")
                if (!r.ok && up && c.startsWith("ip link add")) break
            }
            val show = Shell.run("ip -d link show ${spec.name}; ip addr show ${spec.name}", root = true)
            tunLog.add(show.out.trim())
        }
    }

    fun ifaceNames(): List<String> = NetUtils.interfaces().filter { it.up }.map { it.name }

    override fun onCleared() {
        sender?.stop(); receiver?.stop(); net.releaseLocks()
    }
}
