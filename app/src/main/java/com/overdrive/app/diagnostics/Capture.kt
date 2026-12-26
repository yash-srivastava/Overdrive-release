package com.overdrive.app.diagnostics

import android.os.Debug
import android.os.Process
import android.os.SystemClock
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

internal object AndroidClock : TraceClock {
    override fun nanos() = SystemClock.elapsedRealtimeNanos()
    override fun threadCpuNanos() = Debug.threadCpuTimeNanos()
    override fun tid() = Process.myTid()
}

private val levels = listOf("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL")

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

internal class Capture(val id: String, val detail: Detail, val role: String, val pid: Int, val clock: TraceClock = AndroidClock) {
    private val queue = ArrayBlockingQueue<JSONObject>(512)
    val drops = AtomicLong()
    val sequence = AtomicLong()
    val vehicle = VehicleTrace.State()
    val epoch = java.util.UUID.randomUUID().toString()
    private val rows = AtomicLong()
    private val throttled = AtomicLong()
    private val invalid = AtomicLong()
    val producerNanos = AtomicLong()
    private val window = AtomicLong()
    private val emitted = AtomicLong()
    private val current = ThreadLocal<Span>()
    val flow = ThreadLocal<WorkTrace.Handoff>()
    fun currentSpan() = current.get()
    val pending get() = queue.size
    @Volatile var closed = false

    class Span(val owner: Capture, val site: String, val kind: String, val operation: String,
               val start: Long, val cpu: Long, val number: Long, val parent: Span?) {
        val root: Long = parent?.root ?: number
        var link: Long? = null
        var route: String? = null
        var trip: Long? = null
        var outcome: String? = null
        var streamStartNs = -1L
        var upgraded = false
        var peerDisconnected = false
        var queueNs = -1L
    }

    fun begin(site: String, kind: String, operation: String): Span {
        val span = Span(this, site, kind, operation, clock.nanos(), clock.threadCpuNanos(),
            sequence.incrementAndGet(), current.get())
        if (kind == "http") flow.get()?.let { span.queueNs = it.started - it.queued }
        current.set(span)
        return span
    }

    fun end(span: Span, error: Throwable?, status: Int?, size: Long? = null) {
        if (span.parent == null) current.remove() else current.set(span.parent)
        if (closed) return
        val completed = clock.nanos()
        val end = if (span.streamStartNs >= 0L) span.streamStartNs else completed
        val duration = end - span.start
        val slow = !span.peerDisconnected && duration >= when (span.kind) {
            "database", "disk" -> 100_000_000L
            "render", "camera" -> 50_000_000L
            else -> 1_000_000_000L
        }
        val level = when {
            span.peerDisconnected -> 2
            error != null || (status ?: 0) >= 500 -> 4
            slow || (status ?: 0) >= 400 || span.outcome?.let { it != "written" } == true -> 3
            else -> 1
        }
        event(span.kind, span.operation, level, span.site, error, span = span, force = true) {
            put("durationNs", duration)
            if (span.peerDisconnected) put("peerDisconnected", true)
            if (span.streamStartNs < 0) put("cpuNs", (clock.threadCpuNanos() - span.cpu).coerceAtLeast(0))
            else put("monoNs", end).put("streamNs", completed - end)
            if (span.queueNs >= 0) put("queueNs", span.queueNs)
            put("startedNs", span.start)
            if (slow) flag("slow_operation")
            if (span.queueNs > 250_000_000) flag("queue_delay")
            if (span.outcome?.let { it != "written" } == true) flag(
                if (span.kind == "database" && span.operation in writes) "write_incomplete" else "operation_incomplete")
            span.trip?.let { put("trip", it) }
            span.outcome?.let { put("outcome", it) }
            span.link?.let { put("link", it) }
            span.route?.let { put("route", it) }
            if (status != null) put("status", status)
            if (size != null) put("size", size)
            put("success", !span.peerDisconnected && error == null && (span.outcome == null || span.outcome == "written") && (status == null || status in 100..399))
        }
    }

    fun event(category: String, operation: String, severity: Int = 2,
              site: String = "diagnostics.Capture#event", failure: Throwable? = null,
              span: Span? = current.get(), force: Boolean = false, fields: (JSONObject.() -> Unit)? = null) {
        if (closed || (!force && severity < detail.minimum)) return
        val now = clock.nanos()
        val second = now / 1_000_000_000
        val previous = window.get()
        if (second > previous && window.compareAndSet(previous, second)) emitted.set(0)
        val count = emitted.incrementAndGet()
        if ((severity < 5 && category !in critical && count > detail.eventsPerSecond + (if (severity >= 3) 24 else 0)) ||
            (severity < 3 && category !in critical && queue.remainingCapacity() < 32)) {
            throttled.incrementAndGet()
            drops.incrementAndGet()
            return
        }
        try {
            val component = site.substringBefore('#')
            val row = JSONObject().put("session", id).put("process", role).put("pid", pid)
                .put("tid", clock.tid()).put("timeMs", System.currentTimeMillis()).put("monoNs", now)
                .put("epoch", epoch).put("rowSeq", rows.incrementAndGet()).put("seq", sequence.incrementAndGet()).put("severity", levels[severity])
                .put("module", component.substringBefore('.')).put("component", component.substringAfterLast('.'))
                .put("site", site).put("category", category).put("event", operation)
            flow.get()?.let { row.put("flow", it.id) }
            if (span != null) {
                row.put("trace", "$epoch-${span.root}").put("span", span.number)
                span.parent?.let { row.put("parent", it.number) }
            }
            if (failure != null) row.put("stack", safeStack(failure))
            fields?.invoke(row)
            enqueue(row)
        } catch (_: Throwable) {
            invalid.incrementAndGet()
            drops.incrementAndGet()
        } finally {
            producerNanos.addAndGet(clock.nanos() - now)
        }
    }

    fun report(row: JSONObject) {
        val lost = drops.get()
        row.put("dropped", lost).put("throttled", throttled.get()).put("encodingErrors", invalid.get())
            .put("queueLoss", (lost - throttled.get() - invalid.get()).coerceAtLeast(0))
    }

    fun receive(row: JSONObject, draining: Boolean = false): Boolean {
        require(row.getString("session") == id && row.getString("process") == "camera")
        if (closed) return false
        if (row.optString("severity") == "FATAL") return enqueue(row)
        if (queue.offer(row, if (draining) 200L else 10L, TimeUnit.MILLISECONDS)) return true
        drops.incrementAndGet()
        return false
    }

    @Synchronized private fun enqueue(row: JSONObject): Boolean {
        if (closed) return false
        if (queue.offer(row)) return true
        if (row.optString("severity") == "FATAL") {
            val victim = queue.firstOrNull { it.optString("severity") != "FATAL" }
            if (victim != null && queue.remove(victim)) drops.incrementAndGet()
            if (queue.offer(row)) return true
        }
        drops.incrementAndGet()
        return false
    }

    fun poll(waitMs: Long = 0): JSONObject? =
        if (waitMs == 0L) queue.poll() else queue.poll(waitMs, TimeUnit.MILLISECONDS)

    companion object {
        // JDBC execute() is ambiguous without inspecting SQL. Only classify known writes.
        private val writes = setOf("INSERT", "UPDATE", "update", "batch", "commit")
        private val critical = setOf("session", "metrics", "watchdog", "overhead", "frames")
    }
}
