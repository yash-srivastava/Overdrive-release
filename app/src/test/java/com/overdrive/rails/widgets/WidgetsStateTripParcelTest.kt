package com.overdrive.rails.widgets

import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The trip section's later fields, the car's usual consumption and whether a hybrid's engine ran, between cores and
 * launchers of different ages: an older core says neither (never a guess), an older launcher reads past them.
 */
class WidgetsStateTripParcelTest {
    private fun sample() = WidgetsState().apply {
        changed = WidgetsState.SECTION_TRIP or WidgetsState.SECTION_RANGE
        tripLive = WidgetsState.YES
        tripKm = 12f
        tripWhPerKm = 209
        tripCost = 0.63f
        tripCurrency = "CHF "
        tripSparkKind = WidgetsState.SPARK_SPEED
        tripSpark[0] = 40f
        tripSpark[1] = 60f
        tripSparkCount = 2
        tripUsualWhPerKm = 160
        tripEngine = WidgetsState.NO
        calibratedKm = 412
    }

    private fun parcel(s: WidgetsState) = Parcel.obtain().apply { s.writeToParcel(this, 0); setDataPosition(0) }

    @Test
    fun bothArriveWithTheTrip() {
        val a = sample()
        val b = WidgetsState.CREATOR.createFromParcel(parcel(a))
        assertEquals(160, b.tripUsualWhPerKm)
        assertEquals(WidgetsState.NO, b.tripEngine)
        assertEquals(209, b.tripWhPerKm)
        assertEquals(2, b.tripSparkCount)
        assertEquals("the section after it is untouched", 412, b.calibratedKm)
        assertEquals(0, b.differingSections(a))
    }

    @Test
    fun anOlderCoreLeavesBothUnknown() {
        // the trip section as it was: it ended with the sparkline, eight bytes earlier
        val now = parcel(sample())
        val sizeAt = 8 + 8 + 4
        now.setDataPosition(sizeAt)
        val size = now.readInt()
        val bytes = now.marshall()
        val end = sizeAt + 4 + size
        val old = Parcel.obtain()
        old.unmarshall(bytes.copyOfRange(0, end - 8) + bytes.copyOfRange(end, bytes.size), 0, bytes.size - 8)
        old.setDataPosition(sizeAt)
        old.writeInt(size - 8)
        old.setDataPosition(0)
        val b = WidgetsState.CREATOR.createFromParcel(old)
        assertEquals(WidgetsState.UNKNOWN, b.tripUsualWhPerKm)
        assertEquals(WidgetsState.UNKNOWN, b.tripEngine)
        assertEquals(2, b.tripSparkCount)
        assertEquals(60f, b.tripSpark[1], 0f)
        assertEquals(412, b.calibratedKm)
        assertEquals(old.dataSize(), old.dataPosition())
    }

    @Test
    fun resetCopyAndDifferCoverBoth() {
        val a = sample()
        val b = WidgetsState()
        assertEquals(WidgetsState.UNKNOWN, b.tripUsualWhPerKm)
        assertEquals(WidgetsState.UNKNOWN, b.tripEngine)
        b.copyFrom(a, WidgetsState.SECTION_TRIP)
        assertEquals(0, b.differingSections(a) and WidgetsState.SECTION_TRIP)
        b.tripUsualWhPerKm = 161
        assertTrue(b.differingSections(a) and WidgetsState.SECTION_TRIP != 0)
        b.copyFrom(a, WidgetsState.SECTION_TRIP)
        b.tripEngine = WidgetsState.YES
        assertTrue(b.differingSections(a) and WidgetsState.SECTION_TRIP != 0)
        b.reset(WidgetsState.SECTION_TRIP)
        assertEquals(WidgetsState.UNKNOWN, b.tripUsualWhPerKm)
        assertEquals(WidgetsState.UNKNOWN, b.tripEngine)
    }
}
