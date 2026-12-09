package com.overdrive.app.launcher

import android.hardware.display.DisplayManager
import com.overdrive.app.daemon.CameraDaemon
import com.overdrive.app.logging.DaemonLogger
import java.util.Locale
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
    private const val MOVE_CHECKS = 3
    private const val MOVE_CHECK_MS = 120L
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

    /** `d0 4 tasks d1[41 com.overdrive.app v, 40 ?]`: the head unit as a count, [cluster] displays in full; `v` = visible. */
    @JvmStatic
    fun describe(tasks: List<ClusterTask>?, cluster: Collection<Int>): String {
        if (tasks == null) return "unavailable"
        val full = cluster.filter { it > 0 }.distinct().sorted().map { d ->
            tasks.filter { it.displayId == d }.joinToString(", ", "d$d[", "]") { t ->
                "${t.taskId} ${t.pkg.ifEmpty { "?" }}${if (t.visible) " v" else ""}"
            }
        }
        return (listOf("d0 ${tasks.count { it.displayId == 0 }} tasks") + full).joinToString(" ")
    }

    /** The displays named fission when any is known, else every other display the task list reports. */
    @JvmStatic
    fun clusterDisplays(tasks: List<ClusterTask>?, named: Collection<Int>): List<Int> =
        (named.takeIf { it.isNotEmpty() } ?: tasks.orEmpty().map { it.displayId }).filter { it > 0 }.distinct().sorted()

    /** Logs the head unit's task count and the cluster displays' tasks before and after one projection opcode. */
    @JvmStatic
    fun <T> aroundOpcode(op: Int, send: Supplier<T>): T {
        logNow("before AutoContainer $op")
        try {
            return send.get()
        } finally {
            // Neither read delays the opcode's caller; an OEM reaction (a task moving displays) can land a moment later.
            later("after AutoContainer $op", 0L)
            later("$SETTLED_AFTER_MS ms after AutoContainer $op", SETTLED_AFTER_MS)
        }
    }

    /**
     * Moves exactly [taskId] to the head unit without bringing it to the front: the root-task move first, then
     * `am stack move-task` for firmware without it, only while the task still belongs to [pkg]. True once it is off
     * its display.
     */
    @JvmStatic
    fun moveToHeadUnitInBackground(taskId: Int, pkg: String): Boolean {
        if (taskId <= 0) return false
        if (ClusterFreeformWindow.moveTaskToDefaultDisplayBackground(taskId)) return true
        val task = read()?.firstOrNull { it.taskId == taskId } ?: return false
        if (task.displayId == 0) return true
        if (task.pkg.isEmpty() || task.pkg != packageOf(pkg) || !AppLauncher.moveTaskToDisplay0Background(taskId)) return false
        repeat(MOVE_CHECKS) {
            val now = read() ?: return false
            if (now.none { it.taskId == taskId && it.displayId != 0 }) return true
            try {
                Thread.sleep(MOVE_CHECK_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return false
    }

    /** Bounded: an opcode never waits longer than [SNAPSHOT_WAIT_MS] for evidence, nor behind a stuck read. */
    private fun logNow(label: String) {
        if (!busy.compareAndSet(false, true)) {
            log.info("tasks $label: previous read still running")
            return
        }
        val text = try {
            worker.submit<String> {
                try { describeNow() } finally { busy.set(false) }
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

    private fun later(label: String, delayMs: Long) {
        try {
            worker.schedule({ logOnWorker(label) }, delayMs, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        }
    }

    private fun logOnWorker(label: String) {
        if (!busy.compareAndSet(false, true)) return
        try {
            log.info("tasks $label: ${describeNow()}")
        } finally {
            busy.set(false)
        }
    }

    private fun describeNow(): String {
        val tasks = read()
        return describe(tasks, clusterDisplays(tasks, fissionByName()))
    }

    /** Live displays named fission (not DiLink 5's shared surface); empty when the daemon cannot list them. */
    @JvmStatic
    fun fissionByName(): List<Int> = try {
        val displays = CameraDaemon.getAppContext()?.getSystemService(DisplayManager::class.java)?.displays
        displays.orEmpty().filter { d ->
            val name = d.name.orEmpty().lowercase(Locale.ROOT)
            d.displayId > 0 && "fission" in name && "shared_fission" !in name
        }.map { it.displayId }
    } catch (_: Throwable) {
        emptyList()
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
