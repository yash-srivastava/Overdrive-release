package com.overdrive.app.network;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure rules for getting a parked car back onto a saved Wi-Fi network.
 *
 * <p>With the screen off and Wi-Fi disconnected, Android 11's WifiConnectivityManager only starts
 * a disconnected PNO scan, never its periodic scans. Head units whose Wi-Fi chip does not offload
 * PNO therefore never scan while parked, so a saved network in range is never found, even though
 * the parked keep-alive holds the radio on. Any single scan fixes that: its results go through the
 * all-single-scan listener, which runs network selection and connects with the screen off. The
 * daemon runs as shell, which holds NETWORK_SETTINGS, so {@code cmd wifi start-scan} is not
 * throttled.
 *
 * <p>This class decides when to check and scan, and reads the {@code cmd wifi} shell output. It
 * never changes a saved network and never toggles the radio. {@code cmd wifi status} and
 * {@code start-scan} exist from Android 11: on older head units the state reads unknown and
 * nothing is scanned.
 */
public final class ParkedWifiRejoin {

    /** How often to check while the car has just parked. */
    public static final long FAST_INTERVAL_MS = 60_000L;
    /** How long after parking the fast checks run. */
    public static final long FAST_WINDOW_MS = 15 * 60_000L;
    /** How often to check after that. */
    public static final long SLOW_INTERVAL_MS = 5 * 60_000L;
    /** Checks in a row that find Wi-Fi on but not connected before the checks back off. */
    public static final int BACKOFF_AFTER_MISSES = 6;
    /** The longest gap between checks once backed off. */
    public static final long MAX_INTERVAL_MS = 30 * 60_000L;

    /** Shell commands, as shell (uid 2000). */
    public static final String CMD_STATUS = "cmd wifi status";
    public static final String CMD_SCAN = "cmd wifi start-scan";
    public static final String CMD_SAVED = "cmd wifi list-networks";
    public static final String CMD_SCAN_RESULTS = "cmd wifi list-scan-results";

    /** Scratch file the daemon writes after each check, for the diagnostics route. */
    public static final String RECORD_FILE = "wifi-rejoin.json";

    /** What {@code cmd wifi status} says about the client radio. */
    public enum State { CONNECTED, DISCONNECTED, OFF, UNKNOWN }

    /** One saved network from {@code cmd wifi list-networks}. */
    public static final class Saved {
        public final int networkId;
        public final String ssid;
        public final String security;

        Saved(int networkId, String ssid, String security) {
            this.networkId = networkId;
            this.ssid = ssid;
            this.security = security;
        }
    }

    /** One access point from {@code cmd wifi list-scan-results}. */
    public static final class Seen {
        public final String ssid;
        public final int frequency;
        public final int rssi;
        /** Seconds since the access point was seen, or -1 when the car did not say. */
        public final double ageSeconds;

        Seen(String ssid, int frequency, int rssi, double ageSeconds) {
            this.ssid = ssid;
            this.frequency = frequency;
            this.rssi = rssi;
            this.ageSeconds = ageSeconds;
        }
    }

    /** The security column reads "wpa2" on Android 11 and "wpa2-psk/wpa3-sae^" on newer ones. */
    private static final Pattern SAVED_ROW = Pattern.compile("^\\s*(\\d+)\\s+(.*?)\\s+(\\S+)\\s*$");
    /** Any row that starts with a network id, whatever its security column says. */
    private static final Pattern SAVED_ID_ROW = Pattern.compile("^\\s*\\d+\\s+\\S");
    private static final Pattern SCAN_ROW = Pattern.compile(
            "^\\s*([0-9a-fA-F]{2}(?::[0-9a-fA-F]{2}){5})\\s+(\\d+)\\s+(-?\\d+)(?:\\([^)]*\\))?"
                    + "\\s+(\\S+)\\s+(.*?)\\s*(\\[.*\\])?\\s*$");

    private ParkedWifiRejoin() {}

    /**
     * Check interval for how long the car has been parked and how many checks in a row found
     * Wi-Fi on but not connected. From the sixth such miss the interval doubles with each one,
     * up to 30 minutes, so a car parked away from every saved network is not scanned every 5
     * minutes for the whole park. A check that reads connected puts the count back to zero.
     */
    public static long intervalFor(long parkedForMs, int missesInARow) {
        long interval = parkedForMs < FAST_WINDOW_MS ? FAST_INTERVAL_MS : SLOW_INTERVAL_MS;
        for (int miss = BACKOFF_AFTER_MISSES; miss <= missesInARow && interval < MAX_INTERVAL_MS; miss++) {
            interval *= 2;
        }
        return Math.min(interval, MAX_INTERVAL_MS);
    }

    /**
     * Whether it is time to check Wi-Fi again. {@code sinceLastCheckMs} below zero means this
     * park has not been checked yet.
     */
    public static boolean checkDue(long parkedForMs, long sinceLastCheckMs, int missesInARow) {
        return sinceLastCheckMs < 0
                || sinceLastCheckMs >= intervalFor(Math.max(0L, parkedForMs), missesInARow);
    }

    /** Whether to ask for a scan after a check found this state. */
    public static boolean shouldScan(State state) {
        return state == State.DISCONNECTED;
    }

    /** Reads {@code cmd wifi status}. */
    public static State parseState(String statusOutput) {
        if (statusOutput == null) return State.UNKNOWN;
        for (String raw : statusOutput.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.equals("Wifi is disabled")) return State.OFF;
            if (line.startsWith("Wifi is connected to")) return State.CONNECTED;
            if (line.equals("Wifi is not connected")) return State.DISCONNECTED;
        }
        return State.UNKNOWN;
    }

    /**
     * Whether {@code cmd wifi list-networks} answered and listed no network: there is then
     * nothing a scan could join. A read that failed (null or blank) is not "none", so the scan
     * still runs.
     */
    public static boolean noSavedNetworks(String listNetworksOutput) {
        if (listNetworksOutput == null || listNetworksOutput.trim().isEmpty()) return false;
        for (String line : listNetworksOutput.split("\\r?\\n")) {
            if (SAVED_ID_ROW.matcher(line).find()) return false;
        }
        return true;
    }

    /** Reads {@code cmd wifi list-networks}. */
    public static List<Saved> parseSaved(String output) {
        if (output == null) return Collections.emptyList();
        List<Saved> saved = new ArrayList<>();
        for (String line : output.split("\\r?\\n")) {
            Matcher row = SAVED_ROW.matcher(line);
            if (!row.matches()) continue;
            String ssid = row.group(2).trim();
            if (ssid.isEmpty()) continue;
            saved.add(new Saved(Integer.parseInt(row.group(1)), ssid, row.group(3)));
        }
        return saved;
    }

    /** Reads {@code cmd wifi list-scan-results}. Hidden networks (no name) are left out. */
    public static List<Seen> parseScan(String output) {
        if (output == null) return Collections.emptyList();
        List<Seen> seen = new ArrayList<>();
        for (String line : output.split("\\r?\\n")) {
            Matcher row = SCAN_ROW.matcher(line);
            if (!row.matches()) continue;
            String ssid = row.group(5).trim();
            if (ssid.isEmpty()) continue;
            seen.add(new Seen(ssid, Integer.parseInt(row.group(2)), Integer.parseInt(row.group(3)),
                    parseAge(row.group(4))));
        }
        return seen;
    }

    /** The strongest sighting of each saved network, strongest first. */
    public static List<Seen> savedInRange(List<Saved> saved, List<Seen> seen) {
        Map<String, Seen> best = new LinkedHashMap<>();
        for (Saved network : saved) {
            for (Seen ap : seen) {
                if (!ap.ssid.equals(network.ssid)) continue;
                Seen current = best.get(network.ssid);
                if (current == null || ap.rssi > current.rssi) best.put(network.ssid, ap);
            }
        }
        List<Seen> result = new ArrayList<>(best.values());
        result.sort((a, b) -> Integer.compare(b.rssi, a.rssi));
        return result;
    }

    /** Short log line for one check. */
    public static String describe(State state, long parkedForMs, int scansThisPark) {
        return String.format(Locale.US, "Wi-Fi rejoin: %s, parked %d min, %d scans this park",
                state.name().toLowerCase(Locale.US), parkedForMs / 60_000L, scansThisPark);
    }

    /** Log line for a scan request, with when the next check is due. */
    public static String describeScan(long parkedForMs, int scansThisPark, long nextCheckMs) {
        return String.format(Locale.US, "Wi-Fi rejoin: scanned, parked %d min, scan %d this park, next check in %d min",
                parkedForMs / 60_000L, scansThisPark, nextCheckMs / 60_000L);
    }

    /** Log line for the first check that reads connected after this park's scans. */
    public static String describeJoin(long parkedForMs, int scansSinceConnected) {
        return String.format(Locale.US, "Wi-Fi rejoin: joined after %d scan%s, parked %d min",
                scansSinceConnected, scansSinceConnected == 1 ? "" : "s", parkedForMs / 60_000L);
    }

    private static double parseAge(String token) {
        try {
            return Double.parseDouble(token);
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
