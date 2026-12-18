package com.overdrive.app.launcher.adb

/**
 * BYD100F restore outcomes for the uploadable daemon log; the app process's own log is not
 * uploaded. The daemon is down while ADB is off, so lines wait here and are retried for a few
 * minutes after each new line or [kick].
 */
internal class AdbRestoreDiagnostics(
    private val send: (String) -> Boolean,
    private val schedule: (delayMs: Long, task: () -> Unit) -> Unit,
    private val nowMs: () -> Long,
    private val stamp: () -> String,
) {
    private val pending = ArrayDeque<String>()
    private var lastBody: String? = null
    private var lastAtMs = 0L
    private var draining = false
    private var failures = 0

    /** Queues one outcome. The same outcome again within a minute is the same flap and is dropped. */
    fun add(body: String) {
        synchronized(this) {
            val now = nowMs()
            if (body == lastBody && now - lastAtMs < REPEAT_MS) return
            lastBody = body
            lastAtMs = now
            if (pending.size >= MAX_PENDING) pending.removeFirst()
            pending.addLast("[${stamp()}] $body")
            failures = 0
        }
        kick()
    }

    /** Resumes delivery of queued lines, e.g. when ADB and the daemon may be back. */
    fun kick() {
        synchronized(this) {
            if (draining || pending.isEmpty()) return
            draining = true
            failures = 0
        }
        schedule(0L, ::drain)
    }

    private fun drain() {
        while (true) {
            val line = synchronized(this) {
                pending.firstOrNull().also { if (it == null) draining = false }
            } ?: return
            if (try { send(line) } catch (_: Exception) { false }) {
                synchronized(this) { if (pending.firstOrNull() === line) pending.removeFirst() }
                continue
            }
            val retry = synchronized(this) { (++failures < MAX_FAILURES).also { draining = it } }
            if (retry) schedule(RETRY_MS, ::drain)
            return
        }
    }

    internal companion object {
        const val MAX_PENDING = 8
        const val MAX_FAILURES = 20
        const val RETRY_MS = 15_000L
        const val REPEAT_MS = 60_000L
    }
}
