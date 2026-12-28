package com.overdrive.app.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterTextInputAccessTest {
    private val keyboard = "com.overdrive.app/com.overdrive.app.services.ClusterTextInputService"
    private val keepAlive = "com.overdrive.app/com.overdrive.app.services.KeepAliveAccessibilityService"
    private val putList = "settings put secure enabled_accessibility_services "
    private val putOn = "settings put secure accessibility_enabled 1"

    /** Secure settings as the shell sees them; puts land unless [dropWrites]. */
    private class FakeSettings(var list: String?, var on: String, val dropWrites: Boolean = false) {
        val commands = ArrayList<String>()

        fun shell(cmd: String): String? {
            commands += cmd
            when {
                cmd == "settings get secure enabled_accessibility_services" -> return list ?: "null"
                cmd == "settings get secure accessibility_enabled" -> return on
                cmd.startsWith("settings put secure enabled_accessibility_services '") -> {
                    if (!dropWrites) list = cmd.substringAfter(" '").removeSuffix("'")
                }
                cmd == "settings put secure accessibility_enabled 1" -> if (!dropWrites) on = "1"
                else -> return null
            }
            return ""
        }
    }

    @Test
    fun writesListsAfterEveryOtherEntry() {
        assertEquals(listOf("$putList'com.other/.Reader:$keepAlive:$keyboard'"),
            ClusterTextInputAccess.writes("com.other/.Reader:$keepAlive", true))
    }

    @Test
    fun writesNothingWhenListedAndOn() {
        assertEquals(emptyList<String>(), ClusterTextInputAccess.writes(keyboard, true))
        assertEquals(emptyList<String>(),
            ClusterTextInputAccess.writes("com.other/.Reader:com.overdrive.app/.services.ClusterTextInputService", true))
    }

    @Test
    fun writesForAnEmptyList() {
        for (empty in listOf(null, "", "null")) {
            assertEquals(listOf("$putList'$keyboard'"), ClusterTextInputAccess.writes(empty, true))
        }
    }

    @Test
    fun writesTurnsAccessibilityOn() {
        assertEquals(listOf(putOn), ClusterTextInputAccess.writes(keyboard, false))
        assertEquals(listOf("$putList'$keyboard'", putOn), ClusterTextInputAccess.writes("", false))
    }

    @Test
    fun writesRefusesAListItCannotQuote() {
        assertNull(ClusterTextInputAccess.writes("com.other/.Reader'; reboot; '", true))
        assertNull(ClusterTextInputAccess.writes("com.other/.Reader com.x/.Y", true))
    }

    @Test
    fun ensureListedConfirmsTheReadBack() {
        val settings = FakeSettings("com.other/.Reader", "0")
        assertTrue(ClusterTextInputAccess.ensureListed(settings::shell))
        assertEquals("com.other/.Reader:$keyboard", settings.list)
        assertEquals("1", settings.on)
    }

    @Test
    fun ensureListedWritesNothingWhenAlreadyOn() {
        val settings = FakeSettings("$keepAlive:$keyboard", "1")
        assertTrue(ClusterTextInputAccess.ensureListed(settings::shell))
        assertFalse(settings.commands.any { it.startsWith("settings put") })
    }

    @Test
    fun ensureListedFailsWhenTheWriteDoesNotLand() {
        assertFalse(ClusterTextInputAccess.ensureListed(FakeSettings("", "1", dropWrites = true)::shell))
    }

    @Test
    fun ensureListedFailsWithoutAShell() {
        assertFalse(ClusterTextInputAccess.ensureListed { null })
    }

    @Test
    fun ensureListedLeavesAnUnquotableListAlone() {
        val settings = FakeSettings("com.other/.Reader'x", "1")
        assertFalse(ClusterTextInputAccess.ensureListed(settings::shell))
        assertFalse(settings.commands.any { it.startsWith("settings put") })
    }

    @Test
    fun relistsOnlyForAutomaticPromptsOnAndroid11WhileTheServiceIsOff() {
        assertTrue(ClusterTextInputAccess.shouldRelist(30, autoPrompt = true, running = false))
        assertTrue(ClusterTextInputAccess.shouldRelist(33, autoPrompt = true, running = false))
        assertFalse(ClusterTextInputAccess.shouldRelist(29, autoPrompt = true, running = false))
        assertFalse(ClusterTextInputAccess.shouldRelist(30, autoPrompt = false, running = false))
        assertFalse(ClusterTextInputAccess.shouldRelist(30, autoPrompt = true, running = true))
    }

    @Test
    fun relistStopsAtTheFirstListing() {
        val slept = ArrayList<Long>()
        val answers = ArrayDeque(listOf(false, true, true))
        val asks = ClusterTextInputAccess.relist(longArrayOf(5_000L, 30_000L, 90_000L),
            sleep = { slept += it; true }, wanted = { true }, ask = { answers.removeFirst() })
        assertEquals(2, asks)
        assertEquals(listOf(5_000L, 30_000L), slept)
    }

    @Test
    fun relistStopsOnceTheServiceIsBackOrPromptsAreOff() {
        var wanted = true
        val asks = ClusterTextInputAccess.relist(longArrayOf(1L, 1L, 1L), sleep = { true },
            wanted = { wanted }, ask = { wanted = false; false })
        assertEquals(1, asks)
    }

    @Test
    fun relistGivesUpAfterItsLastTry() {
        assertEquals(3, ClusterTextInputAccess.relist(longArrayOf(1L, 1L, 1L), sleep = { true },
            wanted = { true }, ask = { false }))
    }

    @Test
    fun relistStopsWhenItsSleepIsInterrupted() {
        assertEquals(0, ClusterTextInputAccess.relist(longArrayOf(1L, 1L), sleep = { false },
            wanted = { true }, ask = { true }))
    }

    @Test
    fun replyOkOnlyForSuccess() {
        assertTrue(ClusterTextInputAccess.listingReplyOk(200, "{\"success\":true}"))
        assertFalse(ClusterTextInputAccess.listingReplyOk(200, "{\"success\":false}"))
        assertFalse(ClusterTextInputAccess.listingReplyOk(404, "{\"success\":true}"))
        assertFalse(ClusterTextInputAccess.listingReplyOk(200, "<html>"))
        assertFalse(ClusterTextInputAccess.listingReplyOk(200, null))
    }
}
