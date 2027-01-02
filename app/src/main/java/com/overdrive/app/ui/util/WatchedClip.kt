package com.overdrive.app.ui.util

import com.overdrive.app.ui.model.RecordingFile

/** A clip the player can mark as watched, as the daemon names it. */
data class WatchedClip(val id: String, val sizeBytes: Long, val mp4Mtime: Long) {

    companion object {
        /** [clip] as a fragment argument; empty when there is nothing to mark: already watched, or not indexed. */
        fun toArg(clip: RecordingFile): String =
            if (clip.watched || clip.recordingId == null) "" else "${clip.recordingId} ${clip.sizeBytes} ${clip.mp4Mtime}"

        fun fromArg(arg: String): WatchedClip? = arg.split(' ').takeIf { it.size == 3 }
            ?.let { (id, size, mtime) -> WatchedClip(id, size.toLong(), mtime.toLong()) }
    }
}

/** Time played in one go, from the positions of a player read every [tickMs]: a seek starts it again. */
class PlayedTime(private val tickMs: Long) {
    private var lastMs = -1L
    private var playedMs = 0L

    fun reset() {
        lastMs = -1L
        playedMs = 0L
    }

    /** True once the clip counts as watched. [durationMs] <= 0: unknown. */
    fun tick(positionMs: Long, durationMs: Long): Boolean {
        val step = if (lastMs < 0) 0 else positionMs - lastMs
        lastMs = positionMs
        // A busy screen can read a few ticks late.
        playedMs = if (step in 0..4 * tickMs) playedMs + step else 0
        // The last moments of a short clip are played between two ticks.
        val needed = if (durationMs <= 0) WATCHED_AFTER_MS else (durationMs - 2 * tickMs).coerceIn(1, WATCHED_AFTER_MS)
        return playedMs >= needed
    }

    private companion object {
        /** Same as the timeline. */
        const val WATCHED_AFTER_MS = 3_000L
    }
}
