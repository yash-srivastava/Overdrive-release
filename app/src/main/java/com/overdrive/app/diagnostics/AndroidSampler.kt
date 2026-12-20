package com.overdrive.app.diagnostics

import android.net.TrafficStats
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.view.FrameMetrics
import android.view.Window
import com.overdrive.app.BuildConfig
import com.overdrive.app.daemon.CameraDaemon
import com.overdrive.app.monitor.PerformanceMonitor
import org.json.JSONObject
import java.io.Closeable
import java.io.File

internal object AndroidClock : TraceClock {
    override fun nanos() = SystemClock.elapsedRealtimeNanos()
    override fun threadCpuNanos() = Debug.threadCpuTimeNanos()
    override fun tid() = Process.myTid()
}

internal fun systemInfo(): JSONObject = JSONObject()
    .put("version", BuildConfig.VERSION_NAME).put("build", BuildConfig.BUILD_TYPE)
    .put("revision", BuildConfig.SOURCE_SHA).put("dirty", BuildConfig.SOURCE_DIRTY)
    .put("sdk", Build.VERSION.SDK_INT).put("android", Build.VERSION.RELEASE)
    .put("hardware", Build.HARDWARE).put("model", Build.MODEL).put("abi", Build.SUPPORTED_ABIS.firstOrNull())
    .put("cores", Runtime.getRuntime().availableProcessors()).put("maxHeapBytes", Runtime.getRuntime().maxMemory())
    .put("ticksPerSecond", Os.sysconf(OsConstants._SC_CLK_TCK))
    .put("pageBytes", Os.sysconf(OsConstants._SC_PAGESIZE))

internal class AndroidSampler(private val capture: Capture, private val storage: File?) : Closeable {
    private val daemon = capture.role == "camera"
    private val thread = HandlerThread("DiagnosticSampler", Process.THREAD_PRIORITY_BACKGROUND)
    private val main = Looper.getMainLooper()?.let { Handler(it) }
    private val proc = ProcessStats()
    private val trends = Trends()
    private var lastCpu = Process.getElapsedCpuTime()
    private var lastTime = SystemClock.elapsedRealtime()
    private var trafficAvailable = true
    private var nextSample = 0L
    private var nextDeep = 0L
    private var blocked = emptySet<Long>()
    private var frameStart = lastTime
    private var frames = 0
    private var maxNs = 0L
    private var totalNs = 0L
    private var slow = 0
    private var missing = 0
    private var pingMs = 0L
    @Volatile private var waiting = false
    private val ack = Runnable { waiting = false }
    private val client = "debugModeLocal"
    private lateinit var worker: Handler
    @Volatile private var stopped = false

    private val listener = Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
        val ns = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
        if (ns >= 0) {
            frames++
            missing += dropped
            totalNs += ns
            maxNs = maxOf(maxNs, ns)
            if (ns > 32_000_000) slow++
            if (capture.detail == Detail.EXHAUSTIVE || ns > 100_000_000) {
                capture.event("render", "frame", if (ns > 100_000_000) 3 else 0, "ui.MainActivity#draw") {
                    put("durationNs", ns).put("drawNs", metrics.getMetric(FrameMetrics.DRAW_DURATION))
                    put("layoutNs", metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION))
                    if (Build.VERSION.SDK_INT >= 31) put("gpuNs", metrics.getMetric(FrameMetrics.GPU_DURATION))
                    if (ns > 100_000_000) put("anomaly", "slow_frame")
                }
            }
        }
    }

    fun attach(window: Window) { if (!stopped) window.addOnFrameMetricsAvailableListener(listener, worker) }
    fun detach(window: Window) { runCatching { window.removeOnFrameMetricsAvailableListener(listener) } }

    fun start() {
        thread.start()
        worker = Handler(thread.looper)
        worker.post(::tick)
    }

    private fun tick() {
        if (stopped) return
        try {
            val now = SystemClock.elapsedRealtime()
            if (main != null && !waiting) {
                pingMs = SystemClock.uptimeMillis()
                waiting = true
                main.post(ack)
            } else if (main != null) {
                val lag = SystemClock.uptimeMillis() - pingMs
                if (lag >= 1000) {
                    val frames = main.looper.thread.stackTrace
                    capture.event("watchdog", "main", 3, "runtime.Looper#dispatch") {
                        put("delayMs", lag).put("anomaly", "main_stall")
                        put("stack", frames.take(96).joinToString("\n").take(12000))
                    }
                }
            }
            if (now >= nextSample) {
                val start = AndroidClock.nanos()
                val cpu = AndroidClock.threadCpuNanos()
                val deep = now >= nextDeep
                nextSample = now + capture.detail.intervalMs
                if (deep) nextDeep = now + 10_000
                sample(now, deep)
                capture.event("overhead", "sampling") {
                    put("sampleNs", AndroidClock.nanos() - start)
                    put("sampleCpuNs", AndroidClock.threadCpuNanos() - cpu)
                    put("producerNs", capture.producerNanos.getAndSet(0))
                    put("queue", capture.pending).put("dropped", capture.drops.get())
                }
            }
        } catch (e: Exception) {
            capture.event("metrics", "unavailable", 3, failure = e)
        } finally {
            if (!stopped) worker.postDelayed(::tick, 500)
        }
    }

    private fun sample(now: Long, deep: Boolean) {
        val cpu = Process.getElapsedCpuTime()
        val runtime = Runtime.getRuntime()
        val heap = runtime.totalMemory() - runtime.freeMemory()
        val pct = (cpu - lastCpu) * 100 / maxOf(1, now - lastTime)
        lastTime = now
        lastCpu = cpu
        val stats = runCatching { Debug.getRuntimeStats() }.getOrNull().orEmpty()
        val gc = stats["art.gc.gc-count"]?.toLongOrNull() ?: -1
        val sample = JSONObject().put("cpuPct", pct).put("heapBytes", heap)
            .put("committedBytes", runtime.totalMemory()).put("nativeBytes", Debug.getNativeHeapAllocatedSize())
            .put("gcCount", gc).put("gcMs", stats["art.gc.gc-time"]?.toLongOrNull())
            .put("allocatedBytes", stats["art.gc.bytes-allocated"]?.toLongOrNull())
            .put("freedBytes", stats["art.gc.bytes-freed"]?.toLongOrNull())
        // app_process may have no network stats service. The remaining probes are independent.
        if (trafficAvailable) {
            try {
                sample.put("uidRxBytes", TrafficStats.getUidRxBytes(Process.myUid()))
                    .put("uidTxBytes", TrafficStats.getUidTxBytes(Process.myUid()))
            } catch (_: Exception) {
                trafficAvailable = false
            }
        }
        if (!trafficAvailable) sample.put("uidTrafficAvailable", false)
        storage?.let { sample.put("freeBytes", it.usableSpace) }
        runCatching { proc.read(sample, capture.detail != Detail.STANDARD) }
        if (deep) {
            runCatching {
                val mem = Debug.MemoryInfo()
                Debug.getMemoryInfo(mem)
                sample.put("pssKb", mem.totalPss).put("graphicsKb", mem.getMemoryStat("summary.graphics")?.toLongOrNull())
            }
            if (daemon) runCatching { proc.daemons(sample) }
            if (capture.detail == Detail.EXHAUSTIVE) runCatching { stacks() }
        }
        val trend = trends.observe(heap, gc, sample.optLong("fds", -1), sample.optLong("threads", -1))
        when {
            trend != null -> sample.put("anomaly", trend)
            heap > runtime.maxMemory() * 9 / 10 -> sample.put("anomaly", "heap_pressure")
            pct > 85 * runtime.availableProcessors() -> sample.put("anomaly", "cpu_pressure")
        }
        if (daemon) {
            runCatching {
                val monitor = PerformanceMonitor.getInstance()
                synchronized(this) { if (!stopped) monitor.clientHeartbeat(client) }
                monitor.latestSnapshot?.let { sample.put("hardware", it.toJson()) }
            }
            CameraDaemon.getGpuPipeline()?.let { pipeline ->
                val last = pipeline.lastEncodedFrameMs
                val writing = pipeline.isEncoderWriting
                sample.put("pipeline", JSONObject().put("running", pipeline.isRunning)
                    .put("generation", pipeline.lifecycleGeneration).put("recording", pipeline.isRecording)
                    .put("writing", writing).put("streaming", pipeline.isStreamingEnabled)
                    .put("targetFps", pipeline.cameraTargetFps).put("lastEncodedMs", last)
                    .put("lastDiskWriteMs", pipeline.lastDiskWrittenMs))
                if (writing && last > 0 && System.currentTimeMillis() - last > 5000) {
                    sample.put("anomaly", "encoder_stall")
                }
            }
        } else if (now > frameStart) {
            if (frames > 0) capture.event("frames", "window", site = "ui.MainActivity#draw") {
                put("frames", frames).put("fps", frames * 1000.0 / (now - frameStart))
                put("slow32ms", slow).put("maxFrameNs", maxNs).put("meanNs", totalNs / frames)
                put("missedCallbacks", missing)
            }
            frames = 0; maxNs = 0; totalNs = 0; missing = 0; slow = 0; frameStart = now
        }
        capture.event("metrics", "process", if (sample.has("anomaly")) 3 else 2) {
            sample.keys().forEach { key -> put(key, sample.get(key)) }
        }
    }

    @Suppress("DEPRECATION") // Thread.threadId() is unavailable on the oldest supported devices.
    private fun stacks() {
        val current = mutableSetOf<Long>()
        var runnable = 0
        for ((target, stack) in Thread.getAllStackTraces()) {
            val waitingOnLock = target.state == Thread.State.BLOCKED
            if (waitingOnLock) current.add(target.id)
            if (!waitingOnLock && (target.state != Thread.State.RUNNABLE || runnable++ >= 12)) continue
            val stuck = target.id in blocked
            capture.event("concurrency", "stack", if (stuck) 3 else 0) {
                put("javaThreadId", target.id).put("state", target.state.name)
                put("stack", stack.take(32).joinToString("\n").take(4096))
                if (stuck) put("anomaly", "repeated_lock_wait")
            }
        }
        blocked = current
    }

    override fun close() {
        synchronized(this) { stopped = true }
        main?.removeCallbacks(ack)
        thread.quit()
        if (daemon) runCatching { PerformanceMonitor.getInstance().clientDisconnected(client) }
    }
}
