package com.overdrive.app.diagnostics

import org.json.JSONObject
import java.io.File

/** Writer-owned. Protect one incident against eviction from the rolling event segments. */
internal class IncidentHistory(private val directory: File, private val limit: Int = 512 * 1024) {
    private data class Entry(val time: Long, val bytes: ByteArray)
    private val ring = ArrayDeque<Entry>()
    private var size = 0
    private var latest = 0L
    private var trigger = -1L
    private var until = -1L
    private var priority = -1
    private var cooldown = -1L
    private var clipped = false
    private var clippedAt = -1L
    private var post = 0
    private val selected = ArrayList<ByteArray>()

    fun observe(row: JSONObject, data: ByteArray) {
        latest = maxOf(latest, row.optLong("monoNs"))
        if (until >= 0 && latest > until) finish()
        ring.addLast(Entry(latest, data))
        size += data.size
        while (size > limit / 2 || ring.first().time < latest - 60 * SECOND) {
            val old = ring.removeFirst()
            size -= old.bytes.size
            clippedAt = old.time
            if (ring.isEmpty()) break
        }
        // A more severe incident takes over even during follow-up or cooldown.
        val rank = when (row.optString("severity")) {
            "FATAL" -> 2
            "ERROR" -> 1
            else -> if (row.has("anomaly")) 0 else -1
        }
        if (until >= 0 && rank <= priority) {
            if (post + data.size <= limit / 2) {
                selected.add(data)
                post += data.size
            } else clipped = true
        } else if (rank >= 0 && (rank > priority || (rank == priority && latest >= cooldown))) {
            priority = rank
            selected.clear()
            trigger = latest
            until = trigger + 20 * SECOND
            cooldown = trigger + 90 * SECOND
            clipped = clippedAt >= 0 && clippedAt >= latest - 60 * SECOND
            ring.forEach { selected.add(it.bytes) }
            post = 0
            save(false)
        }
    }

    private fun save(complete: Boolean) {
        val temp = File(directory, "incident.part")
        SessionJournal.compress(temp, File(directory, "incident.z")) { sink ->
            val meta = JSONObject().put("triggerNs", trigger).put("clipped", clipped)
                .put("followUpComplete", complete).put("rows", selected.size)
            sink.write((meta.toString() + "\n").toByteArray())
            selected.forEach { sink.write(it) }
        }
    }

    fun finish() {
        if (until < 0) return
        save(latest >= until)
        selected.clear()
        until = -1L
    }

    private companion object {
        const val SECOND = 1_000_000_000L
    }
}
