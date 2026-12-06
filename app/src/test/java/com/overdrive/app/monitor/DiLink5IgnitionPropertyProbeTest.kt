package com.overdrive.app.monitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** #1522: the probe only reads, and reads the same ids the ignition evidence uses. */
class DiLink5IgnitionPropertyProbeTest {
    @Test
    fun probesThePowerAndBothReadyProperties() {
        assertEquals(listOf(0x2140500f, 0x21405065, 0x21405091),
            DiLink5IgnitionPropertyProbe.PROPERTIES.values.toList())
        assertEquals("SecurityException: denied",
            DiLink5IgnitionPropertyProbe.describe(SecurityException("denied")))
    }

    @Test
    fun isReadOnlyAndRunsOncePerProcess() {
        val src = read("app/src/main/java/com/overdrive/app/monitor/DiLink5IgnitionPropertyProbe.kt")
        assertFalse(src.contains("setProperty") || src.contains("setIntProperty"))
        assertTrue(src.contains("done.compareAndSet(false, true)"))
        // Visible on DiLink 5 builds that drop info lines, and the SDK power level is probed too.
        assertTrue(src.contains("logger.warn(\"DI5 ignition property probe (#1522, read-only): \""))
        assertFalse(src.contains("logger.info(\"DI5 ignition property probe"))
        assertTrue(src.contains("callGetter(device, \"getPowerLevel\")"))
        val collector = read("app/src/main/java/com/overdrive/app/byd/BydDataCollector.java")
        assertTrue(collector.contains("DiLink5IgnitionPropertyProbe.runOnce(context);"))
    }

    private fun read(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        repeat(6) {
            val f = File(dir, relative)
            if (f.isFile) return f.readText()
            dir = dir?.parentFile
        }
        throw AssertionError("Missing $relative")
    }
}
