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

internal fun systemInfo(): JSONObject = JSONObject()
    .put("version", BuildConfig.VERSION_NAME).put("build", BuildConfig.BUILD_TYPE)
    .put("revision", BuildConfig.SOURCE_SHA).put("dirty", BuildConfig.SOURCE_DIRTY)
    .put("sdk", Build.VERSION.SDK_INT).put("android", Build.VERSION.RELEASE)
    .put("hardware", Build.HARDWARE).put("model", Build.MODEL).put("abi", Build.SUPPORTED_ABIS.firstOrNull())
    .put("cores", Runtime.getRuntime().availableProcessors()).put("maxHeapBytes", Runtime.getRuntime().maxMemory())
    .put("ticksPerSecond", Os.sysconf(OsConstants._SC_CLK_TCK))
    .put("pageBytes", Os.sysconf(OsConstants._SC_PAGESIZE))

internal class AndroidSampler(
    private val intervalMs: Long,
    private val detailed: Boolean,
    private val exhaustive: Boolean,
    private val storage: File?,
    private val emit: (String, String, Int, String, JSONObject) -> Unit
) : Closeable {
    private val daemon = storage == null
    private val thread = HandlerThread("DiagnosticSampler", Process.THREAD_PRIORITY_BACKGROUND)
    private val main = Looper.getMainLooper()?.let { Handler(it) }
    private val proc = ProcessStats()
    private val pressure = SystemPressure(intervalMs)
    private var trends = Trends()
    private var lastCpu = Process.getElapsedCpuTime()
    private var lastTime = SystemClock.elapsedRealtime()
    private var trafficAvailable = true
    private var nextSample = 0L
    private var nextDeep = 0L
    private var blocked = emptySet<Long>()
    private var frameStart = SystemClock.uptimeMillis()
    private val ui = TimingWindow("ui.MainActivity#draw")
    val pipeline = if (daemon) PipelineStats() else null
    val swaps = TimingWindow("camera.EGLCore#swapBuffers")
    val inference = TimingWindow.inference()
    private val windows = if (daemon) listOf(swaps, inference) else listOf(ui, swaps, inference)
    private var pingMs = 0L
    private var reported = false
    @Volatile private var waiting = false
    private val ack = Runnable { waiting = false }
    private lateinit var worker: Handler
    @Volatile private var stopped = false

    private val listener = Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
        ui.add(metrics.getMetric(FrameMetrics.TOTAL_DURATION), dropped,
            metrics.getMetric(FrameMetrics.DRAW_DURATION), metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION),
            if (Build.VERSION.SDK_INT >= 31) metrics.getMetric(FrameMetrics.GPU_DURATION) else -1)
    }

    @Synchronized private fun flushWindows(now: Long) {
        val duration = now - frameStart
        if (duration <= 0) return
        for (window in windows) {
            val row = window.drain(duration) ?: continue
            emit("frames", "window", if (row.has("anomaly")) 3 else 2, window.site, row)
        }
        pipeline?.drain(duration)?.let { row ->
            emit("camera", "stages", if (row.has("anomaly")) 3 else 2, "surveillance.GpuMosaicRecorder#pipeline", row)
        }
        frameStart = now
    }

    private fun event(category: String, name: String, severity: Int = 2,
                      site: String = "diagnostics.AndroidSampler#sample", fields: JSONObject.() -> Unit) {
        emit(category, name, severity, site, JSONObject().apply(fields))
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
                reported = false
                main.post(ack)
            } else if (main != null) {
                val lag = SystemClock.uptimeMillis() - pingMs
                if (lag >= 1000 && !reported) {
                    reported = true
                    val frames = main.looper.thread.stackTrace
                    event("watchdog", "main", 3, "runtime.Looper#dispatch") {
                        put("delayMs", lag).put("anomaly", "main_stall")
                        put("stack", frames.take(96).joinToString("\n").take(12000))
                    }
                }
            }
            if (now >= nextSample) {
                val start = SystemClock.elapsedRealtimeNanos()
                val cpu = Debug.threadCpuTimeNanos()
                val deep = now >= nextDeep
                nextSample = now + intervalMs
                if (deep) nextDeep = now + 10_000
                flushWindows(SystemClock.uptimeMillis())
                sample(deep)
                event("overhead", "sampling") {
                    put("sampleNs", SystemClock.elapsedRealtimeNanos() - start)
                    put("sampleCpuNs", Debug.threadCpuTimeNanos() - cpu)
                }
            }
        } catch (failure: Throwable) {
            runCatching { event("metrics", "unavailable", 3) { put("type", failure.javaClass.name) } }
        } finally {
            if (!stopped) worker.postDelayed(::tick, 500)
        }
    }

    private fun sample(deep: Boolean) {
        // Keep all three readings together, after any watchdog or frame work.
        val now = SystemClock.elapsedRealtime()
        val awake = SystemClock.uptimeMillis()
        val wall = System.currentTimeMillis()
        val cpu = Process.getElapsedCpuTime()
        val runtime = Runtime.getRuntime()
        val heap = runtime.totalMemory() - runtime.freeMemory()
        val pct = (cpu - lastCpu) * 100 / maxOf(1, now - lastTime)
        lastTime = now
        lastCpu = cpu
        val stats = runCatching { Debug.getRuntimeStats() }.getOrNull().orEmpty()
        val gc = stats["art.gc.gc-count"]?.toLongOrNull() ?: -1
        val sample = JSONObject().put("heapBytes", heap)
            .put("committedBytes", runtime.totalMemory()).put("nativeBytes", Debug.getNativeHeapAllocatedSize())
            .put("gcCount", gc).put("gcMs", stats["art.gc.gc-time"]?.toLongOrNull())
            .put("allocatedBytes", stats["art.gc.bytes-allocated"]?.toLongOrNull())
            .put("freedBytes", stats["art.gc.bytes-freed"]?.toLongOrNull())
        // app_process may have no network stats service. The remaining probes are independent.
        val gap = pressure.clocks(sample, now, awake, wall)
        if (gap) {
            proc.reset()
            trends = Trends()
        } else sample.put("cpuPct", pct)
        if (trafficAvailable) {
            try {
                val rx = TrafficStats.getUidRxBytes(Process.myUid())
                val tx = TrafficStats.getUidTxBytes(Process.myUid())
                if (rx < 0 || tx < 0) trafficAvailable = false
                else sample.put("uidRxBytes", rx).put("uidTxBytes", tx)
            } catch (_: Exception) {
                trafficAvailable = false
            }
        }
        if (!trafficAvailable) sample.put("uidTrafficAvailable", false)
        storage?.let { sample.put("freeBytes", it.usableSpace) }
        runCatching { proc.read(sample, detailed) }
        if (deep && daemon) runCatching { proc.daemons(sample) }
        val saturated = pressure.observe(sample)
        if (deep && exhaustive && !saturated) runCatching { stacks() }
        val trend = trends.observe(heap, gc, sample.optLong("fds", -1), sample.optLong("threads", -1))
        if (trend != null) sample.flag(trend)
        if (heap > runtime.maxMemory() * 9 / 10) sample.flag("heap_pressure")
        if (!gap && pct > 85 * runtime.availableProcessors()) sample.flag("cpu_pressure")
        if (daemon) {
            runCatching {
                // Passively reuse a recent snapshot. A heartbeat would enable PSS polling.
                sample.put("hardwareSource", "unavailable")
                PerformanceMonitor.getInstance().latestSnapshot?.let {
                    val age = System.currentTimeMillis() - it.timestamp
                    sample.put("hardwareAgeMs", age)
                    if (age in 0L..10_000L) sample.put("hardware", it.toJson()).put("hardwareSource", "cached")
                    else sample.put("hardwareSource", "stale")
                }
            }
            CameraDaemon.getGpuPipeline()?.let { pipeline ->
                this.pipeline?.generation(pipeline.lifecycleGeneration)
                val recorder = pipeline.recordingEncoder
                val last = recorder?.lastEncodedFrameElapsedMs ?: 0L
                val writing = pipeline.isEncoderWriting
                sample.put("pipeline", JSONObject().put("running", pipeline.isRunning)
                    .put("generation", pipeline.lifecycleGeneration).put("recording", pipeline.isRecording)
                    .put("writing", writing).put("streaming", pipeline.isStreamingEnabled)
                    .put("targetFps", pipeline.cameraTargetFps)
                    .put("queue", recorder?.muxerQueueDepth).put("drops", recorder?.muxerDropCount)
                    .put("encodedAgeMs", if (last in 1..now) now - last else null))
                pressure.encoder(sample, writing && recorder != null, pipeline.lifecycleGeneration.toLong(), last)
            }
        }
        emit("metrics", "process", if (sample.has("anomaly")) 3 else 2,
            "diagnostics.AndroidSampler#sample", sample)
    }

    @Suppress("DEPRECATION") // Thread.threadId() is unavailable on the oldest supported devices.
    private fun stacks() {
        val current = mutableSetOf<Long>()
        var runnable = 0
        var remaining = 24
        for ((target, stack) in Thread.getAllStackTraces()) {
            val waitingOnLock = target.state == Thread.State.BLOCKED
            if (waitingOnLock) current.add(target.id)
            if (!waitingOnLock && (target.state != Thread.State.RUNNABLE || runnable++ >= 12)) continue
            if (remaining-- == 0) break
            val stuck = target.id in blocked
            event("concurrency", "stack", if (stuck) 3 else 0) {
                put("javaThreadId", target.id).put("state", target.state.name)
                put("stack", stack.take(32).joinToString("\n").take(4096))
                if (stuck) put("anomaly", "repeated_lock_wait")
            }
        }
        blocked = current
    }

    override fun close() {
        stopped = true
        main?.removeCallbacks(ack)
        thread.quit()
        flushWindows(SystemClock.uptimeMillis())
    }
}
