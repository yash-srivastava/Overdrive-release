package com.overdrive.app.rails.host;

import com.overdrive.rails.VehicleSnapshot;
import com.overdrive.rails.widgets.WidgetsContract;

import org.json.JSONObject;

/**
 * lv2-sentry: the latest Sentry or proximity event as the rails snapshot shows it, from its recordings-index row (the
 * newest of {@code RecordingsIndex.queryRecordings}): its headline kind and label, its time, its recording id (null
 * unless well formed), and whether its sidecar has named a hero frame yet. Pure.
 */
public final class SentryEvent {
    /**
     * How long a new event may take to settle. Its sidecar (the counts behind its kind, and its hero frame) lands
     * seconds after the clip is indexed; until then the row is read again on every pass.
     */
    public static final long SETTLE_MS = 120_000L;

    /** The recording id, or null when the row's is malformed. */
    public final String id;
    /** VehicleSnapshot.EVENT_*. */
    public final int kind;
    public final String label;
    public final long atMs;
    public final boolean hasHero;

    private SentryEvent(String id, int kind, String label, long atMs, boolean hasHero) {
        this.id = id;
        this.kind = kind;
        this.label = label;
        this.atMs = atMs;
        this.hasHero = hasHero;
    }

    /** The event of index row {@code row}, or null for no row. */
    public static SentryEvent of(JSONObject row) {
        if (row == null) return null;
        int kind;
        String label;
        if (row.optInt("personCount", 0) > 0) { kind = VehicleSnapshot.EVENT_PERSON; label = "person"; }
        else if (row.optInt("bikeCount", 0) > 0) { kind = VehicleSnapshot.EVENT_BIKE; label = "bike"; }
        else if (row.optInt("vehicleCount", 0) > 0) { kind = VehicleSnapshot.EVENT_VEHICLE; label = "vehicle"; }
        else if (row.optInt("animalCount", 0) > 0) { kind = VehicleSnapshot.EVENT_ANIMAL; label = "animal"; }
        else { kind = VehicleSnapshot.EVENT_MOTION; label = "motion"; }
        String id = row.optString("id", "");
        return new SentryEvent(WidgetsContract.validEventId(id) ? id : null, kind, label,
                row.optLong("timestamp", 0L), !row.optString("heroThumbnailName", "").isEmpty());
    }

    /** Whether {@code next} is another event than {@code prev}, or another reading of it. */
    public static boolean sameEvent(SentryEvent prev, SentryEvent next) {
        if (prev == null || next == null) return prev == next;
        return prev.atMs == next.atMs && (prev.id == null ? next.id == null : prev.id.equals(next.id));
    }

    /**
     * Whether the row needs reading again on this pass: the event count moved, or the latest event, first seen
     * {@code seenAgoMs} ago, is still settling (no hero named yet).
     */
    public static boolean reread(boolean countMoved, SentryEvent latest, long seenAgoMs) {
        return countMoved || latest != null && !settled(latest, seenAgoMs);
    }

    /** Whether {@code latest}, first seen {@code seenAgoMs} ago, has settled: its hero is named, or it had its time. */
    public static boolean settled(SentryEvent latest, long seenAgoMs) {
        return latest == null || latest.hasHero || seenAgoMs < 0 || seenAgoMs >= SETTLE_MS;
    }

    /**
     * The event whose still the launcher's card shows: today's latest only, as the card says "No events today"
     * otherwise. Null for none.
     */
    public static String stillFor(int eventsToday, SentryEvent latest) {
        return eventsToday > 0 && latest != null ? latest.id : null;
    }
}
