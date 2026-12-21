package com.overdrive.app.diagnostics

import android.os.Process
import com.overdrive.app.remote.RemoteDevViewBridgeAuth
import org.json.JSONObject
import java.io.BufferedReader
import java.io.Closeable
import java.io.EOFException
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** A local, app-UID-only subscription. The daemon keeps no files and the socket owns its lifetime. */
object DaemonFeed {
    private val subscribed = AtomicBoolean()

    internal fun previousExit(value: String?, expected: Int): JSONObject? {
        if (expected <= 0 || value == null || value.length > 40) return null
        val parts = value.split(',')
        if (parts.size != 3 || parts[0].toIntOrNull() != expected) return null
        val status = parts[1].toIntOrNull()?.takeIf { it in 0..255 } ?: return null
        val lifetime = parts[2].toLongOrNull()?.takeIf { it >= 0 } ?: return null
        return JSONObject().put("previousPid", expected).put("exitStatus", status).put("lifetimeSec", lifetime)
    }

    @JvmStatic fun serve(socket: Socket, input: BufferedReader, output: PrintWriter, request: JSONObject) {
        socket.use {
            if (!subscribed.compareAndSet(false, true)) return
            try {
                socket.soTimeout = 3500
                val id = UUID.fromString(request.getString("session")).toString()
                val nonce = UUID.fromString(request.getString("challenge")).toString()
                val detail = Detail.valueOf(request.getString("detail"))
                output.println(RemoteDevViewBridgeAuth.sign(JSONObject().put("debugChallenge", nonce)))
                if (input.boundedLine(8) != "start") return
                val capture = Capture(id, detail, "camera", Process.myPid(), AndroidClock)
                capture.sampler(null).use { sampler ->
                    sampler.start()
                    DebugTrace.active = capture
                    DebugTrace.sampler = sampler
                    try {
                        capture.event("session", "connected", site = "diagnostics.DaemonFeed#serve") {
                            put("system", systemInfo())
                            val previous = request.optInt("previousPid", 0)
                            if (previous != capture.pid && previous > 0) {
                                put("processChanged", true)
                                put("supervisor", previousExit(System.getenv("OD_PREVIOUS_CAMERA_EXIT"), previous))
                            }
                        }
                        while (true) {
                            val command = input.boundedLine(8)
                            if (command != "next" && command != "stop") break
                            val end = command == "stop"
                            if (end) {
                                DebugTrace.active = null
                                DebugTrace.sampler = null
                                sampler.close()
                                // The final marker must fit even with 512 queued records.
                                repeat(capture.pending) {
                                    val row = capture.poll()
                                    if (row != null) output.print(row.toString() + "\n")
                                }
                                capture.event("session", "disconnected", site = "diagnostics.DaemonFeed#serve") {
                                    capture.report(this)
                                }
                                synchronized(capture) { capture.closed = true }
                            }
                            var sent = 0
                            while (end || sent < 160) {
                                val row = capture.poll() ?: break
                                output.print(row.toString())
                                output.print('\n')
                                sent++
                            }
                            output.println(".")
                            if (output.checkError() || end) break
                        }
                    } finally {
                        DebugTrace.active = null
                        DebugTrace.sampler = null
                        capture.closed = true
                    }
                }
            } catch (_: Exception) {
                // App stopped, peer vanished, authentication unavailable, or heartbeat expired.
            } finally {
                subscribed.set(false)
            }
        }
    }
}

internal class FeedReader(private val capture: Capture, private val changed: (Boolean) -> Unit) : Closeable {
    private val stop = CountDownLatch(1)
    private val stopping get() = stop.count == 0L
    @Volatile private var peer: Socket? = null
    private val thread = Thread(::run, "DiagnosticBridge")

    @Volatile private var batches = 0L
    @Volatile private var bridgeCpu = 0L
    @Volatile private var bridgeNs = 0L

    fun start() = thread.start()

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        var connected = false
        var attempted = false
        var previousPid = 0
        while (!stopping) {
            try {
                Socket().use { socket ->
                    peer = socket
                    socket.connect(InetSocketAddress("127.0.0.1", 19877), 750)
                    socket.soTimeout = 1500
                    val input = socket.getInputStream().bufferedReader()
                    val output = PrintWriter(socket.getOutputStream(), true)
                    val nonce = UUID.randomUUID().toString()
                    output.println(JSONObject().put("command", "DEBUG_STREAM").put("session", capture.id)
                        .put("challenge", nonce).put("previousPid", previousPid).put("detail", capture.detail.name).toString())
                    val hello = RemoteDevViewBridgeAuth.verify(input.boundedLine(4096))
                    check(hello.request.getString("debugChallenge") == nonce)
                    if (stopping) return
                    output.println("start")
                    connected = true
                    changed(true)
                    while (true) {
                        val end = stopping
                        output.println(if (end) "stop" else "next")
                        val started = android.os.SystemClock.elapsedRealtimeNanos()
                        val cpu = android.os.Debug.threadCpuTimeNanos()
                        var acknowledged = false
                        var n = 0
                        while (true) {
                            val line = input.boundedLine(96 * 1024)
                            if (line == ".") break
                            check(++n <= if (end) 1024 else 512)
                            val row = JSONObject(line)
                            if (row.optString("event") == "connected") previousPid = row.optInt("pid")
                            if (capture.receive(row, end) && end && row.optString("event") == "disconnected") {
                                acknowledged = true
                            }
                        }
                        batches++
                        bridgeCpu += android.os.Debug.threadCpuTimeNanos() - cpu
                        bridgeNs += android.os.SystemClock.elapsedRealtimeNanos() - started
                        if (end) {
                            if (!acknowledged) capture.event("session", "incomplete_tail", 3)
                            return
                        }
                        if (n < 160) stop.await(if (n == 0) 500 else 200, TimeUnit.MILLISECONDS)
                    }
                }
            } catch (error: Exception) {
                if (!attempted || connected) capture.event("session", "daemon_unavailable", 3, "diagnostics.FeedReader#run", error)
                attempted = true
            } finally {
                peer = null
                if (connected && !stopping) changed(false)
                connected = false
            }
            stop.await(5, TimeUnit.SECONDS)
        }
    }

    override fun close() = finish { thread.join(10) }

    fun finish(consume: () -> Unit) {
        stop.countDown()
        val deadline = System.nanoTime() + 1_500_000_000L
        try {
            while (thread.isAlive && System.nanoTime() < deadline) consume()
        } finally {
            if (thread.isAlive) runCatching { peer?.close() }
        }
        capture.event("overhead", "transport") {
            put("batches", batches).put("bridgeCpuNs", bridgeCpu).put("bridgeNs", bridgeNs)
        }
        if (thread.isAlive) {
            thread.join(250)
            capture.event("session", "daemon_drain_timeout", 3, "diagnostics.FeedReader#close")
        }
    }
}

internal fun BufferedReader.boundedLine(limit: Int): String {
    val result = StringBuilder()
    while (true) {
        val ch = read()
        if (ch < 0) throw EOFException()
        if (ch == 10) return result.toString()
        require(result.length < limit)
        result.append(ch.toChar())
    }
}
