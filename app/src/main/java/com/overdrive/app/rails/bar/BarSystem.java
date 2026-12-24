package com.overdrive.app.rails.bar;

import android.graphics.Rect;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;

import androidx.annotation.Nullable;

import java.io.FileDescriptor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * The privileged platform calls the bar needs, in process and as the shell UID: global settings through
 * SettingsProvider's external access (the daemon's own ContentResolver is not attached to the activity manager), the
 * display's overscan and stable insets through the window manager, key injection through the input manager, and
 * external provider references through the activity manager. Every method is bounded and throws only checked failures
 * the caller logs; nothing here spawns a process. {@link #globalGet} is also how Service Mode reads a global setting.
 */
public final class BarSystem {
    static final String POLICY_CONTROL = "policy_control";
    private static final String SETTINGS_AUTHORITY = "settings";
    private static final String SHELL_PACKAGE = "com.android.shell";
    private static final String TAG = "OverDriveBar";

    private BarSystem() {}

    // getMethods() copies every public method into new objects on each call (hundreds on the activity manager), and
    // the bar reads a global setting every few seconds through three of these lookups. A class's table does not change.
    private static final java.util.concurrent.ConcurrentHashMap<Class<?>, Method[]> METHODS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Class<?>, java.lang.reflect.Field> PROVIDER_FIELDS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile Method activityManagerGetService;
    private static volatile Method activityManagerGetCurrentUser;

    /** {@code c.getMethods()}, the same array (same order) every time. */
    static Method[] methodsOf(Class<?> c) {
        Method[] methods = METHODS.get(c);
        if (methods == null) {
            methods = c.getMethods();
            Method[] raced = METHODS.putIfAbsent(c, methods);
            if (raced != null) methods = raced;
        }
        return methods;
    }

    private static Object providerOf(Object holder) throws Exception {
        Class<?> c = holder.getClass();
        java.lang.reflect.Field field = PROVIDER_FIELDS.get(c);
        if (field == null) {
            field = c.getField("provider");
            PROVIDER_FIELDS.putIfAbsent(c, field);
        }
        return field.get(holder);
    }

    // ── Global settings ──────────────────────────────────────────────────────────────────────────────────────────

    /** A global setting, or null when unset. Throws when SettingsProvider can't be reached. */
    @Nullable
    public static String globalGet(String name) throws Exception {
        Bundle reply = settingsCall("GET_global", name, null);
        if (reply == null) return null;
        Object v = reply.get("value");
        return v != null ? String.valueOf(v) : null;
    }

    /**
     * One global setting read again and again: it keeps the provider, so each read is a single call. (SettingsProvider lives
     * in the system server; the reference goes with this process.)
     */
    public static final class GlobalReader {
        private final String name;
        private final IBinder token = new Binder();
        private Object holder;

        public GlobalReader(String name) {
            this.name = name;
        }

        /** The setting, or null when unset. Throws when SettingsProvider can't be reached. */
        @Nullable
        public synchronized String read() throws Exception {
            int user = Math.max(0, currentUser());
            if (holder == null) holder = providerAcquire(SETTINGS_AUTHORITY, user, token, TAG);
            if (holder == null) throw new IllegalStateException("SettingsProvider unavailable");
            try {
                Bundle args = new Bundle();
                args.putInt("_user", user);
                Bundle reply = providerCall(holder, SETTINGS_AUTHORITY, "GET_global", name, args);
                Object v = reply != null ? reply.get("value") : null;
                return v != null ? String.valueOf(v) : null;
            } catch (Exception e) {
                holder = null;
                providerRelease(SETTINGS_AUTHORITY, token, user);
                throw e;
            }
        }
    }

    /** Writes a global setting; null deletes it. */
    static void globalPut(String name, @Nullable String value) throws Exception {
        if (value == null) {
            settingsCall("DELETE_global", name, null);
        } else {
            Bundle extras = new Bundle();
            extras.putString("value", value);
            settingsCall("PUT_global", name, extras);
        }
    }

    private static Bundle settingsCall(String method, String name, @Nullable Bundle extras) throws Exception {
        Bundle args = extras != null ? extras : new Bundle();
        int user = currentUser();
        args.putInt("_user", user < 0 ? 0 : user);
        IBinder token = new Binder();
        Object holder = providerAcquire(SETTINGS_AUTHORITY, user < 0 ? 0 : user, token, TAG);
        if (holder == null) throw new IllegalStateException("SettingsProvider unavailable");
        try {
            return providerCall(holder, SETTINGS_AUTHORITY, method, name, args);
        } finally {
            providerRelease(SETTINGS_AUTHORITY, token, user < 0 ? 0 : user);
        }
    }

    // ── External provider references ─────────────────────────────────────────────────────────────────────────────

    /**
     * {@code IActivityManager.getContentProviderExternal}: the provider's holder, starting its process when needed. The
     * reference lasts until {@link #providerRelease} or until {@code token}'s process dies, and holds the provider's
     * process at foreground priority meanwhile. Null when the provider does not exist (or its app is disabled).
     */
    @Nullable
    static Object providerAcquire(String authority, int userId, IBinder token, String tag) throws Exception {
        bypassHiddenApi();
        Object am = activityManager();
        for (Method m : methodsOf(am.getClass())) {
            if (!"getContentProviderExternal".equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 4 && p[0] == String.class && p[1] == int.class && IBinder.class.isAssignableFrom(p[2])
                    && p[3] == String.class) {
                return m.invoke(am, authority, userId, token, tag);
            }
            if (p.length == 3 && p[0] == String.class && p[1] == int.class && IBinder.class.isAssignableFrom(p[2])) {
                return m.invoke(am, authority, userId, token);
            }
        }
        throw new NoSuchMethodException("getContentProviderExternal");
    }

    /** The holder's provider binder (IContentProvider), or null. */
    @Nullable
    static IBinder providerBinder(Object holder) {
        try {
            Object provider = holder.getClass().getField("provider").get(holder);
            if (provider == null) return null;
            Object b = provider.getClass().getMethod("asBinder").invoke(provider);
            return b instanceof IBinder ? (IBinder) b : null;
        } catch (Throwable t) {
            return null;
        }
    }

    static void providerRelease(String authority, IBinder token, int userId) {
        try {
            Object am = activityManager();
            for (Method m : methodsOf(am.getClass())) {
                if ("removeContentProviderExternalAsUser".equals(m.getName()) && m.getParameterTypes().length == 3) {
                    m.invoke(am, authority, token, userId);
                    return;
                }
            }
            for (Method m : methodsOf(am.getClass())) {
                if ("removeContentProviderExternal".equals(m.getName()) && m.getParameterTypes().length == 2) {
                    m.invoke(am, authority, token);
                    return;
                }
            }
        } catch (Throwable ignored) {
            // The reference goes with this process anyway.
        }
    }

    private static Bundle providerCall(Object holder, String authority, String method, String arg, Bundle extras)
            throws Exception {
        Object provider = providerOf(holder);
        if (provider == null) throw new IllegalStateException("provider " + authority + " has no binder");
        Method q = null, r = null, s = null;
        for (Method m : methodsOf(provider.getClass())) {
            if (!"call".equals(m.getName())) continue;
            Class<?>[] t = m.getParameterTypes();
            if (t.length == 5 && t[0] == String.class && t[1] == String.class && t[2] == String.class
                    && t[3] == String.class && t[4] == Bundle.class) {
                q = m; // Android 10: (callingPkg, authority, method, arg, extras)
            } else if (t.length == 6 && t[0] == String.class && t[5] == Bundle.class) {
                r = m; // Android 11: (callingPkg, attributionTag, authority, method, arg, extras)
            } else if (t.length == 5 && t[4] == Bundle.class
                    && "android.content.AttributionSource".equals(t[0].getName())) {
                s = m; // Android 12+
            }
        }
        Object result;
        if (s != null && Build.VERSION.SDK_INT >= 31) {
            Object attribution = new android.content.AttributionSource.Builder(Process.myUid())
                    .setPackageName(SHELL_PACKAGE).build();
            result = s.invoke(provider, attribution, authority, method, arg, extras);
        } else if (r != null) {
            result = r.invoke(provider, SHELL_PACKAGE, null, authority, method, arg, extras);
        } else if (q != null) {
            result = q.invoke(provider, SHELL_PACKAGE, authority, method, arg, extras);
        } else {
            throw new NoSuchMethodException("IContentProvider.call");
        }
        return result instanceof Bundle ? (Bundle) result : null;
    }

    // ── Window manager: overscan and insets ──────────────────────────────────────────────────────────────────────

    private static volatile Object windowManager;

    /** A system service's binder, looked up afresh (never cached), or null. */
    @Nullable
    static IBinder serviceBinder(String name) {
        try {
            bypassHiddenApi();
            Object b = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, name);
            return b instanceof IBinder ? (IBinder) b : null;
        } catch (Throwable t) {
            return null;
        }
    }

    static Object windowManager() throws Exception {
        Object wm = windowManager;
        if (wm != null) return wm;
        bypassHiddenApi();
        IBinder b = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                .invoke(null, "window");
        if (b == null) throw new IllegalStateException("no window service");
        wm = Class.forName("android.view.IWindowManager$Stub").getMethod("asInterface", IBinder.class).invoke(null, b);
        windowManager = wm;
        return wm;
    }

    /** {@code IWindowManager.setOverscan} (Android 10 and earlier; persisted by the window manager). */
    static void setOverscan(int displayId, Rect r) throws Exception {
        Object wm = windowManager();
        wm.getClass().getMethod("setOverscan", int.class, int.class, int.class, int.class, int.class)
                .invoke(wm, displayId, r.left, r.top, r.right, r.bottom);
    }

    /** Whether this platform still has overscan (removed in Android 11). */
    static boolean hasOverscan() {
        try {
            Object wm = windowManager();
            wm.getClass().getMethod("setOverscan", int.class, int.class, int.class, int.class, int.class);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** {@code Display.getOverscanInsets} of display, refreshed. */
    static void overscanOf(android.view.Display display, Rect out) throws Exception {
        display.getClass().getMethod("getOverscanInsets", Rect.class).invoke(display, out);
    }

    /** The window manager's stable insets of displayId: the status and navigation bars' share of the screen. */
    static boolean stableInsets(int displayId, Rect out) {
        try {
            Object wm = windowManager();
            wm.getClass().getMethod("getStableInsets", int.class, Rect.class).invoke(wm, displayId, out);
            return true;
        } catch (Throwable t) {
            out.setEmpty();
            return false;
        }
    }

    /** Whether displayId has a navigation bar window at all. */
    static boolean hasNavigationBar(int displayId) {
        try {
            Object wm = windowManager();
            try {
                return (Boolean) wm.getClass().getMethod("hasNavigationBar", int.class).invoke(wm, displayId);
            } catch (NoSuchMethodException old) {
                return (Boolean) wm.getClass().getMethod("hasNavigationBar").invoke(wm);
            }
        } catch (Throwable t) {
            return true;
        }
    }

    /** A display's top fullscreen window as the window manager's policy sees it. */
    static final class TopWindow {
        /** It hides the status bar: FLAG_FULLSCREEN, a theme's windowFullscreen, or the system UI flag. */
        final boolean fullscreen;
        /** Its app, or null when the window is not an activity's (or there is none). */
        @Nullable final String pkg;
        /** The app whose starting window (its splash, "Splash Screen pkg") it is: that app's own is still to come. */
        @Nullable final String starting;

        TopWindow(boolean fullscreen, @Nullable String pkg) {
            this(fullscreen, pkg, null);
        }

        TopWindow(boolean fullscreen, @Nullable String pkg, @Nullable String starting) {
            this.fullscreen = fullscreen;
            this.pkg = pkg;
            this.starting = starting;
        }
    }

    /**
     * Display displayId's top fullscreen window, from the window manager's own dump read in this process (no dumpsys
     * process): its policy's mTopIsFullscreen and mTopFullscreenOpaqueWindowState. The system UI visibility every
     * window hears carries the fullscreen flag only for an app that set it on a view, not for one that hides the
     * status bar with its window's flag (a theme's windowFullscreen, FLAG_FULLSCREEN), and only this says so for
     * those. Android 10 dumps the policy with each display; Android 9 has one policy, in the policy section. Null when
     * unreadable. About 10 ms; at most timeoutMs.
     */
    @Nullable
    static TopWindow topWindow(int displayId, long timeoutMs) {
        TopWindow t = readTopWindow(new String[] {"displays"}, displayId, true, timeoutMs);
        return t != null || Build.VERSION.SDK_INT >= 29 ? t : readTopWindow(new String[] {"policy"}, displayId, false,
                timeoutMs);
    }

    @Nullable
    private static TopWindow readTopWindow(String[] args, int displayId, boolean bySection, long timeoutMs) {
        IBinder wm = serviceBinder("window");
        if (wm == null) return null;
        ParcelFileDescriptor[] pipe;
        try {
            pipe = ParcelFileDescriptor.createPipe();
        } catch (Throwable t) {
            return null;
        }
        try (ParcelFileDescriptor in = pipe[0]) {
            try (ParcelFileDescriptor out = pipe[1]) {
                // One way: the window manager writes on its own thread into its copy of the write end, which it
                // closes when done; ours closes here, so the end of its dump is the end of the pipe.
                wm.dumpAsync(out.getFileDescriptor(), args);
            }
            return parseTopWindow(in.getFileDescriptor(), displayId, bySection, timeoutMs);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Reads lines until both fields of displayId are seen (then stops, leaving the rest unread), the end, or the deadline. */
    @Nullable
    private static TopWindow parseTopWindow(FileDescriptor fd, int displayId, boolean bySection, long timeoutMs)
            throws Exception {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        StructPollfd poll = new StructPollfd();
        poll.fd = fd;
        poll.events = (short) OsConstants.POLLIN;
        StructPollfd[] polls = {poll};
        byte[] buf = new byte[8192];
        StringBuilder line = new StringBuilder(256);
        TopWindowLines lines = new TopWindowLines(displayId, bySection);
        while (true) {
            long left = deadline - SystemClock.uptimeMillis();
            if (left <= 0) return null;
            poll.revents = 0;
            if (Os.poll(polls, (int) left) == 0) return null;
            int n = Os.read(fd, buf, 0, buf.length);
            if (n <= 0) break;
            for (int i = 0; i < n; i++) {
                char c = (char) (buf[i] & 0xff);
                if (c != '\n') {
                    if (line.length() < 4096) line.append(c);
                    continue;
                }
                boolean done = lines.feed(line.toString());
                line.setLength(0);
                if (done) return lines.result();
            }
        }
        return lines.result();
    }

    /**
     * The window manager's dump, line by line, down to one display's top fullscreen window. Android 10 heads each
     * display's part "Display: mDisplayId=N" and dumps that display's policy inside it; Android 9's policy section has
     * one display's fields and no heading.
     */
    static final class TopWindowLines {
        private static final String DISPLAY = "Display: mDisplayId=";
        private static final String OWNER = "mTopFullscreenOpaqueWindowState=";
        private static final String FULL = "mTopIsFullscreen=";
        private final String heading;
        private final boolean bySection;
        private boolean inSection;
        @Nullable private Boolean full;
        @Nullable private String owner;
        @Nullable private String starting;
        private boolean ownerSeen;
        private boolean done;

        TopWindowLines(int displayId, boolean bySection) {
            this.heading = DISPLAY + displayId;
            this.bySection = bySection;
            this.inSection = !bySection;
        }

        /** Takes one line; true once nothing more is needed. */
        boolean feed(String raw) {
            if (done) return true;
            String s = raw.trim();
            if (bySection && s.startsWith(DISPLAY)) {
                if (inSection) return done = true;
                inSection = s.startsWith(heading) && !Character.isDigit(at(s, heading.length()));
                return false;
            }
            if (!inSection) return false;
            int k = s.indexOf(OWNER);
            if (k >= 0) {
                String token = s.substring(k + OWNER.length());
                owner = windowPackage(token);
                starting = startingPackage(token);
                ownerSeen = true;
            }
            k = s.indexOf(FULL);
            if (k >= 0) full = s.startsWith("true", k + FULL.length());
            return done = full != null && ownerSeen;
        }

        /** What was seen; null when the display's policy fields never came. */
        @Nullable
        TopWindow result() {
            return full != null ? new TopWindow(full, owner, starting) : null;
        }
    }

    /**
     * "Window{5144c81 u0 Splash Screen com.example}" (Android 10 to 13 title an app's starting window so, "EXITING" may
     * follow) → "com.example"; null for any other window.
     */
    @Nullable
    static String startingPackage(String token) {
        if (!token.startsWith("Window{")) return null;
        int end = token.indexOf('}');
        String[] parts = (end > 0 ? token.substring(7, end) : token.substring(7)).split(" ");
        if (parts.length < 5 || !parts[1].matches("u\\d+") || !"Splash".equals(parts[2]) || !"Screen".equals(parts[3])) {
            return null;
        }
        return parts[4].isEmpty() || parts[4].indexOf('/') >= 0 ? null : parts[4];
    }

    private static char at(String s, int i) {
        return i < s.length() ? s.charAt(i) : ' ';
    }

    /** "Window{f2fedf4 u0 com.example/com.example.Main}" → "com.example"; null for "null" or a window not an activity's. */
    @Nullable
    static String windowPackage(String token) {
        if (!token.startsWith("Window{")) return null;
        int end = token.indexOf('}');
        String body = end > 0 ? token.substring(7, end) : token.substring(7);
        String[] parts = body.split(" ");
        if (parts.length < 3 || !parts[1].matches("u\\d+")) return null;
        String name = parts[2];
        int slash = name.indexOf('/');
        return slash > 0 ? name.substring(0, slash) : null;
    }

    // ── Input ────────────────────────────────────────────────────────────────────────────────────────────────────

    private static volatile Object inputManager;
    private static volatile Method injectMethod;
    private static volatile Method keySetDisplay;

    /**
     * Presses and releases keyCode on displayId the way SystemUI's navigation bar does: a virtual hard key from the
     * system, injected asynchronously in process (no {@code input} command).
     */
    static boolean injectKey(int keyCode, int displayId) {
        try {
            resolveInput();
            long now = SystemClock.uptimeMillis();
            int flags = KeyEvent.FLAG_FROM_SYSTEM | KeyEvent.FLAG_VIRTUAL_HARD_KEY;
            KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD);
            KeyEvent up = new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD);
            Method sd = keySetDisplay;
            if (sd != null) {
                sd.invoke(down, displayId);
                sd.invoke(up, displayId);
            }
            Object ok = injectMethod.invoke(inputManager, down, 0 /* INJECT_INPUT_EVENT_MODE_ASYNC */);
            if (ok instanceof Boolean && !(Boolean) ok) return false;
            injectMethod.invoke(inputManager, up, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void resolveInput() throws Exception {
        if (injectMethod != null) return;
        bypassHiddenApi();
        IBinder b = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                .invoke(null, "input");
        Object im = Class.forName("android.hardware.input.IInputManager$Stub").getMethod("asInterface", IBinder.class)
                .invoke(null, b);
        Method inject = im.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
        try {
            keySetDisplay = KeyEvent.class.getMethod("setDisplayId", int.class);
        } catch (NoSuchMethodException none) {
            keySetDisplay = null;
        }
        inputManager = im;
        injectMethod = inject;
    }

    private static volatile Method motionSetDisplay;
    private static volatile boolean motionSetDisplayLooked;

    /** Puts a touch on display 0 ({@code MotionEvent.setDisplayId} is hidden); left as it is where it can't be. */
    static void onDisplayZero(android.view.MotionEvent e) {
        try {
            if (!motionSetDisplayLooked) {
                bypassHiddenApi();
                try {
                    motionSetDisplay = android.view.MotionEvent.class.getMethod("setDisplayId", int.class);
                } catch (NoSuchMethodException none) {
                    motionSetDisplay = null;
                }
                motionSetDisplayLooked = true;
            }
            Method m = motionSetDisplay;
            if (m != null) m.invoke(e, android.view.Display.DEFAULT_DISPLAY);
        } catch (Throwable ignored) {
            // Display 0 is a new event's display anyway.
        }
    }

    /**
     * The top band: injects one touch, asynchronously and in process, the way {@link #injectKey} injects keys (to the
     * window under it, since the band is untouchable meanwhile).
     */
    static boolean injectMotion(android.view.MotionEvent e) {
        try {
            resolveInput();
            Object ok = injectMethod.invoke(inputManager, e, 0 /* INJECT_INPUT_EVENT_MODE_ASYNC */);
            return !(ok instanceof Boolean) || (Boolean) ok;
        } catch (Throwable t) {
            return false;
        }
    }

    // ── The status bar service ───────────────────────────────────────────────────────────────────────────────────

    /** The top band: {@code IStatusBarService.expandNotificationsPanel} (EXPAND_STATUS_BAR, the shell has it). */
    static boolean expandStatusBar() {
        try {
            bypassHiddenApi();
            IBinder b = serviceBinder("statusbar");
            if (b == null) return false;
            Object sb = Class.forName("com.android.internal.statusbar.IStatusBarService$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, b);
            sb.getClass().getMethod("expandNotificationsPanel").invoke(sb);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** A system property ({@code android.os.SystemProperties.get}, hidden), or "" when unreadable. */
    static String prop(String key) {
        try {
            bypassHiddenApi();
            Object v = Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, key);
            return v != null ? String.valueOf(v) : "";
        } catch (Throwable t) {
            return "";
        }
    }

    // ── A service's dump, in process ─────────────────────────────────────────────────────────────────────────────

    /**
     * Service {@code service}'s own dump with {@code args} ({@code dumpsys window displays}, {@code dumpsys window
     * StatusBar}, {@code dumpsys input}), read in this process (no dumpsys process): at most {@code maxBytes}, within
     * {@code timeoutMs}. Null when unreadable or late. A named window dump is about 4 KB and 1-5 ms.
     */
    @Nullable
    static String dump(String service, String[] args, int maxBytes, long timeoutMs) {
        IBinder b = serviceBinder(service);
        if (b == null) return null;
        ParcelFileDescriptor[] pipe;
        try {
            pipe = ParcelFileDescriptor.createPipe();
        } catch (Throwable t) {
            return null;
        }
        try (ParcelFileDescriptor in = pipe[0]) {
            try (ParcelFileDescriptor out = pipe[1]) {
                // One way: the service writes on its own thread into its copy of the write end and closes it when
                // done; ours closes here, so the end of its dump is the end of the pipe.
                b.dumpAsync(out.getFileDescriptor(), args);
            }
            return readAll(in.getFileDescriptor(), maxBytes, timeoutMs);
        } catch (Throwable t) {
            return null;
        }
    }

    @Nullable
    private static String readAll(FileDescriptor fd, int maxBytes, long timeoutMs) throws Exception {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        StructPollfd poll = new StructPollfd();
        poll.fd = fd;
        poll.events = (short) OsConstants.POLLIN;
        StructPollfd[] polls = {poll};
        byte[] buf = new byte[8192];
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(8192);
        while (out.size() < maxBytes) {
            long left = deadline - SystemClock.uptimeMillis();
            if (left <= 0) return null;
            poll.revents = 0;
            if (Os.poll(polls, (int) left) == 0) return null;
            int n = Os.read(fd, buf, 0, Math.min(buf.length, maxBytes - out.size()));
            if (n <= 0) break;
            out.write(buf, 0, n);
        }
        return out.toString("UTF-8");
    }

    // ── Starting activities ──────────────────────────────────────────────────────────────────────────────────────

    private static volatile Object taskManager;
    private static volatile Method startAsUser;

    /**
     * Starts intent as the shell, the way {@code am start} does on Android 10: {@code IActivityTaskManager
     * .startActivityAsUser} with no caller (the daemon's own Context has no Instrumentation to start through). Returns
     * the activity manager's result code (>= 0 started or brought forward; negative refused).
     */
    public static int startActivity(android.content.Intent intent, @Nullable Bundle options, int userId) throws Exception {
        bypassHiddenApi();
        Method m = startAsUser;
        Object atm = taskManager;
        if (m == null || atm == null) {
            Object a = null;
            try {
                a = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
            } catch (Throwable notQ) {
                // Android 9: the activity manager starts activities.
            }
            if (a == null) a = activityManager();
            Method found = null;
            for (Method c : a.getClass().getMethods()) {
                if (!"startActivityAsUser".equals(c.getName())) continue;
                Class<?>[] p = c.getParameterTypes();
                // Android 10: (IApplicationThread caller, String callingPackage, Intent, String resolvedType,
                //  IBinder resultTo, String resultWho, int requestCode, int flags, ProfilerInfo, Bundle options,
                //  int userId). lv2-addapp: Android 11 and later add String callingFeatureId after callingPackage; that
                //  one was never found there, so every start through core failed on DiLink 4/5 (the bar editor
                //  opened from Customise didn't open, and dock launches fell back to the shared launcher).
                if (p.length == 11 && p[1] == String.class && p[2] == android.content.Intent.class
                        && p[9] == Bundle.class && p[10] == int.class
                        || p.length == 12 && p[1] == String.class && p[2] == String.class
                        && p[3] == android.content.Intent.class && p[10] == Bundle.class && p[11] == int.class) {
                    found = c;
                    break;
                }
            }
            if (found == null) throw new NoSuchMethodException("startActivityAsUser");
            taskManager = atm = a;
            startAsUser = m = found;
        }
        int user = userId < 0 ? 0 : userId;
        Object r = m.getParameterTypes().length == 12
                ? m.invoke(atm, null, SHELL_PACKAGE, null, intent, null, null, null, 0, 0, null, options, user)
                : m.invoke(atm, null, SHELL_PACKAGE, intent, null, null, null, 0, 0, null, options, user);
        return r instanceof Integer ? (Integer) r : 0;
    }

    // ── carplay: a phone projection app shown on the cluster ─────────────────────────────────────────────────────

    /**
     * The stack holding {@code pkg}'s task on the cluster's projection display
     * ({@link com.overdrive.rails.ProjectionApps#isProjectionDisplay}), as {stackId, displayId}; null when there is none
     * or the stacks can't be read. Android 10's stack list; Android 12 names them root tasks.
     */
    @Nullable
    static int[] projectionStackOf(android.content.Context context, String pkg) {
        try {
            bypassHiddenApi();
            Object svc = taskService();
            Object list = null;
            for (String name : new String[] {"getAllStackInfos", "getAllRootTaskInfos"}) {
                try {
                    list = svc.getClass().getMethod(name).invoke(svc);
                    break;
                } catch (NoSuchMethodException other) {
                    // The other generation's name.
                }
            }
            if (!(list instanceof java.util.List)) return null;
            android.hardware.display.DisplayManager dm =
                    context.getSystemService(android.hardware.display.DisplayManager.class);
            for (Object info : (java.util.List<?>) list) {
                if (info == null) continue;
                Object top = field(info, "topActivity");
                Object display = field(info, "displayId");
                Object id = field(info, "stackId");
                if (!(id instanceof Integer)) id = field(info, "taskId");
                if (!(top instanceof android.content.ComponentName) || !(display instanceof Integer)
                        || !(id instanceof Integer) || (Integer) display == android.view.Display.DEFAULT_DISPLAY) {
                    continue;
                }
                if (!pkg.equals(((android.content.ComponentName) top).getPackageName())) continue;
                android.view.Display d = dm != null ? dm.getDisplay((Integer) display) : null;
                if (d != null && com.overdrive.rails.ProjectionApps.isProjectionDisplay(d.getName())) {
                    return new int[] {(Integer) id, (Integer) display};
                }
            }
        } catch (Throwable unreadable) {
            // No stack list here: nothing is moved.
        }
        return null;
    }

    /** Moves stack {@code stackId} and its tasks to the front of {@code displayId}; true once Android took it. */
    static boolean moveStack(int stackId, int displayId) {
        try {
            Object svc = taskService();
            for (String name : new String[] {"moveStackToDisplay", "moveRootTaskToDisplay"}) {
                try {
                    svc.getClass().getMethod(name, int.class, int.class).invoke(svc, stackId, displayId);
                    return true;
                } catch (NoSuchMethodException other) {
                    // The other generation's name.
                }
            }
        } catch (Throwable refused) {
            // Left where it is.
        }
        return false;
    }

    /** IActivityTaskManager (Android 10+), else the activity manager. */
    private static Object taskService() throws Exception {
        try {
            Object a = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
            if (a != null) return a;
        } catch (Throwable notQ) {
            // Android 9: the activity manager has the stacks.
        }
        return activityManager();
    }

    @Nullable
    private static Object field(Object o, String name) {
        try {
            return o.getClass().getField(name).get(o);
        } catch (Throwable t) {
            return null;
        }
    }

    // ── Activity manager ─────────────────────────────────────────────────────────────────────────────────────────

    static Object activityManager() throws Exception {
        Method getService = activityManagerGetService;
        if (getService == null) {
            getService = Class.forName("android.app.ActivityManager").getMethod("getService");
            activityManagerGetService = getService;
        }
        Object am = getService.invoke(null);
        if (am == null) throw new IllegalStateException("no activity manager");
        return am;
    }

    /** The foreground user, or -1. */
    static int currentUser() {
        try {
            Method getCurrentUser = activityManagerGetCurrentUser;
            if (getCurrentUser == null) {
                getCurrentUser = Class.forName("android.app.ActivityManager").getMethod("getCurrentUser");
                activityManagerGetCurrentUser = getCurrentUser;
            }
            Object u = getCurrentUser.invoke(null);
            return u instanceof Integer ? (Integer) u : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    static void bypassHiddenApi() {
        try {
            com.overdrive.app.shell.HiddenApiBypass.INSTANCE.bypass();
        } catch (Throwable ignored) {
            // The daemon lifts the restriction at startup.
        }
    }

    static String describe(Throwable t) {
        Throwable c = t instanceof InvocationTargetException && t.getCause() != null ? t.getCause() : t;
        return c.getClass().getSimpleName() + (c.getMessage() != null ? ": " + c.getMessage() : "");
    }
}
