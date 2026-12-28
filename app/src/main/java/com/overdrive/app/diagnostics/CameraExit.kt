package com.overdrive.app.diagnostics

import android.system.Os
import android.system.OsConstants
import com.overdrive.app.logging.DaemonLogPaths
import org.json.JSONObject

/** Reconnect only. Never change supervision or persist any text from the existing log. */
internal object CameraExit {
    private const val LIMIT = 64 * 1024
    private val pid = Regex("""CameraDaemon: \[[0-9:. -]{23}] PID: ([0-9]+), UID: [0-9]+""")
    private val start = Regex("""\[[^]]{1,80}] Starting CameraDaemon\.\.\.""")
    private val clean = Regex("""\[[^]]{1,80}] Daemon exited cleanly \(code 0\), restarting in 10s\.\.\.""")
    private val failed = Regex("""\[[^]]{1,80}] Daemon exited with code ([0-9]+) after ([0-9]+)s \(attempt [0-9]+\), retrying in [0-9]+s\.\.\.""")

    fun read(previous: Int, current: Int): JSONObject? = runCatching {
        val fd = Os.open(DaemonLogPaths.pathFor("camera"), OsConstants.O_RDONLY or
            OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
        try {
            val stat = Os.fstat(fd)
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size <= 0) return null
            val bytes = ByteArray(minOf(stat.st_size, LIMIT.toLong()).toInt())
            val offset = stat.st_size - bytes.size
            if (Os.pread(fd, bytes, 0, bytes.size, offset) != bytes.size) return null
            val text = String(bytes, Charsets.US_ASCII)
            parse(if (offset == 0L) text else text.substringAfter('\n', ""), previous, current)
        } finally {
            Os.close(fd)
        }
    }.getOrNull()

    // Require two adjacent, identified launches. Rotation, suppressed logging or a missing
    // boundary leaves the exit unknown. A status alone cannot establish cause.
    internal fun parse(text: String, previous: Int, current: Int): JSONObject? {
        if (previous <= 0 || current <= 0 || previous == current || text.length > LIMIT) return null
        val markers = ArrayDeque<String>(4)
        for (line in text.substringBeforeLast('\n', "").lineSequence()) {
            if (line.length > 200) continue
            if (pid.matches(line) || start.matches(line) || (line.startsWith("[") && "] Daemon exited" in line)) {
                if (markers.size == 4) markers.removeFirst()
                markers.addLast(line)
            }
        }
        if (markers.size != 4 || pid.matchEntire(markers[0])?.groupValues?.get(1) != previous.toString() ||
            !start.matches(markers[2]) || pid.matchEntire(markers[3])?.groupValues?.get(1) != current.toString()) return null
        if (clean.matches(markers[1])) return JSONObject().put("exitStatus", 0)
        val match = failed.matchEntire(markers[1]) ?: return null
        val status = match.groupValues[1].toIntOrNull()?.takeIf { it in 1..255 } ?: return null
        val lifetime = match.groupValues[2].toLongOrNull() ?: return null
        return JSONObject().put("exitStatus", status).put("lifetimeSec", lifetime)
    }
}
