package com.overdrive.app.telenav;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class DeferredNavQueueTest {

    private static final long HOUR = 3_600_000L;
    private static final long NOW = 1_800_000_000_000L;

    /** UnifiedConfigManager.updateValues merges keys into the section. */
    private static void merge(JSONObject section, Map<String, Object> values) throws Exception {
        for (Map.Entry<String, Object> e : values.entrySet()) section.put(e.getKey(), e.getValue());
    }

    private static DeferredNavEntry muse(long receivedAt) {
        return DeferredNavEntry.muse("a1b2c3d4e5f60718", "Dentist", "12 High St, Auckland", -36.849, 174.766, receivedAt);
    }

    @Test
    public void museWaitsTwelveHours() throws Exception {
        assertFalse(muse(NOW - 11 * HOUR).expired(NOW, 4));
        assertFalse(muse(NOW - 12 * HOUR).expired(NOW, 4));
        assertTrue(muse(NOW - 12 * HOUR - 1).expired(NOW, 4));
        // The phone expiry setting does not shorten or lengthen it.
        assertFalse(muse(NOW - 6 * HOUR).expired(NOW, 1));
        assertTrue(muse(NOW - 13 * HOUR).expired(NOW, 72));
        // A clock reset that dates it far ahead does not keep it forever.
        assertTrue(muse(NOW + 13 * HOUR).expired(NOW, 4));
        assertFalse(muse(NOW + HOUR).expired(NOW, 4));
        assertTrue(muse(0L).expired(NOW, 4));
    }

    @Test
    public void phoneKeepsItsExpirySetting() throws Exception {
        DeferredNavEntry three = DeferredNavEntry.phone("p1", "Shared location", 1.0, 2.0, NOW - 3 * HOUR);
        DeferredNavEntry five = DeferredNavEntry.phone("p2", "Shared location", 1.0, 2.0, NOW - 5 * HOUR);
        assertFalse(three.expired(NOW, 4));
        assertTrue(five.expired(NOW, 4));
        assertFalse(five.expired(NOW, 8));
        assertEquals(4 * HOUR, three.ttlMs(4));
        // As before, a phone target dated ahead is not expired.
        assertFalse(DeferredNavEntry.phone("p3", "x", 1.0, 2.0, NOW + 30 * HOUR).expired(NOW, 4));
    }

    @Test
    public void theLatestReplacesEverythingOfTheOldOne() throws Exception {
        JSONObject section = new JSONObject().put("telenavOwned", "boot|1:2").put("posX", 10).put("posY", 20);
        merge(section, muse(NOW).toValues());
        DeferredNavEntry first = DeferredNavEntry.fromSection(section);
        assertNotNull(first);
        assertTrue(first.isMuse());
        assertEquals("12 High St, Auckland", first.place);

        merge(section, DeferredNavEntry.phone("p9", "Cafe", 1.5, 2.5, NOW + 1).toValues());
        DeferredNavEntry latest = DeferredNavEntry.fromSection(section);
        assertNotNull(latest);
        assertFalse(latest.isMuse());
        assertEquals("p9", latest.id);
        assertEquals("Cafe", latest.name);
        assertEquals("", latest.place);
        assertEquals("", latest.label);
        assertEquals(1.5, latest.lat, 0.0);
        assertEquals(NOW + 1, latest.receivedAt);
        // The Telenav ownership and the card position are not part of a target.
        assertEquals("boot|1:2", section.getString("telenavOwned"));
        assertEquals(10, section.getInt("posX"));

        merge(section, DeferredNavEntry.clearedValues());
        assertNull(DeferredNavEntry.fromSection(section));
        assertEquals("", section.getString("place"));
        assertEquals("", section.getString("name"));
        assertEquals("boot|1:2", section.getString("telenavOwned"));
    }

    @Test
    public void aTargetStoredByTheOldCodeIsAPhoneTarget() throws Exception {
        JSONObject legacy = new JSONObject().put("pending", true).put("name", "Shared location")
                .put("lat", 13.7563).put("lng", 100.5018).put("receivedAt", NOW - HOUR);
        DeferredNavEntry e = DeferredNavEntry.fromSection(legacy);
        assertNotNull(e);
        assertFalse(e.isMuse());
        assertEquals("", e.id);
        assertEquals("Shared location", e.name);
        assertTrue(e.hasValidPoint());
        assertFalse(e.expired(NOW, 4));
        // As the old prompt read it: a missing name is "Shared location", an empty one stays empty.
        assertEquals("Shared location", DeferredNavEntry.fromSection(
                new JSONObject().put("pending", true).put("lat", 1).put("lng", 2)).name);
        assertEquals("", DeferredNavEntry.fromSection(
                new JSONObject().put("pending", true).put("name", "").put("lat", 1).put("lng", 2)).name);
        assertNull(DeferredNavEntry.fromSection(new JSONObject().put("pending", false).put("lat", 1)));
        assertNull(DeferredNavEntry.fromSection(new JSONObject()));
        assertNull(DeferredNavEntry.fromSection(null));
        assertFalse(DeferredNavEntry.fromSection(
                new JSONObject().put("pending", true).put("lat", 95).put("lng", 2)).hasValidPoint());
    }

    @Test
    public void aStoredMuseTargetIsCleanedAgainOnRead() throws Exception {
        JSONObject section = new JSONObject();
        merge(section, muse(NOW).toValues());
        section.put("label", "Den\u202Etist\n").put("place", "");
        DeferredNavEntry e = DeferredNavEntry.fromSection(section);
        assertEquals("Dentist", e.label);
        assertEquals(DeferredNavEntry.coordsLine(-36.849, 174.766), e.place);
        assertEquals("Dentist", e.name);
    }

    @Test
    public void thePhoneCardRequestIsUnchanged() throws Exception {
        JSONObject req = DeferredNavEntry.phone("p1", "Cafe", 1.5, 2.5, NOW).promptRequest(3.0,
                Arrays.asList("google"));
        Set<String> keys = new HashSet<String>();
        for (Iterator<String> it = req.keys(); it.hasNext(); ) keys.add(it.next());
        assertEquals(new HashSet<String>(Arrays.asList("op", "name", "lat", "lng")), keys);
        assertEquals("showNavPrompt", req.getString("op"));
        assertEquals("Cafe", req.getString("name"));
        assertEquals(1.5, req.getDouble("lat"), 0.0);
        assertEquals(2.5, req.getDouble("lng"), 0.0);
        assertNull(DeferredNavEntry.promptFrom(req));
    }

    @Test
    public void theMuseCardRequestRoundTrips() throws Exception {
        JSONObject req = muse(NOW).promptRequest(8.24, Arrays.asList("google", "waze", "bogus", "google", "geo"));
        assertEquals("muse", req.getString("source"));
        assertEquals(8.2, req.getDouble("km"), 1e-9);
        assertEquals("Dentist", req.getString("name"));
        DeferredNavEntry.Prompt p = DeferredNavEntry.promptFrom(req);
        assertNotNull(p);
        assertEquals("a1b2c3d4e5f60718", p.id);
        assertEquals("12 High St, Auckland", p.place);
        assertEquals("Dentist", p.label);
        assertEquals("Dentist", p.navName);
        assertTrue(p.showsLabel());
        assertEquals(Arrays.asList("google", "waze", "geo"), p.apps);
        assertEquals(-36.849, p.lat, 0.0);
        // No fix: no distance on the card.
        assertFalse(muse(NOW).promptRequest(Double.NaN, null).has("km"));
        assertTrue(Double.isNaN(DeferredNavEntry.promptFrom(muse(NOW).promptRequest(Double.NaN, null)).km));
    }

    @Test
    public void aMuseCardRequestIsCheckedInTheApp() throws Exception {
        JSONObject ok = muse(NOW).promptRequest(1.0, Collections.singletonList("waze"));
        assertNull(DeferredNavEntry.promptFrom(new JSONObject(ok.toString()).put("id", "../x")));
        assertNull(DeferredNavEntry.promptFrom(new JSONObject(ok.toString()).put("id", "")));
        assertNull(DeferredNavEntry.promptFrom(new JSONObject(ok.toString()).put("lat", 91)));
        DeferredNavEntry.Prompt odd = DeferredNavEntry.promptFrom(new JSONObject(ok.toString())
                .put("km", -4).put("apps", new JSONArray().put("rm -rf").put(7)).put("place", "\u0000\u200B")
                .put("label", "12 High St, Auckland"));
        assertNotNull(odd);
        assertTrue(Double.isNaN(odd.km));
        assertEquals(Collections.singletonList("geo"), odd.apps);
        assertEquals(DeferredNavEntry.coordsLine(-36.849, 174.766), odd.place);
        assertEquals("12 High St, Auckland", odd.navName);
        DeferredNavEntry.Prompt same = DeferredNavEntry.promptFrom(new JSONObject(ok.toString())
                .put("label", "12 HIGH ST, AUCKLAND"));
        assertFalse(same.showsLabel());
        DeferredNavEntry.Prompt none = DeferredNavEntry.promptFrom(new JSONObject(ok.toString()).put("label", ""));
        assertFalse(none.showsLabel());
        assertEquals("12 High St, Auckland", none.navName);
    }

    @Test
    public void cardAppsAreKnownUniqueAndAtMostFive() throws Exception {
        assertEquals(Collections.singletonList("geo"), DeferredNavEntry.cardApps(null));
        assertEquals(Collections.singletonList("geo"), DeferredNavEntry.cardApps(Arrays.asList("car", "x")));
        assertEquals(Arrays.asList("overdrive", "google", "waze", "telenav", "geo"), DeferredNavEntry.cardApps(
                Arrays.asList("overdrive", "google", "waze", "telenav", "geo", "google")));
    }

    @Test
    public void museShowsNowOnlyWhenOnAndInPark() throws Exception {
        assertEquals(DeferredNavEntry.SHOW_NOW, DeferredNavEntry.decide(false, false, DeferredNavEntry.PARKED));
        assertEquals(DeferredNavEntry.QUEUE_FOR_PARK, DeferredNavEntry.decide(false, false, DeferredNavEntry.MOVING));
        assertEquals(DeferredNavEntry.QUEUE_FOR_PARK, DeferredNavEntry.decide(false, false, DeferredNavEntry.GEAR_UNKNOWN));
        assertEquals(DeferredNavEntry.QUEUE_FOR_START, DeferredNavEntry.decide(true, false, DeferredNavEntry.PARKED));
        assertEquals(DeferredNavEntry.QUEUE_FOR_START, DeferredNavEntry.decide(false, true, DeferredNavEntry.PARKED));
        // ACC not known: treated as on, as the phone path does.
        assertEquals(DeferredNavEntry.SHOW_NOW, DeferredNavEntry.decide(null, false, DeferredNavEntry.PARKED));
    }

    @Test
    public void aCardTheCarDroveAwayFromComesBackAtMostTwice() throws Exception {
        DeferredNavEntry shown = muse(NOW);
        assertTrue(DeferredNavEntry.mayRequeue(shown, null, NOW));
        assertTrue(DeferredNavEntry.mayRequeue(shown.withOffers(1), null, NOW));
        assertFalse(DeferredNavEntry.mayRequeue(shown.withOffers(2), null, NOW));
        // A newer target wins; an expired one and a phone one never come back.
        assertFalse(DeferredNavEntry.mayRequeue(shown, DeferredNavEntry.phone("p", "x", 1, 2, NOW), NOW));
        assertFalse(DeferredNavEntry.mayRequeue(shown, null, NOW + 13 * HOUR));
        assertFalse(DeferredNavEntry.mayRequeue(DeferredNavEntry.phone("p", "x", 1, 2, NOW), null, NOW));
        assertEquals(2, shown.withOffers(2).offers);
        assertEquals(shown.id, shown.withOffers(2).id);
        // Put back under a new id, so the id that was shown stays spent; one more show counted.
        DeferredNavEntry back = shown.again("ffff0000ffff0000");
        assertEquals("ffff0000ffff0000", back.id);
        assertEquals(1, back.offers);
        assertEquals(shown.place, back.place);
        assertEquals(shown.label, back.label);
        assertEquals(shown.receivedAt, back.receivedAt);
        assertTrue(back.isMuse());
    }

    @Test
    public void speedOverridesAParkReading() throws Exception {
        assertEquals(DeferredNavEntry.PARKED, DeferredNavEntry.withSpeed(DeferredNavEntry.PARKED, 0.0));
        assertEquals(DeferredNavEntry.PARKED, DeferredNavEntry.withSpeed(DeferredNavEntry.PARKED, 3.0));
        assertEquals(DeferredNavEntry.MOVING, DeferredNavEntry.withSpeed(DeferredNavEntry.PARKED, 3.1));
        assertEquals(DeferredNavEntry.MOVING, DeferredNavEntry.withSpeed(DeferredNavEntry.GEAR_UNKNOWN, 40.0));
        assertEquals(DeferredNavEntry.PARKED, DeferredNavEntry.withSpeed(DeferredNavEntry.PARKED, Double.NaN));
        assertEquals(DeferredNavEntry.MOVING, DeferredNavEntry.withSpeed(DeferredNavEntry.MOVING, 0.0));
        assertEquals(DeferredNavEntry.GEAR_UNKNOWN, DeferredNavEntry.withSpeed(DeferredNavEntry.GEAR_UNKNOWN, 1.0));
    }

    @Test
    public void aWaitingCardTriesOnceParkHolds() throws Exception {
        DeferredNavEntry.ParkHold hold = new DeferredNavEntry.ParkHold();
        assertFalse(hold.due(DeferredNavEntry.PARKED, 1_000L));
        // A stale reading neither starts nor ends the hold.
        assertFalse(hold.due(DeferredNavEntry.GEAR_UNKNOWN, 2_000L));
        assertFalse(hold.due(DeferredNavEntry.PARKED, 3_999L));
        assertTrue(hold.due(DeferredNavEntry.PARKED, 4_000L));
        // Moving ends the hold; it starts again at the next Park.
        assertFalse(hold.due(DeferredNavEntry.MOVING, 5_000L));
        assertFalse(hold.due(DeferredNavEntry.PARKED, 6_000L));
        assertTrue(hold.due(DeferredNavEntry.PARKED, 9_000L));
        // A service visit pauses it.
        hold.reset();
        assertFalse(hold.due(DeferredNavEntry.PARKED, 9_500L));
        assertTrue(hold.due(DeferredNavEntry.PARKED, 12_500L));
    }

    @Test
    public void afterAFailedTryTheNextOneWaitsForAMoveAndANewPark() throws Exception {
        DeferredNavEntry.ParkHold hold = new DeferredNavEntry.ParkHold();
        hold.due(DeferredNavEntry.PARKED, 0L);
        assertTrue(hold.due(DeferredNavEntry.PARKED, 3_000L));
        hold.failed();
        // Staying in Park, however long, is not another try.
        assertFalse(hold.due(DeferredNavEntry.PARKED, 10_000L));
        assertFalse(hold.due(DeferredNavEntry.PARKED, 60_000L));
        assertFalse(hold.due(DeferredNavEntry.GEAR_UNKNOWN, 61_000L));
        // Moving, then Park held again: one more try.
        assertFalse(hold.due(DeferredNavEntry.MOVING, 62_000L));
        assertFalse(hold.due(DeferredNavEntry.PARKED, 70_000L));
        assertTrue(hold.due(DeferredNavEntry.PARKED, 73_000L));
    }

    @Test
    public void theCardDistanceReadsWell() throws Exception {
        assertEquals("8.2", DeferredNavEntry.distanceText(8.24, Locale.US));
        assertEquals("0.1", DeferredNavEntry.distanceText(0.01, Locale.US));
        assertEquals("42", DeferredNavEntry.distanceText(41.6, Locale.US));
        assertEquals("8,2", DeferredNavEntry.distanceText(8.24, Locale.GERMANY));
        assertEquals("-36.84900, 174.76600", DeferredNavEntry.coordsLine(-36.849, 174.766));
    }

    @Test
    public void idsAreShortAndPlain() throws Exception {
        assertTrue(DeferredNavEntry.isSafeId("a1b2c3d4e5f60718"));
        assertFalse(DeferredNavEntry.isSafeId(""));
        assertFalse(DeferredNavEntry.isSafeId(null));
        assertFalse(DeferredNavEntry.isSafeId("a-b"));
        assertFalse(DeferredNavEntry.isSafeId("0123456789abcdef0123456789abcdef0"));
    }
}
