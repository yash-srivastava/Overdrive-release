package com.overdrive.app.rails.bundle;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.SystemClock;

import com.overdrive.app.util.OptSwitch;
import com.overdrive.rails.bundle.BundleContract;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Properties;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * coldstart: the launcher (and core) compiled ahead of time on the head unit, so a cold start runs compiled code instead
 * of interpreting and JIT-compiling the same start-up path every time.
 *
 * <p>Android compiles an app's hot code in its idle maintenance job (charging, screen off, the device idle), which a
 * head unit rarely reaches, and a debug build not even at install. So the bundle thread asks for it:
 * <ul>
 *   <li><b>After each launcher install or update</b> (and when it is turned on): the launcher's androidx profile
 *   installer writes its baseline profile (the start-up path, carried in the APK) into ART's profile, then
 *   {@code cmd package compile -m speed-profile -f} compiles it with what the JIT recorded; with no profile,
 *   {@code -m speed} compiles everything.</li>
 *   <li><b>Once per boot</b>, {@value #START_DELAY_MS} ms after the daemon's first start: {@code -m speed-profile}
 *   without {@code -f}, which compiles only when the launcher's profile grew (what the idle job would have done).</li>
 *   <li><b>Core</b> ({@code debug.od.opt.core_aot}): the same once-per-boot refresh for its own APK, and after each of
 *   its updates.</li>
 * </ul>
 * dex2oat runs in installd at background priority. Check for driving before each step and defer the remaining
 * work by {@value #DRIVING_WAIT_MS} ms if needed. A compile already in progress runs to completion.
 * A debuggable build is compiled only as far as Android allows.
 * {@code setprop debug.od.opt.launcher_aot 0} turns all of it off. Bundle thread only.
 */
final class LauncherAot {
    static final String CORE = "com.overdrive.app";
    /** After the daemon's start: the boot's own rush is over. */
    static final long START_DELAY_MS = 90_000;
    static final long DRIVING_WAIT_MS = 2 * 60_000;
    private static final long PROFILE_TIMEOUT_MS = 60_000;
    private static final long COMPILE_TIMEOUT_MS = 10 * 60_000;

    static final String PROFILE_ACTION = "androidx.profileinstaller.action.INSTALL_PROFILE";
    static final String PROFILE_RECEIVER = "androidx.profileinstaller.ProfileInstallReceiver";

    /** What one package needs now. */
    static final int NONE = 0;
    /** Something is due, but the car is driven: look again later. */
    static final int WAIT = 1;
    /** A new install: the profile, then a forced compile. */
    static final int FULL = 2;
    /** The boot's look: compile only if the profile grew. */
    static final int REFRESH = 3;

    private static final Pattern RESULT = Pattern.compile("Broadcast completed: result=(-?\\d+)");

    private final BundleJournal journal;
    private final File stateFile;
    private final Properties state = new Properties();
    /** The boot's refresh is still owed (the daemon's first start in this boot). */
    private boolean launcherRefreshDue;
    private boolean coreRefreshDue;

    LauncherAot(BundleJournal journal, boolean newBoot) {
        this.journal = journal;
        this.stateFile = new File(journal.dir(), "aot.properties");
        this.launcherRefreshDue = newBoot;
        this.coreRefreshDue = newBoot;
        try (FileInputStream in = new FileInputStream(stateFile)) {
            state.load(in);
        } catch (Throwable ignored) {
            // nothing compiled yet
        }
    }

    // ── pure ─────────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * What a package needs: [installKey] says which install it is (null: not installed), [compiledKey] the install
     * last compiled here; [enabled] a package that is off never runs; [refreshDue] the boot's look is owed.
     */
    static int plan(String installKey, boolean enabled, String compiledKey, boolean refreshDue, BooleanSupplier driving) {
        if (installKey == null || !enabled) return NONE;
        boolean fresh = !installKey.equals(compiledKey);
        if (!fresh && !refreshDue) return NONE;
        if (driving.getAsBoolean()) return WAIT;
        return fresh ? FULL : REFRESH;
    }

    /** The profile installer's result code in {@code am broadcast}'s output, or -1 when there is none. */
    static int profileResult(String amOutput) {
        if (amOutput == null) return -1;
        Matcher m = RESULT.matcher(amOutput);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    /** androidx.profileinstaller: 1 installed, 2 already installed; anything else left no baseline profile. */
    static boolean profileReady(int result) {
        return result == 1 || result == 2;
    }

    /** The filter for a full compile: the profile's start-up path, else everything. */
    static String filter(boolean profile) {
        return profile ? "speed-profile" : "speed";
    }

    /** One install of a package: its update time, version and APK path (a reinstall of the same version differs). */
    static String installKey(long lastUpdateTime, long versionCode, String apk) {
        return lastUpdateTime + ":" + versionCode + ":" + (apk == null ? "" : apk);
    }

    // ── on the head unit ─────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Compiles what is due for the launcher, then core. Returns how long to wait before looking again (the car is
     * driven), or 0 when nothing more is owed now.
     */
    long run(Context ctx, String why, BooleanSupplier driving, int user) {
        if (!OptSwitch.on(OptSwitch.LAUNCHER_AOT)) return 0;
        PackageManager pm = ctx.getPackageManager();
        String launcherKey = key(pm, BundleContract.LAUNCHER_PACKAGE);
        int p = plan(launcherKey, enabled(pm, BundleContract.LAUNCHER_PACKAGE),
                state.getProperty("launcher"), launcherRefreshDue, driving);
        if (p == WAIT) return waitForPark(why);
        if (p != NONE) {
            boolean full = p == FULL;
            String selected = launcherFilter(full, () -> installProfile(user), driving);
            if (selected == null) return waitForPark(why);
            if (compile(BundleContract.LAUNCHER_PACKAGE, selected, full, why)) {
                state.setProperty("launcher", launcherKey);
            }
            launcherRefreshDue = false;
            save();
        } else if (launcherKey != null) {
            launcherRefreshDue = false;
        }
        if (OptSwitch.on(OptSwitch.CORE_AOT)) {
            String coreKey = key(pm, CORE);
            int c = plan(coreKey, true, state.getProperty("core"), coreRefreshDue, driving);
            if (c == WAIT) return waitForPark(why);
            if (c != NONE) {
                // never forced: core's own profile is what the JIT recorded, compiled once it holds something new
                if (compile(CORE, "speed-profile", false, why)) state.setProperty("core", coreKey);
                coreRefreshDue = false;
                save();
            }
        }
        return 0;
    }

    private long waitForPark(String why) {
        journal.write("aot-waits", "the car is driven; compiling in " + DRIVING_WAIT_MS / 1000 + " s (" + why + ")");
        return DRIVING_WAIT_MS;
    }

    /** A profile broadcast can outlast the parked interval. A null filter leaves the install due. */
    static String launcherFilter(boolean full, Supplier<String> installProfile, BooleanSupplier driving) {
        if (!full) return "speed-profile";
        String selected = installProfile.get();
        return driving.getAsBoolean() ? null : selected;
    }

    private String installProfile(int user) {
        long t0 = SystemClock.elapsedRealtime();
        ShellCmd.Result r = ShellCmd.run(PROFILE_TIMEOUT_MS, "/system/bin/am", "broadcast", "--user", "" + user,
                "-a", PROFILE_ACTION, "-n", BundleContract.LAUNCHER_PACKAGE + "/" + PROFILE_RECEIVER);
        int code = profileResult(r.out);
        boolean profile = profileReady(code);
        journal.write("aot-profile", (profile ? "the baseline profile is in" : "no baseline profile")
                + " (result " + code + ", " + (SystemClock.elapsedRealtime() - t0) + " ms)");
        return filter(profile);
    }

    private boolean compile(String pkg, String filter, boolean force, String why) {
        long t0 = SystemClock.elapsedRealtime();
        ShellCmd.Result r = force
                ? ShellCmd.run(COMPILE_TIMEOUT_MS, "/system/bin/cmd", "package", "compile", "-m", filter, "-f", pkg)
                : ShellCmd.run(COMPILE_TIMEOUT_MS, "/system/bin/cmd", "package", "compile", "-m", filter, pkg);
        boolean ok = r.ok() && r.out.contains("Success");
        journal.write(ok ? "aot-compiled" : "aot-failed", pkg + " " + filter + (force ? " (forced)" : "") + " in "
                + (SystemClock.elapsedRealtime() - t0) + " ms (" + why + "): " + r.brief());
        return ok;
    }

    @SuppressWarnings("deprecation")
    private static String key(PackageManager pm, String pkg) {
        try {
            PackageInfo pi = pm.getPackageInfo(pkg, 0);
            return installKey(pi.lastUpdateTime, pi.getLongVersionCode(),
                    pi.applicationInfo != null ? pi.applicationInfo.sourceDir : null);
        } catch (PackageManager.NameNotFoundException | RuntimeException missing) {
            return null;
        }
    }

    private static boolean enabled(PackageManager pm, String pkg) {
        try {
            return pm.getApplicationInfo(pkg, 0).enabled;
        } catch (PackageManager.NameNotFoundException | RuntimeException missing) {
            return false;
        }
    }

    private void save() {
        try (FileOutputStream out = new FileOutputStream(stateFile)) {
            state.store(out, "coldstart: the installs compiled ahead of time");
        } catch (Throwable ignored) {
            // compiled again at the next look
        }
    }
}
