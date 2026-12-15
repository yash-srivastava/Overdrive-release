package com.overdrive.app.byd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths

class BydSdkLogQuietTest {
    private val keys = BydSdkLogQuiet.TAGS.map { "log.tag.$it" }
    private val n = keys.size
    private val off = "BYD SDK debug logs: off (debug.od.opt.sdk_logs=0), restored"

    @Test
    fun appliesSuppressToEveryTag() {
        val seen = ArrayList<Pair<String, String>>()
        val line = BydSdkLogQuiet.apply(enabled = true, set = { key, value -> seen += key to value }, get = { "" })
        assertEquals(keys.map { it to "I" }, seen)
        assertEquals("BYD SDK debug logs quiet: $n of $n tags", line)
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
        for (key in keys) assertTrue(key, key.length <= 31)
    }

    @Test
    fun disabledSetsNothing() {
        var calls = 0
        val line = BydSdkLogQuiet.apply(enabled = false, set = { _, _ -> calls++ }, get = { "" })
        assertEquals(0, calls)
        assertEquals("$off 0", line)
    }

    @Test
    fun setterFailureIsSwallowed() {
        val tried = ArrayList<String>()
        val line = BydSdkLogQuiet.apply(enabled = true, set = { key, _ ->
            tried += key
            if (tried.size == 1) throw RuntimeException("denied")
        }, get = { "" })
        assertEquals(keys, tried)
        assertEquals("BYD SDK debug logs quiet: ${n - 1} of $n tags", line)
    }

    @Test
    fun disabledClearsOurInfoLevel() {
        val seen = ArrayList<Pair<String, String>>()
        val line = BydSdkLogQuiet.apply(enabled = false, set = { key, value -> seen += key to value }, get = { "I" })
        assertEquals(keys.map { it to "" }, seen)
        assertEquals("$off $n", line)
    }

    @Test
    fun disabledLeavesOtherValuesAlone() {
        // A developer's own setprop survives the switch.
        var calls = 0
        val line = BydSdkLogQuiet.apply(enabled = false, set = { _, _ -> calls++ }, get = { "V" })
        assertEquals(0, calls)
        assertEquals("$off 0", line)
    }

    @Test
    fun enabledIsUnchanged() {
        // On, every tag ends at "I" whatever it held; one already at "I" is not written again (no call to init).
        val held = keys.withIndex().associate { (i, key) -> key to listOf("I", "V", "")[i % 3] }
        val atInfo = keys.filter { held[it] == "I" }
        assertTrue(atInfo.isNotEmpty() && atInfo.size < n)
        val seen = ArrayList<Pair<String, String>>()
        val line = BydSdkLogQuiet.apply(
            enabled = true,
            set = { key, value -> seen += key to value },
            get = { held.getValue(it) },
        )
        assertEquals(keys.filterNot { it in atInfo }.map { it to "I" }, seen)
        // A tag already at "I" counts as quiet.
        assertEquals("BYD SDK debug logs quiet: $n of $n tags", line)
    }

    @Test
    fun restoreFailureIsSwallowed() {
        val read = ArrayList<String>()
        val cleared = ArrayList<String>()
        val line = BydSdkLogQuiet.apply(
            enabled = false,
            set = { key, _ ->
                if (key == keys[1]) throw RuntimeException("denied")
                cleared += key
            },
            get = { key ->
                read += key
                if (key == keys[0]) throw RuntimeException("unreadable")
                "I"
            },
        )
        assertEquals(keys, read)
        assertEquals(keys.drop(2), cleared)
        assertEquals("$off ${n - 2}", line)
    }

    @Test
    fun daemonQuietsAtStartAndOnAccOn() {
        val daemon = source("daemon/CameraDaemon.java")
        val call = "BydSdkLogQuiet.apply()"
        val start = daemon.substringAfter("DaemonThreads.startSweep();").substringBefore("Looper.loop();")
        assertTrue("$call missing after DaemonThreads.startSweep()", start.contains(call))
        // On ACC on, last in the branch: after the RecordingModeManager and OEM Dashcam starts, so neither waits.
        val tail = daemon.substringAfter("OEM Dashcam ACC ON dispatch failed").substringBefore("lastNotifiedGear")
        val last = tail.indexOf("recordingModeManager null on ACC ON")
        assertTrue("ACC-on branch tail not found", last >= 0)
        assertTrue("$call missing at the end of the ACC-on branch", tail.indexOf(call, last) > last)
        assertEquals(2, Regex(Regex.escape(call)).findAll(daemon).count())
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
