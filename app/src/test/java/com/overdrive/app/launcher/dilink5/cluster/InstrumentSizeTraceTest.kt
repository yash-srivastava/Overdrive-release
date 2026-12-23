package com.overdrive.app.launcher.dilink5.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * The car's own log says what our log can't: who took the size away, and whether the instrument lets our picture through. Its
 * link to the instrument numbers every message both ways.
 */
class InstrumentSizeTraceTest {
    private val lostAt = 1_798_016_100_200L
    private val fullAt = lostAt - 100L

    private fun line(at: Long, text: String) = "         ${epoch(at)}  2211  2290 E QnxMessageCenter: $text"
    private fun epoch(at: Long) = String.format(Locale.US, "%d.%03d", at / 1_000L, at % 1_000L)

    /** The instrument's report [code] (1 the size, 5 what it shows) with its first byte. */
    private fun from(at: Long, code: Int, value: Int) =
        line(at, "QnxMessageFdbusServer:onInvoke fdbus Message code :${code}byteArray :[$value, 0, 0, 0]")

    /** A message of the head unit to the instrument: 2 the route, 3 the size, 14 the map focus, 15 what its map shows. */
    private fun to(at: Long, subType: Int) =
        line(at, "QnxMessageServiceImpl: sendMessage called + msgType: 3 subType: $subType")

    private fun map(at: Long, state: String) = line(at, "navigation_pop_info: $state")

    private fun lost(vararg lines: String, askedAt: Long = 0L) = InstrumentSizeTrace.lost(lines.toList(), fullAt, lostAt, askedAt)

    @Test
    fun aChangeTheInstrumentReportsIsItsOwn() {
        // Log 79AY6SGA, with the request that follows at once and what came of it.
        val line = lost(from(lostAt - 210L, 1, 1), from(lostAt - 205L, 5, 7), to(lostAt + 60L, 3), to(lostAt + 65L, 15),
            map(lostAt + 65L, "OPEN_NAVI_FULL"), to(lostAt + 70L, 14), from(lostAt + 110L, 5, 1))
        assertEquals("Instrument navigation left Full: the instrument changed it (its button on the wheel, or by itself); " +
            "instrument 1=1 -0.2 s, instrument 5=7 (map closed) -0.2 s, head unit 3/3 +0.1 s, head unit 3/15 +0.1 s, " +
            "map OPEN_NAVI_FULL +0.1 s, head unit 3/14 +0.1 s, instrument 5=1 (map shown) +0.1 s", line)
    }

    @Test
    fun aSizeTheHeadUnitSentIsAnotherApps() {
        assertEquals("Instrument navigation left Full: the head unit sent another size; head unit 3/3 -0.2 s, instrument 1=1 -0.1 s",
            lost(to(lostAt - 200L, 3), from(lostAt - 60L, 1, 1)))
    }

    @Test
    fun ourOwnRequestBeforeItIsNotTakenForIt() {
        val asked = lostAt - 600L
        assertTrue(lost(to(asked + 40L, 3), from(asked + 90L, 1, 4), from(asked + 95L, 5, 1), from(lostAt - 120L, 1, 1), askedAt = asked)
            .startsWith("Instrument navigation left Full: the instrument changed it"))
        assertEquals("Instrument navigation left Full: the car's log does not say why (3 lines read)",
            lost(to(fullAt - 900L, 3), from(fullAt - 800L, 1, 4), from(fullAt - 750L, 5, 1)))
    }

    @Test
    fun aReportOfFullIsNoChangeAwayFromIt() {
        assertTrue(lost(from(lostAt - 220L, 1, 4), to(lostAt - 200L, 3), from(lostAt - 100L, 1, 1)).contains("the head unit sent"))
        // What the map shows or whose it is says nothing of the size.
        assertTrue(lost(to(lostAt - 200L, 14), to(lostAt - 190L, 15), to(lostAt - 180L, 2)).contains("does not say why"))
    }

    @Test
    fun aStartSaysWhetherTheInstrumentLetsThePictureThrough() {
        val asked = lostAt
        assertEquals("The instrument after the start: head unit 3/3 +0.0 s, head unit 3/15 +0.0 s, map OPEN_NAVI_FULL +0.0 s, " +
            "instrument 5=1 (map shown) +0.2 s", InstrumentSizeTrace.answered(listOf(from(asked - 900L, 5, 7), to(asked + 20L, 3),
            to(asked + 22L, 15), map(asked + 22L, "OPEN_NAVI_FULL"), from(asked + 160L, 5, 1), from(asked + 4_000L, 5, 7)), asked))
        assertEquals("The instrument after the start: head unit 3/3 +0.0 s, instrument 5=2 (map hidden) +0.1 s",
            InstrumentSizeTrace.answered(listOf(to(asked + 20L, 3), from(asked + 90L, 5, 2)), asked))
        assertEquals("The instrument after the start: nothing in the car's log (0 lines read)",
            InstrumentSizeTrace.answered(listOf("--------- beginning of main", ""), asked))
    }

    @Test
    fun onlyNumbersAndKnownStatesComeOutOfTheCarsLog() {
        val road = line(lostAt - 150L, "QnxMessageServiceImpl: sendMessage called + msgType: 3 subType: 7 content: null " +
            "bundle: Bundle[{nextRoadName=Example Street, mode=1}]")
        val call = line(lostAt - 140L, "QnxMessageServiceImpl: sendMessage called + msgType: 2 subType: 3 CallName=Example Person")
        val named = line(lostAt - 130L, "QnxMessageServiceImpl: sendMessage called + msgType: 3 subType: 3 Example Street")
        val state = map(lostAt - 125L, "Example")
        val other = "         ${epoch(lostAt - 120L)}  2211  2290 I SomeApp : onInvoke code :1byteArray :[1] Example Street"
        val line = lost(road, call, named, state, other, "--------- beginning of main", "")
        assertFalse(line, line.contains("Example"))
        assertEquals("Instrument navigation left Full: the head unit sent another size; head unit 3/3 -0.1 s", line)
    }

    @Test
    fun aBusyLogIsCutShort() {
        val events = lost(*(0 until 40).map { from(lostAt - 200L + it, 5, 1 + it % 7) }.toTypedArray()).substringAfter("; ").split(", ")
        assertEquals(12, events.size)
    }

    @Test
    fun theCarsLogIsReadFromGivenTimeOn() {
        assertEquals("exec logcat -d -v epoch -t '1798016099.650' -s QnxMessageCenter:V", InstrumentSizeTrace.command(1_798_016_099_650L))
    }

    @Test
    fun aLossEverySecondIsNotLookedUpEverySecond() {
        val looks = InstrumentSizeTrace.Looks()
        assertEquals(listOf(0L, 1_500L, 3_000L, 4_500L), (0L..5_900L step 100L).filter { looks.allowed(it) })
        assertTrue(looks.allowed(3_600_000L))
        val many = InstrumentSizeTrace.Looks()
        assertEquals("a projection", 40, (0L until 100L).count { many.allowed(it * 60_000L) })
    }
}
