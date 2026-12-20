@file:JvmName("TimedCalls")

package com.overdrive.app.diagnostics

import android.opengl.EGL14
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import com.overdrive.app.surveillance.SurveillanceEngineGpu
import okhttp3.Call
import okhttp3.Response
import java.io.FileDescriptor
import java.net.HttpURLConnection
import java.nio.channels.FileChannel
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.Statement

// The site is a compiler constant. Raw arguments go only to the original API.
private inline fun <T> timed(site: String, kind: String, operation: String, size: Long? = null, call: () -> T): T {
    val span = DebugTrace.begin(site, kind, operation) ?: return call()
    val result = try { call() } catch (failure: Throwable) {
        DebugTrace.finish(span, failure)
        throw failure
    }
    val status = when {
        result is Response -> result.code
        kind == "network" -> result as? Int
        else -> null
    }
    DebugTrace.finish(span, null, status, size ?: (result as? Int)?.takeIf { kind == "database" }?.toLong())
    return result
}

private fun verb(sql: String?): String {
    if (DebugTrace.active == null || sql == null) return "execute"
    return when (val word = sql.take(16).trimStart().takeWhile { it.isLetter() }.uppercase()) {
        "SELECT", "UPDATE", "INSERT", "DELETE", "MERGE", "CREATE", "ALTER", "DROP", "WITH" -> word
        else -> "execute"
    }
}

fun getConnection(url: String?, user: String?, password: String?, site: String) =
    timed(site, "database", "connect") { DriverManager.getConnection(url, user, password) }
fun getConnection(url: String?, site: String) =
    timed(site, "database", "connect") { DriverManager.getConnection(url) }
fun prepareStatement(c: Connection, sql: String?, site: String) =
    timed(site, "database", if (DebugTrace.active == null) "prepare" else "prepare.${verb(sql)}") { c.prepareStatement(sql) }
fun commit(c: Connection, site: String) = timed(site, "database", "commit") { c.commit() }
fun rollback(c: Connection, site: String) = timed(site, "database", "rollback") { c.rollback() }
fun close(c: Connection, site: String) = timed(site, "database", "close") { c.close() }
fun setAutoCommit(c: Connection, enabled: Boolean, site: String) =
    timed(site, "database", if (enabled) "autoCommit" else "begin") { c.autoCommit = enabled }
fun executeQuery(s: Statement, sql: String?, site: String) =
    timed(site, "database", verb(sql)) { s.executeQuery(sql) }
fun executeUpdate(s: Statement, sql: String?, site: String) =
    timed(site, "database", verb(sql)) { s.executeUpdate(sql) }
fun execute(s: Statement, sql: String?, site: String) =
    timed(site, "database", verb(sql)) { s.execute(sql) }
fun executeQuery(s: PreparedStatement, site: String) = timed(site, "database", "query") { s.executeQuery() }
fun executeUpdate(s: PreparedStatement, site: String) = timed(site, "database", "update") { s.executeUpdate() }
fun executeBatch(s: PreparedStatement, site: String) = timed(site, "database", "batch") { s.executeBatch() }
fun execute(s: PreparedStatement, site: String) = timed(site, "database", "execute") { s.execute() }
fun getResponseCode(c: HttpURLConnection, site: String) = timed(site, "network", "response") { c.responseCode }
fun execute(c: Call, site: String) = timed(site, "network", "execute") { c.execute() }
fun sync(fd: FileDescriptor, site: String) = timed(site, "disk", "sync") { fd.sync() }
fun force(channel: FileChannel, metadata: Boolean, site: String) = timed(site, "disk", "force") { channel.force(metadata) }
fun eglSwapBuffers(display: EGLDisplay?, surface: EGLSurface?, site: String) =
    timed(site, "render", "swap") { EGL14.eglSwapBuffers(display, surface) }
fun processFrame(engine: SurveillanceEngineGpu, frame: ByteArray?, site: String) =
    timed(site, "camera", "motion", if (DebugTrace.active == null) null else frame?.size?.toLong()) {
        engine.processFrame(frame)
    }
