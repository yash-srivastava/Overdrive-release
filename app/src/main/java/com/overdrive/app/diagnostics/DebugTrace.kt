package com.overdrive.app.diagnostics

import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal enum class Detail(val intervalMs: Long, val minimum: Int, val eventsPerSecond: Int) {
    STANDARD(5000, 2, 60), DETAILED(2000, 1, 200), EXHAUSTIVE(1000, 0, 500)
}

internal interface TraceClock {
    fun nanos(): Long
    fun threadCpuNanos(): Long
    fun tid(): Int
}

internal val levels = listOf("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL")

// Only code coordinates, never a Throwable's message, toString, or arbitrary stack text.
internal fun safeStack(failure: Throwable): String {
    val result = StringBuilder()
    val seen = java.util.IdentityHashMap<Throwable, Boolean>()
    fun append(error: Throwable, relation: String) {
        if (result.length >= 16384 || seen.size >= 24 || seen.put(error, true) != null) return
        result.append(relation).append(error.javaClass.name)
        for (frame in error.stackTrace) {
            if (result.length >= 16384) break
            result.append("\n  ").append(frame.className).append('.').append(frame.methodName)
                .append('(').append(frame.fileName).append(':').append(frame.lineNumber).append(')')
        }
        error.suppressed.forEach { append(it, "\nSuppressed: ") }
        error.cause?.let { append(it, "\nCaused by: ") }
    }
    append(failure, "")
    return if (result.length >= 16384 || seen.size == 24) result.take(16384).toString() + "\n[limited]" else result.toString()
}

internal class Capture(val id: String, val detail: Detail, val role: String, val pid: Int, val clock: TraceClock) {
    private val queue = ArrayBlockingQueue<JSONObject>(512)
    val drops = AtomicLong()
    val sequence = AtomicLong()
    val producerNanos = AtomicLong()
    private val window = AtomicLong()
    private val emitted = AtomicLong()
    private val current = ThreadLocal<Span>()
    val pending get() = queue.size
    @Volatile var closed = false

    class Span(val owner: Capture, val site: String, val kind: String, val operation: String,
               val start: Long, val cpu: Long, val number: Long, val parent: Span?) {
        val root: Long = parent?.root ?: number
        var link: Long? = null
        var route: String? = null
    }

    fun begin(site: String, kind: String, operation: String): Span {
        val span = Span(this, site, kind, operation, clock.nanos(), clock.threadCpuNanos(),
            sequence.incrementAndGet(), current.get())
        current.set(span)
        return span
    }

    fun end(span: Span, error: Throwable?, status: Int?, size: Long? = null) {
        current.set(span.parent)
        if (closed) return
        val duration = clock.nanos() - span.start
        val slow = duration >= when (span.kind) {
            "database", "disk" -> 100_000_000L
            "render", "camera" -> 50_000_000L
            else -> 1_000_000_000L
        }
        val level = when {
            error != null || (status ?: 0) >= 500 -> 4
            slow || (status ?: 0) >= 400 -> 3
            else -> 1
        }
        event(span.kind, span.operation, level, span.site, error, span = span, force = true) {
            put("durationNs", duration)
            put("cpuNs", (clock.threadCpuNanos() - span.cpu).coerceAtLeast(0))
            put("startedNs", span.start)
            if (slow) put("anomaly", "slow_operation")
            span.link?.let { put("link", it) }
            span.route?.let { put("route", it) }
            if (status != null) put("status", status)
            if (size != null) put("size", size)
            put("success", error == null && (status == null || status in 100..399))
        }
    }

    fun event(category: String, operation: String, severity: Int = 2,
              site: String = when {
                  operation == "daemon_unavailable" || operation == "daemon_drain_timeout" ->
                      "diagnostics.FeedReader#run@DaemonFeed.kt"
                  category == "session" && role == "camera" -> "diagnostics.DaemonFeed#serve@DaemonFeed.kt"
                  category == "session" || operation == "writer" -> "diagnostics.DebugSessions#record@DebugSessions.kt"
                  else -> "diagnostics.AndroidSampler#sample@AndroidSampler.kt"
              }, failure: Throwable? = null,
              span: Span? = current.get(), force: Boolean = false, fields: (JSONObject.() -> Unit)? = null) {
        if (closed || (!force && severity < detail.minimum)) return
        val now = clock.nanos()
        val second = now / 1_000_000_000
        val previous = window.get()
        if (second > previous && window.compareAndSet(previous, second)) emitted.set(0)
        val count = emitted.incrementAndGet()
        if ((severity < 5 && category !in critical && count > detail.eventsPerSecond + (if (severity >= 3) 24 else 0)) ||
            (severity < 3 && category !in critical && queue.remainingCapacity() < 32)) {
            drops.incrementAndGet()
            return
        }
        try {
            val component = site.substringBefore('#')
            val row = JSONObject().put("session", id).put("process", role).put("pid", pid)
                .put("tid", clock.tid()).put("timeMs", System.currentTimeMillis()).put("monoNs", now)
                .put("seq", sequence.incrementAndGet()).put("severity", levels[severity])
                .put("module", component.substringBefore('.')).put("component", component.substringAfterLast('.'))
                .put("site", site).put("category", category).put("event", operation)
            if (span != null) {
                row.put("trace", "$pid-${span.root}").put("span", span.number)
                span.parent?.let { row.put("parent", it.number) }
            }
            if (failure != null) row.put("stack", safeStack(failure))
            fields?.invoke(row)
            if (!queue.offer(row)) {
                drops.incrementAndGet()
                if (severity == 5) { queue.poll(); queue.offer(row) }
            }
        } catch (_: Throwable) {
            drops.incrementAndGet()
        } finally {
            producerNanos.addAndGet(clock.nanos() - now)
        }
    }

    fun receive(row: JSONObject) {
        if (closed) return
        if (!queue.offer(row)) {
            drops.incrementAndGet()
            if (row.optString("severity") == "FATAL") {
                queue.poll()
                queue.offer(row)
            }
        }
    }

    fun poll(waitMs: Long = 0): JSONObject? =
        if (waitMs == 0L) queue.poll() else queue.poll(waitMs, TimeUnit.MILLISECONDS)

    companion object {
        private val critical = setOf("session", "metrics", "watchdog", "overhead", "frames")
    }
}

/** Process-local instrumentation boundary. Hooks must never alter the observed call's outcome. */
object DebugTrace {
    @Volatile internal var active: Capture? = null

    @JvmStatic fun log(failure: Throwable?, level: Int, site: String) {
        val capture = active ?: return
        if (level >= capture.detail.minimum) capture.event("log", "call", level, site, failure)
    }

    internal fun begin(site: String, kind: String, operation: String): Capture.Span? {
        val capture = active ?: return null
        return try { capture.begin(site, kind, operation) } catch (_: Throwable) { null }
    }

    internal fun finish(span: Capture.Span?, error: Throwable? = null, status: Int? = null, size: Long? = null) {
        if (span == null) return
        try { span.owner.end(span, error, status, size) } catch (_: Throwable) { }
    }

    @JvmStatic fun httpStart(): Any? = begin("server.HttpServer#handleClient@HttpServer.java", "http", "request")

    internal fun loopback(): String? {
        val capture = active ?: return null
        val link = capture.sequence.incrementAndGet()
        capture.event("http", "open", site = "util.DaemonHttpClient#open@DaemonHttpClient.kt") {
            put("link", link)
        }
        return capture.id.take(8) + "." + link
    }

    @JvmStatic fun httpLink(token: Any?, line: String) {
        val span = token as? Capture.Span ?: return
        if (line.length > 42) return
        val value = line.substringAfter(':').trim()
        if (value.startsWith(span.owner.id.take(8) + ".")) {
            span.link = value.substringAfter('.').toLongOrNull()?.takeIf { it > 0 }
        }
    }

    @JvmStatic fun httpRoute(token: Any?, method: String, path: String) {
        val span = token as? Capture.Span ?: return
        val verb = when (method) {
            "GET", "POST", "PUT", "DELETE", "OPTIONS" -> method
            else -> "OTHER"
        }
        val group = when {
            path.startsWith("/status") -> "status"
            path.startsWith("/api/vehicle/") -> "vehicle"
            path.startsWith("/api/stream/") -> "stream"
            path.startsWith("/api/recording") -> "recording"
            path.startsWith("/api/surveillance") -> "surveillance"
            path.startsWith("/api/trips") -> "trips"
            path.startsWith("/api/performance") -> "performance"
            path.startsWith("/api/") -> "otherApi"
            else -> "other"
        }
        span.route = "$verb $group"
    }

    @JvmStatic fun httpEnd(token: Any?, status: Int, error: Throwable?, pending: Int) {
        val span = token as? Capture.Span ?: return
        if (pending > 0) span.owner.event("concurrency", "http_queue", if (pending > 16) 3 else 1, span.site) {
            put("pending", pending)
        }
        finish(span, error, status)
    }

    @JvmStatic fun fatal(error: Throwable) {
        active?.event("session", "uncaught", 5, "runtime.Thread#uncaughtException", error)
    }
}
