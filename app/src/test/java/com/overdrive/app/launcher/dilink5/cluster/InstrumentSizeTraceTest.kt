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

    /**
     * A message of the head unit to the instrument, as real cars log it (#1504, #1426): 2 the route, 3 the size, 14 the map
     * focus, 15 what its map shows. Its first field stands on the line itself, any other on a line of its own.
     */
    private fun to(at: Long, code: Int, vararg fields: String) = fields.withIndex().map { (n, field) ->
        line(at, if (n == 0) "QnxMessageFdbusServer:sendFDbusMessageToQnx broadcast : msg_code:$code result:true obj : $field" else field)
    }

    private fun size(at: Long, name: String) = to(at, 3, "nCurrNaviType: VEHNAVITYPE_$name")
    private fun map(at: Long, state: String, whose: String = "LOCAL_MAP") =
        to(at, 15, "mCurrMapType: $whose", "navigation_pop_info: $state")
    private fun focus(at: Long, whose: String) = to(at, 14, "nCurrMapType: $whose")

    private fun lost(vararg lines: Any, askedAt: Long = 0L) = InstrumentSizeTrace.lost(flat(*lines), fullAt, lostAt, askedAt)

    private fun flat(vararg lines: Any): List<String> = lines.flatMap { if (it is List<*>) it.map(Any?::toString) else listOf(it.toString()) }

    @Test
    fun aChangeTheInstrumentReportsIsItsOwn() {
        // Log 79AY6SGA, with the request that follows at once and what came of it.
        val line = lost(from(lostAt - 210L, 1, 1), from(lostAt - 205L, 5, 7), size(lostAt + 60L, "FULL"),
            map(lostAt + 65L, "OPEN_NAVI_FULL"), focus(lostAt + 70L, "LOCAL_MAP"), from(lostAt + 110L, 5, 1))
        assertEquals("Instrument navigation left Full: the instrument changed it (its button on the wheel, or by itself); " +
            "instrument 1=1 -0.2 s, instrument 5=7 (map closed) -0.2 s, head unit 3/3 VEHNAVITYPE_FULL +0.1 s, " +
            "head unit 3/15 LOCAL_MAP OPEN_NAVI_FULL +0.1 s, head unit 3/14 LOCAL_MAP +0.1 s, " +
            "instrument 5=1 (picture let through) +0.1 s", line)
    }

    @Test
    fun aSizeTheHeadUnitSentIsAnotherApps() {
        assertEquals("Instrument navigation left Full: the head unit sent another size; head unit 3/3 VEHNAVITYPE_CLOSED -0.2 s, " +
            "head unit 3/15 LOCAL_MAP CLOSE_NAVI -0.2 s, instrument 5=7 (map closed) -0.1 s",
            lost(size(lostAt - 200L, "CLOSED"), map(lostAt - 185L, "CLOSE_NAVI"), from(lostAt - 60L, 5, 7)))
    }

    @Test
    fun ourOwnRequestBeforeItIsNotTakenForIt() {
        val asked = lostAt - 600L
        assertTrue(lost(size(asked + 40L, "FULL"), from(asked + 90L, 1, 4), from(asked + 95L, 5, 1), from(lostAt - 120L, 1, 1), askedAt = asked)
            .startsWith("Instrument navigation left Full: the instrument changed it"))
        assertEquals("Instrument navigation left Full: the car's log does not say why (3 lines read)",
            lost(size(fullAt - 900L, "FULL"), from(fullAt - 800L, 1, 4), from(fullAt - 750L, 5, 1)))
    }

    @Test
    fun aSizeOfFullIsNoChangeAwayFromIt() {
        assertTrue(lost(from(lostAt - 220L, 1, 4), size(lostAt - 200L, "SMALL"), from(lostAt - 100L, 1, 1)).contains("the head unit sent"))
        assertTrue(lost(size(lostAt - 220L, "FULL"), from(lostAt - 100L, 1, 1)).contains("the instrument changed it"))
        // What the map shows, whose it is, a route or another button's setting says nothing of the size.
        assertTrue(lost(focus(lostAt - 200L, "CARPLAY_MAP"), map(lostAt - 190L, "OPEN_NAVI_FULL", "CARPLAY_MAP"),
            to(lostAt - 180L, 2, "nMapType: LOCAL_MAP", "nCurrMedNaviStat: NAVITYPESTATE_OPENN"),
            to(lostAt - 170L, 3, "nCurrLight: LIGHTGEAR_5")).contains("does not say why"))
    }

    @Test
    fun aPictureTheInstrumentTookAwayAtFullSaysWhatCameBefore() {
        fun hidden(vararg lines: Any) = InstrumentSizeTrace.lost(flat(*lines), fullAt, lostAt, askedAt = 0L, hidden = true)
        assertEquals("The instrument went back to its own picture at Full; head unit 3/15 LOCAL_MAP CLOSE_NAVI -0.2 s, " +
            "instrument 5=2 (picture not let through) -0.2 s", hidden(map(lostAt - 190L, "CLOSE_NAVI"), from(lostAt - 170L, 5, 2)))
        assertEquals("The instrument went back to its own picture at Full; nothing in the car's log (0 lines read)", hidden())
    }

    @Test
    fun aStartSaysWhetherTheInstrumentLetsThePictureThrough() {
        val asked = lostAt
        assertEquals("The instrument after the start: head unit 3/3 VEHNAVITYPE_FULL +0.0 s, " +
            "head unit 3/15 LOCAL_MAP OPEN_NAVI_FULL +0.0 s, instrument 5=1 (picture let through) +0.2 s",
            InstrumentSizeTrace.answered(flat(from(asked - 900L, 5, 7), size(asked + 20L, "FULL"), map(asked + 22L, "OPEN_NAVI_FULL"),
                from(asked + 160L, 5, 1), from(asked + 4_000L, 5, 7)), asked))
        assertEquals("The instrument after the start: head unit 3/3 VEHNAVITYPE_FULL +0.0 s, instrument 5=2 (picture not let through) +0.1 s",
            InstrumentSizeTrace.answered(flat(size(asked + 20L, "FULL"), from(asked + 90L, 5, 2)), asked))
        assertEquals("The instrument after the start: nothing in the car's log (0 lines read)",
            InstrumentSizeTrace.answered(listOf("--------- beginning of main", ""), asked))
    }

    @Test
    fun theCarsOwnLinesAreRead() {
        // As two Sealion 7 owners captured them: the car's navigation opening Full (April), and a size sent twice (June).
        val at = 1_798_016_100_000L
        fun real(ms: Long, level: String, text: String) = "         ${epoch(at + ms)}  1475  1729 $level QnxMessageCenter: $text"
        assertEquals("The instrument after the start: head unit 3/15 LOCAL_MAP OPEN_NAVI_FULL +0.0 s, instrument 5=1 (picture let through) +0.0 s",
            InstrumentSizeTrace.answered(listOf(
                real(0L, "W", "QnxMessageFdbusServer:sendFDbusMessageToQnx broadcast : msg_code:15 result:true obj : mCurrMapType: LOCAL_MAP"),
                real(0L, "W", "navigation_pop_info: OPEN_NAVI_FULL"),
                real(20L, "E", "QnxMessageFdbusServer:onInvoke fdbus Message code :5byteArray :[1, 0, 0, 0]"),
            ), at))
        // The capture may start in the middle of a message.
        assertEquals("The instrument after the start: head unit 3/3 VEHNAVITYPE_CLOSED +0.0 s, head unit 3/15 CLOSE_NAVI +0.0 s, " +
            "head unit 3/2 NAVITYPESTATE_CLOSE +0.1 s",
            InstrumentSizeTrace.answered(listOf(
                real(0L, "W", "QnxMessageFdbusServer:sendFDbusMessageToQnx broadcast : msg_code:3 result:true obj : nCurrNaviType: VEHNAVITYPE_CLOSED"),
                real(15L, "W", "navigation_pop_info: CLOSE_NAVI"),
                real(100L, "W", "nCurrMedNaviStat: NAVITYPESTATE_CLOSE"),
            ), at))
    }

    @Test
    fun onlyNumbersAndKnownStatesComeOutOfTheCarsLog() {
        val road = to(lostAt - 150L, 7, "map_type: LOCAL_MAP", "destination_info: Example Street", "turn_tip_digit: 300.0")
        val call = to(lostAt - 140L, 6, "contact_name: EXAMPLE_PERSON")
        val named = to(lostAt - 135L, 3, "nCurrNaviType: EXAMPLE_STREET")
        val sized = to(lostAt - 130L, 3, "nCurrNaviType: VEHNAVITYPE_CLOSED Example Street")
        val state = to(lostAt - 125L, 15, "mCurrMapType: Example", "navigation_pop_info: EXAMPLE_ROAD")
        val other = "         ${epoch(lostAt - 120L)}  2211  2290 I SomeApp : onInvoke code :1byteArray :[1] Example Street"
        val line = lost(road, call, named, sized, state, other, "--------- beginning of main", "")
        assertFalse(line, line.contains("Example", ignoreCase = true))
        assertEquals("Instrument navigation left Full: the head unit sent another size; head unit 3/3 VEHNAVITYPE_CLOSED -0.1 s", line)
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
