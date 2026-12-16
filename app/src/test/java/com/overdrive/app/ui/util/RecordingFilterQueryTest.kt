package com.overdrive.app.ui.util

import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingFilterQueryTest {
    @Test
    fun pagedAndContextQueriesShareAllEncodedFiltersInOrder() {
        val filter = RecordingsApiClient.Filter(
            type = "sentry",
            types = linkedSetOf("normal", "oemDashcam"),
            date = "2026-01-05",
            classes = linkedSetOf("person", "vehicle"),
            severities = setOf("alert"),
            proximities = setOf("very close"),
            place = "A&B",
            placeContains = "Bay + café",
            country = "ch",
            storages = linkedSetOf("SD_CARD", "USB"),
            parkingSessionId = "park_20260105_131415",
            group = "event"
        )
        val expected = "type=normal%2CoemDashcam&date=2026-01-05" +
            "&class=person%2Cvehicle&severity=alert&proximity=very%20close" +
            "&place=A%26B&placeContains=Bay%20%2B%20caf%C3%A9&country=ch" +
            "&storage=SD_CARD%2CUSB&parkingSessionId=park_20260105_131415&group=event"
        assertEquals(expected, filter.toContextQuery())
        assertEquals("page=3&pageSize=20&$expected", filter.toQuery(3, 20))
    }

    @Test
    fun emptyFiltersDoNotAddSeparatorsAndSingleTypeStillWorks() {
        val empty = RecordingsApiClient.Filter(type = "", date = "", place = "",
            placeContains = "", country = "", parkingSessionId = "")
        assertEquals("", empty.toContextQuery())
        assertEquals("page=1&pageSize=30", empty.toQuery(1, 30))
        val single = empty.copy(type = "replay")
        assertEquals("type=replay", single.toContextQuery())
        assertEquals("page=1&pageSize=30&type=replay", single.toQuery(1, 30))
    }
}
