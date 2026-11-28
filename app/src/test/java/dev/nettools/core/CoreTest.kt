package dev.nettools.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.ByteBuffer

class HammerPacketTest {
    @Test fun roundTrip() {
        val b = HammerPacket.encode(HammerPacket.Header(7, 123456789L, 42L), 100)
        assertEquals(100, b.size)
        val h = HammerPacket.parse(ByteBuffer.wrap(b), 0, b.size)!!
        assertEquals(7, h.streamId); assertEquals(123456789L, h.seq); assertEquals(42L, h.txEpochNs)
        assertEquals('M'.code.toByte(), b[0])
    }

    @Test fun rejectsForeign() {
        assertNull(HammerPacket.parse(ByteBuffer.wrap(ByteArray(64)), 0, 64))
        assertNull(HammerPacket.parse(ByteBuffer.wrap(ByteArray(8)), 0, 8))
    }
}

class StreamStatsTest {
    private fun feed(s: StreamStats, vararg seqs: Long) = seqs.forEach { s.onPacket(it, 0, 1000, it * 10, 100) }

    @Test fun inOrderNoLoss() {
        val s = StreamStats("k"); feed(s, 0, 1, 2, 3, 4)
        assertEquals(0, s.lost); assertEquals(0, s.duplicates); assertEquals(0, s.reordered); assertEquals(5, s.expected)
    }

    @Test fun gapThenLateFill() {
        val s = StreamStats("k"); feed(s, 0, 1, 4, 5)
        assertEquals(2, s.lost)
        feed(s, 2)
        assertEquals(1, s.lost); assertEquals(1, s.reordered)
    }

    @Test fun duplicates() {
        val s = StreamStats("k"); feed(s, 10, 11, 11, 12, 10)
        assertEquals(2, s.duplicates); assertEquals(0, s.lost); assertEquals(3, s.expected)
    }

    @Test fun bigJumpClearsWindow() {
        val s = StreamStats("k"); feed(s, 0, 1)
        val far = StreamStats.WINDOW * 3L + 5
        feed(s, far, far - 1)
        assertEquals(0, s.duplicates); assertEquals(1, s.reordered)
        assertEquals(far + 1 - 4, s.lost)
    }

    @Test fun jitterAndGap() {
        val s = StreamStats("k")
        s.onPacket(0, 0, 100, 1_000, 10)
        s.onPacket(1, 1000, 1200, 5_000, 10)  // transit 100 -> 200
        assertEquals(100.0 / 16, s.jitterNs, 1e-9)
        assertEquals(4_000, s.maxGapNs)
    }
}

class VxlanTest {
    @Test fun encapDecap() {
        val group = InetAddress.getByName("239.1.2.3") as Inet4Address
        val src = InetAddress.getByName("10.0.0.10") as Inet4Address
        val payload = HammerPacket.encode(HammerPacket.Header(3, 99, 5), 64)
        val buf = ByteBuffer.allocate(Vxlan.OVERHEAD + payload.size)
        Vxlan.writeHeaders(buf, Vxlan.InnerSpec(5001, Vxlan.parseMac("02:00:00:00:00:01"), Vxlan.multicastMac(group), src, group, 40000, 5000), payload.size)
        for (i in payload.indices) buf.put(Vxlan.OVERHEAD + i, payload[i])

        // IPv4 header checksum must validate to 0
        assertEquals(0, Vxlan.ipv4Checksum(buf, Vxlan.VXLAN_HDR + Vxlan.ETH_HDR, 20))

        val d = Vxlan.decode(buf, buf.capacity())!!
        assertEquals(5001, d.vni); assertEquals(group, d.dstIp); assertEquals(src, d.srcIp)
        assertEquals(5000, d.dstPort); assertEquals(payload.size, d.payloadLen)
        assertEquals(99L, HammerPacket.parse(buf, d.payloadOffset, d.payloadLen)!!.seq)
    }

    @Test fun mcastMac() {
        assertEquals("01:00:5e:01:02:03", Vxlan.formatMac(Vxlan.multicastMac(InetAddress.getByName("239.129.2.3") as Inet4Address)))
    }
}

class TunnelSpecTest {
    @Test fun vxlanUnicast() {
        val t = TunnelSpec(TunnelType.VXLAN, "vx100", "192.168.1.10", "192.168.1.1", "wlan0", vni = 100,
            address = "10.200.0.2/24", routes = listOf("10.50.0.0/16"))
        val up = t.upCommands()
        assertEquals("ip link add vx100 type vxlan id 100 dstport 4789 remote 192.168.1.1 local 192.168.1.10 dev wlan0 ttl 64", up[0])
        assertTrue(up.contains("ip route replace 10.50.0.0/16 dev vx100"))
        assertTrue(up.contains("ip rule add to 10.50.0.0/16 lookup main pref 5000"))
        assertTrue(t.validate().isEmpty())
        assertEquals("ip link del vx100", t.downCommands().last())
    }

    @Test fun greKeyAndValidation() {
        val t = TunnelSpec(TunnelType.GRE, "gre1", "1.1.1.1", "2.2.2.2", greKey = "42")
        assertTrue(t.upCommands()[0].endsWith("key 42"))
        assertEquals(28, t.overheadBytes())
        assertTrue(TunnelSpec(TunnelType.GRE, "this-name-is-too-long", "", "").validate().size >= 2)
    }
}

class PingParserTest {
    @Test fun reply() {
        val p = PingParser.parse("PING 8.8.8.8 (8.8.8.8) 56(84) bytes of data.\n64 bytes from 8.8.8.8: icmp_seq=1 ttl=117 time=12.3 ms\n")
        assertEquals(PingParser.Probe.Reply("8.8.8.8", 117, 12.3), p)
    }

    @Test fun timeExceeded() {
        assertEquals(PingParser.Probe.TimeExceeded("192.168.1.1"),
            PingParser.parse("From 192.168.1.1: icmp_seq=1 Time to live exceeded"))
        assertEquals(PingParser.Probe.TimeExceeded("10.0.0.1"),
            PingParser.parse("From 10.0.0.1 icmp_seq=1 Time to live exceeded"))
    }

    @Test fun unreachableAndTimeout() {
        assertTrue(PingParser.parse("From 10.1.1.1 icmp_seq=1 Destination Host Unreachable") is PingParser.Probe.Unreachable)
        assertEquals(PingParser.Probe.Timeout, PingParser.parse("1 packets transmitted, 0 received, 100% packet loss"))
    }
}

/** End-to-end over loopback: real sockets, real pacing. */
class LoopbackIntegrationTest {
    private fun freePort() = java.net.DatagramSocket(0).use { it.localPort }

    @Test fun directUnicast() {
        val port = freePort()
        val rx = HammerReceiver(ReceiverConfig(listOf("127.0.0.1"), port))
        rx.start(); Thread.sleep(200)
        val tx = HammerSender(SenderConfig("127.0.0.1", port, pps = 20_000, payloadSize = 128, count = 2000, streamId = 9))
        tx.start()
        while (tx.isRunning) Thread.sleep(20)
        Thread.sleep(200); rx.stop()
        assertEquals(2000, tx.stats.sent.get())
        val s = rx.streams.values.single().snapshot()
        assertTrue(s.key.endsWith("#9"))
        assertEquals(2000, s.received)
        assertEquals(0, s.lost)
        assertEquals(1999, s.maxSeq)
    }

    @Test fun vxlanEncapDecap() {
        val port = freePort()
        val rx = HammerReceiver(ReceiverConfig(listOf("239.9.9.9"), 5000, vxlanPort = port, vniFilter = 777))
        rx.start(); Thread.sleep(200)
        val tx = HammerSender(SenderConfig("239.9.9.9", 5000, pps = 0, payloadSize = 64, count = 500,
            vxlan = VxlanOptions("127.0.0.1", port, 777, "10.0.0.10")))
        tx.start()
        while (tx.isRunning) Thread.sleep(20)
        Thread.sleep(200); rx.stop()
        val s = rx.streams.values.single().snapshot()
        assertNotNull(s)
        assertTrue(s.key, s.key.startsWith("vni 777 239.9.9.9:5000 ← 10.0.0.10"))
        assertTrue("received ${s.received}", s.received > 400) // unpaced burst over loopback
        assertEquals(s.lost, s.expected - s.received)
    }

    @Test fun multicastLoop() {
        org.junit.Assume.assumeNotNull(NetUtils.resolveInterface(null, false))
        val port = freePort()
        val rx = HammerReceiver(ReceiverConfig(listOf("239.77.0.1", "239.77.0.2"), port))
        rx.start(); Thread.sleep(300)
        val txs = listOf("239.77.0.1" to 1, "239.77.0.2" to 2).map { (g, id) ->
            HammerSender(SenderConfig(g, port, ttl = 0, loopback = true, pps = 5000, count = 1000, streamId = id)).also { it.start() }
        }
        while (txs.any { it.isRunning }) Thread.sleep(20)
        Thread.sleep(200); rx.stop()
        val snaps = rx.streams.values.map { it.snapshot() }.sortedBy { it.key }
        assertEquals(2, snaps.size)
        // binding to the group address keeps groups on the same port separate
        assertTrue(snaps[0].key.startsWith("239.77.0.1:") && snaps[0].key.endsWith("#1"))
        assertTrue(snaps[1].key.startsWith("239.77.0.2:") && snaps[1].key.endsWith("#2"))
        snaps.forEach { assertEquals(1000, it.received); assertEquals(0, it.lost) }
    }

    @Test fun pacerAccuracy() {
        val p = Pacer(10_000) // 100 µs period
        p.reset()
        val t0 = System.nanoTime()
        repeat(2000) { p.awaitNext() }
        val el = (System.nanoTime() - t0) / 1e6
        assertTrue("elapsed $el ms", el in 195.0..260.0)
    }
}
