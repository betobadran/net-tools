package dev.nettools.sys

import java.util.concurrent.TimeUnit

object Shell {
    data class Result(val exit: Int, val out: String) {
        val ok get() = exit == 0
    }

    /** Runs [cmd] with `sh -c` (or `su -c` when [root]). Output is stdout+stderr merged. */
    fun run(cmd: String, root: Boolean = false, timeoutSec: Long = 15): Result {
        val argv = if (root) listOf("su", "-c", cmd) else listOf("sh", "-c", cmd)
        return try {
            val p = ProcessBuilder(argv).redirectErrorStream(true).start()
            val out = StringBuilder()
            val reader = Thread {
                p.inputStream.bufferedReader().useLines { lines -> lines.forEach { synchronized(out) { out.appendLine(it) } } }
            }.apply { start() }
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                reader.join(500)
                return Result(124, synchronized(out) { out.toString() } + "[timeout after ${timeoutSec}s]")
            }
            reader.join(1000)
            Result(p.exitValue(), synchronized(out) { out.toString() })
        } catch (e: Exception) {
            Result(127, e.toString())
        }
    }

    @Volatile private var rootCache: Boolean? = null

    fun hasRoot(): Boolean = rootCache ?: run("id", root = true, timeoutSec = 10).let { r ->
        (r.ok && r.out.contains("uid=0")).also { rootCache = it }
    }
}
