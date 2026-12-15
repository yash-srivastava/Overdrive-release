package com.overdrive.app.byd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths

class BydSdkLogQuietTest {

    @Test
    fun appliesSuppressToEveryTag() {
        val seen = ArrayList<Pair<String, String>>()
        val count = BydSdkLogQuiet.apply(enabled = true) { key, value -> seen += key to value }
        assertEquals(BydSdkLogQuiet.TAGS.map { "log.tag.$it" to "S" }, seen)
        assertEquals(BydSdkLogQuiet.TAGS.size, count)
    }

    @Test
    fun tagListCoversObservedFlood() {
        val tags = BydSdkLogQuiet.TAGS
        for (tag in listOf(
            "AbsBYDAutoDevice", "BYDAutoOTAdevice", "BYDAutoSpeedDevice", "BYDAutoBodyworkDevice",
            "BYDAutoInstrumentDevice", "BYDAutoPM2p5Device",
        )) {
            assertTrue(tag, tag in tags)
        }
        assertEquals(tags.size, tags.toSet().size)
    }

    @Test
    fun propNamesFitLegacyLimit() {
        // The old property protocol takes names of at most 31 characters (PROP_NAME_MAX 32 with the NUL).
        for (tag in BydSdkLogQuiet.TAGS) assertTrue(tag, "log.tag.$tag".length <= 31)
    }

    @Test
    fun disabledSetsNothing() {
        var calls = 0
        assertEquals(0, BydSdkLogQuiet.apply(enabled = false) { _, _ -> calls++ })
        assertEquals(0, calls)
    }

    @Test
    fun setterFailureIsSwallowed() {
        val tried = ArrayList<String>()
        val count = BydSdkLogQuiet.apply(enabled = true) { key, _ ->
            tried += key
            if (tried.size == 1) throw RuntimeException("denied")
        }
        assertEquals(BydSdkLogQuiet.TAGS.map { "log.tag.$it" }, tried)
        assertEquals(BydSdkLogQuiet.TAGS.size - 1, count)
    }

    @Test
    fun daemonQuietsAtStartAndOnAccOn() {
        val daemon = source("daemon/CameraDaemon.java")
        val call = "BydSdkLogQuiet.apply()"
        val start = daemon.substringAfter("DaemonThreads.startSweep();").substringBefore("Looper.loop();")
        assertTrue("$call missing after DaemonThreads.startSweep()", start.contains(call))
        val accOn = daemon.substringAfter("startAccOnRemountAsync();")
            .substringBefore("ACC ON - notifying RecordingModeManager...")
        assertTrue("$call missing in the ACC-on path", accOn.contains(call))
    }

    private fun source(relative: String): String {
        val current = Paths.get("").toAbsolutePath()
        val path = listOf(
            current.resolve("src/main/java/com/overdrive/app/$relative"),
            current.resolve("app/src/main/java/com/overdrive/app/$relative"),
        ).firstOrNull(Files::exists) ?: error("Could not locate $relative")
        return String(Files.readAllBytes(path), StandardCharsets.UTF_8)
    }
}
