package com.overdrive.app.navmap

import com.overdrive.app.navmap.nav.SearchResult
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The search dropdown's Google Maps attribution footer: due while any shown result is Google-sourced. */
class NavSearchAttributionTest {

    private val google = SearchResult("Phoenix Marketcity", Double.NaN, Double.NaN, placeId = "p1", source = "google")
    private val saved = SearchResult("12th Main Road, Bengaluru", 12.97191, 77.64116)
    private val photon = SearchResult("HAL Old Airport Road, Bengaluru", 12.96064, 77.64248, source = "photon")

    @Test
    fun aGoogleResultAnywhereInTheListNeedsIt() {
        assertTrue(NavSearchResultAdapter.needsAttribution(listOf(google)))
        assertTrue(NavSearchResultAdapter.needsAttribution(listOf(saved, photon, google)))
    }

    @Test
    fun otherResultsAndAnEmptyListDoNot() {
        assertFalse(NavSearchResultAdapter.needsAttribution(listOf(saved, photon)))
        assertFalse(NavSearchResultAdapter.needsAttribution(emptyList()))
    }
}
