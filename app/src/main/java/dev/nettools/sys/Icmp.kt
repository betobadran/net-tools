package dev.nettools.sys

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import dev.nettools.core.PingParser
import java.io.FileDescriptor
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Unprivileged ICMP echo using Linux "ping sockets" (SOCK_DGRAM + IPPROTO_ICMP),
 * which Android enables for apps (net.ipv4.ping_group_range). The kernel fills
 * the identifier and checksum; we only match on the sequence number.
 */
class IcmpPinger(val target: InetAddress, ttl: Int = 64, tos: Int = 0) : AutoCloseable {
    private val v6 = target is Inet6Address
    private val fd: FileDescriptor = Os.socket(
        if (v6) OsConstants.AF_INET6 else OsConstants.AF_INET,
        OsConstants.SOCK_DGRAM,
        if (v6) OsConstants.IPPROTO_ICMPV6 else OsConstants.IPPROTO_ICMP,
    )

    init {
        if (v6) Os.setsockoptInt(fd, OsConstants.IPPROTO_IPV6, OsConstants.IPV6_UNICAST_HOPS, ttl)
        else {
            Os.setsockoptInt(fd, OsConstants.IPPROTO_IP, OsConstants.IP_TTL, ttl)
            if (tos != 0) Os.setsockoptInt(fd, OsConstants.IPPROTO_IP, OsConstants.IP_TOS, tos)
        }
    }

    sealed class Result {
        data class Reply(val seq: Int, val bytes: Int, val rttMs: Double, val from: String) : Result()
        data class Timeout(val seq: Int) : Result()
        data class Error(val seq: Int, val msg: String) : Result()
    }

    private val rx = ByteArray(65536)

    fun ping(seq: Int, payloadSize: Int = 56, timeoutMs: Int = 1000): Result {
        val pkt = ByteBuffer.allocate(8 + payloadSize).order(ByteOrder.BIG_ENDIAN)
        pkt.put((if (v6) 128 else 8).toByte()).put(0).putShort(0).putShort(0).putShort(seq.toShort())
        if (payloadSize >= 8) pkt.putLong(System.nanoTime())
        val tx = pkt.array()
        val t0 = System.nanoTime()
        try {
            Os.sendto(fd, tx, 0, tx.size, 0, target, 0)
            val deadline = t0 + timeoutMs * 1_000_000L
            while (true) {
                val left = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
                if (left <= 0) return Result.Timeout(seq)
                val pfd = StructPollfd().apply { fd = this@IcmpPinger.fd; events = OsConstants.POLLIN.toShort() }
                if (Os.poll(arrayOf(pfd), left) == 0) return Result.Timeout(seq)
                val from = InetSocketAddress(0)
                val n = Os.recvfrom(fd, rx, 0, rx.size, 0, from)
                val t1 = System.nanoTime()
                if (n < 8) continue
                val type = rx[0].toInt() and 0xFF
                val rseq = ((rx[6].toInt() and 0xFF) shl 8) or (rx[7].toInt() and 0xFF)
                if (type == (if (v6) 129 else 0) && rseq == (seq and 0xFFFF)) {
                    return Result.Reply(seq, n, (t1 - t0) / 1e6, from.address?.hostAddress ?: target.hostAddress ?: "?")
                }
            }
        } catch (e: ErrnoException) {
            return Result.Error(seq, e.message ?: e.toString())
        }
    }

    override fun close() { runCatching { Os.close(fd) } }
}

/**
 * Traceroute using the system `ping` binary with increasing TTL. Ping sockets do
 * not expose ICMP Time-Exceeded without IP_RECVERR/MSG_ERRQUEUE (not reachable
 * from the Java API), while iputils ping prints them. Hops are probed in
 * parallel batches, so a 30-hop trace takes ~1-2 timeouts instead of 30.
 */
object Traceroute {
    data class Hop(val ttl: Int, val probe: PingParser.Probe, val elapsedMs: Double)

    fun probe(host: String, ttl: Int, timeoutSec: Int, v6: Boolean): Hop {
        val bin = if (v6) "ping6" else "ping"
        val t0 = System.nanoTime()
        val r = Shell.run("$bin -n -c 1 -W $timeoutSec -t $ttl $host", timeoutSec = timeoutSec + 3L)
        val el = (System.nanoTime() - t0) / 1e6
        return Hop(ttl, PingParser.parse(r.out), el)
    }
}
