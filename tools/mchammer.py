#!/usr/bin/env python3
"""Linux/macOS peer for the Net Tools Android app (same MCHM wire format).

  send:  mchammer.py send 239.1.1.1 5000 --pps 10000 --size 256 --ttl 8 [--iface-ip 192.168.1.10]
  recv:  mchammer.py recv 239.1.1.1 5000 [--source 10.0.0.5] [--iface-ip 192.168.1.10]

Header (big-endian): magic 'MCHM' | ver u8 | flags u8 | hdrlen u16 | stream u32 | seq u64 | tx_epoch_ns u64 | rsvd u32
"""
import argparse
import socket
import struct
import sys
import time

MAGIC = 0x4D43484D
HDR = struct.Struct("!IBBHIQQI")  # 32 bytes


def send(a):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    s.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, a.ttl)
    s.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_LOOP, 1 if a.loop else 0)
    if a.dscp:
        s.setsockopt(socket.IPPROTO_IP, socket.IP_TOS, a.dscp << 2)
    if a.iface_ip:
        s.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(a.iface_ip))
    s.connect((a.group, a.port))
    buf = bytearray(max(a.size, HDR.size))
    for i in range(HDR.size, len(buf)):
        buf[i] = i & 0xFF
    period = 1.0 / a.pps if a.pps > 0 else 0.0
    seq, sent, err = 0, 0, 0
    t0 = time.perf_counter()
    last = t0
    try:
        while a.count == 0 or seq < a.count:
            if period:
                deadline = t0 + seq * period
                while (rem := deadline - time.perf_counter()) > 0:
                    if rem > 0.0005:
                        time.sleep(rem - 0.0003)
            HDR.pack_into(buf, 0, MAGIC, 1, 0, HDR.size, a.stream, seq, time.time_ns(), 0)
            try:
                s.send(buf)
                sent += 1
            except OSError:
                err += 1
            seq += 1
            now = time.perf_counter()
            if now - last >= 1:
                print(f"sent={sent} errors={err} rate={sent / (now - t0):.0f} pps", file=sys.stderr)
                last = now
    except KeyboardInterrupt:
        pass
    print(f"done sent={sent} errors={err}")


class Stream:
    def __init__(self):
        self.first = self.max = -1
        self.rx = self.dup = self.reord = 0
        self.seen = set()
        self.jitter = 0.0
        self.prev_transit = None
        self.max_gap = 0
        self.last_rx = 0

    def add(self, seq, tx_ns, rx_ns, mono_ns):
        self.rx += 1
        if self.last_rx:
            self.max_gap = max(self.max_gap, mono_ns - self.last_rx)
        self.last_rx = mono_ns
        transit = rx_ns - tx_ns
        if self.prev_transit is not None:
            self.jitter += (abs(transit - self.prev_transit) - self.jitter) / 16
        self.prev_transit = transit
        if self.first < 0:
            self.first = self.max = seq
        if seq in self.seen:
            self.dup += 1
            return
        if seq < self.max:
            self.reord += 1
        self.max = max(self.max, seq)
        self.seen.add(seq)
        if len(self.seen) > 65536:
            floor = self.max - 32768
            self.seen = {x for x in self.seen if x >= floor}
        self.last_transit = transit

    def lost(self):
        return (self.max - self.first + 1) - (self.rx - self.dup)


def recv(a):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 8 << 20)
    s.bind((a.group, a.port))
    iface = socket.inet_aton(a.iface_ip or "0.0.0.0")
    grp = socket.inet_aton(a.group)
    if a.source:
        # struct ip_mreq_source { imr_multiaddr, imr_interface, imr_sourceaddr } (Linux order)
        mreq = grp + iface + socket.inet_aton(a.source)
        s.setsockopt(socket.IPPROTO_IP, getattr(socket, "IP_ADD_SOURCE_MEMBERSHIP", 39), mreq)
    else:
        s.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, grp + iface)
    s.settimeout(1.0)
    streams, raw = {}, 0
    last = time.monotonic()
    print(f"joined {(a.source or '*')},{a.group}:{a.port}", file=sys.stderr)
    try:
        while True:
            try:
                data, src = s.recvfrom(65535)
            except socket.timeout:
                data = None
            if data:
                rx_ns, mono = time.time_ns(), time.monotonic_ns()
                if len(data) >= HDR.size:
                    magic, ver, _, _, sid, seq, tx, _ = HDR.unpack_from(data)
                    if magic == MAGIC and ver == 1:
                        streams.setdefault((src[0], sid), Stream()).add(seq, tx, rx_ns, mono)
                        continue
                raw += 1
            if time.monotonic() - last >= 1:
                last = time.monotonic()
                for (ip, sid), st in sorted(streams.items()):
                    print(f"{ip}#{sid} rx={st.rx} lost={st.lost()} dup={st.dup} reord={st.reord} "
                          f"jitter={st.jitter / 1e3:.1f}us maxgap={st.max_gap / 1e3:.1f}us "
                          f"owd={getattr(st, 'last_transit', 0) / 1e3:.1f}us")
                if raw:
                    print(f"non-hammer packets={raw}")
    except KeyboardInterrupt:
        pass


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    ps = sub.add_parser("send")
    ps.add_argument("group"); ps.add_argument("port", type=int)
    ps.add_argument("--pps", type=float, default=1000)
    ps.add_argument("--size", type=int, default=256)
    ps.add_argument("--count", type=int, default=0)
    ps.add_argument("--ttl", type=int, default=8)
    ps.add_argument("--dscp", type=int, default=0)
    ps.add_argument("--stream", type=int, default=1)
    ps.add_argument("--iface-ip")
    ps.add_argument("--loop", action="store_true")
    pr = sub.add_parser("recv")
    pr.add_argument("group"); pr.add_argument("port", type=int)
    pr.add_argument("--source")
    pr.add_argument("--iface-ip")
    a = p.parse_args()
    send(a) if a.cmd == "send" else recv(a)


if __name__ == "__main__":
    main()
