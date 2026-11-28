package dev.nettools.core

import kotlin.math.abs

/**
 * Per-stream sequence analysis: loss, duplicates, reordering, RFC 3550 jitter,
 * one-way latency and max inter-arrival gap (stalls / microbursts).
 *
 * Duplicate detection uses a sliding bitmap of the last [WINDOW] sequence numbers,
 * so it is O(1) per packet and allocation free.
 */
class StreamStats(val key: String) {
    companion object { const val WINDOW = 4096 }

    var received = 0L; private set
    var bytes = 0L; private set
    var duplicates = 0L; private set
    var reordered = 0L; private set
    var firstSeq = -1L; private set
    var maxSeq = -1L; private set
    var tooOld = 0L; private set

    /** RFC 3550 interarrival jitter, ns. */
    var jitterNs = 0.0; private set
    var lastLatencyNs = 0L; private set
    var minLatencyNs = Long.MAX_VALUE; private set
    var maxLatencyNs = Long.MIN_VALUE; private set
    private var sumLatencyNs = 0.0
    var maxGapNs = 0L; private set
    var lastRxMonoNs = 0L; private set

    private var prevTransit = Long.MIN_VALUE
    private val window = BooleanArray(WINDOW)

    private var unique = 0L

    /** Packets that never arrived, assuming nothing above [maxSeq] was sent yet. */
    val lost: Long get() = if (maxSeq < 0) 0 else (maxSeq - firstSeq + 1) - unique
    val lossPct: Double get() { val exp = expected; return if (exp == 0L) 0.0 else lost * 100.0 / exp }
    val expected: Long get() = if (maxSeq < 0) 0 else maxSeq - firstSeq + 1
    val avgLatencyNs: Double get() = if (received == 0L) 0.0 else sumLatencyNs / received

    @Synchronized
    fun onPacket(seq: Long, txEpochNs: Long, rxEpochNs: Long, rxMonoNs: Long, len: Int) {
        received++
        bytes += len
        if (lastRxMonoNs != 0L) {
            val gap = rxMonoNs - lastRxMonoNs
            if (gap > maxGapNs) maxGapNs = gap
        }
        lastRxMonoNs = rxMonoNs

        // latency + jitter
        val transit = rxEpochNs - txEpochNs
        lastLatencyNs = transit
        if (transit < minLatencyNs) minLatencyNs = transit
        if (transit > maxLatencyNs) maxLatencyNs = transit
        sumLatencyNs += transit
        if (prevTransit != Long.MIN_VALUE) {
            val d = abs(transit - prevTransit).toDouble()
            jitterNs += (d - jitterNs) / 16.0
        }
        prevTransit = transit

        // sequence analysis
        if (firstSeq < 0) {
            firstSeq = seq; maxSeq = seq; unique = 1; mark(seq); return
        }
        if (seq < firstSeq) {
            // packet older than the first one we saw: rebase (late joiner)
            tooOld++
            return
        }
        if (seq > maxSeq) {
            // clear window slots we are skipping over
            val steps = minOf(seq - maxSeq, WINDOW.toLong())
            for (i in 1..steps) window[((maxSeq + i) % WINDOW).toInt()] = false
            maxSeq = seq
            mark(seq); unique++
            return
        }
        // seq <= maxSeq: late or duplicate
        if (maxSeq - seq >= WINDOW) { tooOld++; return }
        val idx = (seq % WINDOW).toInt()
        if (window[idx]) duplicates++ else { window[idx] = true; unique++; reordered++ }
    }

    private fun mark(seq: Long) { window[(seq % WINDOW).toInt()] = true }

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(
        key, received, bytes, expected, lost, lossPct, duplicates, reordered,
        jitterNs, lastLatencyNs,
        if (received == 0L) 0 else minLatencyNs,
        if (received == 0L) 0 else maxLatencyNs,
        avgLatencyNs, maxGapNs, maxSeq,
    )

    data class Snapshot(
        val key: String,
        val received: Long,
        val bytes: Long,
        val expected: Long,
        val lost: Long,
        val lossPct: Double,
        val duplicates: Long,
        val reordered: Long,
        val jitterNs: Double,
        val lastLatencyNs: Long,
        val minLatencyNs: Long,
        val maxLatencyNs: Long,
        val avgLatencyNs: Double,
        val maxGapNs: Long,
        val maxSeq: Long,
    )
}

/** Counter for datagrams that are not hammer probes (e.g. a real feed): rate only. */
class RawStats(val key: String) {
    var received = 0L; private set
    var bytes = 0L; private set
    var maxGapNs = 0L; private set
    private var lastRx = 0L

    @Synchronized
    fun onPacket(len: Int, rxMonoNs: Long) {
        received++; bytes += len
        if (lastRx != 0L) { val g = rxMonoNs - lastRx; if (g > maxGapNs) maxGapNs = g }
        lastRx = rxMonoNs
    }

    @Synchronized
    fun snapshot() = Triple(received, bytes, maxGapNs)
}
