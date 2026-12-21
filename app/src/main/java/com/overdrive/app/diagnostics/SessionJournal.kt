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
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** One writer owns this directory. The open segment stays plain so a kill loses at most the buffer. */
internal class SessionJournal(
    private val root: File, id: String, private val quota: Long,
    private val segmentSize: Int = 1024 * 1024
) : Closeable {
    private val date = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date())
    val directory = File(root, "$date-$id")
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
        incident?.observe(row, data)
        length += data.size
        bytes += data.size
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
        GZIPOutputStream(partial.outputStream().buffered()).use { sink ->
            file.inputStream().use { it.copyTo(sink) }
        }
        atomicMove(partial, File(directory, file.name + ".gz"))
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
        private fun atomicMove(from: File, to: File) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }

        private fun save(dir: File, summary: JSONObject) {
            val part = File(dir, "summary.part")
            part.writeText(summary.toString(2))
            atomicMove(part, File(dir, "summary.json"))
            File(dir, "recording").delete()
        }

        private fun segments(dir: File) = dir.listFiles().orEmpty()
            .filter { it.extension == "gz" || (it.extension == "jsonl" && !File(dir, it.name + ".gz").exists()) }
            .sorted()

        private fun read(file: File) = if (file.extension == "gz")
            GZIPInputStream(file.inputStream().buffered()) else file.inputStream()

        // Run only on the serial storage executor, before a new session or an export.
        fun history(root: File): List<File> {
            val dirs = root.listFiles().orEmpty().filter { it.isDirectory }
            for (dir in dirs) {
                if (!File(dir, "recording").exists()) continue
                dir.listFiles().orEmpty().filter { it.extension == "part" }.forEach { it.delete() }
                val rebuilt = Summary()
                var skipped = 0
                for (file in segments(dir)) {
                    try {
                        read(file).bufferedReader().useLines { lines ->
                            for (line in lines) {
                                try { rebuilt.accept(JSONObject(line)) } catch (_: Exception) { skipped++ }
                            }
                        }
                    } catch (_: IOException) { skipped++ }
                }
                save(dir, rebuilt.json("interrupted").put("unreadable", skipped))
            }
            return dirs.filter { File(it, "summary.json").isFile }.sortedByDescending { it.lastModified() }
        }

        fun export(dir: File, output: OutputStream, full: Boolean = true) {
            check(!File(dir, "recording").exists())
            ZipOutputStream(output.buffered()).use { zip ->
                if (!full) {
                    val metrics = MetricsExport(zip)
                    for (file in segments(dir)) {
                        read(file).bufferedReader().useLines { lines ->
                            for (line in lines) metrics.accept(line)
                        }
                    }
                    metrics.finish(JSONObject(File(dir, "summary.json").readText()))
                    return
                }
                zip.putNextEntry(ZipEntry("summary.json"))
                File(dir, "summary.json").inputStream().use { it.copyTo(zip) }
                val incident = File(dir, "incident.z")
                if (incident.isFile) {
                    zip.putNextEntry(ZipEntry("context.jsonl"))
                    GZIPInputStream(incident.inputStream().buffered()).use { it.copyTo(zip) }
                }
                for (file in segments(dir)) {
                    zip.putNextEntry(ZipEntry(file.name.removeSuffix(".gz")))
                    if (file.extension == "gz") read(file).use { it.copyTo(zip) }
                    else read(file).bufferedReader().useLines { lines ->
                        for (line in lines) {
                            try { JSONObject(line) } catch (_: Exception) { continue }
                            zip.write((line + "\n").toByteArray())
                        }
                    }
                }
            }
        }
    }
}
