package com.overdrive.app.network;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reconciles the native cloud path without owning either Android radio. */
final class CloudWifiReconnectPolicy {
    static final String STOCK = "triple_apn";
    static final String WIFI = "double_apn";
    private static final long SETTLE_MS = 15_000;
    private static final long RETRY_MS = 60_000;
    private static final Pattern CLOUD_STATUS = Pattern.compile(
            "Parcel\\(00000000\\s+(00000000|00000001)(?:\\s|\\))");

    private static final Pattern DEFAULT_NETWORK = Pattern.compile(
            "(?m)^\\s*Active default network:\\s*(\\d+)\\s*$");
    private static final Pattern NETWORK_ID = Pattern.compile("\\bnetwork\\{(\\d+)\\}");
    private static final Pattern WIFI_CAPS = Pattern.compile(
            "nc\\{\\[\\s*Transports: WIFI\\s+Capabilities: ([A-Z0-9_&]+)(?:\\s|\\])");

    /** Shell UID fallback: require the default network's own validated Wi-Fi capabilities. */
    static boolean validatedWifiFromDump(String output) {
        Matcher active = DEFAULT_NETWORK.matcher(output);
        if (!active.find()) return false;
        String id = active.group(1);
        for (String raw : output.split("\\r?\\n")) {
            String line = raw.trim();
            if (!line.startsWith("NetworkAgentInfo{")) continue;
            Matcher network = NETWORK_ID.matcher(line);
            Matcher caps = WIFI_CAPS.matcher(line);
            if (!network.find() || !id.equals(network.group(1)) || !caps.find()) continue;
            String names = "&" + caps.group(1) + "&";
            return names.contains("&INTERNET&") && names.contains("&VALIDATED&");
        }
        return false;
    }

    interface Port {
        boolean ownsProfile();
        boolean rememberProfile();
        void forgetProfile();
        String profile();
        Boolean apn1Ready();
        Boolean cloudOnline();
        void selectProfile(String profile);
        void notifyWifi();
        void notifyPathLost();
    }

    private final Port port;
    private long wifiSince = -1;
    private long lostSince = -1;
    private long nextSwitch;
    private long nextSignal;
    private long nextRestore;
    private boolean stockSeen;

    CloudWifiReconnectPolicy(Port port) {
        this.port = port;
    }

    /** Null means the firmware did not provide a recognised status parcel. */
    static Boolean parseCloudOnline(String output) {
        Matcher matcher = CLOUD_STATUS.matcher(output);
        return matcher.find() ? "00000001".equals(matcher.group(1)) : null;
    }

    void tick(boolean enabled, boolean wifi, long now) {
        if (!enabled || !wifi) {
            wifiSince = -1;
            nextSignal = 0;
            if (lostSince < 0) lostSince = now;
            if (!enabled || now - lostSince >= SETTLE_MS) restore(now);
            return;
        }
        lostSince = -1;
        if (wifiSince < 0) wifiSince = now;
        if (now - wifiSince < SETTLE_MS || now < nextSignal) return;

        nextSignal = now + RETRY_MS;
        String profile = port.profile();
        if (!STOCK.equals(profile) && !WIFI.equals(profile)) return;
        Boolean apn1 = port.apn1Ready();
        if (apn1 == null || !Boolean.FALSE.equals(port.cloudOnline())) return;

        if (STOCK.equals(profile)) {
            if (now < nextSwitch || !port.rememberProfile()) return;
            nextSwitch = now + 5 * RETRY_MS;
            stockSeen = false;
            // The broadcast is asynchronous. Retain ownership until readback, and
            // wait before sending the cloud notification on a later tick.
            nextRestore = now + SETTLE_MS;
            port.selectProfile(WIFI);
            nextSignal = now + SETTLE_MS;
        } else if (apn1) {
            port.notifyWifi();
        } else {
            // Do not leave a newly selected but unusable profile in place.
            restore(now);
        }
    }

    /** Only revert a profile that we own; never guess a factory profile. */
    void restore(long now) {
        if (!port.ownsProfile() || now < nextRestore) return;
        nextRestore = now + SETTLE_MS;
        String profile = port.profile();
        if (STOCK.equals(profile)) {
            // Two observations also cover a daemon restart during an in-flight broadcast.
            if (stockSeen) port.forgetProfile();
            stockSeen = true;
        } else if (WIFI.equals(profile)) {
            stockSeen = false;
            port.notifyPathLost();
            port.selectProfile(STOCK);
        } else {
            stockSeen = false;
            // A readable different profile belongs to the OEM/user, not to us.
            if (!profile.isEmpty()) port.forgetProfile();
        }
    }
}
