package com.overdrive.app.diagnostics

/** Tokens cross executor boundaries without retaining the recorder or transferring thread CPU clocks. */
object WorkTrace {
    class Handoff internal constructor(internal val epoch: String, internal val id: Long, internal val queued: Long) {
        internal var started = 0L
        internal var returned = 0L
    }

    @JvmStatic fun submit(): Handoff? {
        val c = DebugTrace.active ?: return null
        return Handoff(c.epoch, c.sequence.incrementAndGet(), c.clock.nanos())
    }

    @JvmStatic fun enter(token: Handoff?) {
        val c = DebugTrace.active ?: return
        if (token == null || token.epoch != c.epoch) return
        token.started = c.clock.nanos()
        c.flow.set(token)
    }

    @JvmStatic fun leave(token: Handoff?) {
        val c = DebugTrace.active ?: return
        if (token == null || token.epoch != c.epoch) return
        token.returned = c.clock.nanos()
        c.flow.remove()
    }

    internal fun dashboard(token: Handoff?, current: Boolean, changed: Boolean, available: Boolean) {
        val c = DebugTrace.active ?: return
        if (token == null || token.epoch != c.epoch) return
        val now = c.clock.nanos()
        c.event("render", "dashboard", site = "ui.DashboardFragment#refreshVehicleStatus") {
            put("flow", token.id).put("startedNs", token.queued).put("durationNs", now - token.queued)
            put("queueNs", token.started - token.queued).put("fetchNs", token.returned - token.started)
            put("deliveryNs", now - token.returned).put("available", available)
            put("outcome", when { !current -> "obsolete"; changed -> "rendered"; else -> "unchanged" })
            if (now - token.queued > 1_000_000_000L) flag("slow_operation")
        }
    }

    @JvmStatic fun upgrade() {
        val span = DebugTrace.active?.currentSpan() ?: return
        if (span.kind == "http") span.upgradeNs = span.owner.clock.nanos()
    }

    @JvmStatic fun rejected(token: Handoff?) {
        val c = DebugTrace.active ?: return
        if (token != null && token.epoch == c.epoch)
            c.event("http", "rejected", 3, "server.HttpServer#accept") {
                put("flow", token.id)
                flag("pool_rejected")
            }
    }

    @JvmStatic fun database(method: String): Any? {
        if (DebugTrace.active == null) return null
        val family = when (method) {
            "executeQuery" -> "query"
            "executeUpdate", "executeLargeUpdate" -> "update"
            "executeBatch", "executeLargeBatch" -> "batch"
            "execute", "commit", "rollback", "setAutoCommit", "prepareStatement", "close" -> method
            else -> return null
        }
        return DebugTrace.begin("storage.H2CommitPoint#call", "database", family)
    }

    @JvmStatic fun automation(delay: Long): Any? {
        val span = DebugTrace.begin("automation.AutomationQueue#executeItem", "automation", "execute")
        span?.queueNs = maxOf(0L, -delay)
        return span
    }

    @JvmStatic fun start(operation: Int): Any? = when (operation) {
        0 -> DebugTrace.begin("mqtt.MqttPublisherService#publishString", "network", "publish")
        1 -> DebugTrace.begin("mqtt.MqttConnectionManager#startConnection", "network", "connect")
        else -> DebugTrace.begin("notifications.NotificationBus#dispatchLive", "notifications", "deliver")
    }

    @JvmStatic fun end(token: Any?, error: Throwable?, success: Boolean) {
        val span = token as? Capture.Span ?: return
        if (!success) span.outcome = "incomplete"
        DebugTrace.finish(span, error)
    }

    @JvmStatic fun state(kind: Int, up: Boolean) {
        val c = DebugTrace.active ?: return
        val site = when (kind) {
            0 -> "streaming.WebSocketStreamServer#send"
            1 -> "audio.AppAudioCaptureController#capture"
            2 -> "network.CellularRelay#availability"
            3 -> "overlay.GlassWidgetsOverlayService#visibility"
            4 -> "mqtt.MqttPublisherService#connection"
            else -> "trips.TripApiHandler#bootstrap"
        }
        c.event("state", if (up) "active" else "inactive", site = site) {
            if (!up && kind == 0) flag("stream_backlog")
            if (!up && kind == 5) flag("partial_response")
        }
    }
}
