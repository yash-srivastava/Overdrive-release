package com.overdrive.app.diagnostics

import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** One writer owns this directory. The open segment stays plain so a kill loses at most the buffer. */
internal class SessionJournal(
    private val root: File, id: String, private val quota: Long,
    private val segmentSize: Int = MAX_SEGMENT
) : Closeable {
    private val date = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date())
    val directory = File(root, "$date-$id")
    val crashFlushed = CountDownLatch(1)
    private val summary = Summary()
    private val incident = if (quota >= 16 * 1024 * 1024) IncidentHistory(directory) else null
    private val reserveBytes = 2L * segmentSize + 256 * 1024 + if (incident == null) 0 else 1200 * 1024
    private var index = 0
    private var length = 0
    private var file = segment()
    private var stream: FileOutputStream? = null
    private var buffer: OutputStream? = null
    var rotatedOut = 0
        private set
    var bytes = 0L
        private set

    init {
        check(directory.mkdirs())
        try {
            reserve()
            File(directory, "recording").createNewFile()
        } catch (e: Exception) {
            directory.delete()
            throw e
        }
    }

    private fun segment() = File(directory, "events-${index.toString().padStart(8, '0')}.jsonl")

    private fun reserve() {
        checkSpace()
        val sessions = root.listFiles().orEmpty().filter { it.isDirectory && it != directory }
            .sortedBy { it.lastModified() }
        val candidates = sessions + directory.listFiles().orEmpty().filter { it.extension == "gz" }.sorted()
        var used = root.walk().filter { it.isFile }.sumOf { it.length() }
        // Keep room for the open file, its compression copy and the bounded summary.
        for (old in candidates) {
            if (used + reserveBytes <= quota) break
            val size = old.walk().filter { it.isFile }.sumOf { it.length() }
            val own = old.parentFile == directory
            if (!old.deleteRecursively()) throw IOException("Retention failed")
            if (own) rotatedOut++
            used -= size
        }
        check(used + reserveBytes <= quota)
    }

    fun checkSpace() {
        if (root.usableSpace < 64L * 1024 * 1024) throw IOException("Low storage")
    }

    fun append(row: JSONObject) {
        summary.accept(row)
        val data = (row.toString() + "\n").toByteArray()
        if (length > 0 && length + data.size > segmentSize) {
            seal()
            index++
            file = segment()
            reserve()
        }
        if (buffer == null) {
            stream = FileOutputStream(file)
            buffer = stream!!.buffered(32 * 1024)
        }
        buffer!!.write(data)
        length += data.size
        bytes += data.size
        if (row.optString("severity") == "FATAL") {
            // The crash handler has only 350 ms. Do not make it wait for snapshot compression.
            flush(true)
            if (row.optString("event") == "uncaught" && row.optString("process") == "app") crashFlushed.countDown()
        }
        incident?.observe(row, data)
    }

    fun flush(sync: Boolean) {
        buffer?.flush()
        if (sync) stream?.fd?.sync()
    }

    private fun seal() {
        if (buffer == null) return
        flush(true)
        close()
        val partial = File(directory, file.name + ".part")
        compress(partial, File(directory, file.name + ".gz")) { sink ->
            file.inputStream().use { it.copyTo(sink) }
        }
        check(file.delete())
        length = 0
    }

    fun finish(reason: String) {
        incident?.finish()
        seal()
        save(directory, summary.json(reason).put("rotatedOut", rotatedOut))
    }

    override fun close() {
        try { buffer?.close() } finally { buffer = null; stream = null }
    }

    companion object {
        private const val MAX_SEGMENT = 1024 * 1024

        private fun atomicMove(from: File, to: File) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }

        internal fun compress(part: File, target: File, write: (OutputStream) -> Unit) {
            part.outputStream().use { out ->
                GZIPOutputStream(out.buffered()).use { sink ->
                    write(sink)
                    sink.finish()
                    sink.flush()
                    out.fd.sync()
                }
            }
            atomicMove(part, target)
        }

        private fun save(dir: File, summary: JSONObject) {
            val part = File(dir, "summary.part")
            part.outputStream().use { out ->
                out.write(summary.toString(2).toByteArray())
                out.fd.sync()
            }
            atomicMove(part, File(dir, "summary.json"))
            File(dir, "recording").delete()
        }

        private fun segments(dir: File) = dir.listFiles().orEmpty()
            .filter { it.extension == "jsonl" || (it.extension == "gz" && !File(dir, it.nameWithoutExtension).exists()) }
            .sorted()

        // Validate the entire input (including gzip trailer) before opening a ZIP entry.
        // Never catch output errors here. A full destination must fail the export.
        private fun load(file: File, buffer: ByteArray): Int = try {
            file.inputStream().buffered().use { raw ->
                (if (file.extension == "jsonl") raw else GZIPInputStream(raw)).use { input ->
                    var used = 0
                    while (used < buffer.size) {
                        val n = input.read(buffer, used, buffer.size - used)
                        if (n < 0) break
                        used += n
                    }
                    if (used == 0 || used == buffer.size) -1 else used
                }
            }
        } catch (_: IOException) { -1 }

        // Run only on the serial storage executor, before a new session or an export.
        fun history(root: File): List<File> {
            val dirs = root.listFiles().orEmpty().filter { it.isDirectory }
            for (dir in dirs) {
                if (!File(dir, "recording").exists()) continue
                dir.listFiles().orEmpty().filter { it.extension == "part" }.forEach { it.delete() }
                val rebuilt = Summary()
                var skipped = 0
                val buffer = ByteArray(MAX_SEGMENT + 1)
                for (file in segments(dir)) {
                    val size = load(file, buffer)
                    if (size < 0) { skipped++; continue }
                    buffer.inputStream(0, size).bufferedReader().forEachLine { line ->
                        try { rebuilt.accept(JSONObject(line)) } catch (_: Exception) { skipped++ }
                    }
                }
                save(dir, rebuilt.json("interrupted").put("unreadable", skipped))
            }
            return dirs.filter { File(it, "summary.json").isFile }.sortedByDescending { it.lastModified() }
        }

        fun export(dir: File, output: OutputStream, full: Boolean = true) {
            check(!File(dir, "recording").exists())
            ZipOutputStream(output.buffered()).use { zip ->
                val report = JSONObject(File(dir, "summary.json").readText())
                val buffer = ByteArray(MAX_SEGMENT + 1)
                val metrics = if (full) null else MetricsExport(zip)
                var skipped = 0
                for (file in segments(dir)) {
                    val size = load(file, buffer)
                    if (size < 0) { skipped++; continue }
                    if (metrics != null) {
                        buffer.inputStream(0, size).bufferedReader().forEachLine { metrics.accept(it) }
                        continue
                    }
                    zip.putNextEntry(ZipEntry(file.name.removeSuffix(".gz")))
                    if (file.extension == "gz") zip.write(buffer, 0, size)
                    else buffer.inputStream(0, size).bufferedReader().forEachLine { line ->
                        try { JSONObject(line) } catch (_: Exception) { return@forEachLine }
                        zip.write((line + "\n").toByteArray())
                    }
                }
                report.put("skippedSegments", skipped)
                if (metrics != null) {
                    metrics.finish(report)
                    return
                }
                val incident = File(dir, "incident.z")
                if (incident.isFile) {
                    val size = load(incident, buffer)
                    if (size < 0) report.put("skippedContext", true)
                    else {
                        zip.putNextEntry(ZipEntry("context.jsonl"))
                        zip.write(buffer, 0, size)
                    }
                }
                zip.putNextEntry(ZipEntry("summary.json"))
                zip.write(report.toString(2).toByteArray())
            }
        }
    }
}
