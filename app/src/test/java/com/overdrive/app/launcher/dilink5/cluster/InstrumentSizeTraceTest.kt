package com.overdrive.app.launcher.dilink5.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

/**
 * Log 63HHHVX5: the size left Full six times in three minutes and nothing in our log says who did it. The car's own log does:
 * its link to the instrument numbers every message both ways.
 */
class InstrumentSizeTraceTest {
    private val lostAt = 1_798_016_100_200L
    private val fullAt = lostAt - 250L

    private fun line(at: Long, text: String) = "         ${epoch(at)}  2211  2290 E QnxMessageCenter: $text"
    private fun epoch(at: Long) = String.format(Locale.US, "%d.%03d", at / 1_000L, at % 1_000L)

    /** The instrument's report [code] (1 the size, 5 what it shows) with its first byte. */
    private fun from(at: Long, code: Int, value: Int) =
        line(at, "QnxMessageFdbusServer:onInvoke fdbus Message code :${code}byteArray :[$value, 0, 0, 0]")

    /** A message of the head unit to the instrument: 2 the route, 3 the size, 14 the map focus, 15 what its map shows. */
    private fun to(at: Long, subType: Int) =
        line(at, "QnxMessageServiceImpl: sendMessage called + msgType: 3 subType: $subType")

    private fun trace(vararg lines: String) = InstrumentSizeTrace.of(lines.toList(), fullAt, lostAt)

    @Test
    fun aChangeTheInstrumentReportsIsItsOwn() {
        // The head unit passes the new size on to the instrument right behind it: no second change.
        val trace = trace(from(lostAt - 210L, 1, 1), from(lostAt - 205L, 5, 7), to(lostAt - 140L, 3))
        assertEquals(InstrumentSizeTrace.By.INSTRUMENT, trace.by)
        assertEquals("Instrument navigation left Full: the instrument changed it (its button on the wheel, or by itself); " +
            "instrument 1=1 -0.2 s, instrument 5=7 -0.2 s, head unit 3/3 -0.1 s", trace.line(writer = null))
    }

    @Test
    fun aSizeTheHeadUnitSentIsAnotherApps() {
        val trace = trace(to(lostAt - 200L, 3), from(lostAt - 60L, 1, 1))
        assertEquals(InstrumentSizeTrace.By.HEAD_UNIT, trace.by)
        assertEquals("Instrument navigation left Full: the head unit sent another size (setting written by com.example.nav); " +
            "head unit 3/3 -0.2 s, instrument 1=1 -0.1 s", trace.line(writer = "com.example.nav"))
    }

    @Test
    fun ourOwnRequestBeforeItWasLastAtFullIsNotTakenForIt() {
        val trace = trace(to(fullAt - 900L, 3), from(fullAt - 700L, 1, 4), from(fullAt - 650L, 5, 1))
        assertEquals(InstrumentSizeTrace.By.UNKNOWN, trace.by)
        assertEquals("Instrument navigation left Full: the car's log does not say why (3 lines read)", trace.line(writer = null))
    }

    @Test
    fun aReportOfFullIsNoChangeAwayFromIt() {
        val trace = trace(from(lostAt - 220L, 1, 4), to(lostAt - 200L, 3), from(lostAt - 100L, 1, 1))
        assertEquals(InstrumentSizeTrace.By.HEAD_UNIT, trace.by)
        // What the map shows or whose it is says nothing of the size.
        assertEquals(InstrumentSizeTrace.By.UNKNOWN, trace(to(lostAt - 200L, 14), to(lostAt - 190L, 15), to(lostAt - 180L, 2)).by)
    }

    @Test
    fun onlyNumbersComeOutOfTheCarsLog() {
        val road = line(lostAt - 150L, "QnxMessageServiceImpl: sendMessage called + msgType: 3 subType: 7 content: null " +
            "bundle: Bundle[{nextRoadName=Example Street, mode=1}]")
        val call = line(lostAt - 140L, "QnxMessageServiceImpl: sendMessage called + msgType: 2 subType: 3 CallName=Example Person")
        val named = line(lostAt - 130L, "QnxMessageServiceImpl: sendMessage called + msgType: 3 subType: 3 Example Street")
        val other = "         ${epoch(lostAt - 120L)}  2211  2290 I SomeApp : onInvoke code :1byteArray :[1] Example Street"
        val line = trace(road, call, named, other, "--------- beginning of main", "").line(writer = null)
        assertFalse(line, line.contains("Example"))
        assertEquals("Instrument navigation left Full: the head unit sent another size; head unit 3/3 -0.1 s", line)
    }

    @Test
    fun aBusyLogIsCutShort() {
        val events = InstrumentSizeTrace.of((0 until 40).map { from(lostAt - 200L + it, 5, it % 7) }, fullAt, lostAt)
            .line(writer = null).substringAfter("; ").split(", ")
        assertEquals(8, events.size)
    }

    @Test
    fun theCarsLogIsReadFromJustBeforeItWasLastAtFull() {
        assertEquals("exec logcat -d -v epoch -t '1798016099.650' -s QnxMessageCenter:V", InstrumentSizeTrace.command(fullAt))
    }

    @Test
    fun whoWroteTheSettingIsItsPackageOnly() {
        assertEquals("com.ts.appservice.cluster", InstrumentSizeTrace.writer(
            "_id:98 name:moet_extension_navi_display_mode pkg:com.ts.appservice.cluster value:1 default:4 defaultSystemSet:true"))
        assertNull(InstrumentSizeTrace.writer("Failure calling service settings"))
        assertNull(InstrumentSizeTrace.writer(null))
    }

    @Test
    fun aLossEverySecondIsNotLookedUpEverySecond() {
        val looks = InstrumentSizeTrace.Looks()
        assertEquals(listOf(0L, 3_000L, 6_000L, 9_000L), (0L..11_000L step 1_000L).filter { looks.allowed(it) })
        assertTrue(looks.allowed(3_600_000L))
        // Log 63HHHVX5's losses are all looked up.
        val drive = InstrumentSizeTrace.Looks()
        assertTrue(listOf(40_500L, 45_000L, 52_500L, 81_600L, 151_200L, 156_400L).all { drive.allowed(it) })
        val many = InstrumentSizeTrace.Looks()
        assertEquals("a projection", 40, (0L until 100L).count { many.allowed(it * 60_000L) })
    }

    @Test
    fun whoWroteItIsReadBeforeOurOwnRequestWritesItAgain() {
        val source = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
            .resolve("com/overdrive/app/launcher/dilink5/cluster/InstrumentSizeTrace.kt").readText().substringAfter("fun look(")
        val writer = source.indexOf("dumpsys settings")
        assertTrue(writer in 0 until source.indexOf("Thread.sleep(AFTER_MS)"))
        assertTrue(source.indexOf("Thread.sleep(AFTER_MS)") < source.indexOf("command(wall + fullAt)"))
    }
}
