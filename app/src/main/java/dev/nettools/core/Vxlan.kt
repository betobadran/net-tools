package dev.nettools.core

import java.net.Inet4Address
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Userspace VXLAN (RFC 7348) for IPv4 inner frames. Needs NO root: the outer
 * header is produced by a normal UDP socket towards the remote VTEP (port 4789),
 * and this class builds/parses `VXLAN | Ethernet | IPv4 | UDP | payload`.
 *
 * This lets the hammer inject multicast into an EVPN/VXLAN fabric (or a Linux
 * `ip link add type vxlan` VTEP) straight from the phone, and decapsulate
 * flooded/replicated traffic coming back.
 */
object Vxlan {
    const val DEFAULT_PORT = 4789
    const val VXLAN_HDR = 8
    const val ETH_HDR = 14
    const val IPV4_HDR = 20
    const val UDP_HDR = 8
    const val OVERHEAD = VXLAN_HDR + ETH_HDR + IPV4_HDR + UDP_HDR // 50 bytes inner overhead

    data class InnerSpec(
        val vni: Int,
        val srcMac: ByteArray,
        val dstMac: ByteArray,
        val srcIp: Inet4Address,
        val dstIp: Inet4Address,
        val srcPort: Int,
        val dstPort: Int,
        val ttl: Int = 64,
        val tos: Int = 0,
    )

    data class Decoded(
        val vni: Int,
        val srcIp: Inet4Address,
        val dstIp: Inet4Address,
        val srcPort: Int,
        val dstPort: Int,
        /** Offset of the inner UDP payload inside the source buffer. */
        val payloadOffset: Int,
        val payloadLen: Int,
    )

    /** RFC 1112 mapping: 01:00:5e + low 23 bits of the group address. */
    fun multicastMac(group: Inet4Address): ByteArray {
        val a = group.address
        return byteArrayOf(0x01, 0x00, 0x5e, (a[1].toInt() and 0x7f).toByte(), a[2], a[3])
    }

    fun parseMac(s: String): ByteArray {
        val parts = s.trim().split(':', '-')
        require(parts.size == 6) { "invalid MAC: $s" }
        return ByteArray(6) { parts[it].toInt(16).toByte() }
    }

    fun formatMac(b: ByteArray) = b.joinToString(":") { "%02x".format(it) }

    /**
     * Writes VXLAN+Eth+IPv4+UDP headers at [buf] position 0. The caller must
     * place [payloadLen] bytes of payload at offset [OVERHEAD].
     * The inner UDP checksum is left as 0 (legal for IPv4) so the hot path only
     * rewrites payload bytes; the IPv4 header checksum is precomputed here.
     */
    fun writeHeaders(buf: ByteBuffer, spec: InnerSpec, payloadLen: Int, ipId: Int = 0) {
        buf.order(ByteOrder.BIG_ENDIAN)
        // VXLAN: flags (I bit), 24 reserved, VNI(24), 8 reserved
        buf.putInt(0, 0x08000000)
        buf.putInt(4, (spec.vni and 0xFFFFFF) shl 8)
        // Ethernet
        var o = VXLAN_HDR
        for (i in 0 until 6) buf.put(o + i, spec.dstMac[i])
        for (i in 0 until 6) buf.put(o + 6 + i, spec.srcMac[i])
        buf.putShort(o + 12, 0x0800.toShort())
        // IPv4
        o += ETH_HDR
        val totalLen = IPV4_HDR + UDP_HDR + payloadLen
        buf.put(o, 0x45.toByte())
        buf.put(o + 1, spec.tos.toByte())
        buf.putShort(o + 2, totalLen.toShort())
        buf.putShort(o + 4, ipId.toShort())
        buf.putShort(o + 6, 0x4000.toShort()) // DF
        buf.put(o + 8, spec.ttl.toByte())
        buf.put(o + 9, 17)
        buf.putShort(o + 10, 0)
        val s = spec.srcIp.address; val d = spec.dstIp.address
        for (i in 0 until 4) { buf.put(o + 12 + i, s[i]); buf.put(o + 16 + i, d[i]) }
        buf.putShort(o + 10, ipv4Checksum(buf, o, IPV4_HDR).toShort())
        // UDP
        o += IPV4_HDR
        buf.putShort(o, spec.srcPort.toShort())
        buf.putShort(o + 2, spec.dstPort.toShort())
        buf.putShort(o + 4, (UDP_HDR + payloadLen).toShort())
        buf.putShort(o + 6, 0)
    }

    fun ipv4Checksum(buf: ByteBuffer, off: Int, len: Int): Int {
        var sum = 0L
        var i = 0
        while (i < len) {
            sum += buf.getShort(off + i).toInt() and 0xFFFF
            i += 2
        }
        while (sum shr 16 != 0L) sum = (sum and 0xFFFF) + (sum shr 16)
        return (sum.inv() and 0xFFFF).toInt()
    }

    /** Parses a VXLAN datagram; returns null for anything that is not VXLAN/Eth/IPv4/UDP. */
    fun decode(buf: ByteBuffer, len: Int): Decoded? {
        buf.order(ByteOrder.BIG_ENDIAN)
        if (len < OVERHEAD) return null
        if ((buf.get(0).toInt() and 0x08) == 0) return null
        val vni = (buf.getInt(4) ushr 8) and 0xFFFFFF
        var o = VXLAN_HDR
        var etherType = buf.getShort(o + 12).toInt() and 0xFFFF
        o += ETH_HDR
        if (etherType == 0x8100) { // single 802.1Q tag inside the overlay
            etherType = buf.getShort(o + 2).toInt() and 0xFFFF
            o += 4
        }
        if (etherType != 0x0800) return null
        val vihl = buf.get(o).toInt() and 0xFF
        if (vihl shr 4 != 4) return null
        val ihl = (vihl and 0x0F) * 4
        if (buf.get(o + 9).toInt() != 17) return null
        val src = ByteArray(4) { buf.get(o + 12 + it) }
        val dst = ByteArray(4) { buf.get(o + 16 + it) }
        o += ihl
        if (o + UDP_HDR > len) return null
        val sp = buf.getShort(o).toInt() and 0xFFFF
        val dp = buf.getShort(o + 2).toInt() and 0xFFFF
        val udpLen = buf.getShort(o + 4).toInt() and 0xFFFF
        val payOff = o + UDP_HDR
        val payLen = minOf(udpLen - UDP_HDR, len - payOff)
        if (payLen < 0) return null
        return Decoded(
            vni,
            Inet4Address.getByAddress(src) as Inet4Address,
            Inet4Address.getByAddress(dst) as Inet4Address,
            sp, dp, payOff, payLen,
        )
    }
}
