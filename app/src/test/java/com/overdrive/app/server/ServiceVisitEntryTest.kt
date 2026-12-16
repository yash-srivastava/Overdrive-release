package com.overdrive.app.server

import com.overdrive.app.config.ServiceVisit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * OverDrive's own launcher entry during a hidden Service Mode visit: the app's `serviceVisit` provider method (hide,
 * show, state), who may call it and what it tells the app process; the start-up self-heal that never locks the owner
 * out; and the camera daemon's side of the call.
 */
class ServiceVisitEntryTest {
    private lateinit var host: FakeHost

    @Before
    fun setUp() {
        visitSeam("resetForTest")
        host = FakeHost()
    }

    @After
    fun tearDown() {
        visitSeam("resetForTest")
    }

    // ---- hide / show / state ----

    @Test
    fun hideRemovesTasksThenDisables() {
        val answer = ServiceVisitEntry.call(host, SHELL, "hide", null, null)

        assertNotNull(answer)
        assertTrue(answer!!.ok)
        assertEquals(DISABLED, answer.state)
        // Recents first, while MainActivity is still on; then MainActivity, never killing the app.
        assertEquals(listOf("removeTasks", "set:$DISABLED/$DONT_KILL_APP"), host.changes)
        assertEquals(DISABLED, host.entry)
    }

    @Test
    fun hideTurnsTheEntryOffEvenWhenATaskWontGo() {
        host.taskFailure = IllegalArgumentException("task already gone")

        val answer = ServiceVisitEntry.call(host, SHELL, "hide", null, null)!!

        assertTrue(answer.ok)
        assertEquals(DISABLED, host.entry)
    }

    @Test
    fun showRestoresGivenState() {
        host.entry = DISABLED
        val enabled = ServiceVisitEntry.call(host, SHELL, "show", ENABLED, null)!!
        assertTrue(enabled.ok)
        assertEquals(ENABLED, enabled.state)
        assertEquals(listOf("set:$ENABLED/$DONT_KILL_APP"), host.changes)

        // No state given: DEFAULT.
        host.entry = DISABLED
        val byDefault = ServiceVisitEntry.call(host, SHELL, "show", null, null)!!
        assertTrue(byDefault.ok)
        assertEquals(DEFAULT, byDefault.state)
        assertEquals(DEFAULT, host.entry)

        // `content call --extra state:i:1` may hand the state over as a long.
        host.entry = DISABLED
        assertTrue(ServiceVisitEntry.call(host, SHELL, "show", 1L, null)!!.ok)
        assertEquals(ENABLED, host.entry)
        assertFalse("show leaves the tasks alone", host.changes.contains("removeTasks"))
    }

    @Test
    fun showNeverTurnsTheEntryOff() {
        ServiceVisit.applyInApp(true, JSONObject().put(ServiceVisit.KEEP_CABIN_AUDIO, true))
        for (state in listOf<Any>(DISABLED, 3, 4, -1, 1L shl 32, "off")) {
            val answer = ServiceVisitEntry.call(host, SHELL, "show", state, null)!!
            assertFalse("$state", answer.ok)
        }
        assertTrue(host.changes.isEmpty())
        assertEquals(DEFAULT, host.entry)
        // A refused request tells the app process nothing.
        assertTrue(ServiceVisit.isHidden())
        assertTrue(ServiceVisit.keeps(ServiceVisit.KEEP_CABIN_AUDIO))
    }

    @Test
    fun nonShellCallerRejected() {
        ServiceVisit.applyInApp(true, JSONObject().put(ServiceVisit.KEEP_CABIN_AUDIO, true))
        // System (which holds DUMP too), another system UID, an ordinary app, the UID next to the shell's.
        for (uid in listOf(1000, 1001, 10057, 2001)) {
            for (action in listOf("hide", "show", "state")) {
                assertNull("uid $uid $action", ServiceVisitEntry.call(host, uid, action, DEFAULT, null))
            }
        }
        assertTrue(host.changes.isEmpty())
        assertEquals(0, host.visitReads)
        assertTrue(ServiceVisit.isHidden())
        assertTrue(ServiceVisit.keeps(ServiceVisit.KEEP_CABIN_AUDIO))

        // The shell and root may.
        assertTrue(ServiceVisitEntry.call(host, ROOT, "hide", null, null)!!.ok)
        assertTrue(ServiceVisitEntry.call(host, SHELL, "show", DEFAULT, null)!!.ok)
    }

    @Test
    fun unknownArgRejected() {
        ServiceVisit.applyInApp(true, JSONObject().put(ServiceVisit.KEEP_CABIN_AUDIO, true))
        for (arg in listOf(null, "", "HIDE", "enable", "show ", "hide;")) {
            val answer = ServiceVisitEntry.call(host, SHELL, arg, DEFAULT, null)
            assertNotNull("$arg", answer)
            assertFalse("$arg", answer!!.ok)
            assertFalse("$arg", answer.error.isNullOrEmpty())
        }
        assertTrue(host.changes.isEmpty())
        assertTrue(ServiceVisit.isHidden())
        assertTrue(ServiceVisit.keeps(ServiceVisit.KEEP_CABIN_AUDIO))
    }

    @Test
    fun applyInAppFiredOnHideAndShow() {
        val seen = CopyOnWriteArrayList<Boolean>()
        ServiceVisit.addListener { seen.add(it) }

        ServiceVisitEntry.call(host, SHELL, "hide", null, """{"dashcam":false,"cabin_audio":true}""")
        assertTrue(ServiceVisit.isHidden())
        assertFalse(ServiceVisit.keeps(ServiceVisit.KEEP_DASHCAM))
        assertTrue(ServiceVisit.keeps(ServiceVisit.KEEP_CABIN_AUDIO))
        assertTrue("not given: the default", ServiceVisit.keeps(ServiceVisit.KEEP_ALERTS))

        ServiceVisitEntry.call(host, SHELL, "show", DEFAULT, null)
        assertFalse(ServiceVisit.isHidden())
        visitSeam("drainForTest")
        assertEquals(listOf(true, false), seen)
    }

    @Test
    fun hideTellsTheAppEvenWhenTheEntryCantChange() {
        host.setFailure = SecurityException("not allowed")

        val answer = ServiceVisitEntry.call(host, SHELL, "hide", null, null)!!

        assertFalse(answer.ok)
        assertEquals(DEFAULT, answer.state)
        assertTrue(answer.error, answer.error!!.contains("not allowed"))
        assertTrue("the visit is hidden, whatever the entry did", ServiceVisit.isHidden())
    }

    @Test
    fun hideWithAnUnreadableKeepUsesTheDefaults() {
        val answer = ServiceVisitEntry.call(host, SHELL, "hide", null, "{not json")!!

        assertTrue(answer.ok)
        assertTrue(ServiceVisit.isHidden())
        assertTrue(ServiceVisit.keeps(ServiceVisit.KEEP_DASHCAM))
        assertFalse(ServiceVisit.keeps(ServiceVisit.KEEP_CABIN_AUDIO))
        assertTrue(ServiceVisit.keeps(ServiceVisit.KEEP_ALERTS))
    }

    @Test
    fun stateReportsAndRetellsTheSavedVisit() {
        host.entry = DISABLED
        host.visit = visit().put("keep", JSONObject().put(ServiceVisit.KEEP_CABIN_AUDIO, true))
        val answer = ServiceVisitEntry.call(host, SHELL, "state", null, null)!!
        assertTrue(answer.ok)
        assertEquals(DISABLED, answer.state)
        assertTrue(ServiceVisit.isHidden())
        assertTrue(ServiceVisit.keeps(ServiceVisit.KEEP_CABIN_AUDIO))

        // The visit is over: the app process hears it.
        host.visit = JSONObject().put("enabled", false)
        assertTrue(ServiceVisitEntry.call(host, SHELL, "state", null, null)!!.ok)
        assertFalse(ServiceVisit.isHidden())

        // The config can't be read: it hears nothing, and the last value stays.
        ServiceVisit.applyInApp(true, null)
        host.visitFailure = IllegalStateException("config busy")
        assertTrue(ServiceVisitEntry.call(host, SHELL, "state", null, null)!!.ok)
        assertTrue(ServiceVisit.isHidden())
        assertTrue("state never changes the entry", host.changes.isEmpty())
    }

    // ---- Self-heal at app start ----

    @Test
    fun selfHealReEnablesEntryWithoutVisit() {
        val noHiddenVisit = listOf<JSONObject?>(
            null,                                   // no serviceMode section
            JSONObject().put("enabled", false),     // no visit
            visit(hidden = false),                  // a visit without Hide OverDrive
            visit(endsAt = NOW - 1L),               // past its end date
            visit(ending = true))                   // ending
        for (section in noHiddenVisit) {
            host.entry = DISABLED
            host.visit = section
            host.changes.clear()

            assertTrue("$section", ServiceVisitEntry.selfHeal(host))

            assertEquals("$section", DEFAULT, host.entry)
            assertEquals("$section", listOf("set:$DEFAULT/$DONT_KILL_APP"), host.changes)
        }
    }

    @Test
    fun selfHealLeavesAHiddenVisitAlone() {
        host.entry = DISABLED
        host.visit = visit()

        assertFalse(ServiceVisitEntry.selfHeal(host))

        assertEquals(DISABLED, host.entry)
        assertTrue(host.changes.isEmpty())
    }

    @Test
    fun selfHealDoesNothingWhileTheEntryIsOn() {
        host.visit = JSONObject().put("enabled", false)
        for (state in listOf(DEFAULT, ENABLED)) {
            host.entry = state
            assertFalse(ServiceVisitEntry.selfHeal(host))
            assertEquals(state, host.entry)
        }
        assertEquals("the config is not even read", 0, host.visitReads)
        assertTrue(host.changes.isEmpty())
    }

    @Test
    fun selfHealSkipsOnUnreadableConfig() {
        host.entry = DISABLED
        host.visitFailure = IllegalStateException("Durable config is absent")

        assertFalse(ServiceVisitEntry.selfHeal(host))
        assertEquals(DISABLED, host.entry)

        // Nor when the entry itself can't be read.
        host.visitFailure = null
        host.readFailure = IllegalStateException("package manager unavailable")
        assertFalse(ServiceVisitEntry.selfHeal(host))
        assertTrue(host.changes.isEmpty())
    }

    @Test
    fun selfHealNeverUndoesAHideThatLandsMeanwhile() {
        host.entry = DISABLED
        // The config read finds no visit; a new hidden visit is saved and its hide arrives before the self-heal acts.
        host.onVisitRead = { ServiceVisitEntry.call(host, SHELL, "hide", null, null) }

        assertFalse(ServiceVisitEntry.selfHeal(host))

        assertEquals(DISABLED, host.entry)
        assertFalse(host.changes.toString(), host.changes.contains("set:$DEFAULT/$DONT_KILL_APP"))
    }

    // ---- The camera daemon's call ----

    @Test
    fun deviceEntryAsksTheAppProvider() {
        val commands = mutableListOf<String>()
        var reply = "Result: Bundle[{ok=true, state=2}]"
        val device = ServiceModePlatform.Device(
            java.util.function.Function { command ->
                commands.add(command)
                ServiceModePlatform.Shell(true, reply)
            },
            ServiceModePlatform.Device.GlobalReader { null })
        // The visit as this daemon applied it: its keep options travel with the hide.
        ServiceVisit.apply(true, JSONObject().put(ServiceVisit.KEEP_CABIN_AUDIO, true))

        val hidden = device.entry(10, "hide", DISABLED)

        assertTrue(hidden.error, hidden.ok)
        assertEquals(DISABLED, hidden.state)
        val hide = commands.single()
        val prefix = "content call --user 10 --uri content://com.overdrive.app.rails --method serviceVisit" +
                " --arg 'hide' --extra 'keep:s:"
        assertTrue(hide, hide.startsWith(prefix) && hide.endsWith("'"))
        val keep = JSONObject(hide.substring(prefix.length, hide.length - 1))
        assertEquals(3, keep.length())
        assertTrue(keep.getBoolean(ServiceVisit.KEEP_DASHCAM))
        assertTrue(keep.getBoolean(ServiceVisit.KEEP_CABIN_AUDIO))
        assertTrue(keep.getBoolean(ServiceVisit.KEEP_ALERTS))

        commands.clear()
        reply = "Result: Bundle[{ok=true, state=1}]"
        val shown = device.entry(10, "show", ENABLED)
        assertTrue(shown.error, shown.ok)
        assertEquals(ENABLED, shown.state)
        assertEquals(listOf("content call --user 10 --uri content://com.overdrive.app.rails --method serviceVisit" +
                " --arg 'show' --extra 'state:i:1'"), commands)

        // A visit saved without its user goes to the current one.
        commands.clear()
        reply = "Result: Bundle[{ok=true, state=0}]"
        assertTrue(device.entry(-1, "show", DEFAULT).ok)
        assertEquals(listOf("content call --uri content://com.overdrive.app.rails --method serviceVisit" +
                " --arg 'show' --extra 'state:i:0'"), commands)
    }

    @Test
    fun deviceEntryNeedsTheAppsAnswer() {
        // `content call` exits 0 even when the provider can't be reached or answers nothing: only the app's own
        // answer counts, and only with the state it reports.
        val refused = mapOf(
            ServiceModePlatform.Shell(true, "Result: null") to "",
            ServiceModePlatform.Shell(true, "Error while accessing provider:com.overdrive.app.rails\n" +
                    "java.lang.IllegalStateException: Could not find provider: com.overdrive.app.rails")
                    to "Could not find provider",
            ServiceModePlatform.Shell(false, "Command timed out") to "Command timed out",
            ServiceModePlatform.Shell(true, "Result: Bundle[{ok=true}]") to "",
            ServiceModePlatform.Shell(true, "Result: Bundle[{ok=false, error=java.lang.SecurityException: " +
                    "state=2 refused, state=0}]") to "java.lang.SecurityException: state=2 refused")
        for ((result, why) in refused) {
            val device = ServiceModePlatform.Device(
                java.util.function.Function { result }, ServiceModePlatform.Device.GlobalReader { null })

            val answer = device.entry(0, "hide", DISABLED)

            assertFalse(result.out, answer.ok)
            assertFalse(result.out, answer.error.isEmpty())
            assertTrue(result.out + " -> " + answer.error, answer.error.contains(why))
        }
        val failed = ServiceModePlatform.Device(
            java.util.function.Function {
                ServiceModePlatform.Shell(true, "Result: Bundle[{ok=false, error=java.lang.SecurityException: " +
                        "state=2 refused, state=0}]")
            },
            ServiceModePlatform.Device.GlobalReader { null }).entry(0, "hide", DISABLED)
        assertEquals("the state the app reports, not one in its error text", DEFAULT, failed.state)

        // A linker warning printed before the answer changes nothing.
        val noisy = ServiceModePlatform.Device(
            java.util.function.Function {
                ServiceModePlatform.Shell(true, "WARNING: linker: libfoo.so: unused DT entry\n" +
                        "Result: Bundle[{ok=true, state=2}]")
            },
            ServiceModePlatform.Device.GlobalReader { null }).entry(0, "hide", DISABLED)
        assertTrue(noisy.error, noisy.ok)
        assertEquals(DISABLED, noisy.state)
    }

    // ---- Helpers ----

    private fun visit(hidden: Boolean = true, ending: Boolean = false, endsAt: Long = NOW + DAY): JSONObject =
        JSONObject()
            .put("enabled", true)
            .put("hidden", hidden)
            .put("ending", ending)
            .put("endsAtEpochMs", endsAt)

    /** ServiceVisit's package-private test seams (resetForTest, drainForTest). */
    private fun visitSeam(name: String) {
        ServiceVisit::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(null)
    }

    /** The app's package and activity managers and its saved config, in memory. */
    private class FakeHost : ServiceVisitEntry.Host {
        var entry = DEFAULT
        var visit: JSONObject? = null
        var visitReads = 0
        var visitFailure: Throwable? = null
        var readFailure: Throwable? = null
        var setFailure: Throwable? = null
        var taskFailure: Throwable? = null
        var onVisitRead: (() -> Unit)? = null
        /** removeTasks and every setEntryState, in order, as "set:state/flags". */
        val changes = mutableListOf<String>()

        override fun removeTasks() {
            changes.add("removeTasks")
            taskFailure?.let { throw it }
        }

        override fun entryState(): Int {
            readFailure?.let { throw it }
            return entry
        }

        override fun setEntryState(state: Int, flags: Int) {
            changes.add("set:$state/$flags")
            setFailure?.let { throw it }
            entry = state
        }

        override fun readVisit(): JSONObject? {
            visitReads++
            visitFailure?.let { throw it }
            val read = visit?.let { JSONObject(it.toString()) }
            onVisitRead?.invoke()
            return read
        }

        override fun now(): Long = NOW
    }

    private companion object {
        const val SHELL = 2000
        const val ROOT = 0
        // PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, _ENABLED, _DISABLED and DONT_KILL_APP.
        const val DEFAULT = 0
        const val ENABLED = 1
        const val DISABLED = 2
        const val DONT_KILL_APP = 1
        const val NOW = 1_800_000_000_000L
        const val DAY = 24L * 60 * 60 * 1000
    }
}
