package com.overdrive.app.voice.daemon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AppSearchPageTest {

    private static final String YT = "app.morphe.android.youtube";
    private static final String YTM = "app.morphe.android.apps.youtube.music";

    // ---- uriFor ----

    @Test
    public void uriForBuildsTheResultsPageForBothApps() {
        assertEquals("https://www.youtube.com/results?search_query="
                        + VoiceNavigator.encode("Big C"),
                AppSearchPage.uriFor(YT, "Big C"));
        assertEquals("https://music.youtube.com/search?q="
                        + VoiceNavigator.encode("เพลงรัก"),
                AppSearchPage.uriFor(YTM, "เพลงรัก"));
    }

    @Test
    public void uriForEncodesQuotesAndAmpersand() {
        String q = "rock 'n' roll & more";
        String yt = AppSearchPage.uriFor(YT, q);
        String ytm = AppSearchPage.uriFor(YTM, q);
        for (String uri : new String[] {yt, ytm}) {
            assertFalse(uri, uri.contains("'"));
            assertFalse(uri, uri.contains(" "));
        }
        assertTrue(yt, yt.contains("%27"));
        assertTrue(ytm, ytm.contains("%26"));
    }

    @Test
    public void uriForIsNullOrBlankForOtherApps() {
        assertNull(AppSearchPage.uriFor("com.spotify.music", "Big C"));
        assertNull(AppSearchPage.uriFor(null, "Big C"));
        assertNull(AppSearchPage.uriFor("", "Big C"));
        assertNull(AppSearchPage.uriFor(YT, ""));
        assertNull(AppSearchPage.uriFor(YT, "   "));
        assertNull(AppSearchPage.uriFor(YT, null));
    }

    // ---- isVideoApp ----

    @Test
    public void isVideoAppIsOnlyThePlainVideoApp() {
        assertTrue(AppSearchPage.isVideoApp(YT));
        assertFalse(AppSearchPage.isVideoApp(YTM));
        assertFalse(AppSearchPage.isVideoApp("com.spotify.music"));
        assertFalse(AppSearchPage.isVideoApp(null));
    }

    // ---- command ----

    @Test
    public void commandQuotesBothValues() {
        String uri = "https://www.youtube.com/results?search_query=Big%20C";
        assertEquals("am start -a android.intent.action.VIEW -f 0x10000000 -p '" + YT
                        + "' -d '" + uri + "'",
                AppSearchPage.command(YT, uri));
    }

    @Test
    public void commandIsNullForAnUnsafePackageOrNullUri() {
        assertNull(AppSearchPage.command("app;rm -rf /", "https://x"));
        assertNull(AppSearchPage.command("app.morphe.android.youtube", null));
        assertNull(AppSearchPage.command(null, "https://x"));
    }
}
