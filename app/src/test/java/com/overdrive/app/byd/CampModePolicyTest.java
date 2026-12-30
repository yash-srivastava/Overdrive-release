package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.CampModePolicy.Acc;
import com.overdrive.app.byd.CampModePolicy.Item;
import com.overdrive.app.byd.CampModePolicy.Lights;
import com.overdrive.app.byd.CampModePolicy.Parked;
import com.overdrive.app.byd.CampModePolicy.Patch;
import com.overdrive.app.byd.CampModePolicy.Settings;
import com.overdrive.app.byd.CampModePolicy.Source;
import com.overdrive.app.byd.CampModePolicy.V2l;

import java.util.ArrayList;
import java.util.List;

import org.json.JSONObject;
import org.junit.Test;

public class CampModePolicyTest {
    private static final int UNKNOWN = CampModePolicy.UNKNOWN;
    private static final long MIN = 60_000L;
    /** What the car's V2L timer counts down from after each start. */
    private static final long FIVE_HOURS = 5L * 60L * MIN;

    private final CampModePolicy policy = new CampModePolicy();
    private final FakeCar car = new FakeCar();

    // ── When camp mode applies ──────────────────────────────────────────

    @Test
    public void switchesOffWhatIsOnOnlyWithCampOnV2lRunningAndTheCarOff() {
        car.settings = settings(false);
        policy.tick(car);
        assertTrue(car.commands.isEmpty());
        assertEquals("camp mode off reads nothing from the car", 0, car.v2lReads);

        car.settings = settings(true);
        car.acc = Acc.UNKNOWN;
        policy.tick(car);
        car.acc = Acc.ON;
        policy.tick(car);
        car.acc = Acc.OFF;
        car.state = CampModePolicy.V2L_OFF;
        policy.tick(car);
        car.state = CampModePolicy.V2L_STARTING;
        policy.tick(car);
        assertTrue(car.commands.isEmpty());
        assertFalse(policy.active());

        car.state = CampModePolicy.V2L_RUNNING;
        policy.tick(car);
        assertEquals(List.of("headlights 1", "drl off", "ambient off", "reading off", "welcome off"),
                car.commands);
        assertTrue(policy.active());
        assertEquals(List.of("headlights", "drl", "ambient", "reading", "welcome"), policy.applied());

        // Each item is looked at once per session: a light switched back on by hand stays on.
        car.commands.clear();
        car.reading = true;
        policy.tick(car);
        assertTrue(car.commands.isEmpty());
    }

    @Test
    public void onlyTouchesWhatWasOnAndRetriesWhatCouldNotBeRead() {
        car.settings = new Settings(true, true, true, true, true, true, 25);
        car.drl = false;
        car.reading = false;
        car.ambient = null;
        car.screen = true;
        running(300 * MIN);
        policy.tick(car);
        assertEquals(List.of("headlights 1", "welcome off", "screen off"), car.commands);
        assertEquals(List.of("headlights", "welcome", "screen"), policy.applied());

        car.commands.clear();
        car.ambient = true;
        policy.tick(car);
        assertEquals(List.of("ambient off"), car.commands);
    }

    @Test
    public void choicesThatAreOffAreLeftAlone() {
        car.settings = new Settings(true, false, false, true, false, true, 25);
        running(300 * MIN);
        policy.tick(car);
        assertEquals(List.of("welcome off"), car.commands);
    }

    @Test
    public void aFailedSwitchOffIsNotedAndKeptForPuttingBackToCheck() {
        car.settings = settings(true);
        car.failing.add("drl off");
        running(300 * MIN);
        policy.tick(car);
        assertTrue("it may have taken", policy.applied().contains("drl"));
        assertEquals(CampModePolicy.NOTE_SWITCH_OFF_FAILED, policy.noteKey());

        car.commands.clear();
        car.acc = Acc.ON;
        policy.tick(car);
        assertFalse("it reads as on, so it is left alone", car.commands.contains("drl on"));
        assertFalse(policy.applied().contains("drl"));
    }

    @Test
    public void aSwitchOffThatTimedOutButTookIsStillPutBack() {
        car.settings = settings(true);
        car.failing.add("drl off");
        car.tookAnyway.add("drl off");
        running(300 * MIN);
        policy.tick(car);
        assertFalse(car.drl);

        car.commands.clear();
        car.acc = Acc.ON;
        policy.tick(car);
        assertTrue(car.commands.contains("drl on"));
        assertTrue(car.drl);
    }

    @Test
    public void eachItemIsSavedBeforeItsSwitchOffIsSent() {
        car.settings = settings(true);
        car.onPersist = () -> car.events.add(
                "saved " + policy.stateJson().optJSONObject("saved").length());
        running(300 * MIN);
        policy.tick(car);
        assertEquals(List.of("saved 1", "headlights 1", "saved 2", "drl off", "saved 3",
                "ambient off", "saved 4", "reading off", "saved 5", "welcome off"), car.events);
    }

    // ── Putting things back ─────────────────────────────────────────────

    @Test
    public void theCarComingOnPutsBackExactlyWhatChangedAtOnce() {
        car.settings = settings(true);
        car.headlightMode = CampModePolicy.HEADLIGHT_LOW_BEAM;
        car.ambient = false;
        running(300 * MIN);
        policy.tick(car);
        assertFalse(car.commands.contains("ambient off"));

        car.commands.clear();
        car.acc = Acc.ON;
        policy.tick(car);
        assertEquals(List.of("headlights 4", "drl on", "reading on", "welcome on"), car.commands);
        assertEquals("the selector waits for a reading", List.of("headlights"), policy.applied());
        assertEquals(CampModePolicy.LOOP_MS, policy.nextPassMs());
        assertFalse(policy.active());

        car.commands.clear();
        policy.tick(car);
        assertTrue("the reading with the car on confirms it", car.commands.isEmpty());
        assertTrue(policy.applied().isEmpty());
        assertEquals("V2L is not touched with the car on", 0, car.stops + car.starts);
    }

    @Test
    public void theHeadlightSwitchIsRetriedUntilItIsBackOnWithTheCarOn() {
        car.settings = settings(true);
        running(300 * MIN);
        policy.tick(car);
        car.commands.clear();
        car.failing.add("headlights 2");
        car.acc = Acc.ON;
        policy.tick(car);
        assertEquals(List.of("headlights"), policy.applied());
        assertEquals(CampModePolicy.NOTE_RESTORE_FAILED, policy.noteKey());

        car.failing.clear();
        policy.tick(car);
        assertEquals(CampModePolicy.HEADLIGHT_AUTO, car.headlightMode);
        policy.tick(car);
        assertTrue(policy.applied().isEmpty());
    }

    @Test
    public void anUnknownSelectorPositionIsPutBackAsAuto() {
        car.settings = settings(true);
        car.modeReadable = false;
        car.lowBeam = true;
        running(300 * MIN);
        policy.tick(car);
        assertTrue(car.commands.contains("headlights 1"));

        car.commands.clear();
        car.acc = Acc.ON;
        policy.tick(car);
        assertTrue(car.commands.contains("headlights 2"));
        assertEquals(CampModePolicy.HEADLIGHT_AUTO, CampModePolicy.restoreMode(UNKNOWN));
        assertEquals(CampModePolicy.HEADLIGHT_AUTO,
                CampModePolicy.restoreMode(CampModePolicy.HEADLIGHT_OFF));
        assertEquals(CampModePolicy.HEADLIGHT_PARKING,
                CampModePolicy.restoreMode(CampModePolicy.HEADLIGHT_PARKING));
    }

    @Test
    public void v2lStoppingPutsTheSettingsBackAfterThirtySecondsAndTheLightsWhenTheCarIsOn() {
        car.settings = new Settings(true, true, true, true, true, true, 25);
        car.screen = true;
        running(200 * MIN);
        policy.tick(car);
        car.commands.clear();

        car.state = CampModePolicy.V2L_OFF;
        policy.tick(car);
        car.now += 20_000L;
        policy.tick(car);
        assertTrue("still inside the grace", car.commands.isEmpty());
        car.now += 20_000L;
        policy.tick(car);
        assertEquals(List.of("headlights 2", "drl on", "welcome on"), car.commands);
        assertEquals("what lights up waits for the car, the selector for a reading",
                List.of("headlights", "ambient", "reading", "screen"), policy.applied());
        assertFalse(policy.active());
        assertEquals("stopped with plenty of time left: never started again", 0, car.starts);

        car.commands.clear();
        car.now += CampModePolicy.IDLE_AFTER_MS;
        policy.tick(car);
        assertTrue("nothing is sent again with the car off", car.commands.isEmpty());

        car.acc = Acc.ON;
        policy.noteWake();
        policy.tick(car);
        assertEquals(List.of("ambient on", "reading on", "screen on"), car.commands);
        assertTrue(policy.applied().isEmpty());
    }

    @Test
    public void theHeadlightsStaySavedUntilAReadingWithTheCarOnShowsTheSelector() {
        car.settings = settings(true);
        running(200 * MIN);
        policy.tick(car);
        car.state = CampModePolicy.V2L_OFF;
        policy.tick(car);
        car.now += 31_000L;
        policy.tick(car);
        assertTrue(car.commands.contains("headlights 2"));
        assertTrue(policy.applied().contains("headlights"));

        // the car did not keep the write: with the car on it reads off and is sent again
        car.headlightMode = CampModePolicy.HEADLIGHT_OFF;
        car.commands.clear();
        car.acc = Acc.ON;
        policy.tick(car);
        assertEquals("headlights 2", car.commands.get(0));
        assertTrue(policy.applied().contains("headlights"));
        policy.tick(car);
        assertTrue(policy.applied().isEmpty());

        // a selector that cannot be read waits for the car, and is then taken on the write
        CampModePolicy unreadable = new CampModePolicy();
        car.acc = Acc.OFF;
        car.modeReadable = false;
        car.lowBeam = true;
        car.headlightMode = CampModePolicy.HEADLIGHT_AUTO;
        running(200 * MIN);
        unreadable.tick(car);
        car.state = CampModePolicy.V2L_OFF;
        unreadable.tick(car);
        car.now += 31_000L;
        car.commands.clear();
        unreadable.tick(car);
        assertFalse(car.commands.contains("headlights 2"));
        car.acc = Acc.ON;
        unreadable.tick(car);
        assertTrue(car.commands.contains("headlights 2"));
        assertTrue(unreadable.applied().isEmpty());
    }

    @Test
    public void aFailedRestoreWithTheCarOffThinsOutAndStopsAtThe12VoltFloor() {
        car.settings = settings(true);
        running(200 * MIN);
        policy.tick(car);
        car.state = CampModePolicy.V2L_OFF;
        car.failing.add("drl on");
        policy.tick(car);
        car.now += 31_000L;
        policy.tick(car);
        assertEquals(CampModePolicy.NOTE_RESTORE_FAILED, policy.noteKey());
        assertEquals(CampModePolicy.LOOP_MS, policy.nextPassMs());

        car.now += CampModePolicy.IDLE_AFTER_MS;
        policy.tick(car);
        assertEquals("still to put back, but the car is off and V2L is not running",
                CampModePolicy.IDLE_LOOP_MS, policy.nextPassMs());

        car.aux = 11.7;
        int sent = car.commands.size();
        policy.tick(car);
        assertEquals(CampModePolicy.NO_PASS, policy.nextPassMs());
        assertEquals(CampModePolicy.NOTE_AUX_LOW, policy.noteKey());
        assertEquals("nothing sent with the 12 V battery low", sent, car.commands.size());

        // the car coming on puts it all back
        car.failing.clear();
        car.acc = Acc.ON;
        policy.noteWake();
        policy.tick(car);
        assertTrue(car.commands.contains("drl on"));
        assertTrue(car.commands.contains("ambient on"));
        assertTrue(policy.applied().isEmpty());
    }

    @Test
    public void unpluggingTheAdapterCountsAsV2lStopping() {
        car.settings = settings(true);
        running(200 * MIN);
        policy.tick(car);
        car.commands.clear();
        car.adapter = false;
        policy.tick(car);
        car.now += 31_000L;
        policy.tick(car);
        assertEquals(List.of("headlights 2", "drl on", "welcome on"), car.commands);
        assertFalse(policy.active());
    }

    @Test
    public void switchingCampModeOffPutsEverythingBack() {
        car.settings = settings(true);
        running(200 * MIN);
        policy.tick(car);
        car.commands.clear();
        car.settings = settings(false);
        policy.tick(car);
        assertEquals("the owner's own switch puts back the lights too", 5, car.commands.size());
        assertEquals(List.of("headlights"), policy.applied());
        assertFalse(policy.active());
        assertEquals("camp mode off with the car off: no pass until it comes on",
                CampModePolicy.NO_PASS, policy.nextPassMs());

        car.commands.clear();
        car.acc = Acc.ON;
        policy.noteWake();
        policy.tick(car);
        assertTrue(car.commands.isEmpty());
        assertTrue(policy.applied().isEmpty());
    }

    @Test
    public void droppingOneChoiceWhileActivePutsBackOnlyThatChoice() {
        car.settings = settings(true);
        running(200 * MIN);
        policy.tick(car);
        car.commands.clear();
        car.settings = new Settings(true, true, false, true, false, true, 25);
        policy.tick(car);
        assertEquals(List.of("ambient on", "reading on"), car.commands);
        assertEquals(List.of("headlights", "drl", "welcome"), policy.applied());
    }

    @Test
    public void somethingAlreadyPutBackBySomeoneElseIsLeftAlone() {
        car.settings = settings(true);
        running(200 * MIN);
        policy.tick(car);
        car.commands.clear();
        car.drl = true;
        car.headlightMode = CampModePolicy.HEADLIGHT_LOW_BEAM;
        car.acc = Acc.ON;
        policy.tick(car);
        assertEquals(List.of("ambient on", "reading on", "welcome on"), car.commands);
        assertTrue(policy.applied().isEmpty());
    }

    @Test
    public void whatWasSwitchedOffSurvivesADaemonRestart() throws Exception {
        car.settings = settings(true);
        car.headlightMode = CampModePolicy.HEADLIGHT_PARKING;
        running(200 * MIN);
        policy.tick(car);

        CampModePolicy restarted = new CampModePolicy(
                new JSONObject(policy.stateJson().toString()));
        assertEquals(policy.applied(), restarted.applied());
        assertTrue(restarted.active());
        car.commands.clear();
        car.acc = Acc.ON;
        restarted.tick(car);
        assertTrue(car.commands.contains("headlights 3"));
        restarted.tick(car);
        assertTrue(restarted.applied().isEmpty());
    }

    // ── Keep alive ──────────────────────────────────────────────────────

    @Test
    public void restartsV2lNearTheEndOfTheTimerAndNeverAsksForALongerOne() {
        car.settings = settings(true);
        running(10 * MIN);
        policy.tick(car);
        car.remaining = CampModePolicy.RESTART_AT_MS + MIN;
        policy.tick(car);
        assertEquals("nothing before the last two minutes", 0, car.stops + car.starts);
        assertNull(policy.lastKeepAliveJson());

        car.remaining = CampModePolicy.RESTART_AT_MS;
        policy.tick(car);
        assertEquals(1, car.stops);
        assertEquals(1, car.starts);
        assertEquals(CampModePolicy.V2L_RUNNING, car.state);
        assertEquals("a fresh five hours", Long.valueOf(FIVE_HOURS), car.remaining);
        JSONObject keepAlive = policy.lastKeepAliveJson();
        assertNotNull(keepAlive);
        assertEquals(CampModePolicy.METHOD_RESTART, keepAlive.optString("method"));
        assertTrue(keepAlive.optBoolean("ok"));
        assertNull(policy.noteKey());
        assertTrue("the restart never puts the lights back", policy.active());
        assertFalse(car.commands.contains("drl on"));

        policy.tick(car);
        assertEquals("one restart per countdown", 1, car.starts);
    }

    @Test
    public void aKeepAliveRecordFromAnEarlierTimerBuildIsDropped() throws Exception {
        CampModePolicy restarted = new CampModePolicy(new JSONObject()
                .put("keepAliveAt", 5_000L).put("keepAliveMethod", "timer")
                .put("keepAliveOk", true));
        assertNull(restarted.lastKeepAliveJson());
        assertFalse(restarted.stateJson().has("keepAliveMethod"));

        CampModePolicy kept = new CampModePolicy(new JSONObject()
                .put("keepAliveAt", 5_000L).put("keepAliveMethod", "restart")
                .put("keepAliveOk", true));
        assertEquals("restart", kept.lastKeepAliveJson().optString("method"));
        assertFalse(kept.stateJson().has("timerTried"));
    }

    @Test
    public void startsV2lAgainWhenTheTimerRanOutBetweenPasses() {
        car.settings = settings(true);
        running(150_000L);
        policy.tick(car);
        assertEquals(0, car.stops);

        car.now += 20_000L;
        car.state = CampModePolicy.V2L_OFF;
        car.remaining = null;
        policy.tick(car);
        assertEquals(1, car.starts);
        assertEquals(0, car.stops);
        assertEquals(CampModePolicy.METHOD_RESTART, policy.lastKeepAliveJson().optString("method"));
        assertTrue(policy.active());
    }

    @Test
    public void neverStartsV2lAgainAfterTheOwnerStoppedIt() {
        car.settings = settings(true);
        running(150_000L);
        policy.tick(car);
        policy.noteUserStop(car.now);
        car.now += 20_000L;
        car.state = CampModePolicy.V2L_OFF;
        policy.tick(car);
        car.now += 20_000L;
        policy.tick(car);
        assertEquals(0, car.starts);
        assertTrue(policy.userStopped());

        // A slow stop still reading as running does not clear it.
        CampModePolicy slow = new CampModePolicy();
        slow.noteUserStop(car.now);
        car.state = CampModePolicy.V2L_RUNNING;
        car.remaining = 200 * MIN;
        slow.tick(car);
        assertTrue(slow.userStopped());
        // Seen running well after the stop: cleared.
        car.now += CampModePolicy.NOT_RUNNING_GRACE_MS;
        slow.tick(car);
        assertFalse(slow.userStopped());
    }

    @Test
    public void anOwnerStopDuringTheRestartIsNeverUndone() {
        car.settings = settings(true);
        running(2 * MIN);
        car.onStop = () -> policy.noteUserStop(car.now);
        policy.tick(car);
        assertEquals(1, car.stops);
        assertEquals("the owner's stop came in while camp mode cycled V2L", 0, car.starts);
        assertEquals(CampModePolicy.V2L_OFF, car.state);
        assertTrue(policy.userStopped());

        car.onStop = null;
        for (int i = 0; i < 4; i++) {
            car.now += 20_000L;
            policy.tick(car);
        }
        assertEquals(0, car.starts);
        assertTrue(policy.userStopped());
    }

    @Test
    public void neverKeepsV2lOnBelowTheBatteryFloor() {
        car.settings = settings(true);
        car.soc = 24.0;
        running(1 * MIN);
        policy.tick(car);
        assertEquals(0, car.stops + car.starts);
        assertEquals(CampModePolicy.NOTE_SOC_LOW, policy.noteKey());
        assertEquals("25", policy.noteArg());

        car.now += 20_000L;
        car.state = CampModePolicy.V2L_OFF;
        policy.tick(car);
        assertEquals(0, car.starts);

        CampModePolicy unknownBattery = new CampModePolicy();
        car.soc = null;
        running(1 * MIN);
        unknownBattery.tick(car);
        assertEquals(0, car.stops + car.starts);
        assertEquals(CampModePolicy.NOTE_SOC_UNKNOWN, unknownBattery.noteKey());
    }

    @Test
    public void keepAliveNeedsItsSettingTheCarOffAndTheAdapterIn() {
        car.settings = new Settings(true, true, true, true, false, false, 25);
        running(1 * MIN);
        policy.tick(car);
        assertEquals(0, car.stops + car.starts);

        CampModePolicy unknownAcc = new CampModePolicy();
        car.settings = settings(true);
        car.acc = Acc.UNKNOWN;
        unknownAcc.tick(car);
        assertEquals(0, car.stops + car.starts);

        CampModePolicy unplugged = new CampModePolicy();
        car.acc = Acc.OFF;
        running(150_000L);
        unplugged.tick(car);
        car.now += 20_000L;
        car.state = CampModePolicy.V2L_OFF;
        car.adapter = false;
        unplugged.tick(car);
        assertEquals(0, car.starts);
        assertEquals(CampModePolicy.NOTE_ADAPTER_UNKNOWN, unplugged.noteKey());
    }

    @Test
    public void aRestartThatDoesNotComeBackIsRecordedAndGivesUpAfterThreeTries() {
        car.settings = settings(true);
        car.startWorks = false;
        running(2 * MIN);
        policy.tick(car);
        assertEquals(1, car.stops);
        assertEquals(1, car.starts);
        JSONObject keepAlive = policy.lastKeepAliveJson();
        assertEquals(CampModePolicy.METHOD_RESTART, keepAlive.optString("method"));
        assertFalse(keepAlive.optBoolean("ok"));
        assertEquals(CampModePolicy.NOTE_RESTART_FAILED, policy.noteKey());

        for (int i = 0; i < 4; i++) {
            car.now += 20_000L;
            policy.tick(car);
        }
        assertEquals(CampModePolicy.MAX_RESTART_ATTEMPTS, car.starts);
        assertEquals(CampModePolicy.NOTE_RESTART_LIMIT, policy.noteKey());
        assertTrue("lights back once V2L stayed off", policy.applied().isEmpty());
    }

    @Test
    public void onlyAStopTheCarTookWithCampModeOnIsTheOwnersStop() {
        assertTrue(CampModePolicy.ownerStopped(true, false, true));
        assertFalse("camp mode is off", CampModePolicy.ownerStopped(false, false, true));
        assertFalse("a start", CampModePolicy.ownerStopped(true, true, true));
        assertFalse("the stop failed", CampModePolicy.ownerStopped(true, false, false));
    }

    // ── How often it looks ──────────────────────────────────────────────

    @Test
    public void campModeOffNeedsNoPassAtAll() {
        policy.tick(car);
        assertEquals(CampModePolicy.NO_PASS, policy.nextPassMs());
        assertEquals("nothing is read from the car", 0, car.v2lReads);
    }

    @Test
    public void passesThinOutWhileV2lIsOffWithTheCarParked() {
        car.settings = settings(true);
        car.acc = Acc.OFF;
        policy.tick(car);
        assertEquals(CampModePolicy.LOOP_MS, policy.nextPassMs());
        car.now += CampModePolicy.IDLE_AFTER_MS;
        policy.tick(car);
        assertEquals(CampModePolicy.IDLE_LOOP_MS, policy.nextPassMs());
        car.now += CampModePolicy.LONG_IDLE_AFTER_MS;
        policy.tick(car);
        assertEquals(CampModePolicy.LONG_IDLE_LOOP_MS, policy.nextPassMs());

        // the car, a settings save or the V2L switch brings the usual pace back
        policy.noteWake();
        policy.tick(car);
        assertEquals(CampModePolicy.LOOP_MS, policy.nextPassMs());

        // and so does V2L running, for as long as it runs
        car.now += 2 * CampModePolicy.LONG_IDLE_AFTER_MS;
        running(FIVE_HOURS);
        policy.tick(car);
        assertEquals(CampModePolicy.LOOP_MS, policy.nextPassMs());
        assertTrue(policy.active());
    }

    @Test
    public void withTheCarOnAPassReadsNothingAndIsOnlyABackstop() {
        car.settings = settings(true);
        car.acc = Acc.ON;
        policy.tick(car);
        assertEquals(CampModePolicy.IDLE_LOOP_MS, policy.nextPassMs());
        assertEquals(0, car.v2lReads);
    }

    @Test
    public void aLow12VoltBatteryEndsThePassesUntilTheCarOrTheOwnerWakesIt() {
        car.settings = settings(true);
        car.acc = Acc.OFF;
        car.aux = 11.7;
        policy.tick(car);
        assertEquals(CampModePolicy.NO_PASS, policy.nextPassMs());
        assertEquals(CampModePolicy.NOTE_AUX_LOW, policy.noteKey());

        // still low at the wake: one look, then it rests again
        policy.noteWake();
        policy.tick(car);
        assertEquals(CampModePolicy.NO_PASS, policy.nextPassMs());

        car.aux = 12.6;
        policy.noteWake();
        policy.tick(car);
        assertEquals(CampModePolicy.LOOP_MS, policy.nextPassMs());
        assertNull(policy.noteKey());
    }

    @Test
    public void the12VoltBatteryIsNotLookedAtWhileV2lRunsOrWhenItCannotBeRead() {
        car.settings = settings(true);
        car.acc = Acc.OFF;
        car.aux = 11.0;
        running(FIVE_HOURS);
        policy.tick(car);
        assertTrue("V2L keeps the 12 V battery charged, so camp mode carries on", policy.active());
        assertEquals(CampModePolicy.LOOP_MS, policy.nextPassMs());

        CampModePolicy second = new CampModePolicy();
        car.state = CampModePolicy.V2L_OFF;
        car.aux = null;
        second.tick(car);
        assertEquals(CampModePolicy.LOOP_MS, second.nextPassMs());
        assertNull(second.noteKey());
    }

    // ── Settings ────────────────────────────────────────────────────────

    @Test
    public void defaultsAreOffWithEverySwitchOffChoiceButTheScreen() throws Exception {
        Settings defaults = Settings.from(null);
        JSONObject json = defaults.toJson();
        assertFalse(json.getBoolean("enabled"));
        assertTrue(json.getBoolean("lightsOff"));
        assertTrue(json.getBoolean("interiorOff"));
        assertTrue(json.getBoolean("welcomeOff"));
        assertFalse(json.getBoolean("screenOff"));
        assertTrue(json.getBoolean("keepV2lOn"));
        assertEquals(25, json.getInt("minSocPercent"));
        assertEquals(90, Settings.from(new JSONObject().put(Settings.KEY_MIN_SOC, 120))
                .minSocPercent);
    }

    @Test
    public void aSettingsSaveTakesAnySubsetAndRefusesLooseInput() throws Exception {
        Patch patch = Settings.patchFrom(new JSONObject("{\"enabled\":true,\"minSocPercent\":40}"));
        assertNull(patch.error);
        assertTrue(patch.vehicle.getBoolean(Settings.KEY_ENABLED));
        assertEquals(40, patch.vehicle.getInt(Settings.KEY_MIN_SOC));
        assertEquals(2, patch.vehicle.length());
        assertEquals(0, Settings.patchFrom(new JSONObject()).vehicle.length());
        assertTrue(Settings.patchFrom(new JSONObject("{\"screenOff\":true}")).vehicle
                .getBoolean(Settings.KEY_SCREEN_OFF));

        refused("{\"enabled\":\"true\"}");
        refused("{\"lightsOff\":1}");
        refused("{\"minSocPercent\":9}");
        refused("{\"minSocPercent\":91}");
        refused("{\"minSocPercent\":\"25\"}");
        refused("{\"minSocPercent\":25.5}");
        refused("{\"enabled\":true,\"lights\":false}");
        assertNotNull(Settings.patchFrom(null).error);
    }

    // ── Tray socket source ──────────────────────────────────────────────

    @Test
    public void theSocketSourceSwitchesOffOnlyWithTheCarOnAndConfirmedInPark() {
        car.settings = socket(true);
        car.acc = Acc.OFF;
        policy.tick(car);
        assertFalse("armed with the car off: switched straight back off", car.settings.enabled);
        assertEquals(CampModePolicy.NOTE_CAR_OFF_DISARMED, policy.noteKey());

        car.settings = socket(true);
        car.acc = Acc.ON;
        car.parked = Parked.UNKNOWN;
        policy.tick(car);
        car.parked = Parked.NO;
        policy.tick(car);
        assertTrue(car.commands.isEmpty());
        assertFalse(policy.active());

        car.parked = Parked.UNKNOWN;
        policy.tick(car);
        assertEquals(CampModePolicy.NOTE_PARK_UNKNOWN, policy.noteKey());

        car.parked = Parked.YES;
        policy.tick(car);
        assertEquals(List.of("headlights 1", "drl off", "ambient off", "reading off",
                "welcome off", "climate off"), car.commands);
        assertTrue(policy.active());
        assertTrue(policy.watchingPark());
        assertNull(policy.noteKey());
        assertEquals("the socket source never reads or touches V2L", 0, car.v2lReads);
        assertEquals(0, car.starts + car.stops);
    }

    @Test
    public void theSocketSourcePutsEverythingBackTheMomentTheCarLeavesPark() {
        engagedOnSocket();
        car.parked = Parked.NO;
        policy.tick(car);
        assertEquals(List.of("headlights 2", "drl on", "ambient on", "reading on", "welcome on"),
                car.commands);
        assertFalse("the climate is never switched back on", car.climate);
        assertEquals("the selector waits for a reading", List.of("headlights"), policy.applied());
        assertFalse(policy.active());
        assertTrue("watched until it is confirmed", policy.watchingPark());

        car.commands.clear();
        policy.tick(car);
        assertTrue(car.commands.isEmpty());
        assertTrue(policy.applied().isEmpty());
        assertFalse(policy.watchingPark());
    }

    @Test
    public void aFailedRestoreKeepsTheParkWatchGoing() {
        engagedOnSocket();
        car.failing.add("drl on");
        car.parked = Parked.NO;
        policy.tick(car);
        assertTrue(policy.applied().contains("drl"));
        assertFalse(policy.active());
        assertTrue("caught again between passes", policy.watchingPark());
        assertEquals(CampModePolicy.LOOP_MS, policy.nextPassMs());

        car.acc = Acc.OFF;
        policy.tick(car);
        assertTrue(policy.applied().contains("drl"));
        assertFalse("nothing to watch with the car off", policy.watchingPark());
        assertEquals(CampModePolicy.IDLE_LOOP_MS, policy.nextPassMs());
    }

    @Test
    public void theParkWatchStartsOnlyAfterAPassThatReadTheCarOn() {
        engagedOnSocket();
        car.failing.add("drl on");
        car.acc = Acc.OFF;
        policy.tick(car);
        assertTrue(policy.applied().contains("drl"));
        assertFalse(policy.watchingPark());

        // a door opening wakes the head unit, with the ignition not confirmed either way
        car.acc = Acc.UNKNOWN;
        policy.tick(car);
        assertTrue(policy.applied().contains("drl"));
        assertFalse("a door waking the head unit does not start it", policy.watchingPark());

        car.acc = Acc.ON;
        policy.tick(car);
        assertTrue(policy.applied().contains("drl"));
        assertTrue("the car coming on starts it", policy.watchingPark());

        car.acc = Acc.UNKNOWN;
        policy.tick(car);
        assertTrue("an unknown reading with the car on does not stop it", policy.watchingPark());
    }

    @Test
    public void aHiddenServiceVisitPutsEverythingBackAndLeavesTheCarAlone() {
        car.settings = settings(true);
        running(5 * 60 * MIN);
        policy.tick(car);
        assertTrue(policy.active());

        car.serviceVisit = true;
        car.acc = Acc.ON;
        car.commands.clear();
        policy.tick(car);
        assertTrue(car.commands.contains("headlights 2"));
        assertTrue(car.commands.contains("drl on"));
        assertFalse(policy.active());
        assertEquals("V2L keeps running", 0, car.stops);
        assertTrue("camp mode stays switched on", car.settings.enabled);

        // its timer is nearly out, and later the car is off with V2L stopped
        policy.tick(car);
        car.commands.clear();
        car.remaining = MIN;
        car.acc = Acc.OFF;
        policy.tick(car);
        car.state = CampModePolicy.V2L_OFF;
        policy.tick(car);
        assertEquals(List.of(), car.commands);
        assertEquals(0, car.stops + car.starts);
        assertEquals("the end of the visit wakes it", CampModePolicy.NO_PASS,
                policy.nextPassMs());

        car.serviceVisit = false;
        running(5 * 60 * MIN);
        policy.noteWake();
        policy.tick(car);
        assertTrue(policy.active());
        assertTrue(car.commands.contains("drl off"));
    }

    @Test
    public void aHiddenServiceVisitStopsNothingAndStartsNothingInPark() {
        car.settings = both(true);
        car.acc = Acc.ON;
        car.parked = Parked.YES;
        car.serviceVisit = true;
        policy.tick(car);
        assertEquals(List.of(), car.commands);
        assertEquals(0, car.starts);
        assertFalse(policy.active());

        car.serviceVisit = false;
        policy.tick(car);
        assertEquals(1, car.starts);
        assertTrue(policy.active());
    }

    @Test
    public void aCarOnSourceIsLookedAtLessOftenWhileTheIgnitionIsUnknown() {
        car.settings = socket(true);
        car.acc = Acc.UNKNOWN;
        policy.tick(car);
        assertEquals(CampModePolicy.IDLE_LOOP_MS, policy.nextPassMs());
        car.acc = Acc.ON;
        policy.tick(car);
        assertEquals(CampModePolicy.LOOP_MS, policy.nextPassMs());
    }

    @Test
    public void theParkWatchWaitsLongerBetweenPassesWhileParkStaysUnconfirmed() {
        long check = 2_000L;
        assertEquals("the first pass runs at once", 0L, CampModePolicy.parkWatchWaitMs(0, check));
        assertEquals(2_000L, CampModePolicy.parkWatchWaitMs(1, check));
        assertEquals(4_000L, CampModePolicy.parkWatchWaitMs(2, check));
        assertEquals(8_000L, CampModePolicy.parkWatchWaitMs(3, check));
        assertEquals(16_000L, CampModePolicy.parkWatchWaitMs(4, check));
        assertEquals(CampModePolicy.PARK_WATCH_MAX_WAIT_MS,
                CampModePolicy.parkWatchWaitMs(5, check));
        assertEquals(CampModePolicy.PARK_WATCH_MAX_WAIT_MS,
                CampModePolicy.parkWatchWaitMs(500, check));
    }

    @Test
    public void shiftingOutOfParkWhileSwitchingOffPutsBackWhatWentOffAndStopsThere() {
        car.settings = both(true);
        car.acc = Acc.ON;
        car.parked = Parked.YES;
        car.afterCommand = () -> {
            if (car.commands.size() == 2) car.parked = Parked.NO;
        };
        policy.tick(car);
        assertEquals("a fresh reading puts back what went off",
                List.of("headlights 1", "drl off", "headlights 2", "drl on"), car.commands);
        assertFalse(policy.active());
        assertTrue(car.ambient);
        assertTrue(car.climate);
        assertEquals("V2L is never started", 0, car.starts);
    }

    @Test
    public void theClimateIsSwitchedOffOnlyOnceEachTimeCampModeIsSwitchedOn() {
        engagedOnSocket();
        car.parked = Parked.NO;
        policy.tick(car);
        // the driver switches the climate back on and drives on, camp mode still armed
        car.climate = true;
        car.parked = Parked.YES;
        car.commands.clear();
        policy.tick(car);
        assertTrue("the lights go off again at the next Park", car.commands.contains("drl off"));
        assertFalse("the climate is left to the driver", car.commands.contains("climate off"));
        assertTrue(car.climate);

        // switched off and on again: a new arming
        car.settings = socket(false);
        policy.tick(car);
        car.settings = socket(true);
        car.commands.clear();
        policy.tick(car);
        assertTrue(car.commands.contains("climate off"));
    }

    @Test
    public void theSocketSourcePutsEverythingBackWhenTheCarSwitchesOffOrCampModeGoesOff() {
        engagedOnSocket();
        car.acc = Acc.OFF;
        policy.tick(car);
        assertTrue(car.commands.contains("headlights 2"));
        assertEquals("the selector waits for the car to come on", List.of("headlights"),
                policy.applied());
        assertFalse("no Park to watch with the car off", policy.watchingPark());

        CampModePolicy second = new CampModePolicy();
        car.settings = socket(true);
        car.acc = Acc.ON;
        car.headlightMode = CampModePolicy.HEADLIGHT_AUTO;
        car.drl = true;
        second.tick(car);
        assertFalse(second.applied().isEmpty());
        car.commands.clear();
        car.settings = socket(false);
        second.tick(car);
        assertTrue(car.commands.contains("headlights 2"));
        second.tick(car);
        assertTrue(second.applied().isEmpty());
    }

    @Test
    public void anUnknownParkReadingPutsEverythingBackAtOnce() {
        engagedOnSocket();
        car.parked = Parked.UNKNOWN;
        policy.tick(car);
        assertEquals(List.of("headlights 2", "drl on", "ambient on", "reading on", "welcome on"),
                car.commands);
        assertEquals("the selector waits for a reading", List.of("headlights"), policy.applied());
        assertFalse(policy.active());
        assertTrue(policy.watchingPark());
        assertEquals(CampModePolicy.NOTE_PARK_UNKNOWN, policy.noteKey());

        car.parked = Parked.YES;
        policy.tick(car);
        assertTrue("a confirmed Park switches them off again", policy.active());
        assertNull(policy.noteKey());
    }

    @Test
    public void anUnknownIgnitionPutsEverythingBackAtOnce() {
        engagedOnSocket();
        car.acc = Acc.UNKNOWN;
        policy.tick(car);
        assertTrue(car.commands.contains("headlights 2"));
        assertTrue(car.commands.contains("drl on"));
        assertEquals("the selector waits for a reading with the car on", List.of("headlights"),
                policy.applied());
        assertEquals("only a confirmed off switches camp mode itself off", 0, car.disarms);
    }

    @Test
    public void theScreenIsNeverSwitchedOffWithTheCarOn() {
        car.settings = new Settings(true, true, true, true, true, true, 25, Source.SOCKET, true);
        car.acc = Acc.ON;
        car.parked = Parked.YES;
        car.screen = true;
        policy.tick(car);
        assertFalse(car.commands.contains("screen off"));
        assertFalse(policy.applied().contains("screen"));
        assertTrue(policy.applied().contains("headlights"));
    }

    @Test
    public void theClimateIsOnlySwitchedOffWhenTheOwnerChoseIt() throws Exception {
        car.settings = Settings.from(new JSONObject()
                .put(Settings.KEY_ENABLED, true).put(Settings.KEY_SOURCE, "socket"));
        car.acc = Acc.ON;
        car.parked = Parked.YES;
        policy.tick(car);
        assertTrue(policy.active());
        assertFalse(car.commands.contains("climate off"));
        assertTrue(car.climate);
    }

    @Test
    public void theBatteryFloorAlertsOnceAndArmsAgainWhenTheBatteryRecovers() {
        car.settings = socket(true);
        car.acc = Acc.ON;
        car.parked = Parked.YES;
        car.soc = 20.0;
        policy.tick(car);
        policy.tick(car);
        assertEquals(List.of("25/20"), car.alerts);
        assertEquals(CampModePolicy.NOTE_SOCKET_SOC_LOW, policy.noteKey());
        assertTrue("the floor never switches anything back on", policy.active());

        car.soc = 26.0;
        policy.tick(car);
        assertEquals("not yet two points above the floor", CampModePolicy.NOTE_SOCKET_SOC_LOW,
                policy.noteKey());
        car.soc = 27.0;
        policy.tick(car);
        assertNull(policy.noteKey());
        car.soc = 24.0;
        policy.tick(car);
        assertEquals(List.of("25/20", "25/24"), car.alerts);

        car.soc = null;
        policy.tick(car);
        assertEquals(2, car.alerts.size());
    }

    @Test
    public void changingTheSourcePutsBackWhatTheOldSourceSwitchedOff() {
        car.settings = settings(true);
        car.acc = Acc.OFF;
        running(5 * 60 * MIN);
        policy.tick(car);
        assertFalse(policy.applied().isEmpty());

        car.commands.clear();
        car.settings = socket(true);
        policy.tick(car);
        assertTrue(car.commands.contains("headlights 2"));
        assertTrue(car.commands.contains("drl on"));
        assertEquals("the selector waits for the car to come on", List.of("headlights"),
                policy.applied());
        assertEquals("with the car off the passes stay far apart", CampModePolicy.IDLE_LOOP_MS,
                policy.nextPassMs());
    }

    @Test
    public void aSocketSessionCarriesOnAfterARestart() throws Exception {
        engagedOnSocket();
        CampModePolicy restarted = new CampModePolicy(policy.stateJson());
        assertEquals("socket", restarted.stateJson().getString("source"));
        car.parked = Parked.NO;
        restarted.tick(car);
        assertTrue(car.commands.contains("headlights 2"));
        restarted.tick(car);
        assertTrue(restarted.applied().isEmpty());
    }

    @Test
    public void parkCountsOnlyWhenConfirmedAndOutOfParkIsFirm() {
        assertEquals(Parked.YES, CampModePolicy.parked(null, true));
        assertEquals(Parked.UNKNOWN, CampModePolicy.parked(null, false));
        assertEquals(Parked.NO, CampModePolicy.parked("not_park", true));
        assertEquals(Parked.NO, CampModePolicy.parked("moving", false));
        assertEquals(Parked.UNKNOWN, CampModePolicy.parked("gear_unknown", true));
        assertEquals(Parked.UNKNOWN, CampModePolicy.parked("speed_unknown", true));
        assertEquals(Parked.UNKNOWN, CampModePolicy.parked("state_unknown", true));
    }

    @Test
    public void theSourceAndClimateSettingsSaveAndRead() throws Exception {
        Settings defaults = Settings.from(null);
        assertEquals(Source.V2L, defaults.source);
        assertFalse("the climate is never put back, so the owner has to choose it",
                defaults.climateOff);
        assertEquals("v2l", defaults.toJson().getString("source"));

        Patch patch = Settings.patchFrom(new JSONObject("{\"source\":\"socket\",\"climateOff\":true}"));
        assertNull(patch.error);
        assertEquals("socket", patch.vehicle.getString(Settings.KEY_SOURCE));
        assertTrue(patch.vehicle.getBoolean(Settings.KEY_CLIMATE_OFF));
        Settings saved = Settings.from(patch.vehicle);
        assertEquals(Source.SOCKET, saved.source);
        assertTrue(saved.climateOff);
        assertEquals(Source.V2L, Settings.from(new JSONObject().put(Settings.KEY_SOURCE, "x")).source);

        Patch both = Settings.patchFrom(new JSONObject("{\"source\":\"both\"}"));
        assertNull(both.error);
        assertEquals(Source.BOTH, Settings.from(both.vehicle).source);
        assertTrue(Source.BOTH.carOn());
        assertTrue(Source.SOCKET.carOn());
        assertFalse(Source.V2L.carOn());

        refused("{\"source\":\"tray\"}");
        refused("{\"source\":1}");
        refused("{\"climateOff\":\"yes\"}");
    }

    @Test
    public void theV2lSourceNeverTouchesTheClimate() {
        car.settings = settings(true);
        car.acc = Acc.OFF;
        running(5 * 60 * MIN);
        policy.tick(car);
        assertFalse(car.commands.contains("climate off"));
    }

    // ── Car on sources are armed by hand ────────────────────────────────

    @Test
    public void theSocketSourceSwitchesItselfOffWhenTheCarGoesOff() {
        engagedOnSocket();
        car.acc = Acc.OFF;
        policy.tick(car);
        assertTrue("what it changed goes back first", car.commands.contains("headlights 2"));
        assertEquals("the selector waits for the car to come on", List.of("headlights"),
                policy.applied());
        assertFalse(car.settings.enabled);
        assertEquals(1, car.disarms);
        assertEquals(CampModePolicy.NOTE_CAR_OFF_DISARMED, policy.noteKey());

        // A remote climate start with the car off reads like the car on in Park.
        car.commands.clear();
        car.acc = Acc.ON;
        car.parked = Parked.YES;
        car.climate = true;
        policy.tick(car);
        policy.tick(car);
        assertTrue(car.commands.isEmpty());
        assertFalse(policy.active());
        assertTrue("the climate the owner started stays on", car.climate);
        assertEquals(1, car.disarms);

        // The owner arms it again with the car on.
        car.settings = socket(true);
        policy.tick(car);
        assertTrue(policy.active());
        assertTrue(car.commands.contains("climate off"));
        assertNull(policy.noteKey());
    }

    @Test
    public void theBothSourceSwitchesItselfOffWhenTheCarGoesOff() {
        engagedOnBoth();
        car.acc = Acc.OFF;
        policy.tick(car);
        assertFalse(car.settings.enabled);
        assertEquals("V2L is left as it is", 0, car.stops);

        car.commands.clear();
        car.acc = Acc.ON;
        car.parked = Parked.YES;
        car.state = CampModePolicy.V2L_OFF;
        policy.tick(car);
        assertTrue(car.commands.isEmpty());
        assertEquals("V2L is not started again", 1, car.starts);
        assertFalse(policy.active());
    }

    @Test
    public void anUnknownIgnitionNeverSwitchesCampModeOff() {
        engagedOnSocket();
        car.acc = Acc.UNKNOWN;
        policy.tick(car);
        assertTrue(car.settings.enabled);
        assertEquals(0, car.disarms);
    }

    @Test
    public void aSwitchOffThatIsNotSavedIsNotedAndTriedAgain() {
        engagedOnSocket();
        car.disarmWorks = false;
        car.acc = Acc.OFF;
        policy.tick(car);
        assertTrue(car.settings.enabled);
        assertEquals(CampModePolicy.NOTE_DISARM_FAILED, policy.noteKey());
        assertTrue("still puts everything back", car.commands.contains("drl on"));
        assertEquals(List.of("headlights"), policy.applied());

        car.disarmWorks = true;
        policy.tick(car);
        assertEquals(2, car.disarms);
        assertFalse(car.settings.enabled);
        assertEquals(CampModePolicy.NOTE_CAR_OFF_DISARMED, policy.noteKey());
    }

    @Test
    public void theV2lSourceStaysOnAcrossCarSessions() {
        car.settings = settings(true);
        running(200 * MIN);
        policy.tick(car);
        assertTrue(policy.active());

        car.acc = Acc.ON;
        policy.tick(car);
        car.acc = Acc.OFF;
        car.commands.clear();
        policy.tick(car);
        assertTrue(car.settings.enabled);
        assertEquals(0, car.disarms);
        assertTrue("a new V2L session switches off again", policy.active());
        assertTrue(car.commands.contains("headlights 1"));
    }

    // ── Both source ─────────────────────────────────────────────────────

    @Test
    public void theBothSourceStartsV2lOnceWhenTheCarIsPutInPark() {
        car.settings = both(true);
        car.acc = Acc.ON;
        car.parked = Parked.UNKNOWN;
        policy.tick(car);
        assertEquals("nothing happens until Park is confirmed", 0, car.starts);

        car.parked = Parked.YES;
        policy.tick(car);
        assertEquals(List.of("headlights 1", "drl off", "ambient off", "reading off",
                "welcome off", "climate off"), car.commands);
        assertEquals(1, car.starts);
        assertEquals(CampModePolicy.V2L_RUNNING, car.state);
        assertTrue(policy.active());
        assertTrue(policy.watchingPark());

        policy.tick(car);
        assertEquals(1, car.starts);

        car.parked = Parked.NO;
        policy.tick(car);
        assertTrue(car.commands.contains("headlights 2"));
        assertEquals("leaving Park never stops V2L", 0, car.stops);
        assertEquals(CampModePolicy.V2L_RUNNING, car.state);
    }

    @Test
    public void theBothSourceLeavesV2lStoppedUntilTheNextPark() {
        engagedOnBoth();
        car.state = CampModePolicy.V2L_OFF;
        car.remaining = null;
        policy.tick(car);
        car.now += CampModePolicy.NOT_RUNNING_GRACE_MS;
        policy.tick(car);
        assertEquals("stopped with time left: not started again this Park", 1, car.starts);
        assertEquals(CampModePolicy.NOTE_BOTH_V2L_OFF, policy.noteKey());
        assertTrue("the lights stay off", policy.active());

        car.parked = Parked.NO;
        policy.tick(car);
        car.parked = Parked.YES;
        policy.tick(car);
        assertEquals("the next Park starts it again", 2, car.starts);
        assertNull(policy.noteKey());
    }

    @Test
    public void aV2lRestartPutsEverythingBackTheMomentTheCarLeavesPark() {
        engagedOnBoth();
        running(CampModePolicy.RESTART_AT_MS);
        // V2L stops but is slow to come back, and the car is shifted out of Park meanwhile
        car.startWorks = false;
        car.onSleep = () -> {
            if (car.sleeps == 2) car.parked = Parked.NO;
        };
        long before = car.now;
        policy.tick(car);
        assertTrue("put back inside the restart, not after it", car.headlightsBackAt > 0L);
        assertTrue(car.headlightsBackAt - before <= 3 * CampModePolicy.POLL_MS);
        assertTrue(car.now - before >= CampModePolicy.WAIT_MS);
        assertTrue(policy.applied().isEmpty());
    }

    @Test
    public void theBothSourceKeepsV2lGoingPastItsTimerWithTheCarOn() {
        engagedOnBoth();
        running(CampModePolicy.RESTART_AT_MS);
        policy.tick(car);
        assertEquals(1, car.stops);
        assertEquals(2, car.starts);
        assertEquals(CampModePolicy.METHOD_RESTART, policy.lastKeepAliveJson().optString("method"));
        assertTrue(policy.active());
    }

    @Test
    public void theBothSourceNeverStartsV2lTheOwnerStoppedUntilCampModeIsSwitchedOnAgain() {
        car.settings = both(true);
        car.acc = Acc.ON;
        car.parked = Parked.YES;
        policy.noteUserStop(car.now);
        policy.tick(car);
        assertEquals(0, car.starts);
        assertEquals(CampModePolicy.NOTE_BOTH_V2L_OFF, policy.noteKey());
        assertTrue("the lights still go off", policy.active());

        car.parked = Parked.NO;
        policy.tick(car);
        car.parked = Parked.YES;
        policy.tick(car);
        assertEquals("an owner stop holds across Park sessions", 0, car.starts);

        car.settings = both(false);
        policy.noteUserStop(car.now);
        policy.tick(car);
        car.settings = both(true);
        policy.clearUserStop();
        assertFalse(policy.userStopped());
        policy.tick(car);
        assertEquals(1, car.starts);
    }

    @Test
    public void theBothSourceWaitsForTheAdapterAndTheBatteryFloor() {
        car.settings = both(true);
        car.acc = Acc.ON;
        car.parked = Parked.YES;
        car.adapter = false;
        policy.tick(car);
        assertEquals(0, car.starts);
        assertEquals(CampModePolicy.NOTE_ADAPTER_UNKNOWN, policy.noteKey());

        car.adapter = true;
        car.soc = 20.0;
        policy.tick(car);
        assertEquals(0, car.starts);
        assertEquals(List.of("25/20"), car.alerts);

        car.soc = 30.0;
        policy.tick(car);
        assertEquals(1, car.starts);
    }

    @Test
    public void changingBetweenSocketAndBothKeepsTheLightsOff() throws Exception {
        engagedOnSocket();
        car.settings = both(true);
        policy.tick(car);
        assertTrue("nothing put back", car.commands.isEmpty());
        assertEquals(1, car.starts);
        assertEquals("both", new CampModePolicy(policy.stateJson()).stateJson().getString("source"));

        car.settings = socket(true);
        policy.tick(car);
        assertTrue(car.commands.isEmpty());
        assertFalse(policy.applied().isEmpty());
    }

    // ── Readings ────────────────────────────────────────────────────────

    @Test
    public void aV2lReadingParsesFromTheV2lControlStatus() throws Exception {
        V2l v2l = V2l.fromStatus(new JSONObject(
                "{\"supported\":true,\"state\":\"running\",\"adapterConnected\":true,"
                        + "\"gunState\":5,\"remainingMinutes\":298}"));
        assertTrue(v2l.running());
        assertEquals(Long.valueOf(298 * MIN), v2l.remainingMs);
        V2l unknown = V2l.fromStatus(new JSONObject("{\"supported\":false,\"state\":\"unknown\"}"));
        assertEquals(UNKNOWN, unknown.state);
        assertNull(unknown.adapterConnected);
        assertNull(unknown.remainingMs);
        assertFalse(unknown.running());
        assertFalse(unknown.stopped());
        assertEquals(UNKNOWN, V2l.fromStatus(null).state);
        assertTrue(new V2l(2, false, null).stopped());
        assertEquals(CampModePolicy.V2L_OFF, CampModePolicy.stateFromName("off"));
        assertEquals(CampModePolicy.V2L_STOPPING, CampModePolicy.stateFromName("stopping"));
        assertEquals(UNKNOWN, CampModePolicy.stateFromName(2));
        assertEquals(Boolean.TRUE, new Lights(UNKNOWN, true, null, null, null, null, null)
                .isOn(Item.HEADLIGHTS));
        assertEquals(Boolean.FALSE, new Lights(1, true, null, null, null, null, null)
                .isOn(Item.HEADLIGHTS));
    }

    // ── Helpers ─────────────────────────────────────────────────────────

    private void running(long remainingMs) {
        car.state = CampModePolicy.V2L_RUNNING;
        car.adapter = true;
        car.remaining = remainingMs;
    }

    private static Settings settings(boolean enabled) {
        return new Settings(enabled, true, true, true, false, true, 25);
    }

    private static Settings socket(boolean enabled) {
        return new Settings(enabled, true, true, true, false, true, 25, Source.SOCKET, true);
    }

    private static Settings both(boolean enabled) {
        return new Settings(enabled, true, true, true, false, true, 25, Source.BOTH, true);
    }

    /** Both camp mode in effect: car on, in Park, everything switched off, V2L started. */
    private void engagedOnBoth() {
        car.settings = both(true);
        car.acc = Acc.ON;
        car.parked = Parked.YES;
        policy.tick(car);
        assertEquals(1, car.starts);
        assertTrue(policy.watchingPark());
        car.commands.clear();
    }

    /** Socket camp mode in effect: car on, in Park, everything switched off. */
    private void engagedOnSocket() {
        car.settings = socket(true);
        car.acc = Acc.ON;
        car.parked = Parked.YES;
        policy.tick(car);
        assertTrue(policy.watchingPark());
        car.commands.clear();
    }

    /** The same settings switched on or off. */
    private static Settings withEnabled(Settings s, boolean enabled) {
        return new Settings(enabled, s.lightsOff, s.interiorOff, s.welcomeOff, s.screenOff,
                s.keepV2lOn, s.minSocPercent, s.source, s.climateOff);
    }

    private static void refused(String json) throws Exception {
        Patch patch = Settings.patchFrom(new JSONObject(json));
        assertNull(json + " was accepted", patch.vehicle);
        assertNotNull(patch.error);
    }

    /** A car whose V2L, lights and commands behave as each test sets them. */
    private static final class FakeCar implements CampModePolicy.Port {
        long now = 1_000_000L;
        Settings settings = CampModePolicyTest.settings(false);
        Acc acc = Acc.OFF;
        int state = CampModePolicy.V2L_OFF;
        Boolean adapter = true;
        Long remaining;
        Double soc = 60.0;
        int headlightMode = CampModePolicy.HEADLIGHT_AUTO;
        boolean modeReadable = true;
        Boolean lowBeam = true;
        Boolean drl = true;
        Boolean ambient = true;
        Boolean reading = true;
        Boolean welcome = true;
        Boolean screen = false;
        Boolean climate = true;
        Double aux;
        int sleeps;
        Runnable onSleep;
        long headlightsBackAt;
        Parked parked = Parked.UNKNOWN;
        boolean serviceVisit;
        final List<String> alerts = new ArrayList<>();
        boolean startWorks = true;
        boolean disarmWorks = true;
        /** Runs inside a stop, as an owner tapping Stop at that moment would. */
        Runnable onStop;
        /** Runs after each light or climate command. */
        Runnable afterCommand;
        /** Runs when the policy saves its state mid pass. */
        Runnable onPersist;
        /** Commands in {@link #failing} that still take, as a write that timed out can. */
        final List<String> tookAnyway = new ArrayList<>();
        /** Commands and mid pass saves, in the order they happened. */
        final List<String> events = new ArrayList<>();
        int v2lReads;
        int stops;
        int starts;
        int disarms;
        final List<String> commands = new ArrayList<>();
        final List<String> failing = new ArrayList<>();
        final List<String> log = new ArrayList<>();

        public long now() { return now; }

        public Settings settings() { return settings; }

        public Acc acc() { return acc; }

        public V2l readV2l() {
            v2lReads++;
            return new V2l(state, adapter, remaining);
        }

        public Double socPercent() { return soc; }

        public Double auxVolts() { return aux; }

        public Lights readLights() {
            return new Lights(modeReadable ? headlightMode : UNKNOWN, lowBeam, drl, ambient,
                    reading, welcome, screen, climate);
        }

        public Parked parked() { return parked; }

        public boolean serviceVisit() { return serviceVisit; }

        public void alertBatteryFloor(int floorPercent, int socPercent) {
            alerts.add(floorPercent + "/" + socPercent);
        }

        public boolean setHeadlightMode(int mode) {
            String command = "headlights " + mode;
            commands.add(command);
            events.add(command);
            boolean refused = failing.contains(command);
            if (!refused || tookAnyway.contains(command)) {
                if (mode != CampModePolicy.HEADLIGHT_OFF && headlightsBackAt == 0L) {
                    headlightsBackAt = now;
                }
                headlightMode = mode;
                lowBeam = mode != CampModePolicy.HEADLIGHT_OFF;
            }
            if (afterCommand != null) afterCommand.run();
            return !refused;
        }

        public boolean setItem(Item item, boolean on) {
            String command = item.key + (on ? " on" : " off");
            commands.add(command);
            events.add(command);
            boolean refused = failing.contains(command);
            if (!refused || tookAnyway.contains(command)) {
                switch (item) {
                    case DRL: drl = on; break;
                    case AMBIENT: ambient = on; break;
                    case READING: reading = on; break;
                    case WELCOME: welcome = on; break;
                    case SCREEN: screen = on; break;
                    case CLIMATE: climate = on; break;
                    default: return false;
                }
            }
            if (afterCommand != null) afterCommand.run();
            return !refused;
        }

        public void persist() {
            if (onPersist != null) onPersist.run();
        }

        public boolean startV2l() {
            starts++;
            if (startWorks && Boolean.TRUE.equals(adapter)) {
                state = CampModePolicy.V2L_RUNNING;
                remaining = FIVE_HOURS;
            }
            return true;
        }

        public boolean stopV2l() {
            stops++;
            state = CampModePolicy.V2L_OFF;
            remaining = null;
            if (onStop != null) onStop.run();
            return true;
        }

        public boolean disarm() {
            disarms++;
            if (!disarmWorks) return false;
            settings = withEnabled(settings, false);
            return true;
        }

        public void sleep(long millis) {
            now += millis;
            sleeps++;
            if (onSleep != null) onSleep.run();
        }

        public void log(String message) { log.add(message); }
    }
}
