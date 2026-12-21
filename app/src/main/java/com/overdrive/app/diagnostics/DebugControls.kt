package com.overdrive.app.diagnostics

import android.content.Context
import android.net.Uri
import android.os.Process
import android.view.Window
import java.io.OutputStream
import androidx.lifecycle.MutableLiveData
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Main-thread controls. Only the single storage worker can recover, rotate or export a session. */
internal abstract class DebugControls {
    protected abstract fun stored(root: File): List<File>
    protected abstract fun archive(directory: File, out: OutputStream, full: Boolean)
    protected abstract fun record(root: File, level: Int, limitMiB: Int)

    enum class State { OFF, STARTING, LOCAL, CONNECTED, SAVING, EXPORTING, SAVED, EXPORTED, FAILED }
    val state = MutableLiveData(State.OFF)
    val recording = MutableLiveData<((Window, Boolean) -> Unit)?>(null)
    val history = MutableLiveData<List<File>>(emptyList())
    val limits = listOf(16, 64, 256)
    private val worker by lazy {
        ThreadPoolExecutor(0, 1, 10L, TimeUnit.SECONDS, LinkedBlockingQueue()) {
            Thread(it, "DiagnosticWriter")
        }
    }
    @Volatile protected var stopRequested = false
        private set
    @Volatile private var busy = false
    @Volatile private var refreshing = false
    private fun root(context: Context) = File(context.noBackupFilesDir, "debug-sessions")

    fun refresh(context: Context) {
        if (busy || refreshing) return
        refreshing = true
        val app = context.applicationContext
        worker.execute {
            runCatching { history.postValue(stored(root(app))) }
                .onFailure { if (!busy) state.postValue(State.FAILED) }
            refreshing = false
        }
    }

    fun export(context: Context, directory: File, uri: Uri, full: Boolean) {
        if (busy || directory !in history.value.orEmpty()) return
        busy = true
        state.value = State.EXPORTING
        val app = context.applicationContext
        worker.execute {
            val result = runCatching {
                val stream = checkNotNull(app.contentResolver.openOutputStream(uri, "wt"))
                stream.use { archive(directory, it, full) }
            }
            busy = false
            state.postValue(if (result.isSuccess) State.EXPORTED else State.FAILED)
        }
    }

    fun start(context: Context, level: Int, limitMiB: Int) {
        if (busy || level !in 0..2 || limitMiB !in limits) return
        busy = true
        stopRequested = false
        state.value = State.STARTING
        val app = context.applicationContext
        worker.execute {
            val result = runCatching {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                val root = root(app)
                stored(root)
                record(root, level, limitMiB)
                history.postValue(stored(root))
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
}
