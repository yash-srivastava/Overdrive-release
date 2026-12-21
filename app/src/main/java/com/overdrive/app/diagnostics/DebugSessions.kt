package com.overdrive.app.diagnostics

import android.os.Process
import android.os.SystemClock
import java.io.File
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal object DebugSessions : DebugControls() {
    override fun stored(root: File) = SessionJournal.history(root)
    override fun archive(directory: File, out: OutputStream, full: Boolean) =
        SessionJournal.export(directory, out, full)

    override fun record(root: File, level: Int, limitMiB: Int) {
        val id = UUID.randomUUID().toString()
        val capture = Capture(id, Detail.entries[level], "app", Process.myPid())
        SessionJournal(root, id, limitMiB * 1048576L).use { journal ->
            record(capture, journal, limitMiB)
        }
    }

    private fun record(capture: Capture, journal: SessionJournal, limitMiB: Int) {
        val flushed = CountDownLatch(1)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val writer = Thread.currentThread()
        val handler = Thread.UncaughtExceptionHandler { thread, error ->
            try {
                DebugTrace.fatal(error)
                if (thread !== writer) flushed.await(350, TimeUnit.MILLISECONDS)
            } finally {
                previous?.uncaughtException(thread, error)
            }
        }
        val sampler = capture.sampler(journal.directory)
        val feed = FeedReader(capture) { connected ->
            if (!stopRequested && DebugTrace.active === capture) state.postValue(if (connected) State.CONNECTED else State.LOCAL)
        }
        try {
            capture.event("session", "start", site = "diagnostics.DebugSessions#record") {
                put("system", systemInfo()).put("detail", capture.detail.name).put("limitMiB", limitMiB)
            }
            journal.append(checkNotNull(capture.poll()))
            journal.flush(true)
            Thread.setDefaultUncaughtExceptionHandler(handler)
            sampler.start()
            DebugTrace.active = capture
            DebugTrace.sampler = sampler
            recording.postValue { window, attach ->
                if (attach) sampler.attach(window) else sampler.detach(window)
            }
            if (!stopRequested) state.postValue(State.LOCAL)
            feed.start()
            var nextFlush = 0L
            var nextSync = 0L
            var writeNs = 0L
            var cpuNs = 0L
            while (!stopRequested) {
                val row = capture.poll(100)
                val start = AndroidClock.nanos()
                val cpu = AndroidClock.threadCpuNanos()
                if (row != null) journal.append(row)
                val now = SystemClock.elapsedRealtime()
                val fatal = row?.optString("severity") == "FATAL"
                if (now >= nextFlush || fatal) {
                    journal.flush(now >= nextSync || fatal)
                    nextFlush = now + 500
                    if (fatal && row?.optString("event") == "uncaught" && row.optString("process") == "app") flushed.countDown()
                    if (now >= nextSync) {
                        journal.checkSpace()
                        capture.event("overhead", "writer", site = "diagnostics.DebugSessions#record") {
                            put("writeNs", writeNs).put("writerCpuNs", cpuNs).put("bytes", journal.bytes)
                            put("rotatedOut", journal.rotatedOut).put("dropped", capture.drops.get())
                        }
                        writeNs = 0
                        cpuNs = 0
                        nextSync = now + 2000
                    }
                }
                writeNs += AndroidClock.nanos() - start
                cpuNs += AndroidClock.threadCpuNanos() - cpu
            }
        } finally {
            DebugTrace.sampler = null
            DebugTrace.active = null
            recording.postValue(null)
            if (Thread.getDefaultUncaughtExceptionHandler() === handler) Thread.setDefaultUncaughtExceptionHandler(previous)
            sampler.close()
            feed.finish { capture.poll(10)?.let(journal::append) }
        }
        while (true) journal.append(capture.poll() ?: break)
        capture.event("session", "stop", site = "diagnostics.DebugSessions#record") { capture.report(this) }
        capture.closed = true
        while (true) journal.append(capture.poll() ?: break)
        journal.finish("stopped")
    }
}
