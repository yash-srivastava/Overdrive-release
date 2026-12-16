package com.overdrive.app.server;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.SystemClock;

import com.overdrive.app.automation.Automations;
import com.overdrive.app.config.ServiceVisit;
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

    /**
     * The app's answer to an entry change: whether it was done, MainActivity's component state now, and why not. A
     * hide that was done may still carry an error: the tasks it could not remove from Recents.
     */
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

    /** MainActivity's component enabled state for [user] as the app itself reports it, -1 when it doesn't answer. */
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

    /**
     * The user a visit acts in (ShellUser.targetUserId): the head unit's current user, the driver's on one whose
     * system user runs headless; -1 when it can't be told (the commands then name no user).
     */
    int targetUser();

    /**
     * A package's enabled state in [user], as PackageManager has it there. IllegalArgumentException: not installed
     * for [user]; any other throw: unreadable (never taken for enabled).
     */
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

    /**
     * What a hidden visit has done with HOME, for the status: {@code {state, stockHome}} as OverDrive Launcher's
     * bundle tells it (state: none, handing, handed, kept, restoring or deferred; stockHome: the head unit's own home
     * has HOME, or null when that can't be told). Null when there is no answer.
     */
    JSONObject launcherHome();

    /**
     * Whether the cluster shows the car's own (true) or still a takeover of OverDrive's (false), for a hidden visit's
     * status; null when that can't be told.
     */
    Boolean clusterStock();

    ServiceModePlatform DEVICE = new Device();

    /** The head unit: the daemon's context, its shell and the unified config. */
    final class Device implements ServiceModePlatform {
        private static final DaemonLogger logger = DaemonLogger.getInstance("ServiceMode");
        /** The app's provider, whose serviceVisit method changes the app's own entry (ServiceVisitEntry). */
        private static final String ENTRY_URI = "content://" + com.overdrive.rails.RailsContract.AUTHORITY;
        /** How `content call` prints the provider's answer. */
        private static final String ANSWER = "Result: Bundle[{";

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

        /** Runs a command with sh, waiting at most [timeoutMs]. */
        interface ShellRunner {
            Shell run(String command, long timeoutMs);
        }

        /**
         * Core's context for a user's packages: only one that really is that user's (core's own, or Android 11's
         * createContextAsUser), else null, and the shell reads them in that user instead.
         */
        interface UserContexts {
            Context forUser(int user);
        }

        private static final long SHELL_TIMEOUT_MS = 8_000L;
        /** The app's provider calls: a cold app start can take longer (LauncherBundle's setHomeEntry waits as long). */
        private static final long PROVIDER_TIMEOUT_MS = 20_000L;

        private final ShellRunner shell;
        private final GlobalReader globals;
        private final UserContexts contexts;

        private Device() {
            this(Device::runShell, HEAD_UNIT_GLOBALS, Device::daemonContextFor);
        }

        /** Tests: this shell (whatever the deadline) and settings provider in place of the head unit's. */
        Device(Function<String, Shell> shell, GlobalReader globals) {
            this((command, timeoutMs) -> shell.apply(command), globals);
        }

        /**
         * Tests: this shell, told each command's deadline, and this settings provider; no package manager for any
         * user, so packages are read through the shell.
         */
        Device(ShellRunner shell, GlobalReader globals) {
            this(shell, globals, user -> null);
        }

        private Device(ShellRunner shell, GlobalReader globals, UserContexts contexts) {
            this.shell = shell;
            this.globals = globals;
            this.contexts = contexts;
        }

        @Override
        public Shell shell(String command) {
            return shell.run(command, SHELL_TIMEOUT_MS);
        }

        private static Shell runShell(String command, long timeoutMs) {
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

                boolean finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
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
            // The app's own answer, from the user its entry changes in: this daemon's context for [user] may fall
            // back to its own user, where the state read would not be the owner's.
            Entry answer = entryAnswer(shell.run(entryCommand(user, "state", 0), PROVIDER_TIMEOUT_MS));
            return answer.ok ? answer.state : -1;
        }

        @Override
        public Entry entry(int user, String action, int state) {
            // Only the app may change its own component: its shell-only provider does it as the app, the way
            // LauncherBundle has the launcher flip its own HOME alias.
            return entryAnswer(shell.run(entryCommand(user, action, state), PROVIDER_TIMEOUT_MS));
        }

        /** The content call for [action] in [user]: show carries the state to restore, hide the visit's keep options. */
        private static String entryCommand(int user, String action, int state) {
            StringBuilder command = new StringBuilder("content call");
            String userFlag = ServiceModeManager.userFlag(user);
            if (!userFlag.isEmpty()) command.append(' ').append(userFlag);
            command.append(" --uri ").append(ENTRY_URI)
                    .append(" --method ").append(ServiceVisit.PROVIDER_METHOD)
                    .append(" --arg ").append(ServiceModeManager.shellQuote(action));
            if ("show".equals(action)) {
                command.append(" --extra ").append(ServiceModeManager.shellQuote("state:i:" + state));
            } else if ("hide".equals(action)) {
                command.append(" --extra ").append(ServiceModeManager.shellQuote("keep:s:" + visitKeep()));
            }
            return command.toString();
        }

        /** The visit's keep options as this daemon applied them, every option present. */
        private static String visitKeep() {
            JSONObject keep = new JSONObject();
            try {
                for (String option : new String[] {
                        ServiceVisit.KEEP_DASHCAM, ServiceVisit.KEEP_CABIN_AUDIO, ServiceVisit.KEEP_ALERTS}) {
                    keep.put(option, ServiceVisit.keeps(option));
                }
            } catch (JSONException impossible) {
                // A boolean under a constant key can't fail.
            }
            return keep.toString();
        }

        /**
         * The app's answer as `content call` prints it: "Result: Bundle[{ok=true, state=2}]". The command exits 0
         * even when the provider can't be reached or answers null, so nothing else counts. A Bundle prints its keys
         * in hash order (ok, error, state): the first "ok=" and the last "state=" are the app's, whatever its error
         * text says. An error beside ok=true comes back too (a hide's tasks left in Recents).
         */
        private static Entry entryAnswer(Shell result) {
            int start = result.out.indexOf(ANSWER);
            if (!result.ok || start < 0) {
                String why = result.out.isEmpty() || result.out.endsWith("Result: null")
                        ? "the app did not answer" : result.out;
                return new Entry(false, -1, why);
            }
            String reply = result.out.substring(start + ANSWER.length());
            int end = reply.lastIndexOf("}]");
            if (end >= 0) reply = reply.substring(0, end);
            int stateKey = reply.lastIndexOf("state=");
            int state = -1;
            if (stateKey >= 0) {
                try {
                    state = Integer.parseInt(reply.substring(stateKey + "state=".length()).trim());
                } catch (NumberFormatException unreadable) {
                    state = -1;
                }
            }
            int error = reply.indexOf("error=");
            int errorEnd = reply.lastIndexOf(", state=");
            String why = error < 0 ? ""
                    : reply.substring(error + "error=".length(), errorEnd > error ? errorEnd : reply.length());
            boolean ok = reply.equals("ok=true") || reply.startsWith("ok=true, ");
            if (ok && state >= 0) return new Entry(true, state, why);
            if (ok) return new Entry(false, -1, "unexpected answer: " + reply);
            return new Entry(false, state, why.isEmpty() ? reply : why);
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
        public int targetUser() {
            return com.overdrive.app.util.ShellUser.targetUserId();
        }

        @Override
        public int packageState(String pkg, int user) {
            Context context = contexts.forUser(user);
            if (context != null) return context.getPackageManager().getApplicationEnabledSetting(pkg);
            return userPackageState(dumpPackage(pkg), pkg, user);
        }

        @Override
        public boolean packageInstalled(String pkg, int user) {
            try {
                Context context = contexts.forUser(user);
                if (context != null) {
                    context.getPackageManager().getApplicationInfo(pkg, 0);
                } else {
                    userPackageState(dumpPackage(pkg), pkg, user);
                }
                return true;
            } catch (PackageManager.NameNotFoundException | IllegalArgumentException error) {
                return false;
            } catch (Throwable error) {
                logger.warn("Could not verify package installation for " + pkg + ": "
                        + error.getMessage());
                return true;
            }
        }

        /** [pkg] as `dumpsys package` prints it (its per-user lines among the rest); throws when that fails. */
        private String dumpPackage(String pkg) {
            Shell dump = shell.run("dumpsys package " + ServiceModeManager.shellQuote(pkg), SHELL_TIMEOUT_MS);
            if (!dump.ok) throw new IllegalStateException("dumpsys package " + pkg + ": " + dump.out);
            return dump.out;
        }

        /**
         * [pkg]'s enabled state in [user] from `dumpsys package` [dump]: its first "User N:" line (the package; a
         * hidden system copy would follow) gives installed= and enabled=. IllegalArgumentException only when the dump
         * says it is not installed for [user] (installed=false) or at all (Unable to find package: [pkg]);
         * IllegalStateException for anything else it can't tell, so the step tries again.
         */
        static int userPackageState(String dump, String pkg, int user) {
            String text = dump == null ? "" : dump;
            java.util.regex.Matcher line = java.util.regex.Pattern
                    .compile("(?m)^\\s*User " + user + ": (.*)$").matcher(text);
            if (!line.find()) {
                if (!text.contains("Package [" + pkg + "]")
                        && text.contains("Unable to find package: " + pkg)) {
                    throw new IllegalArgumentException("Unknown package: " + pkg);
                }
                throw new IllegalStateException("no state for " + pkg + " in user " + user);
            }
            java.util.regex.Matcher installed =
                    java.util.regex.Pattern.compile("\\binstalled=(true|false)\\b").matcher(line.group(1));
            java.util.regex.Matcher enabled =
                    java.util.regex.Pattern.compile("\\benabled=(\\d+)\\b").matcher(line.group(1));
            boolean said = installed.find();
            if (said && "false".equals(installed.group(1))) {
                throw new IllegalArgumentException("Not installed for user " + user + ": " + pkg);
            }
            if (!said || !enabled.find()) {
                throw new IllegalStateException("unreadable state for " + pkg + " in user " + user);
            }
            try {
                return Integer.parseInt(enabled.group(1));
            } catch (NumberFormatException garbled) {
                // (An IllegalArgumentException, which would read as "not installed".)
                throw new IllegalStateException("unreadable state for " + pkg + " in user " + user);
            }
        }

        /**
         * The head unit's: core's own context for its own user (or no user named), and for another user only a
         * context Android really made for it (createContextAsUser, Android 11 on). Below that ShellUser.context falls
         * back to core's own user, whose package states are not that user's: null, and the shell reads them there.
         * Null too while core's context isn't ready: the shell needs none.
         */
        private static Context daemonContextFor(int user) {
            Context own = CameraDaemon.getAppContext();
            if (own == null) return null;
            if (user < 0 || user == android.os.Process.myUid() / 100_000) return own;
            Context forUser = com.overdrive.app.util.ShellUser.context(own, user);
            return forUser != own ? forUser : null;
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

        @Override
        public JSONObject launcherHome() {
            com.overdrive.app.rails.bundle.LauncherBundle.VisitHome home =
                    com.overdrive.app.rails.bundle.LauncherBundle.visitHomeStatus();
            try {
                return new JSONObject()
                        .put("state", home.code)
                        .put("stockHome", home.stockHome == null ? JSONObject.NULL : home.stockHome);
            } catch (JSONException impossible) {
                return null;
            }
        }

        @Override
        public Boolean clusterStock() {
            // OverDrive's takeovers as the public cluster code keeps them: the DiLink 3/4 projection (open, closing or
            // recovering), a DiLink 5 session (active or busy), and the cluster session owners' seam.
            try {
                com.overdrive.app.surveillance.ClusterAdasLifecycle.Source legacy =
                        com.overdrive.app.surveillance.ClusterProjectionController.clusterAdasState();
                if (legacy.active || legacy.busy) return false;
                if (com.overdrive.app.camera.dilink5.ClusterTransport.usesHostedProjectionService()) {
                    com.overdrive.app.surveillance.ClusterAdasLifecycle.Source hosted =
                            com.overdrive.app.launcher.DiLink5ClusterCast.clusterAdasState();
                    if (hosted.active || hosted.busy) return false;
                }
                return !com.overdrive.app.customlayouts.daemon.CustomLayoutsController.ownsCluster();
            } catch (Throwable unknown) {
                return null;
            }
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
