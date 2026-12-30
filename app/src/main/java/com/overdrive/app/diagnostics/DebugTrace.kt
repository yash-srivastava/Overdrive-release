package com.overdrive.app.diagnostics

import java.io.File

internal fun Capture.sampler(storage: File?): AndroidSampler =
    AndroidSampler(detail.intervalMs, detail != Detail.STANDARD, detail == Detail.EXHAUSTIVE, storage) {
        category, name, level, site, data ->
        event(category, name, level, site) {
            data.keys().forEach { key -> put(key, data.get(key)) }
            if (category == "overhead") {
                put("producerNs", producerNanos.getAndSet(0))
                put("queue", pending).put("dropped", drops.get())
            }
        }
    }

/** Process-local instrumentation boundary. Hooks must never alter the observed call's outcome. */
object DebugTrace {
    @Volatile internal var active: Capture? = null

    @JvmField @Volatile internal var sampler: AndroidSampler? = null

    @JvmStatic fun tripStart(insert: Boolean): Any? = if (insert)
        begin("trips.TripDatabase#insertTrip", "database", "INSERT")
    else begin("trips.TripDatabase#updateTrip", "database", "UPDATE")

    @JvmStatic fun tripResult(token: Any?, trip: Any?, error: Exception?, result: Int) {
        val span = token as? Capture.Span ?: return
        span.trip = try { trip?.let { span.owner.vehicle.tripId(it) } } catch (_: Throwable) { null }
        span.outcome = when {
            error != null -> "failed"
            result < 0 -> "unavailable"
            result > 0 -> "written"
            span.operation == "INSERT" -> "missing_key"
            else -> "zero_rows"
        }
        finish(span, error)
    }

    @JvmStatic fun tripEnd(token: Any?, error: Exception?) = finish(token as? Capture.Span, error)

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
            path.startsWith("/api/trips/bootstrap") -> "trips_bootstrap"
            path.startsWith("/api/trips/range") -> "trips_range"
            path.startsWith("/api/trips") -> "trips"
            path.startsWith("/api/performance") -> "performance"
            path.startsWith("/api/") -> "otherApi"
            else -> "other"
        }
        span.route = "$verb $group"
    }

    @JvmStatic fun httpDisconnected(token: Any?) {
        (token as? Capture.Span)?.peerDisconnected = true
    }

    /** Mark a successful upgrade or the start of a file body, never just an Upgrade header. */
    @JvmStatic fun httpStream(upgraded: Boolean) {
        val span = active?.currentSpan() ?: return
        if (span.kind != "http" || span.streamStartNs >= 0L) return
        runCatching {
            span.streamStartNs = span.owner.clock.nanos()
            span.upgraded = upgraded
        }
    }

    @JvmStatic fun httpEnd(token: Any?, status: Int, error: Throwable?, pending: Int) {
        val span = token as? Capture.Span ?: return
        if (pending > 0) span.owner.event("concurrency", "http_queue", if (pending > 16) 3 else 1, span.site) {
            put("pending", pending)
        }
        finish(span, error, if (span.upgraded) 101 else status)
    }

    @JvmStatic fun fatal(error: Throwable) {
        active?.event("session", "uncaught", 5, "runtime.Thread#uncaughtException", error)
    }
}
