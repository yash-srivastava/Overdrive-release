package com.overdrive.app.byd.can

import com.overdrive.app.byd.can.CaptureTestSupport.frame
import com.overdrive.app.byd.can.CaptureTestSupport.front
import com.overdrive.app.byd.can.CaptureTestSupport.rear
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

/** The capture format as written here and as tools/adas-can/adas_can_capture.py reads it. Skipped without python3. */
class AdasCanCaptureReaderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private var nowNs = 5_000_000_000L
    private val ego = FakeEgo()
    private val dir: File by lazy { File(tmp.root, "capture") }

    private fun session(extras: Boolean): CaptureSession {
        val files = CaptureFiles(dir, 20L shl 20)
        return CaptureSession(files.nextSession(), CaptureRequest(), extras, files, ego, { nowNs }, { 1_764_590_000_000L },
            debugBuild = true, log = {})
    }

    @Test
    fun thePythonReaderAgreesWithTheWriter() {
        val script = locate("tools/adas-can/adas_can_capture.py")
        assumeTrue("python3 is not installed", python("--version").first == 0)
        val s = session(extras = true)
        s.pump()
        nowNs += 70_000_000L
        s.offer(frame(0x295, 2, front(2, 120, 300, 1, primary = 1)), 0x295, 2, true)
        s.offer(frame(0x291, 3, rear(3, 140, 150, 4)), 0x291, 3, true)
        s.offer(frame(0x418, 0, byteArrayOf(0b0100, 0b0110, 0, 0)), 0x418, 0, false)
        s.offer(frame(0x295, 6, front(6, 120, 300, 1)), 0x295, 6, false)
        s.finish()
        File(dir, "cap-000001-000.odcan").appendBytes(ByteArray(9) { 7 })

        val (code, out) = python("-I", script.path, "dump", "--json", dir.path)
        assertEquals(out, 0, code)
        val rows = out.lines().filter { it.isNotBlank() }.map(::JSONObject)
        assertEquals(listOf("295/2", "291/3", "418/0", "295/6"), rows.map { it.getString("key") })
        val a = rows[0]
        assertEquals(front(2, 120, 300, 1, primary = 1).joinToString("") { "%02x".format(it) }, a.getString("payload"))
        assertEquals(0.07, a.getDouble("t"), 1e-9)
        assertEquals(72.5, a.getDouble("speed"), 1e-9)
        assertEquals(-12.3, a.getDouble("steering"), 1e-9)
        assertTrue(a.isNull("yaw"))
        assertEquals(listOf(4, 0x71, 1), listOf(a.getInt("gear"), a.getInt("decode"), a.getInt("type")))
        assertEquals(0.07, a.getDouble("egoAge"), 1e-9)
        assertEquals(listOf(true, true, true), listOf(a.getBoolean("object"), a.getBoolean("primary"), a.getBoolean("owned")))
        assertEquals(0.0, a.getDouble("x"), 1e-9)
        assertEquals(20.0, a.getDouble("y"), 1e-9)
        assertEquals(listOf(2.0, 5.0), listOf(rows[1].getDouble("x"), rows[1].getDouble("y")))
        assertEquals(listOf(4, false), listOf(rows[2].getInt("length"), rows[2].getBoolean("owned")))
        assertEquals(listOf(true, false), listOf(rows[3].getBoolean("extra"), rows[3].getBoolean("slot")))

        val (summaryCode, summary) = python("-I", script.path, "summary", dir.path)
        assertEquals(summary, 0, summaryCode)
        assertTrue(summary, summary.contains("9 bytes of a torn last record ignored"))
        assertTrue(summary, summary.contains("extra slots, debug build"))
        assertTrue(summary, summary.contains("decoder check: 0 frames where this script and the app decode differently"))
    }

    private fun python(vararg args: String): Pair<Int, String> = try {
        val process = ProcessBuilder(listOf("python3") + args).redirectErrorStream(true).start()
        val out = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            -1 to "timed out"
        } else {
            process.exitValue() to out
        }
    } catch (missing: java.io.IOException) {
        -1 to "no python3"
    }

    private fun locate(repoRelative: String): File {
        val here = Paths.get("").toAbsolutePath()
        return listOf(here.resolve(repoRelative), here.resolve("..").resolve(repoRelative)).firstOrNull { Files.exists(it) }?.toFile()
            ?: throw AssertionError("cannot find $repoRelative")
    }
}
