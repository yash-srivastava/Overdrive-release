package com.overdrive.app.navmap.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MapNotificationAccessTest {
    private val component = "com.overdrive.app/com.overdrive.app.navmap.cluster.ClusterNavigationNotificationService"
    private val other = "com.other/.Listener"

    /** The listeners setting as the shell sees it; writes land unless [dropWrites], and after [applyAfterReads]. */
    private class FakeSettings(var list: String?, val dropWrites: Boolean = false,
                               private val applyAfterReads: Int = 0) {
        val commands = ArrayList<String>()
        private var pending: String? = null
        private var readsAfterWrite = 0

        fun shell(cmd: String): String? {
            commands += cmd
            if (cmd.startsWith("settings get")) {
                val write = pending
                if (write != null) {
                    readsAfterWrite++
                    if (readsAfterWrite >= applyAfterReads) {
                        applyWrite(write)
                        pending = null
                    }
                }
                return list ?: "null"
            }
            if (!cmd.startsWith("cmd notification allow_listener ") &&
                !cmd.startsWith("cmd notification disallow_listener ")) return null
            if (dropWrites) return ""
            if (applyAfterReads <= 0) applyWrite(cmd) else pending = cmd
            return ""
        }

        private fun applyWrite(cmd: String) {
            val allow = cmd.startsWith("cmd notification allow_listener ")
            val target = cmd.substringAfter("cmd notification ").substringAfter(' ').substringBefore(' ')
            val entries = list?.takeUnless { it == "null" }?.split(':')?.filter { it.isNotBlank() }.orEmpty()
            list = if (allow) (entries + target).joinToString(":")
            else entries.filter { it != target }.joinToString(":")
        }
    }

    @Test
    fun allowsAndKeepsTheOtherEntries() {
        val settings = FakeSettings(other)
        assertTrue(MapNotificationAccess.set(true, -1, settings::shell, pause = {}))
        assertEquals("$other:$component", settings.list)
    }

    @Test
    fun disallowsAndKeepsTheOtherEntries() {
        val settings = FakeSettings("$other:$component")
        assertTrue(MapNotificationAccess.set(false, -1, settings::shell, pause = {}))
        assertEquals(other, settings.list)
    }

    @Test
    fun writesNothingWhenAlreadyInTheWantedState() {
        val listed = FakeSettings(component)
        var pauses = 0
        assertTrue(MapNotificationAccess.set(true, -1, listed::shell, pause = { pauses++ }))
        assertFalse(listed.commands.any { it.startsWith("cmd notification") })
        assertEquals(0, pauses)
        val missing = FakeSettings(other)
        assertTrue(MapNotificationAccess.set(false, -1, missing::shell, pause = { pauses++ }))
        assertFalse(missing.commands.any { it.startsWith("cmd notification") })
        assertEquals(0, pauses)
    }

    @Test
    fun waitsForTheSettingToUpdate() {
        for (allowed in listOf(true, false)) {
            val settings = FakeSettings(if (allowed) other else "$other:$component", applyAfterReads = 4)
            val hits = ArrayDeque(listOf(false, false, false, true, true))
            assertTrue(MapNotificationAccess.set(allowed, -1, settings::shell, pause = { hits.removeFirst() }))
            assertEquals(1, hits.size)
        }
    }

    @Test
    fun failsWhenTheWriteDoesNotLand() {
        for (allowed in listOf(true, false)) {
            val settings = FakeSettings(if (allowed) other else "$other:$component", dropWrites = true)
            assertFalse(MapNotificationAccess.set(allowed, -1, settings::shell, pause = {}))
            val write = settings.commands.indexOfFirst { it.startsWith("cmd notification") }
            assertEquals(10, settings.commands.drop(write + 1).count { it.startsWith("settings get") })
        }
    }

    @Test
    fun failsWithoutAShell() {
        assertFalse(MapNotificationAccess.set(true, -1, shell = { null }, pause = {}))
    }

    @Test
    fun failsWhenTheReadBackFails() {
        val settings = FakeSettings(other)
        var gets = 0
        assertFalse(MapNotificationAccess.set(true, -1, shell = { cmd ->
            if (cmd.startsWith("settings get")) {
                gets++
                if (gets == 2) null else "null"
            } else {
                settings.shell(cmd)
            }
        }, pause = {}))
    }

    @Test
    fun targetsTheUsersSetting() {
        val settings = FakeSettings(other)
        assertTrue(MapNotificationAccess.set(true, 10, settings::shell, pause = {}))
        assertEquals("settings get --user 10 secure enabled_notification_listeners", settings.commands[0])
        assertEquals("cmd notification allow_listener $component 10", settings.commands[1])
        assertEquals("settings get --user 10 secure enabled_notification_listeners", settings.commands[2])
    }

    @Test
    fun leavesTheUserOutForMinusOne() {
        val settings = FakeSettings(other)
        assertTrue(MapNotificationAccess.set(true, -1, settings::shell, pause = {}))
        assertEquals("settings get secure enabled_notification_listeners", settings.commands[0])
        assertEquals("cmd notification allow_listener $component", settings.commands[1])
        assertEquals("settings get secure enabled_notification_listeners", settings.commands[2])
    }

    @Test
    fun isListedMatchesWholeEntriesOnly() {
        val short = "com.overdrive.app/.navmap.cluster.ClusterNavigationNotificationService"
        assertTrue(MapNotificationAccess.isListed(component))
        assertTrue(MapNotificationAccess.isListed(short))
        assertTrue(MapNotificationAccess.isListed(" $other : $component "))
        for (missing in listOf(null, "", "null", component + "2", "$other:$component" + "2")) {
            assertFalse(MapNotificationAccess.isListed(missing))
        }
    }

    @Test
    fun theComponentNamesTheRealService() {
        assertEquals("com.overdrive.app/" + ClusterNavigationNotificationService::class.java.name,
            MapNotificationAccess.COMPONENT)
    }
}
