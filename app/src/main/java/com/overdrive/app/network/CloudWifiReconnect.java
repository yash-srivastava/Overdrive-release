package com.overdrive.app.network;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.SystemClock;

import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.daemon.DaemonThreads;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.monitor.BoundedShell;
import com.overdrive.app.util.ScratchRoot;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Shell-daemon owner of the optional native BYD Cloud Wi-Fi recovery path. */
public final class CloudWifiReconnect {
    private static final DaemonLogger LOG = DaemonLogger.getInstance("CloudWifiReconnect");
    private static final String PROFILE = "getprop persist.sys.byd.apn_type";
    private static final String SELECT = "am broadcast --user 0 -a com.byd.action.RADIO_CONFIG"
            + " -p com.android.phone -f 0x01000000 --es opt_name set_default_data --es apn_type ";
    private static ScheduledExecutorService worker;
    private static CloudWifiReconnectPolicy policy;

    private CloudWifiReconnect() {}

    /** Start one worker, independent of the memory monitor and hotspot owner. */
    public static synchronized void start() {
        if (worker != null) return;
        CloudWifiReconnectPolicy controller = new CloudWifiReconnectPolicy(new NativePort());
        policy = controller;
        worker = Executors.newSingleThreadScheduledExecutor(
                DaemonThreads.factory("CloudWifiReconnect", DaemonThreads.Work.CLOUD));
        worker.scheduleWithFixedDelay(() -> {
            try {
                boolean enabled = UnifiedConfigManager.getHotspot().optBoolean("cloudWifiReconnect", false);
                controller.tick(enabled, enabled && validatedWifi(), SystemClock.elapsedRealtime());
            } catch (RuntimeException e) {
                LOG.warn("Recovery check failed: " + e.getClass().getSimpleName());
            }
        }, 0, 5, TimeUnit.SECONDS);
    }

    /** Stop before daemon teardown. A durable marker allows recovery after a forced exit. */
    public static synchronized void stop() {
        if (worker == null) return;
        worker.shutdownNow();
        try {
            if (worker.awaitTermination(1, TimeUnit.SECONDS)) {
                policy.restore(SystemClock.elapsedRealtime());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            LOG.warn("Profile restoration failed: " + e.getClass().getSimpleName());
        } finally {
            worker = null;
            policy = null;
        }
    }

    private static boolean validatedWifi() {
        try {
            Context context = CameraDaemon.getAppContext();
            ConnectivityManager cm = context == null ? null : (ConnectivityManager)
                    context.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network active = cm == null ? null : cm.getActiveNetwork();
            NetworkCapabilities caps = active == null ? null : cm.getNetworkCapabilities(active);
            if (caps != null) {
                return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            }
        } catch (RuntimeException ignored) {
            // Some OEM builds reject ConnectivityManager calls from the shell UID.
        }
        return CloudWifiReconnectPolicy.validatedWifiFromDump(read("dumpsys connectivity"));
    }

    private static String read(String command) {
        BoundedShell.Result result = BoundedShell.run(command, BoundedShell.DEFAULT_DEADLINE_MS);
        return result.ok() ? result.output : "";
    }

    private static final class NativePort implements CloudWifiReconnectPolicy.Port {
        // Existence records that the observed original profile was triple_apn.
        // Keep it outside portable config backups and create it before the OEM write.
        private File marker() {
            return ScratchRoot.file("cloud-wifi-reconnect-triple-apn");
        }

        @Override public boolean ownsProfile() { return marker().isFile(); }

        @Override public boolean rememberProfile() {
            try {
                return ownsProfile() || marker().createNewFile();
            } catch (IOException e) {
                LOG.warn("Cannot save original APN profile; leaving it unchanged");
                return false;
            }
        }

        @Override public void forgetProfile() {
            if (!marker().delete() && ownsProfile()) LOG.warn("Cannot clear APN recovery marker");
        }

        @Override public String profile() { return read(PROFILE); }

        @Override public Boolean apn1Ready() {
            // On the observed OEM profile, the readiness flag reads 1 despite its name.
            String value = read("getprop persist.radio.net.lte.apn1.disable");
            if ("1".equals(value)) return true;
            if ("0".equals(value)) return false;
            return null;
        }

        @Override public Boolean cloudOnline() {
            return CloudWifiReconnectPolicy.parseCloudOnline(read("service call cloudmanager 7"));
        }

        @Override public void selectProfile(String profile) {
            if (!CloudWifiReconnectPolicy.STOCK.equals(profile)
                    && !CloudWifiReconnectPolicy.WIFI.equals(profile)) return;
            BoundedShell.Result result = BoundedShell.run(SELECT + profile, BoundedShell.DEFAULT_DEADLINE_MS);
            LOG.info("Requested APN profile " + profile + "; shell exit=" + result.exitCode);
        }

        @Override public void notifyWifi() { notifyCloud(4); }
        @Override public void notifyPathLost() { notifyCloud(-5); }

        private void notifyCloud(int event) {
            BoundedShell.Result result = BoundedShell.run("service call cloudmanager 1 i32 " + event,
                    BoundedShell.DEFAULT_DEADLINE_MS);
            boolean accepted = result.ok() && "Result: Parcel(NULL)".equals(result.output);
            LOG.info("Cloud path event " + event + "; accepted=" + accepted);
        }
    }
}
