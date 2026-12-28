package com.overdrive.app.rails.widgets;

import com.overdrive.app.automation.HomeSignals;
import com.overdrive.app.automation.condition.EventData;
import com.overdrive.app.logging.DaemonLogger;

import java.util.Set;

/**
 * Car values: gives readings the Home just started showing a value at once, from what core has now, as the automation
 * editor's live hints are seeded (AutomationApiHandler's state route): the snapshot's readings from the snapshot core
 * last collected (no car round-trip), and each event source's own seed for its kind only (the doors, the radar
 * warnings, the regen level, the sun, the Wi-Fi). Readings with a poller of their own get theirs from its first sample.
 * A store, never a firing: with no rule enabled it fires nothing, and with rules it publishes what they already have.
 */
final class HomeSeeder implements HomeSignals.Seeder {
    private static final DaemonLogger log = DaemonLogger.getInstance("LauncherWidgets");
    private static volatile boolean installed;

    /** Puts the daemon's seeder in force, once. */
    static void install() {
        if (installed) return;
        installed = true;
        HomeSignals.setSeeder(new HomeSeeder());
    }

    @Override
    public void seed(Set<EventData> added) {
        try {
            com.overdrive.app.byd.BydDataCollector collector = com.overdrive.app.byd.BydDataCollector.getInstance();
            collector.runWithDiLink5AutomationFreshness(() -> {
                com.overdrive.app.byd.BydVehicleData snap = collector.getData();
                if (snap != null) com.overdrive.app.automation.condition.BydEvent.bydEvent(snap);
                if (any(added, "doorState")) com.overdrive.app.automation.condition.DoorEvent.seedForEditor();
                if (any(added, "blindSpot", "rearCrossTraffic", "doorOpenWarning")) {
                    com.overdrive.app.automation.condition.BlindSpotEvent.seedForEditor();
                }
                if (any(added, "energyRegen")) com.overdrive.app.automation.condition.EnergyRegenEvent.seedForEditor();
            });
            if (any(added, "sunPhase")) com.overdrive.app.automation.condition.TimeEvent.seedForEditor();
            if (any(added, "wifiState", "wifiSsid")) com.overdrive.app.automation.condition.NetworkEvent.seedForEditor();
        } catch (Throwable t) {
            log.warn("Widgets: car values seed failed: " + t.getClass().getSimpleName());
        }
    }

    private static boolean any(Set<EventData> keys, String... types) {
        for (EventData k : keys) for (String t : types) if (t.equals(k.getType())) return true;
        return false;
    }
}
