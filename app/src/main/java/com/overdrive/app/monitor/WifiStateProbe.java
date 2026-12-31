package com.overdrive.app.monitor;

/**
 * #1860: the head unit's Wi-Fi state as a short log token, for door-lock and BYD Cloud command
 * lines. On the Seal D50F the car ignores the remote-key unlock frame, and BYD's cloud sees the
 * car offline (6002), while the head unit's Wi-Fi is on. Field logs need that state next to each
 * attempt instead of the owner reconstructing it. Never includes the SSID; never throws.
 */
public final class WifiStateProbe {
    private static final long SHELL_DEADLINE_MS = 1500L;

    /** Created on the first async read only. One thread, idle after 30 s; past four queued reads, lines drop. */
    private static final class Async {
        static final java.util.concurrent.ThreadPoolExecutor POOL = new java.util.concurrent.ThreadPoolExecutor(
                0, 1, 30L, java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(4),
                com.overdrive.app.daemon.DaemonThreads.factory("wifi-state-log",
                        com.overdrive.app.daemon.DaemonThreads.Work.TELEMETRY),
                new java.util.concurrent.ThreadPoolExecutor.DiscardPolicy());
    }

    private WifiStateProbe() {}

    /** {@code wifi=connected}, {@code wifi=on_not_connected}, {@code wifi=off} or {@code wifi=unknown}. */
    public static String describe() {
        try {
            NetworkMonitor.getNetworkInfo(); // refreshes a cache older than 10 s
            return token("wifi".equals(NetworkMonitor.getNetworkType()), readWifiOn());
        } catch (Throwable t) {
            return "wifi=unknown";
        }
    }

    /** Whether wlan0 is up with an IPv4 address. No shell read, so a door command can wait for it. Never throws. */
    public static boolean connected() {
        try {
            java.net.NetworkInterface wlan = java.net.NetworkInterface.getByName("wlan0");
            if (wlan == null || !wlan.isUp()) return false;
            for (java.net.InetAddress address : java.util.Collections.list(wlan.getInetAddresses())) {
                if (address instanceof java.net.Inet4Address) return true;
            }
        } catch (Throwable ignored) {
            // Not on Wi-Fi as far as this process can tell.
        }
        return false;
    }

    /** {@link #describe()} on a background thread, so a log line never holds up its caller. */
    public static void describeAsync(java.util.function.Consumer<String> sink) {
        describeAsync(WifiStateProbe::describe, sink);
    }

    static void describeAsync(java.util.function.Supplier<String> probe, java.util.function.Consumer<String> sink) {
        Async.POOL.execute(() -> {
            String token;
            try {
                token = probe.get();
            } catch (Throwable t) {
                token = "wifi=unknown";
            }
            try {
                sink.accept(token);
            } catch (Throwable ignored) {
                // A log line only.
            }
        });
    }

    static String token(boolean connected, Boolean on) {
        if (connected) return "wifi=connected";
        if (on == null) return "wifi=unknown";
        return on ? "wifi=on_not_connected" : "wifi=off";
    }

    /** settings global wifi_on: 1/2 on, 0 off; null when it can't be read. */
    public static Boolean readWifiOn() {
        BoundedShell.Result result = BoundedShell.run("settings get global wifi_on", SHELL_DEADLINE_MS);
        if (result == null || !result.ok() || result.output == null) return null;
        return parseWifiOn(result.output);
    }

    static Boolean parseWifiOn(String output) {
        String value = output == null ? "" : output.trim();
        if ("1".equals(value) || "2".equals(value)) return Boolean.TRUE;
        if ("0".equals(value)) return Boolean.FALSE;
        return null;
    }
}
