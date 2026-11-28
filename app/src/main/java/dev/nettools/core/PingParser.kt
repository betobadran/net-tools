package dev.nettools.core

/** Parses one-probe output of iputils/toybox `ping` (used for traceroute). */
object PingParser {
    sealed class Probe {
        data class Reply(val from: String, val ttl: Int?, val rttMs: Double?) : Probe()
        data class TimeExceeded(val from: String) : Probe()
        data class Unreachable(val from: String, val reason: String) : Probe()
        data object Timeout : Probe()
    }

    private val reply = Regex("""bytes from ([0-9a-fA-F:.]+)(?: \([^)]*\))?:.*?ttl=(\d+).*?time[=<]([\d.]+)""")
    private val exceeded = Regex("""From ([0-9a-fA-F:.]+)(?: \([^)]*\))?:?\s+icmp_seq=\d+\s+Time to live exceeded""", RegexOption.IGNORE_CASE)
    private val exceeded6 = Regex("""From ([0-9a-fA-F:.]+).*?Time exceeded""", RegexOption.IGNORE_CASE)
    private val unreach = Regex("""From ([0-9a-fA-F:.]+)(?: \([^)]*\))?:?\s+icmp_seq=\d+\s+(Destination .*?unreachable|.*?Unreachable.*)""", RegexOption.IGNORE_CASE)

    fun parse(output: String): Probe {
        reply.find(output)?.let { m ->
            return Probe.Reply(m.groupValues[1].trimEnd(':'), m.groupValues[2].toIntOrNull(), m.groupValues[3].toDoubleOrNull())
        }
        (exceeded.find(output) ?: exceeded6.find(output))?.let { return Probe.TimeExceeded(it.groupValues[1].trimEnd(':')) }
        unreach.find(output)?.let { return Probe.Unreachable(it.groupValues[1].trimEnd(':'), it.groupValues[2].trim()) }
        return Probe.Timeout
    }
}
