package com.overdrive.rails.widgets

import android.os.Parcel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Car values (contract 8) on the wire: the keys a launcher may ask for, the VALUES section as changes or as the whole
 * set, between cores and launchers of different ages.
 */
class WidgetsStateValuesParcelTest {
    private fun roundTrip(s: WidgetsState): WidgetsState {
        val p = Parcel.obtain()
        s.writeToParcel(p, 0)
        val bytes = p.marshall()
        val q = Parcel.obtain()
        q.unmarshall(bytes, 0, bytes.size)
        q.setDataPosition(0)
        return WidgetsState.CREATOR.createFromParcel(q)
    }

    @Test
    fun keysAreTheLayoutsWire() {
        assertTrue(WidgetsContract.validKey("door_driver"))
        assertTrue(WidgetsContract.validKey("a1"))
        assertTrue(WidgetsContract.validKey("tyre.fl"))
        assertFalse(WidgetsContract.validKey("a"))
        assertFalse(WidgetsContract.validKey("Door"))
        assertFalse(WidgetsContract.validKey("1door"))
        assertFalse(WidgetsContract.validKey("door-driver"))
        assertFalse(WidgetsContract.validKey("door:driver"))
        assertFalse(WidgetsContract.validKey(null))
        assertTrue(WidgetsContract.validKey("a" + "b".repeat(48)))
        assertFalse(WidgetsContract.validKey("a" + "b".repeat(49)))
    }

    @Test
    fun coreTakesValidKeysOnceEachUpToItsLimit() {
        assertArrayEquals(arrayOf("boot", "gear"), WidgetsContract.valueKeysOf(arrayOf("boot", "BAD", "gear", "boot", null)))
        assertEquals(0, WidgetsContract.valueKeysOf(null).size)
        val many = Array(50) { "key$it" }
        assertEquals(WidgetsContract.VALUE_KEYS_MAX, WidgetsContract.valueKeysOf(many).size)
    }

    @Test
    fun changesTravelAndAreAppliedOverWhatTheLauncherHas() {
        val a = WidgetsState()
        a.putValues(linkedMapOf("door_driver" to true, "drive_mode" to "sport", "steering_angle" to -12.0, "slope" to null),
            false, 3)
        a.changed = WidgetsState.SECTION_VALUES
        val b = roundTrip(a)
        assertEquals(WidgetsState.SECTION_VALUES, b.changed)
        assertEquals(4, b.valueCount)
        assertEquals(3, b.valuesControls)
        val into = HashMap<String, Any?>()
        into["boot"] = false
        b.valuesInto(into)
        assertEquals(mapOf("boot" to false, "door_driver" to true, "drive_mode" to "sport", "steering_angle" to -12.0,
            "slope" to null), into)
    }

    @Test
    fun theWholeSetReplacesWhatTheLauncherHad() {
        val a = WidgetsState()
        a.putValues(linkedMapOf("gear" to "d"), true, 1)
        a.changed = WidgetsState.SECTION_VALUES
        val into = HashMap<String, Any?>(mapOf("boot" to true))
        roundTrip(a).valuesInto(into)
        assertEquals(mapOf("gear" to "d"), into)
    }

    @Test
    fun badReadingsAreNoReadingsAndLongTextIsCut() {
        val a = WidgetsState()
        a.putValues(linkedMapOf("NOT A KEY" to 1.0, "a_nan" to Double.NaN, "a_text" to "x".repeat(200), "a_list" to listOf(1)),
            false, 0)
        assertEquals(3, a.valueCount)
        val into = HashMap<String, Any?>()
        roundTrip(a.apply { changed = WidgetsState.SECTION_VALUES }).valuesInto(into)
        assertNull(into["a_nan"])
        assertTrue(into.containsKey("a_nan"))
        assertEquals(WidgetsState.VALUE_TEXT_MAX, (into["a_text"] as String).length)
        assertNull(into["a_list"])
    }

    @Test
    fun aSectionAReaderDoesntKnowIsSkippedByItsSize() {
        // how a launcher of before contract 8 reads a newer core: a section past its count is skipped whole, and what
        // follows it still reads (here: a section past this contract's count, after RANGE)
        val p = Parcel.obtain()
        p.writeLong(7L); p.writeLong(0L)
        val later = 1 shl (WidgetsState.SECTION_COUNT + 2)
        p.writeInt(WidgetsState.SECTION_RANGE or later)
        var start = WidgetParcels.begin(p)
        p.writeInt(388); p.writeString("bar"); p.writeString("km"); p.writeString("C")
        WidgetParcels.end(p, start)
        start = WidgetParcels.begin(p)
        p.writeInt(12345); p.writeString("from a later core"); p.writeLong(99L)
        WidgetParcels.end(p, start)
        val bytes = p.marshall()
        val q = Parcel.obtain()
        q.unmarshall(bytes, 0, bytes.size)
        q.setDataPosition(0)
        val b = WidgetsState.CREATOR.createFromParcel(q)
        assertEquals(WidgetsState.SECTION_RANGE, b.changed)
        assertEquals(388, b.calibratedKm)
        assertEquals(0, b.valueCount)
    }

    @Test
    fun valuesTravelBesideTheOtherSections() {
        val a = WidgetsState().apply {
            calibratedKm = 388
            putValues(linkedMapOf("gear" to "p"), true, 1)
            connRadios = WidgetsContract.RADIO_BIT_WIFI
            changed = WidgetsState.SECTION_RANGE or WidgetsState.SECTION_VALUES or WidgetsState.SECTION_CONNECTIONS
        }
        val b = roundTrip(a)
        assertEquals(388, b.calibratedKm)
        assertEquals(WidgetsContract.RADIO_BIT_WIFI, b.connRadios)
        assertEquals(1, b.valueCount)
        assertEquals(WidgetsState.VALUES_FULL, b.valuesFlags)
    }

    @Test
    fun sectionsDifferWhenAReadingDoes() {
        val a = WidgetsState().apply { putValues(linkedMapOf("gear" to "p"), false, 0) }
        val b = WidgetsState().apply { putValues(linkedMapOf("gear" to "p"), false, 0) }
        assertEquals(0, a.differingSections(b) and WidgetsState.SECTION_VALUES)
        b.putValues(linkedMapOf("gear" to "d"), false, 0)
        assertEquals(WidgetsState.SECTION_VALUES, a.differingSections(b) and WidgetsState.SECTION_VALUES)
    }
}
