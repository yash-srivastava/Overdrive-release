package com.overdrive.app.voice.daemon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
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
        // The car's built-in map answers the query and is offered as a map app, so both are kept.
        assertEquals(2, VoiceNavigator.geoPackages(output).size());
        assertEquals("com.neusoft.na.navigation", VoiceNavigator.geoPackages(output).get(0));
        assertEquals("com.example.apps.maps.automotive", VoiceNavigator.geoPackages(output).get(1));
    }

    @Test
    public void geoPackagesKeepsTheCarBuiltinMapOnce() {
        String output = "com.neusoft.na.navigation/com.neusoft.na.mots.MainActivity\n"
                + "com.neusoft.na.navigation/com.neusoft.na.mots.MainActivity\n"
                + "com.waze/.WazeActivity\n";
        assertEquals(2, VoiceNavigator.geoPackages(output).size());
        assertEquals("com.neusoft.na.navigation", VoiceNavigator.geoPackages(output).get(0));
        assertEquals("com.waze", VoiceNavigator.geoPackages(output).get(1));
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

    // ---- googleMapsPackage ----

    @Test
    public void googleMapsPackagePrefersTheOfficialBuild() {
        assertEquals(VoiceNavigator.GOOGLE_MAPS, VoiceNavigator.googleMapsPackage(true,
                list("com.example.apps.maps.automotive")));
        assertEquals(VoiceNavigator.GOOGLE_MAPS, VoiceNavigator.googleMapsPackage(true, null));
    }

    @Test
    public void googleMapsPackageFindsARepackagedBuild() {
        assertEquals(REPACKAGED, VoiceNavigator.googleMapsPackage(false,
                list(VoiceNavigator.CAR_MAP, REPACKAGED)));
    }

    @Test
    public void googleMapsPackageIsNullWhenOnlyTheCarMapIsOnTheCar() {
        assertNull(VoiceNavigator.googleMapsPackage(false,
                list(VoiceNavigator.CAR_MAP, VoiceNavigator.WAZE)));
    }

    @Test
    public void googleMapsPackageIsNullForANullList() {
        assertNull(VoiceNavigator.googleMapsPackage(false, null));
    }

    // ---- needsCoordinates ----

    @Test
    public void needsCoordinatesForTelenavAndTheCarMap() {
        assertTrue(VoiceNavigator.needsCoordinates(VoiceNavigator.TELENAV));
        assertTrue(VoiceNavigator.needsCoordinates(VoiceNavigator.CAR_MAP));
        assertFalse(VoiceNavigator.needsCoordinates(VoiceNavigator.GOOGLE_MAPS));
        assertFalse(VoiceNavigator.needsCoordinates(VoiceNavigator.WAZE));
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
        assertEquals("overdrive", VoiceNavigator.mapChoice("OverDrive map"));
        // The car's map names, checked after overdrive so it never reads as overdrive.
        assertEquals("car", VoiceNavigator.mapChoice("car map"));
        assertEquals("car", VoiceNavigator.mapChoice("BYD"));
        assertEquals("car", VoiceNavigator.mapChoice("car navigation"));
        assertEquals("car", VoiceNavigator.mapChoice("builtin map"));
        assertEquals("car", VoiceNavigator.mapChoice("onboard"));
        assertEquals("car", VoiceNavigator.mapChoice("car"));
        // "overdrive" never reads as the car's map.
        assertEquals("overdrive", VoiceNavigator.mapChoice("overdrive map"));
        assertEquals("", VoiceNavigator.mapChoice("maps"));
        assertEquals("", VoiceNavigator.mapChoice("map"));
        assertEquals("other", VoiceNavigator.mapChoice("HERE"));
        assertEquals("other", VoiceNavigator.mapChoice("Apple Maps"));
    }

    @Test
    public void mapChoiceGivesOtherForForeignScripts() {
        assertEquals("other", VoiceNavigator.mapChoice("แผนที่รถ"));
        assertEquals("other", VoiceNavigator.mapChoice("谷歌地图"));
        assertEquals("other", VoiceNavigator.mapChoice("خرائط جوجل"));
    }

    // ---- appOrder ----

    @Test
    public void appOrderPutsThePreferredAppFirstThenTheRestAndGeo() {
        assertEquals(list("overdrive", "google", "waze", "telenav", "geo"),
                VoiceNavigator.appOrder("overdrive"));
        assertEquals(list("waze", "google", "telenav", "geo"),
                VoiceNavigator.appOrder("waze"));
        // "gmaps" and "car" are the setting's words for Google Maps and Telenav.
        assertEquals(list("google", "waze", "telenav", "geo"),
                VoiceNavigator.appOrder("gmaps"));
        assertEquals(list("telenav", "google", "waze", "geo"),
                VoiceNavigator.appOrder("car"));
        // null or an unknown value is like "overdrive".
        assertEquals(list("overdrive", "google", "waze", "telenav", "geo"),
                VoiceNavigator.appOrder(null));
        assertEquals(list("overdrive", "google", "waze", "telenav", "geo"),
                VoiceNavigator.appOrder("something else"));
    }

    @Test
    public void appOrderNeverContainsTheCarMap() {
        for (String preferred : new String[] {null, "overdrive", "waze", "gmaps", "car",
                "something else"}) {
            assertFalse("preferred=" + preferred,
                    VoiceNavigator.appOrder(preferred).contains("car"));
        }
    }

    // ---- openFirst ----

    // A fake opener: returns a canned result per app, or null when that app is not on the car.
    private static final class FakeOpener implements VoiceNavigator.Opener {
        final java.util.Map<String, VoiceNavigator.Result> results = new java.util.HashMap<String, VoiceNavigator.Result>();
        final java.util.List<String> tried = new java.util.ArrayList<String>();

        void on(String app, VoiceNavigator.Result r) {
            results.put(app, r);
        }

        @Override
        public VoiceNavigator.Result open(String app) {
            tried.add(app);
            return results.get(app); // null when the app is not on the car
        }
    }

    @Test
    public void openFirstReturnsTheFirstAppUnchangedAndTriesNoOther() {
        FakeOpener opener = new FakeOpener();
        opener.on("overdrive", new VoiceNavigator.Result(VoiceIntentExecutor.DONE, "Opened."));
        VoiceNavigator.Result r = VoiceNavigator.openFirst(
                list("overdrive", "google", "waze", "telenav", "geo"), opener);
        assertEquals(VoiceIntentExecutor.DONE, r.code);
        assertEquals("Opened.", r.message);
        assertEquals(list("overdrive"), opener.tried);
    }

    @Test
    public void openFirstWrapsALaterAppWithTheReasonAndLabel() {
        FakeOpener opener = new FakeOpener();
        opener.on("overdrive", new VoiceNavigator.Result(VoiceIntentExecutor.FAILED,
                "OverDrive's map did not open."));
        opener.on("waze", new VoiceNavigator.Result(VoiceIntentExecutor.DONE, "Sent to Waze."));
        VoiceNavigator.Result r = VoiceNavigator.openFirst(
                list("overdrive", "google", "waze", "telenav", "geo"), opener);
        assertEquals(VoiceIntentExecutor.DONE, r.code);
        assertTrue(r.message, r.message.contains("OverDrive's map did not open."));
        assertTrue(r.message, r.message.contains("Waze is used instead."));
        assertTrue(r.message, r.message.contains("Sent to Waze."));
        // It does not ask the driver which app to use.
        assertFalse(r.message, r.message.contains("Ask the driver"));
        assertEquals(list("overdrive", "google", "waze"), opener.tried);
    }

    @Test
    public void openFirstSkipsAnAppThatIsNotOnTheCar() {
        FakeOpener opener = new FakeOpener();
        // overdrive is not on the car (null); waze takes it.
        opener.on("waze", new VoiceNavigator.Result(VoiceIntentExecutor.DONE, "Sent to Waze."));
        VoiceNavigator.Result r = VoiceNavigator.openFirst(
                list("overdrive", "google", "waze", "telenav", "geo"), opener);
        assertEquals(VoiceIntentExecutor.DONE, r.code);
        assertTrue(r.message, r.message.contains("OverDrive's map is not on the car."));
        assertEquals(list("overdrive", "google", "waze"), opener.tried);
    }

    @Test
    public void openFirstReturnsANeedsConfirmationUnchangedWithItsToken() {
        FakeOpener opener = new FakeOpener();
        opener.on("geo", new VoiceNavigator.Result(VoiceIntentExecutor.NEEDS_CONFIRMATION,
                "Is this the right place?", "TOKEN123"));
        VoiceNavigator.Result r = VoiceNavigator.openFirst(
                list("overdrive", "google", "waze", "telenav", "geo"), opener);
        assertEquals(VoiceIntentExecutor.NEEDS_CONFIRMATION, r.code);
        assertEquals("Is this the right place?", r.message);
        assertEquals("TOKEN123", r.confirmToken);
        // It stops at the confirmation; the geo link is not launched.
        assertEquals(list("overdrive", "google", "waze", "telenav", "geo"), opener.tried);
    }

    @Test
    public void openFirstFailsWithTheReasonWhenNothingTakesIt() {
        FakeOpener opener = new FakeOpener();
        opener.on("overdrive", new VoiceNavigator.Result(VoiceIntentExecutor.FAILED,
                "OverDrive's map did not open."));
        opener.on("google", new VoiceNavigator.Result(VoiceIntentExecutor.FAILED,
                "Google Maps did not start."));
        VoiceNavigator.Result r = VoiceNavigator.openFirst(
                list("overdrive", "google", "waze", "telenav", "geo"), opener);
        assertEquals(VoiceIntentExecutor.FAILED, r.code);
        assertTrue(r.message, r.message.contains("OverDrive's map did not open."));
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
    public void navigateUsesTheDefaultMapWhenTheCarMapIsNotOnTheCar() {
        VoiceNavigator.Result r = VoiceNavigator.navigate("Big C", "car map", "", "s", null);
        // In a unit test nothing is installed, so the default-map flow ends at the plain geo:
        // link and its code depends on the machine; only the reason and the absence of a
        // question are asserted.
        assertTrue(r.message, r.message.startsWith("The car's own map is not on the car."));
        assertNull(r.confirmToken);
        assertFalse(r.message, r.message.contains("Ask the driver"));
    }

    @Test
    public void navigateUsesTheDefaultMapWhenANamedMapIsNotOnTheCar() {
        VoiceNavigator.Result r = VoiceNavigator.navigate("Big C", "Waze", "", "s", null);
        assertTrue(r.message, r.message.startsWith("Waze is not on the car."));
        assertNull(r.confirmToken);
        assertFalse(r.message, r.message.contains("Ask the driver"));
    }

    // ---- second name ----

    @Test
    public void triesSecondNameOnlyAfterANotFoundWithAName() {
        assertTrue(VoiceNavigator.triesSecondName("not_found", "บิ๊กซี"));
        assertFalse(VoiceNavigator.triesSecondName("search_failed", "บิ๊กซี"));
        assertFalse(VoiceNavigator.triesSecondName("too_far", "บิ๊กซี"));
        assertFalse(VoiceNavigator.triesSecondName("found", "บิ๊กซี"));
        assertFalse(VoiceNavigator.triesSecondName("saved", "บิ๊กซี"));
        assertFalse(VoiceNavigator.triesSecondName("not_found", ""));
        assertFalse(VoiceNavigator.triesSecondName("not_found", null));
    }

    @Test
    public void secondNameIsCleanedAndDroppedWhenItIsTheQuery() {
        // A different name is kept, cleaned like the query.
        assertEquals("Big C Chiang Mai", VoiceNavigator.secondName("Big C", "  Big C   Chiang Mai "));
        // Equal to the query (ignoring case and spaces) is dropped.
        assertEquals("", VoiceNavigator.secondName("Big C", "  big c  "));
        assertEquals("", VoiceNavigator.secondName("Big C", "Big C"));
        assertEquals("", VoiceNavigator.secondName("Big C", ""));
        assertEquals("", VoiceNavigator.secondName("Big C", null));
    }

    // ---- distance and limit ----

    @Test
    public void distanceKmIsZeroForTheSamePoint() {
        assertEquals(0.0, VoiceNavigator.distanceKm(13.7563, 100.5018, 13.7563, 100.5018), 0.001);
    }

    @Test
    public void distanceKmBangkokToChiangMai() {
        double km = VoiceNavigator.distanceKm(13.7563, 100.5018, 18.7883, 98.9853);
        assertTrue("km=" + km, km > 560 && km < 600);
    }

    @Test
    public void tooFarForOwnMapAtTheLimit() {
        assertFalse(VoiceNavigator.tooFarForOwnMap(50.0));
        assertTrue(VoiceNavigator.tooFarForOwnMap(50.1));
        assertFalse(VoiceNavigator.tooFarForOwnMap(Double.NaN));
    }

    @Test
    public void farReasonSaysHowFarTheClosestMatchIs() {
        VoiceNavigator.Place target = new VoiceNavigator.Place("Big C", 13.7563, 100.5018);
        String far = VoiceNavigator.tooFarReason(target, 180.0);
        assertTrue(far, far.contains("The closest match is Big C, about 180 km away."));
    }

    @Test
    public void notFoundReasonSaysThePlaceWasNotFound() {
        assertEquals("The map search did not find Big C.", VoiceNavigator.notFoundReason("Big C"));
    }

    // ---- refuseAsTooFar ----

    @Test
    public void refuseAsTooFarAppliesTheLimitOnlyWhenItIsOn() {
        assertTrue(VoiceNavigator.refuseAsTooFar(true, 180.0));
        assertFalse(VoiceNavigator.refuseAsTooFar(true, 10.0));
        assertFalse(VoiceNavigator.refuseAsTooFar(true, Double.NaN));
        assertFalse(VoiceNavigator.refuseAsTooFar(false, 180.0));
    }

    // ---- match limit ----

    @Test
    public void aHitBeyondTheMatchLimitIsNotAMatchButTheLimitItselfIs() {
        assertTrue(VoiceNavigator.beyondMatch(2001.0));
        assertFalse(VoiceNavigator.beyondMatch(2000.0));
        assertFalse(VoiceNavigator.beyondMatch(580.0));
        assertFalse(VoiceNavigator.beyondMatch(Double.NaN));
    }

    @Test
    public void hitCodeTreatsABeyondMatchHitAsNotFoundForEveryMap() {
        assertEquals("not_found", VoiceNavigator.hitCode(2001.0, true));
        assertEquals("not_found", VoiceNavigator.hitCode(2001.0, false));
        // Between 50 and 2000 km nothing changes.
        assertEquals("too_far", VoiceNavigator.hitCode(580.0, true));
        assertEquals("found", VoiceNavigator.hitCode(580.0, false));
        assertEquals("found", VoiceNavigator.hitCode(2000.0, false));
        assertEquals("found", VoiceNavigator.hitCode(Double.NaN, true));
    }

    @Test
    public void aFarHitCountsAsNotFoundSoTheSecondNameIsTried() {
        // 2001 km is not a match, so the request fails as not found under the driver's name.
        String code = VoiceNavigator.hitCode(2001.0, false);
        assertEquals("not_found", code);
        // And a not-found with another name is searched once more under that name.
        assertTrue(VoiceNavigator.triesSecondName(code, "Big C Chiang Mai"));
    }

    // ---- usedInstead: the named map is not on the car, so the default map is used ----

    @Test
    public void usedInsteadForDoneSaysWhereItOpenedAndToTellTheDriver() {
        VoiceNavigator.Result done = new VoiceNavigator.Result(VoiceIntentExecutor.DONE,
                "The destination Big C was sent to Waze. It starts by itself. Say in one short "
                        + "sentence that the route is being set up, with the place, the map and "
                        + "the distance when given, not that guidance has started.");
        VoiceNavigator.Result r = VoiceNavigator.usedInstead("Waze is not on the car.", done);
        assertEquals(VoiceIntentExecutor.DONE, r.code);
        assertNull(r.confirmToken);
        assertTrue(r.message, r.message.contains("Waze is not on the car."));
        assertTrue(r.message, r.message.contains("Another map is used instead"));
        assertTrue(r.message, r.message.contains("say where the route opened"));
        assertTrue(r.message, r.message.contains("tell the driver that in a few words"));
        assertTrue(r.message, r.message.contains("The destination Big C was sent to Waze"));
    }

    @Test
    public void usedInsteadForNeedsConfirmationKeepsTheTokenAndCode() {
        VoiceNavigator.Result confirm = new VoiceNavigator.Result(
                VoiceIntentExecutor.NEEDS_CONFIRMATION, "Is this the right place?", "TOKEN123");
        VoiceNavigator.Result r = VoiceNavigator.usedInstead("Waze is not on the car.", confirm);
        assertEquals(VoiceIntentExecutor.NEEDS_CONFIRMATION, r.code);
        assertEquals("TOKEN123", r.confirmToken);
        assertTrue(r.message, r.message.contains("Waze is not on the car."));
        assertTrue(r.message, r.message.contains("Is this the right place?"));
        assertFalse(r.message, r.message.contains("Another map is used instead"));
    }

    @Test
    public void usedInsteadForFailedKeepsTheCodeAndMessage() {
        VoiceNavigator.Result failed = new VoiceNavigator.Result(VoiceIntentExecutor.FAILED,
                "No navigation app is installed.");
        VoiceNavigator.Result r = VoiceNavigator.usedInstead("Waze is not on the car.", failed);
        assertEquals(VoiceIntentExecutor.FAILED, r.code);
        assertNull(r.confirmToken);
        assertTrue(r.message, r.message.contains("Waze is not on the car."));
        assertTrue(r.message, r.message.contains("No navigation app is installed."));
        assertFalse(r.message, r.message.contains("Another map is used instead"));
    }

    @Test
    public void confirmedMapKeepsTheAskingMapWithNoNameAndWithTheSameName() {
        assertEquals("overdrive", VoiceNavigator.confirmedMap("overdrive", ""));
        assertEquals("car", VoiceNavigator.confirmedMap("car", ""));
        assertEquals("telenav", VoiceNavigator.confirmedMap("telenav", ""));
        assertEquals("overdrive", VoiceNavigator.confirmedMap("overdrive", "overdrive"));
        assertEquals("car", VoiceNavigator.confirmedMap("car", "car"));
        assertEquals("telenav", VoiceNavigator.confirmedMap("telenav", "telenav"));
    }

    @Test
    public void confirmedMapTakesANewlyNamedMap() {
        // Each map named with the yes opens the confirmed place instead of the one that asked,
        // for the maps the confirmed place can be sent to.
        assertEquals("car", VoiceNavigator.confirmedMap("overdrive", "car"));
        assertEquals("overdrive", VoiceNavigator.confirmedMap("car", "overdrive"));
        assertEquals("telenav", VoiceNavigator.confirmedMap("overdrive", "telenav"));
        assertEquals("google", VoiceNavigator.confirmedMap("overdrive", "google"));
        assertEquals("waze", VoiceNavigator.confirmedMap("car", "waze"));
        assertEquals("other", VoiceNavigator.confirmedMap("telenav", "other"));
    }

    @Test
    public void labelOfNamesTheCarMapToo() {
        // The confirmed path names the map that asked, and that can be the car's map.
        assertEquals("the car's map", VoiceNavigator.labelOf("car"));
        assertEquals("OverDrive's map", VoiceNavigator.labelOf("overdrive"));
        assertEquals("Google Maps", VoiceNavigator.labelOf("google"));
        assertEquals("Waze", VoiceNavigator.labelOf("waze"));
        assertEquals("Telenav", VoiceNavigator.labelOf("telenav"));
        assertEquals("the map app", VoiceNavigator.labelOf("geo"));
    }

    // ---- insteadMessage ----

    @Test
    public void insteadMessageCarriesTheReasonTheLabelAndTheOriginalMessage() {
        String m = VoiceNavigator.insteadMessage("OverDrive's map did not open.", "Waze",
                "The destination Big C was sent to Waze. It starts by itself. Say in one short "
                        + "sentence that the route is being set up, with the place, the map and "
                        + "the distance when given, not that guidance has started.");
        assertTrue(m, m.contains("OverDrive's map did not open."));
        // The preferred app can be any of them, so the message names only the app used.
        assertTrue(m, m.contains("Waze is used instead."));
        assertFalse(m, m.contains("instead of OverDrive's map"));
        assertTrue(m, m.contains("The destination Big C was sent to Waze"));
        assertTrue(m, m.contains("Tell the driver that in a few words."));
    }

    // ---- overDrive map command and result ----

    @Test
    public void overDriveMapCommandEncodesTheLabelAndFormatsThePoint() {
        VoiceNavigator.Place target =
                new VoiceNavigator.Place("Big C 'x' (Chiang Mai)", 18.7883, 98.9853);
        String cmd = VoiceNavigator.overDriveMapCommand(target);
        assertTrue(cmd, cmd.contains("-n com.overdrive.app/.voice.VoiceMapReceiver"));
        assertTrue(cmd, cmd.contains("-a com.overdrive.app.VOICE_NAVIGATE"));
        assertTrue(cmd, cmd.contains("--es name '"));
        assertTrue(cmd, cmd.contains("18.788300"));
        assertTrue(cmd, cmd.contains("98.985300"));
        // The encoded label has no raw space and no extra quote inside its single-quoted value.
        int nameStart = cmd.indexOf("--es name '") + "--es name '".length();
        int nameEnd = cmd.indexOf("'", nameStart);
        String label = cmd.substring(nameStart, nameEnd);
        assertFalse(label, label.contains(" "));
        assertFalse(label, label.contains("'"));
        assertTrue(label, label.contains("%27")); // the single quote is encoded
    }

    @Test
    public void carMapCommandStartsTheBuiltinActivityWithTheGeoLink() {
        VoiceNavigator.Place target =
                new VoiceNavigator.Place("Big C 'x' (Chiang Mai)", 18.7883, 98.9853);
        String cmd = VoiceNavigator.carMapCommand(target);
        assertEquals("am start -a android.intent.action.VIEW -f 0x10000000 -n "
                + "com.neusoft.na.navigation/com.neusoft.na.mots.MainActivity -d '"
                + "geo:18.788300,98.985300?q=18.788300,98.985300"
                + "(Big%20C%20%27x%27%20%28Chiang%20Mai%29)'", cmd);
        // The encoded label has no raw space and no extra quote inside its single-quoted value.
        int uriStart = cmd.indexOf("-d '") + 4; // after the opening quote
        int uriEnd = cmd.indexOf("'", uriStart);
        assertEquals(cmd.length() - 1, uriEnd); // the closing quote is the last character
        String uri = cmd.substring(uriStart, uriEnd);
        assertFalse(uri, uri.contains(" "));
        assertFalse(uri, uri.contains("'"));
        assertTrue(uri, uri.contains("%27")); // the single quote is encoded
    }

    @Test
    public void carMapMessageNamesThePlaceAndTheDistance() {
        VoiceNavigator.Place target = new VoiceNavigator.Place("Big C", 13.7563, 100.5018);
        String withKm = VoiceNavigator.carMapMessage(target, 12.0);
        assertTrue(withKm, withKm.contains("The car's map was opened with the route to Big C"));
        assertTrue(withKm, withKm.contains(", about 12 km away"));
        assertFalse(withKm, withKm.contains("Navigating"));
        // The distance is left out when it is unknown (no fix).
        String noKm = VoiceNavigator.carMapMessage(target, Double.NaN);
        assertTrue(noKm, noKm.contains("The car's map was opened with the route to Big C."));
        assertFalse(noKm, noKm.contains("km away"));
    }

    @Test
    public void overDriveMapStartedReadsTheResultCode() {
        assertTrue(VoiceNavigator.overDriveMapStarted("Broadcast completed: result=1"));
        assertFalse(VoiceNavigator.overDriveMapStarted("Broadcast completed: result=0"));
        assertFalse(VoiceNavigator.overDriveMapStarted("Broadcast completed: result=10"));
        assertFalse(VoiceNavigator.overDriveMapStarted(null));
    }

    // ---- place confirmation ----

    // A too-far target as resolveForMap leaves it: the failure is set and the place and km are kept.
    private static VoiceNavigator.MapTarget farTarget(String label, double km) {
        VoiceNavigator.Place place = new VoiceNavigator.Place(label, 18.7883, 98.9853);
        return new VoiceNavigator.MapTarget(
                new VoiceNavigator.Result(VoiceIntentExecutor.FAILED,
                        VoiceNavigator.tooFarReason(place, km)),
                place, km, "too_far");
    }

    // A place found only under its other name: no failure, code "alt".
    private static VoiceNavigator.MapTarget altTarget(String label, double km) {
        VoiceNavigator.Place place = new VoiceNavigator.Place(label, 13.7563, 100.5018);
        return new VoiceNavigator.MapTarget(null, place, km, "alt");
    }

    @Test
    public void confirmPlaceAsksToConfirmWithATokenTheNameAndTheDistance() {
        VoiceNavigator.Result r = VoiceNavigator.confirmPlace("s", "overdrive", farTarget("Big C", 580.0));
        assertEquals(VoiceIntentExecutor.NEEDS_CONFIRMATION, r.code);
        assertNotNull(r.confirmToken);
        assertTrue(r.message, r.message.contains("Big C"));
        assertTrue(r.message, r.message.contains("580 km away"));
        assertTrue(r.message, r.message.contains("Is this the right place?"));
        assertTrue(r.message, r.message.contains("more exact name"));
    }

    @Test
    public void confirmPlaceLeavesTheDistanceOutWhenItIsUnknown() {
        VoiceNavigator.Result r = VoiceNavigator.confirmPlace("s", "overdrive",
                altTarget("Big C", Double.NaN));
        assertEquals(VoiceIntentExecutor.NEEDS_CONFIRMATION, r.code);
        assertTrue(r.message, r.message.contains("The closest match is Big C."));
        assertFalse(r.message, r.message.contains("km away"));
        assertTrue(r.message, r.message.contains("Is this the right place?"));
    }

    @Test
    public void takeConfirmedGivesBackThePlaceAndMapOnceThenNull() {
        VoiceNavigator.Result r = VoiceNavigator.confirmPlace("s", "overdrive", farTarget("Big C", 580.0));
        VoiceNavigator.Confirmed p = VoiceNavigator.takeConfirmed("s", r.confirmToken);
        assertNotNull(p);
        assertEquals("overdrive", p.map);
        assertEquals("Big C", p.place.label);
        assertEquals(18.7883, p.place.lat, 0.0001);
        assertEquals(98.9853, p.place.lng, 0.0001);
        assertEquals(580.0, p.km, 0.0001);
        // The token is one-time: the same token does not give the place a second time.
        assertNull(VoiceNavigator.takeConfirmed("s", r.confirmToken));
    }

    @Test
    public void confirmPlaceAsksToConfirmForTheCarMap() {
        VoiceNavigator.Result r = VoiceNavigator.confirmPlace("s", "car", farTarget("Big C", 580.0));
        assertEquals(VoiceIntentExecutor.NEEDS_CONFIRMATION, r.code);
        assertNotNull(r.confirmToken);
        assertTrue(r.message, r.message.contains("Big C"));
        assertTrue(r.message, r.message.contains("580 km away"));
        assertTrue(r.message, r.message.contains("Is this the right place?"));
    }

    @Test
    public void takeConfirmedGivesBackTheCarMapThatAsked() {
        VoiceNavigator.Result r = VoiceNavigator.confirmPlace("s", "car",
                altTarget("Big C", Double.NaN));
        VoiceNavigator.Confirmed p = VoiceNavigator.takeConfirmed("s", r.confirmToken);
        assertNotNull(p);
        assertEquals("car", p.map);
        assertEquals("Big C", p.place.label);
    }

    @Test
    public void takeConfirmedGivesBackTheTelenavMapThatAsked() {
        VoiceNavigator.Result r = VoiceNavigator.confirmPlace("s", "telenav",
                altTarget("Big C", Double.NaN));
        VoiceNavigator.Confirmed p = VoiceNavigator.takeConfirmed("s", r.confirmToken);
        assertNotNull(p);
        assertEquals("telenav", p.map);
        assertEquals("Big C", p.place.label);
    }

    @Test
    public void takeConfirmedIsNullForAnotherSessionAWrongAnEmptyOrNullToken() {
        VoiceNavigator.Result r = VoiceNavigator.confirmPlace("s", "overdrive", farTarget("Big C", 580.0));
        assertNull(VoiceNavigator.takeConfirmed("other", r.confirmToken));
        assertNull(VoiceNavigator.takeConfirmed("s", "WRONGTOKEN"));
        assertNull(VoiceNavigator.takeConfirmed("s", ""));
        assertNull(VoiceNavigator.takeConfirmed("s", null));
    }

    @Test
    public void aNewerQuestionReplacesTheOlderOne() {
        VoiceNavigator.Result first = VoiceNavigator.confirmPlace("s", "overdrive", farTarget("Big C", 580.0));
        VoiceNavigator.Result second = VoiceNavigator.confirmPlace("s", "overdrive",
                farTarget("Big C Chiang Mai", 580.0));
        // The newer question's token opens the newer place.
        VoiceNavigator.Confirmed p = VoiceNavigator.takeConfirmed("s", second.confirmToken);
        assertNotNull(p);
        assertEquals("Big C Chiang Mai", p.place.label);
        // The older token no longer opens anything: it was replaced.
        assertNull(VoiceNavigator.takeConfirmed("s", first.confirmToken));
    }

    private static java.util.List<String> list(String... values) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        for (String value : values) out.add(value);
        return out;
    }
}
