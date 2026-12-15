package com.overdrive.app.byd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths

class BydSdkLogQuietTest {
    private val tags = BydSdkLogQuiet.TAGS
    private val keys = tags.map { "log.tag.$it" }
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
        assertEquals("BYD SDK debug logs quiet: ${n - 1} of $n tags (RuntimeException)", line)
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
    fun aTagAlreadyAtALevelIsNotWritten() {
        // Ours from the last start or ACC on is not written again (no call into init); the "V" stays too.
        val held = keys.withIndex().associate { (i, key) -> key to listOf("I", "V", "")[i % 3] }
        val (set, line) = quiet(held)
        assertEquals(keys.filter { held[it] == "" }, set)
        assertEquals("BYD SDK debug logs quiet: ${keys.count { held[it] != "V" }} of $n tags", line)
    }

    @Test
    fun aTagAtVerboseIsLeftAlone() {
        // A developer's `setprop log.tag.<tag> V` wins, and that tag is not quiet.
        val (set, line) = quiet(mapOf(keys[0] to "V"))
        assertEquals(keys.drop(1), set)
        assertEquals("BYD SDK debug logs quiet: ${n - 1} of $n tags", line)
    }

    @Test
    fun aTagAtWarnIsLeftAlone() {
        // "I" would bring back the info lines the firmware turned off.
        val (set, line) = quiet(mapOf(keys[0] to "W"))
        assertEquals(keys.drop(1), set)
        assertEquals("BYD SDK debug logs quiet: $n of $n tags", line)
    }

    @Test
    fun aPersistSuppressIsLeftAlone() {
        // persist.log.tag.<tag> outranks log.tag.<tag>: the tag runs at S even beside a "V", so it counts as quiet.
        for (props in listOf(
            mapOf("persist.log.tag.${tags[0]}" to "S"),
            mapOf("persist.log.tag.${tags[0]}" to "S", keys[0] to "V"),
        )) {
            val (set, line) = quiet(props)
            assertEquals("$props", keys.drop(1), set)
            assertEquals("BYD SDK debug logs quiet: $n of $n tags", line)
        }
    }

    @Test
    fun aQuieterGlobalLevelLeavesEveryTagAlone() {
        for (global in listOf(
            mapOf("log.tag" to "W"),
            mapOf("log.tag" to "WARN"),
            mapOf("persist.log.tag" to "S"),
            // persist.log.tag outranks log.tag (DiLink 5 ships persist W): these run at W and S.
            mapOf("log.tag" to "V", "persist.log.tag" to "W"),
            mapOf("log.tag" to "debug", "persist.log.tag" to "S"),
        )) {
            val (set, line) = quiet(global)
            assertEquals("$global", emptyList<String>(), set)
            assertEquals("BYD SDK debug logs quiet: $n of $n tags", line)
        }
    }

    @Test
    fun aMoreVerboseGlobalLevelStillGetsInfo() {
        for (global in listOf(mapOf("log.tag" to "D"), mapOf("log.tag" to "debug"), mapOf("persist.log.tag" to "V"))) {
            val (set, line) = quiet(global)
            assertEquals("$global", keys, set)
            assertEquals("BYD SDK debug logs quiet: $n of $n tags", line)
        }
    }

    @Test
    fun theCountTakesEachTagsLevelFromWhereItIsSet() {
        val (set, line) = quiet(mapOf(
            keys[0] to "V", // not quiet
            keys[1] to "W",
            "persist.log.tag.${tags[2]}" to "S",
            keys[3] to "I",
            "log.tag" to "D", // the rest are set
        ))
        assertEquals(keys.drop(4), set)
        assertEquals("BYD SDK debug logs quiet: ${n - 1} of $n tags", line)
    }

    @Test
    fun theLineNamesTheFirstFailuresCause() {
        // Reflection wraps the property call's own exception: the line names the one underneath, once.
        var calls = 0
        val line = BydSdkLogQuiet.apply(enabled = true, set = { _, _ ->
            when (++calls) {
                1 -> throw InvocationTargetException(SecurityException("denied"))
                2 -> throw IllegalStateException("later")
            }
        }, get = { "" })
        assertEquals(n, calls)
        assertEquals("BYD SDK debug logs quiet: ${n - 2} of $n tags (SecurityException)", line)
    }

    @Test
    fun anUnreadableGlobalLevelLeavesTagsAlone() {
        val seen = ArrayList<String>()
        val line = BydSdkLogQuiet.apply(enabled = true, set = { key, _ -> seen += key }, get = { key ->
            if (key == "log.tag") throw InvocationTargetException(SecurityException("denied"))
            if (key == keys[0]) "W" else ""
        })
        assertEquals(emptyList<String>(), seen)
        assertEquals("BYD SDK debug logs quiet: 1 of $n tags (SecurityException)", line)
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

    /** apply() on [props] (unset keys read ""): the keys it set to "I", and its line. */
    private fun quiet(props: Map<String, String>): Pair<List<String>, String> {
        val set = ArrayList<String>()
        val line = BydSdkLogQuiet.apply(enabled = true, set = { key, value ->
            assertEquals("I", value)
            set += key
        }, get = { props[it] ?: "" })
        return set to line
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
