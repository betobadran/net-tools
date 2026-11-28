package dev.nettools.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Wire format of a hammer probe (all fields big-endian / network order).
 *
 * ```
 *  0      4   5   6       8           12                  20                  28      32
 *  +------+---+---+-------+-----------+-------------------+-------------------+-------+----
 *  | MCHM |ver|flg| hdrLen| streamId  |  seq (u64)        | txEpochNs (u64)   | rsvd  | pad
 *  +------+---+---+-------+-----------+-------------------+-------------------+-------+----
 * ```
 *
 * The same format is used by `tools/mchammer.py`, so a Linux box can be the
 * other end of any test.
 */
object HammerPacket {
    const val MAGIC: Int = 0x4D43484D // "MCHM"
    const val VERSION: Int = 1
    const val HEADER_LEN: Int = 32

    const val OFF_MAGIC = 0
    const val OFF_VERSION = 4
    const val OFF_FLAGS = 5
    const val OFF_HDRLEN = 6
    const val OFF_STREAM = 8
    const val OFF_SEQ = 12
    const val OFF_TS = 20

    data class Header(val streamId: Int, val seq: Long, val txEpochNs: Long, val flags: Int = 0)

    /** Writes the static part of the header plus a deterministic padding pattern. */
    fun writeTemplate(buf: ByteBuffer, streamId: Int, totalLen: Int, flags: Int = 0) {
        require(totalLen >= HEADER_LEN) { "payload must be >= $HEADER_LEN bytes" }
        val base = buf.position()
        buf.order(ByteOrder.BIG_ENDIAN)
        buf.putInt(base + OFF_MAGIC, MAGIC)
        buf.put(base + OFF_VERSION, VERSION.toByte())
        buf.put(base + OFF_FLAGS, flags.toByte())
        buf.putShort(base + OFF_HDRLEN, HEADER_LEN.toShort())
        buf.putInt(base + OFF_STREAM, streamId)
        buf.putLong(base + OFF_SEQ, 0L)
        buf.putLong(base + OFF_TS, 0L)
        buf.putInt(base + 28, 0)
        for (i in HEADER_LEN until totalLen) buf.put(base + i, (i and 0xFF).toByte())
    }

    /** Hot path: only touches the two mutable fields. */
    fun stamp(buf: ByteBuffer, base: Int, seq: Long, txEpochNs: Long) {
        buf.putLong(base + OFF_SEQ, seq)
        buf.putLong(base + OFF_TS, txEpochNs)
    }

    /** Returns null when the datagram is not a hammer probe (e.g. a real market-data feed). */
    fun parse(buf: ByteBuffer, base: Int, len: Int): Header? {
        if (len < HEADER_LEN) return null
        if (buf.getInt(base + OFF_MAGIC) != MAGIC) return null
        if (buf.get(base + OFF_VERSION).toInt() != VERSION) return null
        return Header(
            streamId = buf.getInt(base + OFF_STREAM),
            seq = buf.getLong(base + OFF_SEQ),
            txEpochNs = buf.getLong(base + OFF_TS),
            flags = buf.get(base + OFF_FLAGS).toInt() and 0xFF,
        )
    }

    fun encode(h: Header, totalLen: Int = HEADER_LEN): ByteArray {
        val b = ByteBuffer.allocate(totalLen)
        writeTemplate(b, h.streamId, totalLen, h.flags)
        stamp(b, 0, h.seq, h.txEpochNs)
        return b.array()
    }
}
