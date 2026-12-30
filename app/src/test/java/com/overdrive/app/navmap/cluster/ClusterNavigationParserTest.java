package com.overdrive.app.navmap.cluster;

import org.junit.Test;
import static org.junit.Assert.*;

public class ClusterNavigationParserTest {
    @Test public void measuresMetricImperialDecimalAndLocalizedDigits() {
        assertEquals(1500, ClusterNavigationParser.distance("1,5 km"));
        assertEquals(1609, ClusterNavigationParser.distance("1 mi"));
        assertEquals(152, ClusterNavigationParser.distance("500 ft"));
        assertEquals(300, ClusterNavigationParser.distance("٣٠٠ m"));
        assertEquals(-1, ClusterNavigationParser.distance("arrive at 18:21"));
    }
    @Test public void iconResourcesWinOverAmbiguousRoadText() {
        ClusterGuidanceFrame frame = ClusterNavigationParser.parse(
                "maps", "300 m", "Left Bank Road", "12 km • 1 h 5 min", "ic_maneuver_turn_right");
        assertNotNull(frame);
        assertEquals(10, frame.maneuverType);
        assertEquals(3900, frame.remainingTimeSeconds);
        assertEquals(12000, frame.remainingDistanceMeters);
    }
    @Test public void sharpAndUturnAreParsedBeforeGenericTurn() {
        assertEquals(13, ClusterNavigationParser.typeFromText("make a u-turn left"));
        assertEquals(11, ClusterNavigationParser.typeFromText("sharp right in 300 m"));
        assertEquals(16, ClusterNavigationParser.typeFromText("keep left in 200 m"));
    }
    @Test public void unrecognizedOrDistanceLessNotificationsDoNotInventGuidance() {
        assertNull(ClusterNavigationParser.parse("waze", "Find parking", "", "", ""));
        assertNull(ClusterNavigationParser.parse("maps", "Turn right", "", "", ""));
        assertNull(ClusterNavigationParser.parse("maps", "300 m", "Traffic ahead", "", ""));
    }
    @Test public void roadNamesContainingDirectionLettersDoNotInventTurns() {
        assertEquals(8, ClusterNavigationParser.typeFromText("continue 600 m on brighton road"));
        assertEquals(-1, ClusterNavigationParser.typeFromText("600 m brighton road"));
        assertEquals(8, ClusterNavigationParser.typeFromText("continue 600 m on left bank road"));
    }
    @Test public void rejectedRoadPhrasesCannotReappearInFallbackParsing() {
        assertNull(ClusterNavigationParser.parse("maps", "600 m", "on Roundabout Road", "", ""));
        assertEquals(-1, ClusterNavigationParser.typeFromText("600 m on U-Turn Avenue"));
        assertEquals(-1, ClusterNavigationParser.typeFromText("600 m on Sharp Right Street"));
        assertEquals(-1, ClusterNavigationParser.typeFromText("600 m onto Straight Road"));
        assertEquals(8, ClusterNavigationParser.typeFromText("Continue 600 m on Roundabout Road"));
        assertEquals(10, ClusterNavigationParser.typeFromText("On Roundabout Road, turn right in 600 m"));
    }
    @Test public void sourcePhrasesSupportArabicGermanItalianAndTurkish() {
        assertEquals(10, ClusterNavigationParser.typeFromText("اتجه يمينًا"));
        assertEquals(15, ClusterNavigationParser.typeFromText("links abbiegen"));
        assertEquals(15, ClusterNavigationParser.typeFromText("svolta a sinistra"));
        assertEquals(10, ClusterNavigationParser.typeFromText("sağa dönün"));
        assertEquals(15, ClusterNavigationParser.typeFromText("פנה שמאלה"));
        assertEquals(1500, ClusterNavigationParser.distance("١,٥ كم"));
        assertEquals(300, ClusterNavigationParser.distance("300\u00a0mt"));
        assertEquals(2700, ClusterNavigationParser.duration("٤٥ دقيقة"));
    }
    @Test public void directionalPhraseWinsOverNamedDestinationRoad() {
        ClusterGuidanceFrame frame = ClusterNavigationParser.parse(
                "maps", "Turn right in 300 m", "onto Destination Avenue", "", "");
        assertNotNull(frame);
        assertEquals(2, frame.canIcon());
        assertEquals(10, frame.maneuverType);
    }
    @Test public void localizedUnitsMakeAnOtherwiseUnknownNotificationNavigable() {
        java.util.Map<String, Double> units = new java.util.HashMap<>();
        units.put("ม", 1.0);
        units.put("กม", 1000.0);
        ClusterGuidanceFrame frame = ClusterNavigationParser.parse(
                "maps", "0 ม.", "มุ่งหน้าทางใต้", "13 นาที · 6.4 กม. · จะมาถึง 23:49 น.",
                "", "maneuver_turn_normal_right", units);
        assertNotNull(frame);
        assertEquals(0, frame.distanceMeters);
        assertEquals(6400, frame.remainingDistanceMeters);
        assertEquals(2, frame.canIcon());
    }

    @Test public void unitWordsAreMatchedLongestFirstAndNeverInsideALetter() {
        java.util.Map<String, Double> units = new java.util.HashMap<>();
        units.put("ม", 1.0);
        units.put("กม", 1000.0);
        assertEquals(350, ClusterNavigationParser.unitDistance("350 ม.", units));
        assertEquals(1200, ClusterNavigationParser.unitDistance("1.2 กม.", units));
        assertEquals(-1, ClusterNavigationParser.unitDistance("มุ่งหน้าทางใต้", units));
        // A vowel sign isn't a letter, but it does make "ม" part of the next word: a road number is no distance.
        assertEquals(-1, ClusterNavigationParser.unitDistance("ทางหลวง 35 มุ่งหน้าไป", units));
    }

    @Test public void aPictureThatContradictsTheTextIsNotShown() {
        assertEquals(2, ClusterNavigationParser.parse("maps", "300 m", "Turn right onto Left Bank Road", "", "",
                "maneuver_turn_normal_left", null).canIcon());
        // A generic "exit" names no side, so the picture decides; so it does for the side of a U-turn.
        assertEquals(14, ClusterNavigationParser.parse("maps", "300 m", "Take exit 12 toward Airport", "", "",
                "maneuver_off_ramp_slight_left", null).canIcon());
        assertEquals(10, ClusterNavigationParser.parse("maps", "300 m", "Make a U-turn at the lights on the left", "", "",
                "maneuver_u_turn_right", null).canIcon());
    }

    @Test public void unitWordStrippingKeepsOnlyTheWord() {
        assertEquals("ม", ClusterNavigationParser.unitWord("0 ม."));
        assertEquals("km", ClusterNavigationParser.unitWord("12.5 km"));
        assertEquals("กม", ClusterNavigationParser.unitWord("1 กม."));
        assertEquals("", ClusterNavigationParser.unitWord(" 12.5 "));
    }

    @Test public void withoutAnIconOrAUnitTheThaiNotificationStaysUnknown() {
        java.util.Map<String, Double> units = new java.util.HashMap<>();
        units.put("ม", 1.0);
        units.put("กม", 1000.0);
        assertNull(ClusterNavigationParser.parse("maps", "0 ม.", "มุ่งหน้าทางใต้",
                "13 นาที · 6.4 กม. · จะมาถึง 23:49 น.", "", "", units));
    }

    @Test public void everyMapsVariantIsRecognisedAndLookalikesAreNot() {
        assertEquals("maps", ClusterNavigationNotificationService.Companion.guidanceSource(
                "com.google.android.apps.maps"));
        assertEquals("maps", ClusterNavigationNotificationService.Companion.guidanceSource(
                "com.google.android.apps.maps.automotive"));
        assertEquals("maps", ClusterNavigationNotificationService.Companion.guidanceSource(
                "app.example.android.apps.maps"));
        assertEquals("maps", ClusterNavigationNotificationService.Companion.guidanceSource(
                "app.someone.android.apps.maps.automotive"));
        assertNull(ClusterNavigationNotificationService.Companion.guidanceSource(
                "com.google.android.apps.mapslite"));
        assertNull(ClusterNavigationNotificationService.Companion.guidanceSource(
                "evil.com.google.android.apps.maps"));
        assertEquals("waze", ClusterNavigationNotificationService.Companion.guidanceSource("com.waze"));
    }

    @Test public void aMatchedPictureStillKeepsTheRoundaboutExitNumber() {
        ClusterGuidanceFrame frame = ClusterNavigationParser.parse("maps",
                "At the roundabout, take the 3rd exit in 300 m", "", "", "",
                "maneuver_roundabout_enter_and_exit_cw_normal_right", null);
        assertNotNull(frame);
        assertEquals(3, frame.roundaboutExit);
        assertEquals(37, frame.canIcon());
        assertEquals(21, frame.hudIcon());
        // Without a picture the text path is unchanged.
        ClusterGuidanceFrame plain = ClusterNavigationParser.parse("maps",
                "At the roundabout, take the 3rd exit in 300 m", "", "", "", "", null);
        assertEquals(3, plain.roundaboutExit);
        assertEquals(26, plain.maneuverType);
        assertEquals(0, plain.hudIconOverride);
    }

    @Test public void roundaboutExitAndDirectionAreSeparateFromExitRamp() {
        ClusterGuidanceFrame frame = ClusterNavigationParser.parse(
                "waze", "At the roundabout, take the 3rd exit in 300 m", "", "", "roundabout_ccw");
        assertNotNull(frame);
        assertEquals(27, frame.canIcon());
        assertEquals(17, frame.clusterIcon());
        assertEquals(3, frame.roundaboutExit);
    }
}
