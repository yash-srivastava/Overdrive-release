package com.overdrive.app.roadsense.detect

import org.json.JSONException
import org.json.JSONObject

/**
 * Encodes/decodes batched IMU frames sent app-sidecar → daemon (D-023).
 *
 * ## Why batching is mandatory
 * The IMU runs at ~100 Hz on TWO sensors (accel + gyro) = ~200 samples/s. The
 * existing GPS sidecar writes one framed JSON line per fix at ~2 Hz; doing that
 * per IMU sample would be ~100× the syscalls and would dominate CPU on the shared
 * Adreno/CPU budget (must not regress camera frames — gate G-5). So the sidecar
 * accumulates ~[TARGET_BATCH_MS] of samples and emits ONE frame.
 *
 * ## Wire format (mirrors the project's newline-delimited JSON IPC to port 19877)
 * One JSON object per line, `command = "IMU_BATCH"`. Samples are packed as flat
 * arrays (not array-of-objects) to keep the payload compact: a 100 ms batch is
 * ~10 accel + ~10 gyro samples.
 *
 * ```
 * {"command":"IMU_BATCH",
 *  "a":[[tMs,ax,ay,az], ...],   // accel samples, m/s²
 *  "g":[[tMs,gx,gy,gz], ...]}   // gyro samples, rad/s
 * ```
 *
 * Each sample carries its own `tMs`, so batching adds at most ~[TARGET_BATCH_MS]
 * of delivery latency but ZERO timing error — downstream timing (GravityFrame,
 * EventDetector, GPS back-projection) all key off the per-sample tMs, not arrival
 * time. ~100 ms latency ≈ 1.7 m at 60 km/h, negligible vs the ≥30 m warning lead.
 *
 * Pure + Android-free (only org.json, which is in the platform) → unit-testable
 * on both sides with no sockets.
 */
object ImuFrameCodec {

    const val COMMAND = "IMU_BATCH"

    /** Sidecar diagnostic line (`{"command":"IMU_STATUS","m":"..."}`), logged by the daemon. */
    const val STATUS_COMMAND = "IMU_STATUS"

    /** Target wall-clock span per batch. ~100 ms ⇒ ~10 samples/sensor at 100 Hz. */
    const val TARGET_BATCH_MS = 100L

    /** Hard cap on samples per sensor per frame (defensive against a stall-then-flush
     *  dumping a huge batch). At 100 Hz, 64 ≈ 640 ms — far above TARGET_BATCH_MS. */
    const val MAX_SAMPLES_PER_FRAME = 64

    private const val KEY_COMMAND = "command"
    private const val KEY_ACCEL = "a"
    private const val KEY_GYRO = "g"
    // Optional accel sample period (ms); only the DiLink 5 sidecar sends it.
    private const val KEY_PERIOD = "p"
    private const val MIN_PERIOD_MS = 2.0
    private const val MAX_PERIOD_MS = 500.0

    /**
     * Encode a batch into a single newline-terminated wire line (the daemon's
     * IPC reader is line-oriented, like the GPS sidecar). Either list may be
     * empty but not both (caller shouldn't send empty frames).
     */
    fun encode(
        accel: List<ImuAccelSample>,
        gyro: List<ImuGyroSample>,
        periodMs: Float? = null,
    ): String {
        // Keys are fixed and all values are numeric: no general JSON object tree or
        // escaping pass is needed. Cap only the initial capacity, not the input.
        val rows = minOf(accel.size, MAX_SAMPLES_PER_FRAME) + minOf(gyro.size, MAX_SAMPLES_PER_FRAME)
        val out = StringBuilder(64 + rows * 48)
        out.append("{\"$KEY_COMMAND\":\"$COMMAND\",\"$KEY_ACCEL\":[")
        var first = true
        for (s in accel) {
            if (!first) out.append(',')
            first = false
            out.appendSample(s.tMs, s.ax, s.ay, s.az)
        }
        out.append("],\"$KEY_GYRO\":[")
        first = true
        for (s in gyro) {
            if (!first) out.append(',')
            first = false
            out.appendSample(s.tMs, s.gx, s.gy, s.gz)
        }
        out.append(']')
        if (periodMs != null) out.append(",\"$KEY_PERIOD\":").append(Math.round(periodMs * 10f) / 10.0)
        return out.append("}\n").toString()
    }

    private fun StringBuilder.appendSample(tMs: Long, x: Float, y: Float, z: Float) {
        append('[').append(tMs).append(',')
        appendComponent(x)
        append(',')
        appendComponent(y)
        append(',')
        appendComponent(z)
        append(']')
    }

    private fun StringBuilder.appendComponent(value: Float) {
        // Preserve JSONArray.put(double)'s rejection of invalid JSON numbers.
        if (!value.isFinite()) throw JSONException("Forbidden numeric value: $value")
        // Keep the legacy zero spelling (including negative zero). decode() reads
        // optDouble().toFloat(); the short Float text survives that double rounding
        // for every finite float except +-7.038531E-26, which lands on the next
        // float, so that one keeps the exact widened Double text.
        if (value == 0f) {
            if (value.toRawBits() < 0) append("-0") else append('0')
        } else if ((value.toRawBits() and 0x7fffffff) == 0x15ae43fd) {
            append(value.toDouble())
        } else {
            append(value)
        }
    }

    /** Decoded frame: the two sample lists pulled off the wire. */
    data class Decoded(
        val accel: List<ImuAccelSample>,
        val gyro: List<ImuGyroSample>,
        /** Tagged accel sample period, or null for an untagged (100 Hz) stream. */
        val periodMs: Float? = null,
    )

    /**
     * Decode one wire line back into samples. Returns null if [line] is not an
     * IMU_BATCH (the daemon's IPC server multiplexes many command types on the
     * same port, so a non-match just means "not for us"). Malformed entries are
     * skipped defensively rather than throwing — a corrupt sample must not stall
     * the whole stream.
     */
    fun decode(line: String): Decoded? {
        val obj = try { JSONObject(line) } catch (_: Throwable) { return null }
        return decode(obj)
    }

    /**
     * Decode from an ALREADY-PARSED JSONObject. The IPC server parses the wire
     * line once to read the command; feeding that same object here avoids a
     * redundant toString()+re-parse of the (nested-array) batch ~10×/sec on the
     * IPC reader thread that shares the SDM665 with the camera pipeline.
     */
    fun decode(obj: JSONObject): Decoded? {
        if (obj.optString(KEY_COMMAND) != COMMAND) return null

        val accel = ArrayList<ImuAccelSample>()
        obj.optJSONArray(KEY_ACCEL)?.let { arr ->
            // Enforce the per-sensor cap HERE (audit detection #11): the daemon
            // ingest consumes untrusted local-IPC bytes, and the sidecar-side cap in
            // RoadSenseImuSidecarService is no defence against a malformed/oversized
            // or hostile IMU_BATCH line. Clamp the loop (and pre-size the list) so a
            // huge array can't allocate unbounded or run the 100 Hz pipeline
            // thousands of times synchronously on the IPC reader thread.
            val n = minOf(arr.length(), MAX_SAMPLES_PER_FRAME)
            accel.ensureCapacity(n)
            for (i in 0 until n) {
                val row = arr.optJSONArray(i) ?: continue
                if (row.length() < 4) continue
                accel.add(
                    ImuAccelSample(
                        tMs = row.optLong(0),
                        ax = row.optDouble(1).toFloat(),
                        ay = row.optDouble(2).toFloat(),
                        az = row.optDouble(3).toFloat(),
                    )
                )
            }
        }
        val gyro = ArrayList<ImuGyroSample>()
        obj.optJSONArray(KEY_GYRO)?.let { arr ->
            val n = minOf(arr.length(), MAX_SAMPLES_PER_FRAME)
            gyro.ensureCapacity(n)
            for (i in 0 until n) {
                val row = arr.optJSONArray(i) ?: continue
                if (row.length() < 4) continue
                gyro.add(
                    ImuGyroSample(
                        tMs = row.optLong(0),
                        gx = row.optDouble(1).toFloat(),
                        gy = row.optDouble(2).toFloat(),
                        gz = row.optDouble(3).toFloat(),
                    )
                )
            }
        }
        val period = obj.optDouble(KEY_PERIOD, Double.NaN)
        val periodMs = if (period >= MIN_PERIOD_MS && period <= MAX_PERIOD_MS) period.toFloat() else null
        return Decoded(accel, gyro, periodMs)
    }

    /** How every line [encode] writes begins; only such lines are worth trying with [decodeLine]. */
    const val LINE_PREFIX = "{\"$KEY_COMMAND\":\"$COMMAND\",\"$KEY_ACCEL\":["

    /**
     * decode(JSONObject(line)) for a line exactly as [encode] writes it, read straight off the text: the JSON
     * tree cost about 9 KB of garbage per batch, about 10 batches a second while driving.
     *
     * Numbers come out as the platform's org.json reads them: a token without '.', 'e' or 'E' as a long (so
     * "-0" is +0), any other as its correctly rounded double, then narrowed like optDouble().toFloat().
     * Anything else returns null and the caller parses the line as JSON, as before: spaces, other keys or
     * order, text after the closing brace, an integer with a leading zero (org.json reads it as octal),
     * a row of other than 4 numbers, or more than [MAX_SAMPLES_PER_FRAME] rows.
     */
    @JvmStatic
    fun decodeLine(line: String): Decoded? = try {
        if (line.startsWith(LINE_PREFIX)) LineReader(line).read() else null
    } catch (_: RuntimeException) {
        null
    }

    private class LineReader(private val s: String) {
        private var i = LINE_PREFIX.length

        fun read(): Decoded? {
            val accel = ArrayList<ImuAccelSample>()
            if (!rows(accel) { t, x, y, z -> ImuAccelSample(t, x, y, z) }) return null
            if (!s.startsWith(GYRO_KEY, i)) return null
            i += GYRO_KEY.length
            val gyro = ArrayList<ImuGyroSample>()
            if (!rows(gyro) { t, x, y, z -> ImuGyroSample(t, x, y, z) }) return null
            var periodMs: Float? = null
            if (s.startsWith(PERIOD_KEY, i)) {
                i += PERIOD_KEY.length
                val end = tokenEnd()
                val period = number(end)
                if (period.isNaN()) return null
                i = end
                periodMs = if (period >= MIN_PERIOD_MS && period <= MAX_PERIOD_MS) period.toFloat() else null
            }
            if (i != s.length - 1 || s[i] != '}') return null
            return Decoded(accel, gyro, periodMs)
        }

        /** The rows of one array after its '[', through its ']'; false when they are not in encode()'s shape. */
        private inline fun <T> rows(out: ArrayList<T>, make: (Long, Float, Float, Float) -> T): Boolean {
            if (at(']')) { i++; return true }
            while (true) {
                if (out.size == MAX_SAMPLES_PER_FRAME || !at('[')) return false
                i++
                val end = tokenEnd()
                if (!at(end, ',')) return false
                val t = integer(end)
                if (t == NOT_INTEGER) return false
                i = end + 1
                val x = component(',')
                if (x.isNaN()) return false
                val y = component(',')
                if (y.isNaN()) return false
                val z = component(']')
                if (z.isNaN()) return false
                out.add(make(t, x, y, z))
                if (at(',')) { i++; continue }
                if (at(']')) { i++; return true }
                return false
            }
        }

        /** One number ending at [close], with i moved past it; NaN (never a decoded value) when it is not plain. */
        private fun component(close: Char): Float {
            val end = tokenEnd()
            if (!at(end, close)) return Float.NaN
            val v = number(end)
            if (v.isNaN()) return Float.NaN
            i = end + 1
            return v.toFloat()
        }

        private fun at(c: Char) = at(i, c)
        private fun at(index: Int, c: Char) = index < s.length && s[index] == c

        /** End of the number token at i: the first character that cannot be part of one. */
        private fun tokenEnd(): Int {
            var j = i
            while (j < s.length) {
                val c = s[j]
                if ((c < '0' || c > '9') && c != '-' && c != '.' && c != 'e' && c != 'E') break
                j++
            }
            return j
        }

        /** The token [i, end) as org.json's optDouble reads it, or NaN when it is outside the plain forms. */
        private fun number(end: Int): Double {
            var integral = true
            for (j in i until end) {
                val c = s[j]
                if (c == '.' || c == 'e' || c == 'E') { integral = false; break }
            }
            if (integral) {
                val v = integer(end)
                return if (v == NOT_INTEGER) Double.NaN else v.toDouble()
            }
            return decimal(end)
        }

        /** -?digits without a leading zero (bar "0" and "-0"), at most 18 digits; else [NOT_INTEGER]. */
        private fun integer(end: Int): Long {
            var j = i
            val negative = at('-')
            if (negative) j++
            val digits = end - j
            if (digits < 1 || digits > 18 || (digits > 1 && s[j] == '0')) return NOT_INTEGER
            var v = 0L
            while (j < end) {
                val c = s[j++]
                if (c < '0' || c > '9') return NOT_INTEGER
                v = v * 10 + (c - '0')
            }
            return if (negative) -v else v
        }

        /**
         * -?digits.digits with an optional [eE]-?digits, or digits with the exponent alone: org.json returns
         * Double.valueOf(token) for it. Up to 15 significant digits and a decimal exponent within 22, the
         * product or quotient below is that same correctly rounded double; past that the token is parsed as
         * text (a token Double.parseDouble refuses throws, and the line goes the JSON way).
         */
        private fun decimal(end: Int): Double {
            var j = i
            val negative = at('-')
            if (negative) j++
            var mantissa = 0L
            var significant = 0
            var scale = 0
            var intDigits = 0
            while (j < end && s[j] in '0'..'9') {
                val d = s[j++] - '0'
                if (mantissa != 0L || d != 0) { mantissa = mantissa * 10 + d; significant++ }
                intDigits++
                if (significant > 15) return java.lang.Double.parseDouble(s.substring(i, end))
            }
            if (intDigits == 0) return Double.NaN
            if (j < end && s[j] == '.') {
                j++
                var fracDigits = 0
                while (j < end && s[j] in '0'..'9') {
                    val d = s[j++] - '0'
                    if (mantissa != 0L || d != 0) { mantissa = mantissa * 10 + d; significant++ }
                    scale--
                    fracDigits++
                    if (significant > 15) return java.lang.Double.parseDouble(s.substring(i, end))
                }
                if (fracDigits == 0) return Double.NaN
            }
            var exponent = 0
            if (j < end && (s[j] == 'e' || s[j] == 'E')) {
                j++
                val expNegative = j < end && s[j] == '-'
                if (expNegative) j++
                var expDigits = 0
                while (j < end && s[j] in '0'..'9') {
                    exponent = exponent * 10 + (s[j++] - '0')
                    if (++expDigits > 4) return Double.NaN
                }
                if (expDigits == 0) return Double.NaN
                if (expNegative) exponent = -exponent
            }
            if (j != end) return Double.NaN
            val e10 = exponent + scale
            val magnitude = when {
                mantissa == 0L -> 0.0
                e10 == 0 -> mantissa.toDouble()
                e10 in 1..22 -> mantissa.toDouble() * POW10[e10]
                e10 in -22..-1 -> mantissa.toDouble() / POW10[-e10]
                else -> return java.lang.Double.parseDouble(s.substring(i, end))
            }
            return if (negative) -magnitude else magnitude
        }
    }

    private const val GYRO_KEY = ",\"$KEY_GYRO\":["
    private const val PERIOD_KEY = ",\"$KEY_PERIOD\":"
    private const val NOT_INTEGER = Long.MIN_VALUE
    /** Powers of ten that are exact doubles. */
    private val POW10 = doubleArrayOf(1e0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7, 1e8, 1e9, 1e10, 1e11, 1e12, 1e13, 1e14,
        1e15, 1e16, 1e17, 1e18, 1e19, 1e20, 1e21, 1e22)
}
