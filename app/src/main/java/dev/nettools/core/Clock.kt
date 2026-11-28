package dev.nettools.core

import java.util.concurrent.locks.LockSupport

/**
 * Nanosecond-resolution wall clock: anchored once to currentTimeMillis and then
 * advanced with the monotonic nanoTime. Avoids the ms granularity of
 * currentTimeMillis and keeps sender/receiver deltas monotonic.
 *
 * One-way latency is only meaningful if both ends are synchronised (PTP/NTP).
 */
object EpochClock {
    private val anchorEpochNs = System.currentTimeMillis() * 1_000_000L
    private val anchorMono = System.nanoTime()
    fun nowNs(): Long = anchorEpochNs + (System.nanoTime() - anchorMono)
}

/**
 * Hybrid pacer: parks the thread while far from the deadline and busy-spins for
 * the last [spinThresholdNs] to get sub-10µs scheduling accuracy without burning
 * a full core at low rates.
 *
 * Deadlines are absolute (start + n * period) so errors never accumulate.
 */
class Pacer(
    packetsPerSecond: Long,
    private val burst: Int = 1,
    private val spinThresholdNs: Long = 200_000L,
) {
    /** Period between bursts; 0 = unlimited. */
    val periodNs: Long = if (packetsPerSecond <= 0) 0 else (1_000_000_000L * burst) / packetsPerSecond
    private var start = 0L
    private var n = 0L

    fun reset() { start = System.nanoTime(); n = 0 }

    /** Blocks until the next burst is due. Returns how many packets to send now. */
    fun awaitNext(): Int {
        if (periodNs == 0L) return burst
        val deadline = start + n * periodNs
        n++
        while (true) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) break
            if (remaining > spinThresholdNs) LockSupport.parkNanos(remaining - spinThresholdNs)
        }
        return burst
    }
}
