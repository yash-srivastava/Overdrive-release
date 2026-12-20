package com.overdrive.app.voice.daemon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class VoiceAppOpenerTest {

    private static JSONArray apps() throws Exception {
        return new JSONArray()
                .put(app("com.google.android.youtube", "YouTube"))
                .put(app("com.google.android.apps.youtube.music", "YouTube Music"))
                .put(app("com.spotify.music", "Spotify"))
                .put(app("com.google.android.apps.maps", "Maps"))
                .put(app("com.byd.music", "เพลง"))
                .put(app("com.example.weather", "Weather Pro"));
    }

    private static JSONObject app(String pkg, String label) throws Exception {
        return new JSONObject().put("package", pkg).put("label", label);
    }

    private static String packageOf(JSONArray apps, String query) {
        JSONObject app = VoiceAppOpener.match(query, apps);
        return app == null ? null : app.optString("package");
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        for (int idx = 0; (idx = haystack.indexOf(needle, idx)) >= 0; idx += needle.length()) {
            count++;
        }
        return count;
    }

    /** How notFoundMessage shows a label: punctuation flattened, cut to 40 chars. */
    private static String display(String label) {
        String s = label.replace('\n', ' ').replace('\r', ' ').replace(',', ' ').trim();
        return s.length() > 40 ? s.substring(0, 40) : s;
    }

    @Test
    public void youtubeMusicByEveryName() throws Exception {
        JSONArray apps = apps();
        assertEquals("com.google.android.apps.youtube.music", packageOf(apps, "YouTube Music"));
        assertEquals("com.google.android.apps.youtube.music", packageOf(apps, "youtube music app"));
        assertEquals("com.google.android.apps.youtube.music", packageOf(apps, "YT Music"));
    }

    @Test
    public void youtubeAloneIsTheVideoApp() throws Exception {
        JSONArray apps = apps();
        assertEquals("com.google.android.youtube", packageOf(apps, "YouTube"));
        assertEquals("com.google.android.youtube", packageOf(apps, "youtube"));
    }

    /** The label is in the car's language, but the English name still finds it via the package. */
    @Test
    public void mapsByEnglishWhenLabelIsForeign() throws Exception {
        for (String label : new String[] {"แผนที่", "地图", "Карты"}) {
            JSONArray apps = new JSONArray()
                    .put(app("com.google.android.apps.maps", label))
                    .put(app("com.spotify.music", "Spotify"));
            assertEquals("com.google.android.apps.maps", packageOf(apps, "Google Maps"));
            assertEquals("com.google.android.apps.maps", packageOf(apps, "maps"));
        }
    }

    @Test
    public void spotifyPrefersTheExactAliasThenThePrefix() throws Exception {
        JSONArray apps = apps();
        assertEquals("com.spotify.music", packageOf(apps, "spotify"));
        assertEquals("com.spotify.music", packageOf(apps, "Spot"));
    }

    @Test
    public void labelsMatchInTiers() throws Exception {
        JSONArray apps = apps();
        assertEquals("com.byd.music", packageOf(apps, "เพลง"));
        assertEquals("com.example.weather", packageOf(apps, "weather"));
        assertEquals("com.example.weather", packageOf(apps, "pro"));
    }

    @Test
    public void unknownOrEmptyQueriesMatchNothing() throws Exception {
        JSONArray apps = apps();
        assertNull(VoiceAppOpener.match(null, apps));
        assertNull(VoiceAppOpener.match("", apps));
        assertNull(VoiceAppOpener.match("   ", apps));
        assertNull(VoiceAppOpener.match("แอป", apps));
        assertNull(VoiceAppOpener.match("Netflix", apps));
        assertNull(VoiceAppOpener.match("yo", apps));
    }

    @Test
    public void youtubeMusicNeverFallsBackToYouTube() throws Exception {
        JSONArray withoutMusic = new JSONArray()
                .put(app("com.google.android.youtube", "YouTube"))
                .put(app("com.spotify.music", "Spotify"))
                .put(app("com.google.android.apps.maps", "Maps"))
                .put(app("com.byd.music", "เพลง"))
                .put(app("com.example.weather", "Weather Pro"));
        assertNull(VoiceAppOpener.match("YouTube Music", withoutMusic));
    }

    /** Re-packaged builds: the vendor prefix differs, the app's own segments stay. */
    private static JSONArray repackagedApps() throws Exception {
        return new JSONArray()
                .put(app("com.example.android.apps.maps.automotive", "Maps"))
                .put(app("com.example.android.apps.youtube.music", "YouTube Music"))
                .put(app("com.example.android.youtube", "YouTube"))
                .put(app("com.spotify.music.overlay", "Spotify Overlay"))
                .put(app("com.spotify.music", "Spotify"))
                .put(app("com.byd.localmusic", "Music"));
    }

    @Test
    public void aliasesMatchRepackagedPackages() throws Exception {
        JSONArray apps = repackagedApps();
        assertEquals("com.example.android.apps.maps.automotive", packageOf(apps, "Google Maps"));
        assertEquals("com.example.android.apps.maps.automotive", packageOf(apps, "maps"));
        assertEquals("com.example.android.apps.youtube.music", packageOf(apps, "YouTube Music"));
        assertEquals("com.example.android.youtube", packageOf(apps, "YouTube"));
        // Two packages carry the fragment; the shortest wins.
        assertEquals("com.spotify.music", packageOf(apps, "Spotify"));
        // Exact label beats the package-fragment path.
        assertEquals("com.byd.localmusic", packageOf(apps, "music"));
    }

    /** A map app that is not on the car must not match one that is, over the common word "maps". */
    @Test
    public void aMapNotOnTheCarDoesNotMatchTheCommonWordMaps() throws Exception {
        JSONArray googleOnly = new JSONArray().put(app("com.google.android.apps.maps", "Google Maps"));
        JSONArray vendorMaps = new JSONArray()
                .put(app("app.morphe.android.apps.maps.automotive", "Maps"));
        JSONArray telenav = new JSONArray().put(app("com.telenav.app", "Telenav"));
        for (JSONArray apps : new JSONArray[] {googleOnly, vendorMaps, telenav}) {
            assertNull(VoiceAppOpener.match("Apple Maps", apps));
            assertNull(VoiceAppOpener.match("HERE", apps));
        }
    }

    @Test
    public void youtubeAliasDoesNotEatYoutubeMusic() throws Exception {
        JSONArray apps = new JSONArray()
                .put(app("com.example.android.apps.youtube.music", "YouTube Music"))
                .put(app("com.example.android.youtube", "YouTube"));
        assertEquals("com.example.android.youtube", packageOf(apps, "YouTube"));
    }

    /** Exact labels match in whatever language the car shows them, and NFKC folds full-width. */
    @Test
    public void exactLabelsMatchInAnyLanguage() throws Exception {
        JSONArray apps = new JSONArray()
                .put(app("com.android.settings", "การตั้งค่า"))
                .put(app("com.baidu.BaiduMap", "百度地图"))
                .put(app("com.apple.files", "ファイル"))
                .put(app("com.yandex.navi", "Яндекс Навигатор"))
                .put(app("com.angami", "أنغامي"))
                .put(app("com.jiosaavn", "जियोसावन"))
                .put(app("com.android.settings2", "Einstellungen"))
                .put(app("com.google.android.youtube", "YouTube"));
        assertEquals("com.android.settings", packageOf(apps, "การตั้งค่า"));
        assertEquals("com.baidu.BaiduMap", packageOf(apps, "百度地图"));
        assertEquals("com.apple.files", packageOf(apps, "ファイル"));
        assertEquals("com.yandex.navi", packageOf(apps, "яндекс навигатор"));
        assertEquals("com.angami", packageOf(apps, "أنغامي"));
        assertEquals("com.jiosaavn", packageOf(apps, "जियोसावन"));
        assertEquals("com.android.settings2", packageOf(apps, "Einstellungen"));
        assertEquals("com.google.android.youtube", packageOf(apps, "ＹｏｕＴｕｂｅ"));
    }

    /** An app with no alias in code is still found by the name on its icon. */
    @Test
    public void unlistedAppFoundByName() throws Exception {
        JSONArray apps = new JSONArray()
                .put(app("org.example.future", "My Future App"))
                .put(app("com.spotify.music", "Spotify"));
        assertEquals("org.example.future", packageOf(apps, "My Future App"));
    }

    /** A name ending in "App" must still find its app even though cleanQuery strips the word. */
    @Test
    public void labelEndingInAppIsFoundUnstripped() throws Exception {
        JSONArray apps = new JSONArray()
                .put(app("com.example.myapp", "My App"))
                .put(app("com.spotify.music", "Spotify"));
        assertEquals("com.example.myapp", packageOf(apps, "My App"));
    }

    /** The stripped query is only two characters, so the unstripped exact match is the only path. */
    @Test
    public void shortLabelEndingInAppIsFoundUnstripped() throws Exception {
        JSONArray apps = new JSONArray()
                .put(app("com.example.a1", "A1 App"))
                .put(app("com.spotify.music", "Spotify"));
        assertEquals("com.example.a1", packageOf(apps, "A1 App"));
    }

    @Test
    public void spotifyAppStillFindsSpotify() throws Exception {
        JSONArray apps = apps();
        assertEquals("com.spotify.music", packageOf(apps, "Spotify app"));
    }

    /** Two apps share the label "Maps"; the alias fragment picks Google Maps, not the first. */
    @Test
    public void twoAppsLabelledMapsGiveGoogleMaps() throws Exception {
        JSONArray apps = new JSONArray()
                .put(app("com.other.maps2", "Maps"))
                .put(app("com.google.android.apps.maps", "Maps"));
        assertEquals("com.google.android.apps.maps", packageOf(apps, "Maps"));
    }

    /** A listed label is cut to 40 chars; the cut name still finds its app via the prefix tier. */
    @Test
    public void cutLabelStillFindsItsApp() throws Exception {
        String label = "A Very Long App Name That Exceeds Forty Chars";
        JSONArray apps = new JSONArray()
                .put(app("com.example.longname", label))
                .put(app("com.spotify.music", "Spotify"));
        String message = VoiceAppOpener.notFoundMessage("Nope", apps);
        assertTrue(message, message.contains(display(label)));
        assertEquals("com.example.longname", packageOf(apps, display(label)));
    }

    /** Every listed name round-trips: match(name) returns the app that listed it. */
    @Test
    public void listedNamesRoundTripThroughMatch() throws Exception {
        JSONArray apps = new JSONArray()
                .put(app("com.android.settings", "การตั้งค่า"))
                .put(app("com.baidu.BaiduMap", "百度地图"))
                .put(app("com.example.long", "A".repeat(20) + " " + "B".repeat(20) + " " + "C".repeat(18)))
                .put(app("com.example.comma", "My,App Name"));
        String message = VoiceAppOpener.notFoundMessage("Nope", apps);
        String list = message.substring(
                message.indexOf(" Installed apps: ") + " Installed apps: ".length(),
                message.indexOf(". If one"));
        String[] names = list.split(", ");
        assertEquals(4, names.length);
        for (String name : names) {
            JSONObject found = VoiceAppOpener.match(name, apps);
            assertNotNull(name, found);
            // The cut long label lists 40 chars but points at the full 60-char app.
            assertEquals(name, display(found.optString("label")));
        }
    }

    @Test
    public void symbolOnlyLabelIsNotListed() throws Exception {
        JSONArray apps = new JSONArray()
                .put(app("com.example.star", "★"))
                .put(app("com.spotify.music", "Spotify"));
        String message = VoiceAppOpener.notFoundMessage("Nope", apps);
        assertFalse(message, message.contains("★"));
        assertTrue(message, message.contains("Spotify"));
    }

    @Test
    public void notFoundMessageListsInstalledApps() throws Exception {
        JSONArray apps = new JSONArray()
                .put(app("com.baidu.BaiduMap", "百度地图"))
                .put(app("com.spotify.music", "Spotify"));
        String message = VoiceAppOpener.notFoundMessage("Baidu Maps", apps);
        assertTrue(message, message.contains("百度地图"));
        assertTrue(message, message.contains("call app.open again with that exact name"));
        // The model can now retry with the exact label.
        assertEquals("com.baidu.BaiduMap", packageOf(apps, "百度地图"));
    }

    @Test
    public void notFoundMessageBaseOnlyWhenNoApps() throws Exception {
        assertEquals("No app called Baidu Maps is installed on the car.",
                VoiceAppOpener.notFoundMessage("Baidu Maps", null));
        assertEquals("No app called Baidu Maps is installed on the car.",
                VoiceAppOpener.notFoundMessage("Baidu Maps", new JSONArray()));
    }

    @Test
    public void notFoundMessageSkipsLabelEqualToPackage() throws Exception {
        JSONArray apps = new JSONArray()
                .put(app("com.example.thing", "com.example.thing"));
        assertEquals("No app called Thing is installed on the car.",
                VoiceAppOpener.notFoundMessage("Thing", apps));
    }

    @Test
    public void notFoundMessageDedupesLabels() throws Exception {
        JSONArray apps = new JSONArray()
                .put(app("com.a.one", "Spotify"))
                .put(app("com.b.two", "Spotify"));
        String message = VoiceAppOpener.notFoundMessage("Baidu Maps", apps);
        assertEquals(1, countOccurrences(message, "Spotify"));
    }

    @Test
    public void notFoundMessageStaysBounded() throws Exception {
        JSONArray apps = new JSONArray();
        for (int i = 0; i < 500; i++) {
            apps.put(app("com.example.pkg" + i, "Long App Name Number " + i + " " + "x".repeat(30)));
        }
        String message = VoiceAppOpener.notFoundMessage("Baidu Maps", apps);
        assertTrue(message.length() + " chars", message.length() < 1900);
    }

    @Test
    public void notFoundMessageKeepsPunctuatedLabelOneEntry() throws Exception {
        JSONArray apps = new JSONArray()
                .put(app("com.example.one", "My,App\nName"));
        String message = VoiceAppOpener.notFoundMessage("Baidu Maps", apps);
        assertTrue(message, message.contains("My App Name"));
        assertFalse(message, message.contains("My,App"));
    }

    @Test
    public void notFoundLogMessageDropsTheAppList() throws Exception {
        JSONArray apps = new JSONArray()
                .put(app("com.baidu.BaiduMap", "百度地图"))
                .put(app("com.spotify.music", "Spotify"));
        String message = VoiceAppOpener.notFoundMessage("Baidu Maps", apps);
        String logged = VoiceAppOpener.notFoundLogMessage(message);
        assertFalse(logged, logged.contains("百度地图"));
        assertFalse(logged, logged.contains("Spotify"));
        assertTrue(logged, logged.contains("No app called Baidu Maps is installed on the car."));
    }

    @Test
    public void normalizeFoldsFullWidthAndAccents() {
        assertEquals("youtube", VoiceAppOpener.normalize("Ｙｏｕｔｕｂｅ"));
        assertEquals("caf\u00e9", VoiceAppOpener.normalize("cafe\u0301"));
    }

    @Test
    public void normalizeKeepsCombiningMarks() {
        assertEquals("การตั้งค่า", VoiceAppOpener.normalize("การตั้งค่า"));
    }
}
