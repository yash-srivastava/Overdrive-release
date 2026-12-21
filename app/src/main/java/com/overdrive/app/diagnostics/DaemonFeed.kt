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
                        capture.event("session", "connected", site = "diagnostics.DaemonFeed#serve") { put("system", systemInfo()) }
                        while (true) {
                            val command = input.boundedLine(8)
                            if (command != "next" && command != "stop") break
                            val end = command == "stop"
                            if (end) {
                                DebugTrace.active = null
                                DebugTrace.sampler = null
                                sampler.close()
                                capture.event("session", "disconnected", site = "diagnostics.DaemonFeed#serve") { put("dropped", capture.drops.get()) }
                                capture.closed = true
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

    fun start() = thread.start()

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        var connected = false
        var attempted = false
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
                        .put("challenge", nonce).put("detail", capture.detail.name).toString())
                    val hello = RemoteDevViewBridgeAuth.verify(input.boundedLine(4096))
                    check(hello.request.getString("debugChallenge") == nonce)
                    if (stopping) return
                    output.println("start")
                    connected = true
                    changed(true)
                    while (true) {
                        val end = stopping
                        output.println(if (end) "stop" else "next")
                        var n = 0
                        while (true) {
                            val line = input.boundedLine(96 * 1024)
                            if (line == ".") break
                            check(++n <= 512)
                            capture.receive(JSONObject(line))
                        }
                        if (end) return
                        if (n < 160) stop.await(200, TimeUnit.MILLISECONDS)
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

    override fun close() {
        stop.countDown()
        thread.join(900)
        if (thread.isAlive) {
            runCatching { peer?.close() }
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
