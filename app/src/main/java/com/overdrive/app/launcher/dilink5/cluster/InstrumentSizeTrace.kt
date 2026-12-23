package com.overdrive.app.launcher.dilink5.cluster

import android.os.SystemClock
import com.overdrive.app.monitor.BoundedShell
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What took the instrument's navigation size away from Full, from the car's own log. The setting only says what it reads
 * now; the head unit's link to the instrument logs every message both ways by number: the instrument reports a size of its
 * own (its button on the wheel, or by itself) as message 1 and what it shows as 5, the head unit sends a size as 3/3. Only
 * those numbers and times come out of it, never a line's text. Not seen on a car yet: a log in another shape says so.
 */
internal object InstrumentSizeTrace {
    enum class By { INSTRUMENT, HEAD_UNIT, UNKNOWN }

    private const val TAG = "QnxMessageCenter"
    private const val SETTING = "moet_extension_navi_display_mode"
    private const val FULL = 4
    /** The report comes a moment before the setting reads it, and the panel's first look a moment after. */
    private const val BEFORE_MS = 300L
    private const val AFTER_MS = 500L
    private const val MAX_EVENTS = 8
    private const val READ_MS = 2_000L

    private val AT = Regex("""^\s*(\d{9,12})\.(\d{3})\d*\s""")
    private val FROM_INSTRUMENT = Regex("""\bonInvoke\b\D*(\d{1,3})\D*\[(-?\d{1,3})\b""")
    private val TO_INSTRUMENT = Regex("""\bsendMessage\b.*?\bmsgType: 3 subType: (\d{1,3})\b""")
    /** Of the head unit's messages: the route's state, the size, whose map it is and what that map shows. */
    private val SENT = setOf(2, 3, 14, 15)
    private val WRITER = Regex("""\bpkg:([A-Za-z0-9._]{1,80})""")

    /** [value] is null for a message to the instrument, whose value the car does not log. */
    private class Event(val at: Long, val code: Int, val value: Int?) {
        fun text(lostAt: Long): String {
            val ago = String.format(Locale.US, "%+.1f s", (at - lostAt) / 1_000.0)
            return if (value != null) "instrument $code=$value $ago" else "head unit 3/$code $ago"
        }
    }

    class Trace internal constructor(val by: By, private val events: List<String>, private val read: Int) {
        /** [writer]: the package that wrote the setting last, when the head unit did it. */
        fun line(writer: String?): String = "Instrument navigation left Full: " + when (by) {
            By.INSTRUMENT -> "the instrument changed it (its button on the wheel, or by itself)"
            By.HEAD_UNIT -> "the head unit sent another size" + writer?.let { " (setting written by $it)" }.orEmpty()
            By.UNKNOWN -> "the car's log does not say why ($read lines read)"
        } + if (events.isEmpty()) "" else events.joinToString(", ", prefix = "; ")
    }

    /** The car's log [lines] around a loss: last read at Full at [fullAt], first read at another size at [lostAt] (wall clock). */
    fun of(lines: List<String>, fullAt: Long, lostAt: Long): Trace {
        val window = fullAt - BEFORE_MS..lostAt + AFTER_MS
        var read = 0
        val events = lines.mapNotNull { line ->
            val at = AT.find(line)?.let { (s, ms) -> s.toLong() * 1_000L + ms.toLong() }
            if (at == null || !line.contains(TAG)) return@mapNotNull null
            read++
            if (at !in window) null else eventOf(at, line)
        }
        val first = events.firstOrNull { if (it.value != null) it.code == 1 && it.value != FULL else it.code == 3 }
        val by = when {
            first == null -> By.UNKNOWN
            first.value != null -> By.INSTRUMENT
            else -> By.HEAD_UNIT
        }
        return Trace(by, events.take(MAX_EVENTS).map { it.text(lostAt) }, read)
    }

    private operator fun MatchResult.component1() = groupValues[1]
    private operator fun MatchResult.component2() = groupValues[2]

    private fun eventOf(at: Long, line: String): Event? {
        FROM_INSTRUMENT.find(line)?.let { (code, value) -> return Event(at, code.toInt(), value.toInt()) }
        return TO_INSTRUMENT.find(line)?.let { Event(at, it.groupValues[1].toInt(), null) }?.takeIf { it.code in SENT }
    }

    fun command(fullAt: Long): String {
        val since = fullAt - BEFORE_MS
        return String.format(Locale.US, "exec logcat -d -v epoch -t '%d.%03d' -s $TAG:V", since / 1_000L, since % 1_000L)
    }

    /** The package in the settings service's line for the size. */
    fun writer(line: String?): String? = line?.let { WRITER.find(it)?.groupValues?.get(1) }

    /** One projection's: a size lost every second is not looked up every second. */
    class Looks {
        private var last = -GAP_MS
        private var count = 0

        fun allowed(now: Long): Boolean {
            if (now - last < GAP_MS || count >= MAX) return false
            last = now
            count++
            return true
        }

        private companion object {
            const val GAP_MS = 3_000L
            const val MAX = 40
        }
    }

    private val looking = AtomicBoolean()

    /** Looks it up on a thread of its own and hands over the log line. [fullAt] and [lostAt] as [SystemClock.elapsedRealtime]. */
    fun look(looks: Looks, fullAt: Long, lostAt: Long, log: (String) -> Unit) {
        if (!looks.allowed(lostAt) || !looking.compareAndSet(false, true)) return
        val wall = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        Thread({
            try {
                // First: our own request writes the setting again a second after the loss.
                val writer = writer(BoundedShell.run("dumpsys settings | grep -m 1 'name:$SETTING '", READ_MS).output)
                // What came with the change is in the log by then.
                Thread.sleep(AFTER_MS)
                val lines = BoundedShell.run(command(wall + fullAt), READ_MS).output.lines()
                log(of(lines, wall + fullAt, wall + lostAt).line(writer))
            } catch (_: Throwable) {
                // Only a log line.
            } finally {
                looking.set(false)
            }
        }, "InstrumentSizeTrace").apply { isDaemon = true }.start()
    }
}
