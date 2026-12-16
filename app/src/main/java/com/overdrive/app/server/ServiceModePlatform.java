package com.overdrive.app.server;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.SystemClock;

import com.overdrive.app.automation.Automations;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.launcher.AppLauncher;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.rails.bar.BarSystem;
import com.overdrive.app.util.ScratchRoot;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Everything ServiceModeManager does outside itself: shell commands, a global setting, OverDrive's own launcher
 * entry, package states, its saved config sections, the clocks, and the live features a pause reaches.
 * {@link #DEVICE} is the head unit; JVM tests install a fake through ServiceModeManager.platformForTest.
 */
interface ServiceModePlatform {

    /** A finished shell command. */
    final class Shell {
        final boolean ok;
        final String out;

        Shell(boolean ok, String out) {
            this.ok = ok;
            this.out = out == null ? "" : out.trim();
        }
    }

    /** The app's answer to an entry change: whether it was done, MainActivity's component state now, and why not. */
    final class Entry {
        final boolean ok;
        final int state;
        final String error;

        Entry(boolean ok, int state, String error) {
            this.ok = ok;
            this.state = state;
            this.error = error == null ? "" : error;
        }
    }

    /** Runs [command] with sh as this daemon (8 s at most). */
    Shell shell(String command);

    /** A global setting's value, null only when it is unset. Throws when it can't be read. */
    String getGlobal(String name) throws Exception;

    boolean putGlobal(String name, String value);

    boolean deleteGlobal(String name);

    /** MainActivity's component enabled state for [user], -1 when it can't be read. */
    int entryState(int user);

    /**
     * Asks the app to change its own entry (the shell may not): "hide" turns MainActivity off, "show" sets it to
     * [state].
     */
    Entry entry(int user, String action, int state);

    /** Wall clock, ms. */
    long now();

    /** Monotonic clock since boot, ms. */
    long elapsedRealtime();

    /** The platform boot counter, -1 when unreadable. */
    long bootCount();

    /** The head unit's Android API level. */
    int sdkInt();

    /** Throws a LocalizedFailure until the daemon's package context is ready. */
    void requireContext(int user);

    /** A package's enabled state, as PackageManager reports it (IllegalArgumentException: not installed). */
    int packageState(String pkg, int user) throws Exception;

    /** Whether [pkg] is installed for [user]; true when that can't be told. */
    boolean packageInstalled(String pkg, int user);

    /** The third-party launchable apps Service Mode may hide. */
    JSONArray launchableApps();

    /** Whether [pkg] is still a third-party launchable app Service Mode may hide. */
    boolean isLaunchable(String pkg);

    boolean exists(String path);

    /** A copy of the saved config section [name], or null when there is none. */
    JSONObject readSection(String name) throws JSONException;

    /** Replaces the saved config section [name]; false when it could not be saved. */
    boolean writeSection(String name, JSONObject value);

    /** The live service of [feature] (proximity, roadsense, widgets) follows its pause changing. */
    void featurePauseChanged(String feature);

    /** Automations' runtime Service Mode gate. */
    void setAutomationsPaused(boolean paused);

    ServiceModePlatform DEVICE = new Device();

    /** The head unit: the daemon's context, its shell and the unified config. */
    final class Device implements ServiceModePlatform {
        private static final DaemonLogger logger = DaemonLogger.getInstance("ServiceMode");
        private static final String APP_PACKAGE = "com.overdrive.app";
        private static final String MAIN_ACTIVITY = "com.overdrive.app.ui.MainActivity";

        /** A global setting from the settings provider: null when it is unset; throws when it can't be read. */
        interface GlobalReader {
            String get(String name) throws Exception;
        }

        /**
         * The head unit's reader: SettingsProvider's external access as the shell. This daemon's own ContentResolver
         * can't reach SettingsProvider, and Settings.Global.getString would answer null (unset) for a failed call;
         * this answers null only for an unset value and throws when the provider can't be reached.
         */
        static final GlobalReader HEAD_UNIT_GLOBALS = BarSystem::globalGet;

        private final Function<String, Shell> shell;
        private final GlobalReader globals;

        private Device() {
            this(Device::runShell, HEAD_UNIT_GLOBALS);
        }

        /** Tests: this shell and settings provider in place of the head unit's. */
        Device(Function<String, Shell> shell, GlobalReader globals) {
            this.shell = shell;
            this.globals = globals;
        }

        @Override
        public Shell shell(String command) {
            return shell.apply(command);
        }

        private static Shell runShell(String command) {
            Process process = null;
            InputStream input = null;
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            Thread reader = null;
            try {
                process = new ProcessBuilder("sh", "-c", ScratchRoot.remap(command))
                        .redirectErrorStream(true)
                        .start();
                input = process.getInputStream();
                final InputStream stream = input;
                final ByteArrayOutputStream capture = output;
                reader = new Thread(() -> {
                    byte[] buffer = new byte[1024];
                    int count;
                    try {
                        while ((count = stream.read(buffer)) != -1) {
                            synchronized (capture) {
                                capture.write(buffer, 0, count);
                            }
                        }
                    } catch (Throwable ignored) { }
                }, "ServiceModeShellOutput");
                reader.setDaemon(true);
                reader.start();

                boolean finished = process.waitFor(8L, TimeUnit.SECONDS);
                if (!finished) {
                    process.destroyForcibly();
                    return new Shell(false, Messages.get("service_mode.command_timed_out"));
                }
                if (reader != null) reader.join(500L);
                String text = output.toString("UTF-8");
                return new Shell(process.exitValue() == 0, text);
            } catch (Throwable error) {
                return new Shell(false, error.getMessage());
            } finally {
                try { if (input != null) input.close(); } catch (Throwable ignored) { }
                try { if (process != null) process.destroy(); } catch (Throwable ignored) { }
            }
        }

        @Override
        public String getGlobal(String name) throws Exception {
            // From SettingsProvider, never parsed out of a command's output (where a stray stderr line would be
            // taken for the value), and never null for a failure: End must not delete a value that was set.
            return globals.get(name);
        }

        /** Writes go through the settings command; only its exit code counts, whatever it prints. */
        @Override
        public boolean putGlobal(String name, String value) {
            return shell("settings put global " + name + " " + ServiceModeManager.shellQuote(value)).ok;
        }

        @Override
        public boolean deleteGlobal(String name) {
            return shell("settings delete global " + name).ok;
        }

        @Override
        public int entryState(int user) {
            try {
                return context(user).getPackageManager().getComponentEnabledSetting(
                        new ComponentName(APP_PACKAGE, MAIN_ACTIVITY));
            } catch (Throwable unreadable) {
                return -1;
            }
        }

        @Override
        public Entry entry(int user, String action, int state) {
            // Only the app may change its own component; until its provider method answers, nothing is changed.
            return new Entry(false, entryState(user), "the app's entry switch is not available");
        }

        @Override
        public long now() {
            return System.currentTimeMillis();
        }

        @Override
        public long elapsedRealtime() {
            return SystemClock.elapsedRealtime();
        }

        @Override
        public long bootCount() {
            try {
                Context context = context(com.overdrive.app.util.ShellUser.targetUserId());
                return android.provider.Settings.Global.getInt(
                        context.getContentResolver(),
                        android.provider.Settings.Global.BOOT_COUNT,
                        -1);
            } catch (Throwable ignored) {
                return -1L;
            }
        }

        @Override
        public int sdkInt() {
            return android.os.Build.VERSION.SDK_INT;
        }

        @Override
        public void requireContext(int user) {
            context(user);
        }

        @Override
        public int packageState(String pkg, int user) {
            return context(user).getPackageManager().getApplicationEnabledSetting(pkg);
        }

        @Override
        public boolean packageInstalled(String pkg, int user) {
            try {
                context(user).getPackageManager().getApplicationInfo(pkg, 0);
                return true;
            } catch (PackageManager.NameNotFoundException error) {
                return false;
            } catch (Throwable error) {
                logger.warn("Could not verify package installation for " + pkg + ": "
                        + error.getMessage());
                return true;
            }
        }

        @Override
        public JSONArray launchableApps() {
            return AppLauncher.listUserLaunchableApps();
        }

        @Override
        public boolean isLaunchable(String pkg) {
            return AppLauncher.isUserLaunchableApp(pkg);
        }

        @Override
        public boolean exists(String path) {
            return new java.io.File(path).exists();
        }

        @Override
        public JSONObject readSection(String name) throws JSONException {
            JSONObject section = UnifiedConfigManager.loadConfig().optJSONObject(name);
            return section == null ? null : new JSONObject(section.toString());
        }

        @Override
        public boolean writeSection(String name, JSONObject value) {
            return UnifiedConfigManager.replaceSection(name, value);
        }

        @Override
        public void featurePauseChanged(String feature) {
            if ("proximity".equals(feature)) {
                if (CameraDaemon.getAppContext() != null) RemoteAccessApiHandler.onServiceModeChanged();
            } else if ("roadsense".equals(feature)) {
                com.overdrive.app.roadsense.RoadSenseController controller = CameraDaemon.getRoadSense();
                if (controller != null) controller.onServiceModeChanged();
            } else if ("widgets".equals(feature)) {
                if (CameraDaemon.getAppContext() != null) {
                    Thread sync = new Thread(GlassWidgetsApiHandler::sync, "service-mode-widgets");
                    sync.setDaemon(true);
                    sync.start();
                }
            }
        }

        @Override
        public void setAutomationsPaused(boolean paused) {
            Automations.setServiceModeDisabled(paused);
        }

        private static Context context(int user) {
            Context context = com.overdrive.app.util.ShellUser.context(CameraDaemon.getAppContext(), user);
            if (context == null) {
                throw new ServiceModeManager.LocalizedFailure("service_mode.context_not_ready");
            }
            return context;
        }
    }
}
