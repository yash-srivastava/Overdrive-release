package com.overdrive.app.voice.daemon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VoiceNavigatorTest {

    private static final String REPACKAGED = "com.example.apps.maps.automotive";

    // ---- geoPackages ----

    @Test
    public void geoPackagesParsesTheRealOutput() {
        String output = "2 activities found:\n"
                + "  Activity #0:\n"
                + "    priority=0 preferredOrder=0 match=0x208000 specificIndex=-1 isDefault=true\n"
                + "    com.neusoft.na.navigation/com.neusoft.na.mots.MainActivity\n"
                + "  Activity #1:\n"
                + "    priority=0 preferredOrder=0 match=0x208000 specificIndex=-1 isDefault=true\n"
                + "    com.example.apps.maps.automotive/com.google.android.maps.MapsActivity\n";
        // The car's built-in map answers the query but is left out, so only the other app is kept.
        assertEquals(1, VoiceNavigator.geoPackages(output).size());
        assertEquals("com.example.apps.maps.automotive", VoiceNavigator.geoPackages(output).get(0));
    }

    @Test
    public void geoPackagesSkipsTheCarBuiltinMap() {
        String output = "com.neusoft.na.navigation/com.neusoft.na.mots.MainActivity\n"
                + "com.waze/.WazeActivity\n";
        assertEquals(1, VoiceNavigator.geoPackages(output).size());
        assertEquals("com.waze", VoiceNavigator.geoPackages(output).get(0));
    }

    @Test
    public void geoPackagesCollapsesDuplicates() {
        String output = "com.waze/.WazeActivity\ncom.waze/.OtherActivity\ncom.waze/.WazeActivity\n";
        assertEquals(1, VoiceNavigator.geoPackages(output).size());
        assertEquals("com.waze", VoiceNavigator.geoPackages(output).get(0));
    }

    @Test
    public void geoPackagesIsEmptyForNullBlankOrNoActivities() {
        assertTrue(VoiceNavigator.geoPackages(null).isEmpty());
        assertTrue(VoiceNavigator.geoPackages("").isEmpty());
        assertTrue(VoiceNavigator.geoPackages("No activities found").isEmpty());
    }

    @Test
    public void geoPackagesLeavesOutThisAppAndAndroid() {
        String output = "com.overdrive.app/.X\nandroid/.Y\ncom.waze/.Z\n";
        assertEquals(1, VoiceNavigator.geoPackages(output).size());
        assertEquals("com.waze", VoiceNavigator.geoPackages(output).get(0));
    }

    @Test
    public void geoPackagesRejectsLinesThatAreNotJustAComponent() {
        assertTrue(VoiceNavigator.geoPackages("a.b/c.D; rm -rf x").isEmpty());
    }

    // ---- askMessage ----

    @Test
    public void askMessageListsEveryAppAndTellsTheAssistantToAsk() {
        String m = VoiceNavigator.askMessage("The map search did not find Big C.",
                list("Waze", "Google Maps"));
        assertTrue(m, m.contains("The map search did not find Big C."));
        assertTrue(m, m.contains("No route was started"));
        assertTrue(m, m.contains("Waze"));
        assertTrue(m, m.contains("Google Maps"));
        assertTrue(m, m.contains("Ask the driver"));
        assertTrue(m, m.contains("media_app"));
    }

    @Test
    public void askMessageIsJustTheReasonWhenNoAppsAreListed() {
        assertEquals("The map search did not find Big C.",
                VoiceNavigator.askMessage("The map search did not find Big C.", list()));
    }

    @Test
    public void namedFailureSaysNoRouteWasStarted() {
        String m = VoiceNavigator.namedFailure("The map search did not find Big C.");
        assertTrue(m, m.contains("The map search did not find Big C."));
        assertTrue(m, m.contains("No route was started"));
        assertTrue(m, m.contains("more exact name"));
    }

    // ---- placeOrText ----

    @Test
    public void placeOrTextUsesTheSavedPlaceWhenThereIsOne() {
        VoiceNavigator.Place saved = new VoiceNavigator.Place("Home", 13.7563, 100.5018);
        VoiceNavigator.Place p = VoiceNavigator.placeOrText(saved, "home");
        assertSame(saved, p);
        assertTrue(p.hasCoordinates());
    }

    @Test
    public void placeOrTextUsesTheTextWithoutCoordinatesOtherwise() {
        VoiceNavigator.Place p = VoiceNavigator.placeOrText(null, "Big C");
        assertNotNull(p);
        assertEquals("Big C", p.label);
        assertFalse(p.hasCoordinates());
    }

    // ---- uriFor ----

    @Test
    public void uriForUsesGoogleNavigationForTheRepackagedBuild() {
        VoiceNavigator.Place place = new VoiceNavigator.Place("Big C Chiang Mai", Double.NaN, Double.NaN);
        assertEquals("google.navigation:q=Big%20C%20Chiang%20Mai",
                VoiceNavigator.uriFor(REPACKAGED, place));
    }

    @Test
    public void uriForUsesCoordinatesForASavedPlace() {
        VoiceNavigator.Place home = new VoiceNavigator.Place("Home", 13.7563, 100.5018);
        assertEquals("google.navigation:q=13.756300,100.501800",
                VoiceNavigator.uriFor(REPACKAGED, home));
    }

    // ---- mapChoice ----

    @Test
    public void mapChoiceCoversEveryOutcome() {
        assertEquals("", VoiceNavigator.mapChoice(""));
        assertEquals("", VoiceNavigator.mapChoice("   "));
        assertEquals("google", VoiceNavigator.mapChoice("Google Maps"));
        assertEquals("waze", VoiceNavigator.mapChoice("Waze"));
        assertEquals("telenav", VoiceNavigator.mapChoice("Telenav"));
        assertEquals("other", VoiceNavigator.mapChoice("OverDrive map"));
        assertEquals("", VoiceNavigator.mapChoice("maps"));
        assertEquals("", VoiceNavigator.mapChoice("map"));
        assertEquals("other", VoiceNavigator.mapChoice("HERE"));
        assertEquals("other", VoiceNavigator.mapChoice("Apple Maps"));
        assertEquals("other", VoiceNavigator.mapChoice("car map"));
        assertEquals("other", VoiceNavigator.mapChoice("BYD"));
    }

    @Test
    public void mapChoiceGivesOtherForForeignScripts() {
        assertEquals("other", VoiceNavigator.mapChoice("แผนที่รถ"));
        assertEquals("other", VoiceNavigator.mapChoice("谷歌地图"));
        assertEquals("other", VoiceNavigator.mapChoice("خرائط جوجل"));
    }

    // ---- sentMessage ----

    @Test
    public void sentMessageNeverClaimsGuidanceIsRunning() {
        VoiceNavigator.Place place = new VoiceNavigator.Place("Big C", Double.NaN, Double.NaN);
        String viaApp = VoiceNavigator.sentMessage("Google Maps", place);
        assertFalse(viaApp, viaApp.contains("Navigating"));
        assertTrue(viaApp, viaApp.contains("was sent to Google Maps"));
    }

    // ---- navigate ----

    @Test
    public void navigateTreatsTheCarBuiltinMapAsAnUnknownMap() {
        VoiceNavigator.Result r = VoiceNavigator.navigate("Big C", "car map");
        assertEquals(VoiceIntentExecutor.FAILED, r.code);
        assertTrue(r.message, r.message.contains("not on the car or cannot be used by voice"));
    }

    @Test
    public void navigateRefusesANamedMapThatIsNotOnTheCar() {
        VoiceNavigator.Result r = VoiceNavigator.navigate("Big C", "Waze");
        assertEquals(VoiceIntentExecutor.FAILED, r.code);
        assertTrue(r.message, r.message.contains("Waze is not on the car."));
    }

    // ---- notFoundReason ----

    @Test
    public void notFoundReasonSaysThePlaceWasNotFound() {
        assertEquals("The map search did not find Big C.", VoiceNavigator.notFoundReason("Big C"));
    }

    private static java.util.List<String> list(String... values) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        for (String value : values) out.add(value);
        return out;
    }
}
