package com.overdrive.app.launcher.dilink5.cluster

import android.os.SystemClock
import com.overdrive.app.monitor.BoundedShell
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What the instrument says itself, from the car's own log: who took its navigation size away from Full, and whether it lets
 * our picture through. The setting only says what was asked for. The head unit's link to the instrument logs every message
 * both ways by number: the instrument reports a size of its own (a button on the wheel, or by itself) as message 1 and what
 * it shows as 5; the head unit sends a route's state as 3/2, a size as 3/3, whose map it is as 3/14 and what that map shows
 * as 3/15. Only numbers, times and the states listed here come out of it, never a line's text.
 */
internal object InstrumentSizeTrace {
    private const val TAG = "QnxMessageCenter"
    private const val FULL = 4
    /** The report comes a moment before the setting reads it. */
    private const val BEFORE_MS = 700L
    /** A request right behind the loss, and what came of it, are in the log by then. */
    private const val AFTER_MS = 500L
    /** Our own request's messages, which are no change of somebody else's. */
    private const val OURS_MS = 300L
    private const val ANSWER_MS = 1_200L
    private const val MAX_EVENTS = 12
    private const val READ_MS = 2_000L

    private val AT = Regex("""^\s*(\d{9,12})\.(\d{3})\d*\s""")
    private val FROM_INSTRUMENT = Regex("""\bonInvoke\b\D*(\d{1,3})\D*\[(-?\d{1,3})\b""")
    private val TO_INSTRUMENT = Regex("""\bsendFDbusMessageToQnx broadcast : msg_code:(\d{1,3})\b""")
    /** A message's first state stands on its own line, any other on a line of its own. */
    private val STATE = Regex("""\b\w+: ([A-Z_]{3,30})\b""")
    private val NEXT_STATE = Regex("""$TAG\s*: (navigation_pop_info|nCurrMedNaviStat): ([A-Z_]{3,30})$""")
    private const val ROUTE_CODE = 2
    private const val SIZE_CODE = 3
    private const val FOCUS_CODE = 14
    private const val MAP_CODE = 15
    private val SENT = setOf(ROUTE_CODE, SIZE_CODE, FOCUS_CODE, MAP_CODE)
    private const val SIZE = "VEHNAVITYPE_"
    private val STATES = setOf("${SIZE}CLOSED", "${SIZE}SIMPLE", "${SIZE}SMALL", "${SIZE}FULL",
        "LOCAL_MAP", "CARPLAY_MAP", "ANDROIDAUTO_MAP", "MAP_TYPE_INVALID",
        "CLOSE_NAVI", "CLOSE_SAMLL_NAVI", "CLOSE_FULL_NAVI", "CLOSE_SIMPLE_NAVI", "OPEN_NAVI_SMALL", "OPEN_NAVI_FULL",
        "OPEN_NAVI_SIMPLE", "MAP_NOT_ATTIVE", "MAP_NOT_AGREED", "MAP_NOT_SUPPORT",
        "NAVITYPESTATE_INVALID", "NAVITYPESTATE_OPENN", "NAVITYPESTATE_CLOSE")

    /** [value] is the instrument's own; a message to it has its [states] instead. */
    private class Event(val at: Long, val code: Int, val value: Int?) {
        val states = mutableListOf<String>()
        val otherSize: Boolean get() =
            if (value != null) code == 1 && value != FULL else states.any { it.startsWith(SIZE) && it != "${SIZE}FULL" }

        fun text(from: Long): String {
            val what = if (value == null) "head unit 3/$code ${states.joinToString(" ")}"
                else "instrument $code=$value" + InstrumentPicture.NAMES[value].takeIf { code == 5 }?.let { " ($it)" }.orEmpty()
            return what + String.format(Locale.US, " %+.1f s", (at - from) / 1_000.0)
        }
    }

    /** The car's log [lines]: how many are the link's, and what they say within [window]. */
    private class Read(lines: List<String>, window: LongRange) {
        var count = 0
            private set
        val events: List<Event>

        init {
            val found = mutableListOf<Event>()
            for (line in lines) {
                val at = AT.find(line)?.let { it.groupValues[1].toLong() * 1_000L + it.groupValues[2].toLong() }
                if (at == null || !line.contains(TAG)) continue
                count++
                if (at in window) add(found, at, line)
            }
            events = found.filter { it.value != null || it.states.isNotEmpty() }
        }

        private fun add(found: MutableList<Event>, at: Long, line: String) {
            FROM_INSTRUMENT.find(line)?.let {
                found += Event(at, it.groupValues[1].toInt(), it.groupValues[2].toInt())
                return
            }
            val next = NEXT_STATE.find(line)
            if (next != null) {
                val code = if (next.groupValues[1] == "navigation_pop_info") MAP_CODE else ROUTE_CODE
                // The rest of the message right before it, or of one the log does not show.
                val event = found.lastOrNull()?.takeIf { it.value == null && it.code == code } ?: Event(at, code, null).also { found += it }
                event.states += STATES.intersect(setOf(next.groupValues[2]))
                return
            }
            val code = TO_INSTRUMENT.find(line)?.groupValues?.get(1)?.toInt() ?: return
            // (a message of another kind still ends the one before it)
            val sent = Event(at, code, null).also { found += it }
            if (code in SENT) sent.states += STATE.findAll(line).map { it.groupValues[1] }.filter { it in STATES }
        }

        fun tail(from: Long) =
            if (events.isEmpty()) "" else events.take(MAX_EVENTS).joinToString(", ", prefix = "; ") { it.text(from) }
    }

    /**
     * Around a loss: last read at Full at [fullAt], first read at another size at [lostAt], Full last asked for at [askedAt]
     * (all wall clock). [hidden]: the size stayed, but the instrument went back to its own picture.
     */
    fun lost(lines: List<String>, fullAt: Long, lostAt: Long, askedAt: Long, hidden: Boolean = false): String {
        val read = Read(lines, maxOf(fullAt - BEFORE_MS, askedAt + OURS_MS)..lostAt + AFTER_MS)
        if (hidden) return "The instrument went back to its own picture at Full" +
            read.tail(lostAt).ifEmpty { "; nothing in the car's log (${read.count} lines read)" }
        val first = read.events.firstOrNull { it.otherSize }
        return "Instrument navigation left Full: " + when {
            first == null -> "the car's log does not say why (${read.count} lines read)"
            first.value != null -> "the instrument changed it (its button on the wheel, or by itself)"
            else -> "the head unit sent another size"
        } + read.tail(lostAt)
    }

    /** What the instrument did with a start's messages, sent at [askedAt] (wall clock). */
    fun answered(lines: List<String>, askedAt: Long): String {
        val read = Read(lines, askedAt - 50L..askedAt + ANSWER_MS)
        return "The instrument after the start: " +
            read.tail(askedAt).removePrefix("; ").ifEmpty { "nothing in the car's log (${read.count} lines read)" }
    }

    fun command(since: Long): String =
        String.format(Locale.US, "exec logcat -d -v epoch -t '%d.%03d' -s $TAG:V", since / 1_000L, since % 1_000L)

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
            const val GAP_MS = 1_500L
            const val MAX = 40
        }
    }

    private val looking = AtomicBoolean()

    /** [lost] on a thread of its own, once what came with the loss is in the log. Times as [SystemClock.elapsedRealtime]. */
    fun lost(looks: Looks, fullAt: Long, lostAt: Long, askedAt: Long, hidden: Boolean, log: (String) -> Unit) =
        look(looks, lostAt, AFTER_MS, fullAt - BEFORE_MS, log) { lines, wall ->
            lost(lines, wall + fullAt, wall + lostAt, wall + askedAt, hidden)
        }

    /** [answered] on a thread of its own, once the instrument had its time. */
    fun answered(looks: Looks, askedAt: Long, log: (String) -> Unit) =
        look(looks, askedAt, ANSWER_MS, askedAt - 50L, log) { lines, wall -> answered(lines, wall + askedAt) }

    private fun look(
        looks: Looks, at: Long, waitMs: Long, since: Long, log: (String) -> Unit, read: (lines: List<String>, wall: Long) -> String,
    ) {
        if (!looks.allowed(at) || !looking.compareAndSet(false, true)) return
        val wall = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        Thread({
            try {
                Thread.sleep(waitMs)
                log(read(BoundedShell.run(command(wall + since), READ_MS).output.lines(), wall))
            } catch (_: Throwable) {
                // Only a log line.
            } finally {
                looking.set(false)
            }
        }, "InstrumentSizeTrace").apply { isDaemon = true }.start()
    }
}
