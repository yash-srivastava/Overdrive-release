package com.overdrive.app.launcher

import com.overdrive.app.logging.DaemonLogger
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Supplier

/** One task as ActivityTaskManager reports it. [visible] is its stack's (root task's) visibility. */
data class ClusterTask(val taskId: Int, val displayId: Int, val pkg: String, val visible: Boolean)

/**
 * Which display each task is on, read from ActivityTaskManager in one Binder call (daemon only, never a shell).
 * Evidence for tasks stranded on the cluster, and the background move that brings one back to the head unit.
 */
object ClusterTaskSnapshot {
    private val log by lazy { DaemonLogger.getInstance("ClusterTasks") }
    private const val SNAPSHOT_WAIT_MS = 250L
    private const val SETTLED_AFTER_MS = 1_500L
    /** The displays logged around projection opcodes: the head unit and the DI3 fission display. */
    private val OPCODE_DISPLAYS = intArrayOf(0, 1)
    private val busy = AtomicBoolean(false)
    private val worker: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ClusterTasks").apply { isDaemon = true } }
    }
    @Volatile private var atm: Any? = null

    /** Every task the system reports, or null when the list could not be read. */
    @JvmStatic
    fun read(): List<ClusterTask>? = try {
        val svc = service()
        val raw = if (svc == null) null else try {
            svc.javaClass.getMethod("getAllStackInfos").invoke(svc)
        } catch (_: NoSuchMethodException) {
            svc.javaClass.getMethod("getAllRootTaskInfos").invoke(svc)
        }
        when (raw) {
            is List<*> -> fromRootTasks(raw)
            is Array<*> -> fromRootTasks(raw.toList())
            else -> null
        }
    } catch (_: Throwable) {
        null
    }

    /** Android 10 StackInfo (taskIds, taskNames) or Android 12 RootTaskInfo (childTaskIds, childTaskNames). */
    @JvmStatic
    fun fromRootTasks(infos: List<*>): List<ClusterTask> {
        val out = ArrayList<ClusterTask>()
        for (info in infos) {
            if (info == null) continue
            val display = field(info, "displayId") as? Int ?: continue
            val ids = (field(info, "taskIds") ?: field(info, "childTaskIds")) as? IntArray ?: continue
            val names = (field(info, "taskNames") ?: field(info, "childTaskNames")) as? Array<*>
            val visible = field(info, "visible") as? Boolean ?: false
            for (i in ids.indices) {
                if (ids[i] <= 0) continue
                out += ClusterTask(ids[i], display, packageOf(names?.getOrNull(i) as? String), visible)
            }
        }
        return out
    }

    /** The package of a task name ("pkg/cls" or a bare package); "" for "unknown" or anything malformed. */
    @JvmStatic
    fun packageOf(taskName: String?): String {
        val pkg = taskName?.substringBefore('/')?.trim().orEmpty()
        if (pkg.isEmpty() || pkg == "unknown" || pkg.length > 255 || '.' !in pkg) return ""
        return if (pkg.all { it.isLetterOrDigit() || it == '.' || it == '_' }) pkg else ""
    }

    /** `d0[12 com.foo v, 40 com.bar] d1[41 com.overdrive.app v]`; `v` marks a visible stack. */
    @JvmStatic
    fun describe(tasks: List<ClusterTask>?, displays: IntArray): String {
        if (tasks == null) return "unavailable"
        return displays.joinToString(" ") { d ->
            tasks.filter { it.displayId == d }.joinToString(", ", "d$d[", "]") { t ->
                "${t.taskId} ${t.pkg.ifEmpty { "?" }}${if (t.visible) " v" else ""}"
            }
        }
    }

    /** Logs the task-to-display map for displays 0 and 1 before and after one projection opcode. */
    @JvmStatic
    fun <T> aroundOpcode(op: Int, send: Supplier<T>): T {
        logNow("before AutoContainer $op")
        try {
            return send.get()
        } finally {
            logNow("after AutoContainer $op")
            // An OEM reaction to the opcode (a task moving displays) can land a moment later.
            try {
                worker.schedule({ logOnWorker("$SETTLED_AFTER_MS ms after AutoContainer $op") },
                    SETTLED_AFTER_MS, TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Moves one task to the head unit without bringing it to the front: the root-task move first, then the
     * `am stack move-task` path for firmware without it. True once the task is off its display.
     */
    @JvmStatic
    fun moveToHeadUnitInBackground(taskId: Int, pkg: String): Boolean {
        if (taskId <= 0) return false
        if (ClusterFreeformWindow.moveTaskToDefaultDisplayBackground(taskId)) return true
        return packageOf(pkg) == pkg && AppLauncher.reparentToDisplay0(pkg)
    }

    /** Bounded: an opcode never waits longer than [SNAPSHOT_WAIT_MS] for evidence, nor behind a stuck read. */
    private fun logNow(label: String) {
        if (!busy.compareAndSet(false, true)) {
            log.info("tasks $label: previous read still running")
            return
        }
        val text = try {
            worker.submit<String> {
                try { describe(read(), OPCODE_DISPLAYS) } finally { busy.set(false) }
            }.get(SNAPSHOT_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (stopped: InterruptedException) {
            Thread.currentThread().interrupt()
            "unavailable (interrupted)"
        } catch (_: Throwable) {
            if (worker.isShutdown) busy.set(false)
            "unavailable (no answer in $SNAPSHOT_WAIT_MS ms)"
        }
        log.info("tasks $label: $text")
    }

    private fun logOnWorker(label: String) {
        if (!busy.compareAndSet(false, true)) return
        try {
            log.info("tasks $label: ${describe(read(), OPCODE_DISPLAYS)}")
        } finally {
            busy.set(false)
        }
    }

    private fun service(): Any? {
        atm?.let { return it }
        for (cls in arrayOf("android.app.ActivityTaskManager", "android.app.ActivityManager")) {
            try {
                val svc = Class.forName(cls).getMethod("getService").invoke(null)
                if (svc != null) {
                    atm = svc
                    return svc
                }
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun field(target: Any, name: String): Any? = try {
        target.javaClass.getField(name).get(target)
    } catch (_: Throwable) {
        null
    }
}
