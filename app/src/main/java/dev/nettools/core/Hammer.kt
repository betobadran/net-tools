package dev.nettools.core

import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.StandardProtocolFamily
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Hook used on Android to pin a socket to a specific `Network` (Wi-Fi vs cellular...). */
typealias SocketBinder = (DatagramChannel) -> Unit

data class VxlanOptions(
    val remoteVtep: String,
    val vtepPort: Int = Vxlan.DEFAULT_PORT,
    val vni: Int,
    val innerSrcIp: String,
    val innerSrcMac: String = "02:00:00:00:00:01",
)

data class SenderConfig(
    val target: String,
    val port: Int,
    val iface: String? = null,
    val ttl: Int = 8,
    val dscp: Int = 0,
    val loopback: Boolean = false,
    val pps: Long = 1000,
    val burst: Int = 1,
    val payloadSize: Int = 256,
    val count: Long = 0,
    val streamId: Int = 1,
    val sndBuf: Int = 4 shl 20,
    val vxlan: VxlanOptions? = null,
)

class SenderStats {
    val sent = AtomicLong()
    val bytes = AtomicLong()
    val errors = AtomicLong()
    @Volatile var lastError: String? = null
}

/** Multicast / unicast UDP hammer. One dedicated thread, zero allocation in the hot loop. */
class HammerSender(
    private val cfg: SenderConfig,
    private val binder: SocketBinder? = null,
    private val log: (String) -> Unit = {},
) {
    val stats = SenderStats()
    @Volatile private var running = false
    private var thread: Thread? = null

    fun start() {
        check(!running)
        running = true
        thread = Thread(::run, "hammer-tx").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    fun stop() { running = false; thread?.join(2000); thread = null }

    val isRunning get() = running

    private fun run() {
        try {
            loop()
        } catch (t: Throwable) {
            stats.lastError = t.toString(); log("TX stopped: $t")
        } finally { running = false }
    }

    private fun loop() {
        val vx = cfg.vxlan
        val dest = InetAddress.getByName(vx?.remoteVtep ?: cfg.target)
        val destPort = vx?.vtepPort ?: cfg.port
        val family = if (dest is Inet6Address) StandardProtocolFamily.INET6 else StandardProtocolFamily.INET
        val nif = cfg.iface?.let { NetworkInterface.getByName(it) ?: error("interface $it not found") }

        DatagramChannel.open(family).use { ch ->
            binder?.invoke(ch)
            ch.setOption(StandardSocketOptions.SO_SNDBUF, cfg.sndBuf)
            if (cfg.dscp != 0) ch.setOption(StandardSocketOptions.IP_TOS, (cfg.dscp and 0x3F) shl 2)
            if (dest.isMulticastAddress) {
                ch.setOption(StandardSocketOptions.IP_MULTICAST_TTL, cfg.ttl)
                ch.setOption(StandardSocketOptions.IP_MULTICAST_LOOP, cfg.loopback)
                if (nif != null) ch.setOption(StandardSocketOptions.IP_MULTICAST_IF, nif)
            }
            ch.connect(InetSocketAddress(dest, destPort))

            val base: Int
            val total: Int
            val buf: ByteBuffer
            if (vx != null) {
                val group = InetAddress.getByName(cfg.target) as? Inet4Address
                    ?: error("VXLAN mode supports IPv4 inner traffic only")
                val src = InetAddress.getByName(vx.innerSrcIp) as Inet4Address
                val dstMac = if (group.isMulticastAddress) Vxlan.multicastMac(group) else Vxlan.parseMac("ff:ff:ff:ff:ff:ff")
                total = Vxlan.OVERHEAD + cfg.payloadSize
                buf = ByteBuffer.allocateDirect(total).order(ByteOrder.BIG_ENDIAN)
                Vxlan.writeHeaders(
                    buf,
                    Vxlan.InnerSpec(vx.vni, Vxlan.parseMac(vx.innerSrcMac), dstMac, src, group,
                        srcPort = 40000 + (cfg.streamId and 0xFFF), dstPort = cfg.port, ttl = cfg.ttl, tos = (cfg.dscp and 0x3F) shl 2),
                    cfg.payloadSize,
                )
                base = Vxlan.OVERHEAD
            } else {
                total = cfg.payloadSize
                buf = ByteBuffer.allocateDirect(total).order(ByteOrder.BIG_ENDIAN)
                base = 0
            }
            buf.position(base)
            HammerPacket.writeTemplate(buf, cfg.streamId, cfg.payloadSize)
            log("TX ${cfg.target}:${cfg.port} via ${dest.hostAddress}:$destPort " +
                (if (vx != null) "VXLAN vni=${vx.vni} " else "") +
                "pps=${if (cfg.pps <= 0) "max" else cfg.pps} burst=${cfg.burst} size=${cfg.payloadSize}B")

            val pacer = Pacer(cfg.pps, cfg.burst.coerceAtLeast(1))
            pacer.reset()
            var seq = 0L
            val limit = if (cfg.count <= 0) Long.MAX_VALUE else cfg.count
            while (running && seq < limit) {
                val n = pacer.awaitNext()
                var i = 0
                while (i < n && seq < limit) {
                    HammerPacket.stamp(buf, base, seq, EpochClock.nowNs())
                    buf.clear()
                    try {
                        ch.write(buf)
                        stats.sent.incrementAndGet()
                        stats.bytes.addAndGet(total.toLong())
                    } catch (e: IOException) {
                        // ENOBUFS / EAGAIN under overload: count and keep hammering
                        stats.errors.incrementAndGet()
                        stats.lastError = e.message
                    }
                    seq++; i++
                }
            }
            log("TX done: sent=${stats.sent.get()} errors=${stats.errors.get()}")
        }
    }
}

data class ReceiverConfig(
    val groups: List<String>,
    val port: Int,
    val source: String? = null,
    val iface: String? = null,
    val busyPoll: Boolean = false,
    val rcvBuf: Int = 8 shl 20,
    /** When set, listen for VXLAN on this UDP port and decapsulate. */
    val vxlanPort: Int? = null,
    val vniFilter: Int? = null,
    /** VXLAN underlay multicast group for BUM replication (e.g. 239.1.1.1), joined on the VTEP socket. */
    val underlayGroup: String? = null,
)

/** Joins one or many (S,G)/(*,G) and analyses every stream. */
class HammerReceiver(
    private val cfg: ReceiverConfig,
    private val binder: SocketBinder? = null,
    private val log: (String) -> Unit = {},
) {
    val streams = ConcurrentHashMap<String, StreamStats>()
    val raw = ConcurrentHashMap<String, RawStats>()
    @Volatile private var running = false
    private var thread: Thread? = null
    private var selector: Selector? = null

    fun start() {
        check(!running)
        running = true
        thread = Thread(::run, "hammer-rx").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    fun stop() {
        running = false
        selector?.wakeup()
        thread?.join(2000); thread = null
    }

    val isRunning get() = running

    fun reset() { streams.clear(); raw.clear() }

    private fun run() {
        val sel = Selector.open().also { selector = it }
        val channels = mutableListOf<DatagramChannel>()
        try {
            if (cfg.vxlanPort != null) openVxlan(sel, channels) else openDirect(sel, channels)
            val buf = ByteBuffer.allocateDirect(65536).order(ByteOrder.BIG_ENDIAN)
            while (running) {
                val ready = if (cfg.busyPoll) sel.selectNow() else sel.select(250)
                if (ready == 0) continue
                val it = sel.selectedKeys().iterator()
                while (it.hasNext()) {
                    val key = it.next(); it.remove()
                    val ch = key.channel() as DatagramChannel
                    val label = key.attachment() as String
                    // drain the socket completely before going back to select
                    while (true) {
                        buf.clear()
                        val from = ch.receive(buf) as InetSocketAddress? ?: break
                        val rxMono = System.nanoTime()
                        val rxEpoch = EpochClock.nowNs()
                        val len = buf.position()
                        if (cfg.vxlanPort != null) onVxlan(buf, len, from, rxEpoch, rxMono)
                        else account("$label ← ${from.address.hostAddress}", buf, 0, len, rxEpoch, rxMono)
                    }
                }
            }
        } catch (t: Throwable) {
            if (running) log("RX error: $t")
        } finally {
            channels.forEach { runCatching { it.close() } }
            runCatching { sel.close() }
            running = false
            log("RX stopped")
        }
    }

    private fun openDirect(sel: Selector, out: MutableList<DatagramChannel>) {
        val src = cfg.source?.takeIf { it.isNotBlank() }?.let { InetAddress.getByName(it) }
        for (g in cfg.groups) {
            val group = InetAddress.getByName(g)
            val family = if (group is Inet6Address) StandardProtocolFamily.INET6 else StandardProtocolFamily.INET
            val ch = DatagramChannel.open(family)
            binder?.invoke(ch)
            ch.setOption(StandardSocketOptions.SO_REUSEADDR, true)
            ch.setOption(StandardSocketOptions.SO_RCVBUF, cfg.rcvBuf)
            if (group.isMulticastAddress) {
                // Binding to the group address makes the kernel filter by destination,
                // so several groups on the same port are accounted separately.
                ch.bind(InetSocketAddress(group, cfg.port))
                val nif = NetUtils.resolveInterface(cfg.iface, group is Inet6Address)
                    ?: error("no multicast-capable interface found")
                if (src != null) ch.join(group, nif, src) else ch.join(group, nif)
                log("RX joined ${if (src != null) "(${src.hostAddress}, $g)" else "(*, $g)"} port ${cfg.port} on ${nif.name}")
            } else {
                ch.bind(InetSocketAddress(group, cfg.port))
                log("RX listening unicast ${group.hostAddress}:${cfg.port}")
            }
            ch.configureBlocking(false)
            ch.register(sel, SelectionKey.OP_READ, "$g:${cfg.port}")
            out += ch
        }
    }

    private fun openVxlan(sel: Selector, out: MutableList<DatagramChannel>) {
        val ch = DatagramChannel.open(StandardProtocolFamily.INET)
        binder?.invoke(ch)
        ch.setOption(StandardSocketOptions.SO_REUSEADDR, true)
        ch.setOption(StandardSocketOptions.SO_RCVBUF, cfg.rcvBuf)
        ch.bind(InetSocketAddress(cfg.vxlanPort!!))
        // An underlay multicast group (BUM replication) may be joined as well
        val nif = NetUtils.resolveInterface(cfg.iface, false)
        cfg.underlayGroup?.takeIf { it.isNotBlank() }?.let { g ->
            val ga = InetAddress.getByName(g)
            require(ga.isMulticastAddress && nif != null) { "invalid underlay group $g" }
            ch.join(ga, nif)
            log("RX joined underlay group $g on ${nif.name}")
        }
        ch.configureBlocking(false)
        ch.register(sel, SelectionKey.OP_READ, "vxlan:${cfg.vxlanPort}")
        out += ch
        log("RX VXLAN decap on UDP ${cfg.vxlanPort}" + (cfg.vniFilter?.let { " vni=$it" } ?: ""))
    }

    private val wanted: Set<String> by lazy {
        cfg.groups.map { InetAddress.getByName(it).hostAddress!! }.toSet()
    }

    private fun onVxlan(buf: ByteBuffer, len: Int, from: InetSocketAddress, rxEpoch: Long, rxMono: Long) {
        val d = Vxlan.decode(buf, len) ?: run {
            raw.getOrPut("vxlan non-decodable ← ${from.address.hostAddress}") { RawStats("x") }.onPacket(len, rxMono); return
        }
        if (cfg.vniFilter != null && d.vni != cfg.vniFilter) return
        val dst = d.dstIp.hostAddress!!
        if (wanted.isNotEmpty() && dst !in wanted) return
        if (d.dstPort != cfg.port && cfg.port != 0) return
        account("vni ${d.vni} $dst:${d.dstPort} ← ${d.srcIp.hostAddress} (vtep ${from.address.hostAddress})",
            buf, d.payloadOffset, d.payloadLen, rxEpoch, rxMono)
    }

    private fun account(label: String, buf: ByteBuffer, off: Int, len: Int, rxEpoch: Long, rxMono: Long) {
        val h = HammerPacket.parse(buf, off, len)
        if (h == null) {
            raw.getOrPut(label) { RawStats(label) }.onPacket(len, rxMono)
            return
        }
        val k = "$label #${h.streamId}"
        streams.getOrPut(k) { StreamStats(k) }.onPacket(h.seq, h.txEpochNs, rxEpoch, rxMono, len)
    }
}

object NetUtils {
    /** Explicit interface by name, else the first up, non-loopback, multicast interface (wlan0 preferred). */
    fun resolveInterface(name: String?, v6: Boolean): NetworkInterface? {
        if (!name.isNullOrBlank()) return NetworkInterface.getByName(name)
        val all = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { runCatching { it.isUp && !it.isLoopback && it.supportsMulticast() }.getOrDefault(false) }
            .filter { nif -> nif.inetAddresses.toList().any { if (v6) it is Inet6Address else it is Inet4Address } }
        return all.firstOrNull { it.name.startsWith("wlan") }
            ?: all.firstOrNull { it.name.startsWith("eth") }
            ?: all.firstOrNull()
    }

    data class IfInfo(val name: String, val up: Boolean, val mtu: Int, val mac: String?, val addrs: List<String>, val multicast: Boolean)

    fun interfaces(): List<IfInfo> = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().map { n ->
        IfInfo(
            n.name,
            runCatching { n.isUp }.getOrDefault(false),
            runCatching { n.mtu }.getOrDefault(-1),
            runCatching { n.hardwareAddress?.let { Vxlan.formatMac(it) } }.getOrNull(),
            n.interfaceAddresses.map { "${it.address.hostAddress?.substringBefore('%')}/${it.networkPrefixLength}" },
            runCatching { n.supportsMulticast() }.getOrDefault(false),
        )
    }.sortedBy { it.name }
}
