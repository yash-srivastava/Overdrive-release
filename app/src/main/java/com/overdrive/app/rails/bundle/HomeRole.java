package com.overdrive.app.rails.bundle;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.UserHandle;

import com.overdrive.rails.bundle.BundleContract;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Reads and moves the default HOME as the shell user. Android 10+ keeps it as the HOME role, which the shell may
 * assign (it holds MANAGE_ROLE_HOLDERS); {@code cmd package set-home-activity} is the fallback, and the only way on
 * Android 9. Never disables another home: the head unit's own home always stays installed and enabled, so the launcher
 * is never the only HOME.
 */
final class HomeRole {
    static final String ROLE_HOME = "android.app.role.HOME";
    /** The head unit's own launcher on BYD DiLink. */
    static final String BYD_HOME = "com.byd.launcher";
    private static final long ROLE_TIMEOUT_MS = 15_000;

    private HomeRole() {}

    static Intent homeIntent() {
        return new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
    }

    /** The default HOME, or null when Android would ask (no default) or it cannot be read. */
    static ComponentName current(PackageManager pm) {
        try {
            ResolveInfo ri = pm.resolveActivity(homeIntent(), PackageManager.MATCH_DEFAULT_ONLY);
            if (ri == null || ri.activityInfo == null) return null;
            // The chooser (package "android") means there is no default.
            if ("android".equals(ri.activityInfo.packageName)) return null;
            return new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    /**
     * The default HOME of {@code userId} as "package/class", or null when Android would ask or it can't be read. In
     * core's own user, as {@link #current(PackageManager)} reads it. Another user's (the driver's, on a head unit whose
     * system user runs headless, while core runs in user 0) is, from Android 10, that user's HOME role holder: what
     * {@link #set} changes for that user, read as the shell may read it. Below Android 10 there is no role to ask, and
     * core's own user's is the answer, as before.
     */
    static String current(Context context, int userId) {
        if (userId == myUserId() || Build.VERSION.SDK_INT < 29) {
            ComponentName home = current(context.getPackageManager());
            return home == null ? null : home.flattenToString();
        }
        List<String> holders = roleHolders(context, userId);
        if (holders == null || holders.isEmpty()) return null;
        return homeOf(holders.get(0),
                homeComponents(com.overdrive.app.util.ShellUser.context(context, userId).getPackageManager()));
    }

    /**
     * {@code pkg}'s HOME activity, "package/class": the launcher's HOME alias, else the first of {@code homes}
     * ("package/class") in that package, else "package/package" (its class unknown: only whose HOME it is counts).
     */
    static String homeOf(String pkg, Collection<String> homes) {
        if (BundleContract.LAUNCHER_PACKAGE.equals(pkg)) {
            return BundleContract.LAUNCHER_PACKAGE + "/" + BundleContract.LAUNCHER_HOME_ALIAS;
        }
        for (String home : homes) {
            if (home.startsWith(pkg + "/")) return home;
        }
        return pkg + "/" + pkg;
    }

    /** Every HOME activity {@code pm} lists, "package/class"; none when it can't say. */
    private static List<String> homeComponents(PackageManager pm) {
        List<String> out = new ArrayList<>();
        try {
            for (ResolveInfo ri : pm.queryIntentActivities(homeIntent(), PackageManager.MATCH_DEFAULT_ONLY)) {
                if (ri.activityInfo != null) out.add(ri.activityInfo.packageName + "/" + ri.activityInfo.name);
            }
        } catch (RuntimeException unavailable) {
            // None known: the package alone.
        }
        return out;
    }

    /** Core's own user: it runs as the shell, in user 0. */
    private static int myUserId() {
        return android.os.Process.myUid() / 100_000;
    }

    /**
     * Enabled HOME activities other than the launcher and boot-time fallbacks (negative priority, such as Settings'
     * FallbackHome), best first: {@code preferred} (the home the launcher replaced), BYD's own, system apps, others.
     */
    static List<ComponentName> stockHomes(PackageManager pm, ComponentName preferred) {
        List<ResolveInfo> all;
        try {
            all = pm.queryIntentActivities(homeIntent(), PackageManager.MATCH_DEFAULT_ONLY);
        } catch (RuntimeException unavailable) {
            all = new ArrayList<>();
        }
        List<ResolveInfo> keep = new ArrayList<>();
        for (ResolveInfo ri : all) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (BundleContract.LAUNCHER_PACKAGE.equals(pkg) || "android".equals(pkg) || ri.priority < 0) continue;
            keep.add(ri);
        }
        keep.sort((a, b) -> Integer.compare(rank(b, preferred), rank(a, preferred)));
        List<ComponentName> out = new ArrayList<>();
        for (ResolveInfo ri : keep) out.add(new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name));
        return out;
    }

    private static int rank(ResolveInfo ri, ComponentName preferred) {
        String pkg = ri.activityInfo.packageName;
        int r = 0;
        if (preferred != null && preferred.getPackageName().equals(pkg)) r += 1_000_000;
        if (BYD_HOME.equals(pkg)) r += 100_000;
        ApplicationInfo ai = ri.activityInfo.applicationInfo;
        if (ai != null && (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0) r += 10_000;
        return r + Math.max(-9_999, Math.min(9_999, ri.priority));
    }

    /**
     * Makes {@code target} the default HOME for {@code userId}. Returns how; throws with the reasons when neither way
     * worked. The caller verifies with {@link #current}, since the role controller applies it asynchronously.
     */
    static String set(Context context, int userId, ComponentName target) throws Exception {
        StringBuilder why = new StringBuilder();
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                Boolean ok = addRoleHolder(context, target.getPackageName(), userId);
                if (Boolean.TRUE.equals(ok)) return "role";
                why.append("role: ").append(ok == null ? "no answer" : "refused");
            } catch (Throwable t) {
                Throwable c = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null
                        ? t.getCause() : t;
                why.append("role: ").append(c.getClass().getSimpleName()).append(": ").append(c.getMessage());
            }
        }
        ShellCmd.Result r = ShellCmd.run(20_000, "/system/bin/cmd", "package", "set-home-activity",
                "--user", String.valueOf(userId), target.flattenToString());
        if (r.ok() && r.out.contains("Success")) return "set-home-activity";
        if (why.length() > 0) why.append("; ");
        why.append("set-home-activity: ").append(r.brief());
        throw new IllegalStateException(why.toString());
    }

    /** RoleManager.addRoleHolderAsUser (a system API): true when the role controller took it. */
    private static Boolean addRoleHolder(Context context, String pkg, int userId) throws Exception {
        Object roles = context.getSystemService("role");
        if (roles == null) throw new IllegalStateException("no role service");
        Method add = roles.getClass().getMethod("addRoleHolderAsUser", String.class, String.class, int.class,
                UserHandle.class, java.util.concurrent.Executor.class, Consumer.class);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Boolean> result = new AtomicReference<>();
        Consumer<Boolean> callback = ok -> {
            result.set(ok);
            done.countDown();
        };
        add.invoke(roles, ROLE_HOME, pkg, 0, userHandle(userId), (java.util.concurrent.Executor) Runnable::run,
                callback);
        done.await(ROLE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        return result.get();
    }

    /** The HOME role's holders, for the journal; null when the platform has no roles or will not say. */
    @SuppressWarnings("unchecked")
    static List<String> roleHolders(Context context, int userId) {
        if (Build.VERSION.SDK_INT < 29) return null;
        try {
            Object roles = context.getSystemService("role");
            if (roles == null) return null;
            Method get = roles.getClass().getMethod("getRoleHoldersAsUser", String.class, UserHandle.class);
            return (List<String>) get.invoke(roles, ROLE_HOME, userHandle(userId));
        } catch (Throwable unavailable) {
            return null;
        }
    }

    /** UserHandle.of, a system API. */
    static UserHandle userHandle(int userId) throws Exception {
        return (UserHandle) UserHandle.class.getMethod("of", int.class).invoke(null, userId);
    }
}
