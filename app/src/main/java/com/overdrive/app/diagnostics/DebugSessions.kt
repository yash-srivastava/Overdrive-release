package com.overdrive.app.diagnostics

import android.content.Context
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import androidx.lifecycle.MutableLiveData
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Main-thread controls. Only the single storage worker can recover, rotate or export a session. */
internal object DebugSessions {
    enum class State { OFF, STARTING, LOCAL, CONNECTED, SAVING, EXPORTING, SAVED, EXPORTED, FAILED }
    val state = MutableLiveData(State.OFF)
    val recording = MutableLiveData<AndroidSampler?>(null)
    val history = MutableLiveData<List<File>>(emptyList())
    val limits = listOf(16, 64, 256)
    private val worker = ThreadPoolExecutor(0, 1, 10L, TimeUnit.SECONDS, LinkedBlockingQueue()) {
        Thread(it, "DiagnosticWriter")
    }
    @Volatile private var stopRequested = false
    @Volatile private var busy = false
    private fun root(context: Context) = File(context.noBackupFilesDir, "debug-sessions")

    fun refresh(context: Context) {
        if (busy) return
        val app = context.applicationContext
        worker.execute {
            runCatching { history.postValue(SessionJournal.history(root(app))) }
                .onFailure { state.postValue(State.FAILED) }
        }
    }

    fun export(context: Context, directory: File, uri: Uri) {
        if (busy || directory !in history.value.orEmpty()) return
        busy = true
        state.value = State.EXPORTING
        val app = context.applicationContext
        worker.execute {
            val result = runCatching {
                val stream = checkNotNull(app.contentResolver.openOutputStream(uri, "wt"))
                stream.use { SessionJournal.export(directory, it) }
            }
            busy = false
            state.postValue(if (result.isSuccess) State.EXPORTED else State.FAILED)
        }
    }

    fun start(context: Context, detail: Detail, limitMiB: Int) {
        if (busy || limitMiB !in limits) return
        busy = true
        stopRequested = false
        state.value = State.STARTING
        val app = context.applicationContext
        worker.execute {
            val result = runCatching {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                val root = root(app)
                SessionJournal.history(root)
                val id = UUID.randomUUID().toString()
                val capture = Capture(id, detail, "app", Process.myPid(), AndroidClock)
                SessionJournal(root, id, limitMiB * 1048576L).use { journal ->
                    record(capture, journal, limitMiB)
                }
                history.postValue(SessionJournal.history(root))
            }
            busy = false
            state.postValue(if (result.isSuccess) State.SAVED else State.FAILED)
        }
    }

    fun stop() {
        if (!busy || (state.value ?: State.OFF) !in listOf(State.STARTING, State.CONNECTED, State.LOCAL)) return
        stopRequested = true
        state.value = State.SAVING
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
        val sampler = AndroidSampler(capture, journal.directory)
        val feed = FeedReader(capture) { connected ->
            if (!stopRequested) state.postValue(if (connected) State.CONNECTED else State.LOCAL)
        }
        try {
            capture.event("session", "start") {
                put("system", systemInfo()).put("detail", capture.detail.name).put("limitMiB", limitMiB)
            }
            journal.append(checkNotNull(capture.poll()))
            journal.flush(true)
            Thread.setDefaultUncaughtExceptionHandler(handler)
            sampler.start()
            DebugTrace.active = capture
            recording.postValue(sampler)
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
                        capture.event("overhead", "writer") {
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
            stopRequested = true
            DebugTrace.active = null
            recording.postValue(null)
            if (Thread.getDefaultUncaughtExceptionHandler() === handler) Thread.setDefaultUncaughtExceptionHandler(previous)
            sampler.close()
            feed.close()
        }
        while (true) journal.append(capture.poll() ?: break)
        capture.event("session", "stop") { put("dropped", capture.drops.get()) }
        capture.closed = true
        while (true) journal.append(capture.poll() ?: break)
        journal.finish("stopped")
    }
}
