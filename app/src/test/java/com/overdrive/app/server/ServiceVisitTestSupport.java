package com.overdrive.app.server;

import static org.junit.Assert.assertNotNull;

import com.overdrive.app.automation.ServiceModeAutomationGate;
import com.overdrive.app.config.ServiceModeFeatureGate;
import com.overdrive.app.config.ServiceVisit;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * What the Service Mode tests share: English messages, clean statics (each reset lets the calls it queued finish
 * first), the shared config as other processes read it, a head unit in memory, and the API.
 */
public final class ServiceVisitTestSupport {
    private ServiceVisitTestSupport() {}

    /** Messages in English from the shipped catalog, without the persisted locale pick. */
    static void pinEnglish() throws Exception {
        Field locale = LocaleManager.class.getDeclaredField("cachedLocale");
        Field at = LocaleManager.class.getDeclaredField("cachedAt");
        locale.setAccessible(true);
        at.setAccessible(true);
        locale.set(null, "en");
        at.setLong(null, Long.MAX_VALUE);
        Field catalogsField = Messages.class.getDeclaredField("CATALOGS");
        catalogsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, JSONObject> catalogs = (Map<String, JSONObject>) catalogsField.get(null);
        synchronized (Messages.class) {
            catalogs.put("en", new JSONObject(read("app/src/main/assets/server-i18n/en.json")));
        }
    }

    /**
     * The visit predicate, the participants and the feature gates as a fresh daemon has them. Both resets let every
     * call they queued finish first, so none runs into the next test.
     */
    public static void resetShared() throws Exception {
        ServiceModeParticipants.resetForTest();
        visitSeam("resetForTest");
        ServiceModeFeatureGate.apply(null);
        ServiceModeAutomationGate.setPaused(false);
    }

    /**
     * Other processes' view (the app process): the shared config holds an active hidden visit that keeps [keep]
     * (null: the defaults). The visit predicate starts fresh, so the next read sees it.
     */
    public static void hiddenInConfig(JSONObject keep) throws Exception {
        JSONObject section = new JSONObject()
                .put("enabled", true)
                .put("hidden", true)
                .put("ending", false)
                .put("endsAtEpochMs", System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1));
        if (keep != null) section.put("keep", keep);
        visitSeam("resetForTest");
        configSource(() -> section);
    }

    /** The shared config holds no visit. The visit predicate starts fresh, so the next read sees it. */
    public static void noVisitInConfig() throws Exception {
        visitSeam("resetForTest");
        configSource(() -> null);
    }

    /** One of ServiceVisit's package-private seams without arguments. */
    private static void visitSeam(String name) throws Exception {
        Method seam = ServiceVisit.class.getDeclaredMethod(name);
        seam.setAccessible(true);
        seam.invoke(null);
    }

    /** ServiceVisit's config seam: what other processes read as the saved section. */
    private static void configSource(Supplier<JSONObject> section) throws Exception {
        Method seam = ServiceVisit.class.getDeclaredMethod("configSourceForTest", Supplier.class);
        seam.setAccessible(true);
        seam.invoke(null, section);
    }

    /** A repository file, found from the test's working directory upwards. */
    static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            for (Path candidate : new Path[] {current.resolve(relativePath),
                    current.resolve(relativePath.replaceFirst("^app/", ""))}) {
                if (Files.isRegularFile(candidate)) {
                    return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
                }
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }

    /** A method's body in [src]: from [declaration] to its closing brace at [indent]. */
    static String body(String src, String declaration, String indent) {
        int from = src.indexOf(declaration);
        if (from < 0) throw new AssertionError("not found: " + declaration);
        int next = src.indexOf("\n" + indent + "}\n", from);
        return src.substring(from, next < 0 ? src.length() : next);
    }

    /** Head-unit local date [days] from [now], as yyyy-MM-dd. */
    static String dateIn(long now, int days) {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        format.setTimeZone(TimeZone.getDefault());
        return format.format(new Date(now + days * 24L * 60 * 60 * 1000));
    }

    /** One answer of the Service Mode API. */
    static final class Reply {
        final int status;
        final JSONObject json;

        Reply(int status, JSONObject json) {
            this.status = status;
            this.json = json;
        }

        @Override public String toString() {
            return status + " " + json;
        }
    }

    /** [method] [path] with [body] through ServiceModeApiHandler, as HttpServer routes it. */
    static Reply call(String method, String path, String body) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ServiceModeApiHandler.handle(method, path, body, out)) return new Reply(-1, new JSONObject());
        String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
        int status = Integer.parseInt(text.substring(text.indexOf(' ') + 1, text.indexOf(' ') + 4));
        String json = text.substring(text.indexOf("\r\n\r\n") + 4);
        return new Reply(status, new JSONObject(json));
    }

    /** A head unit in memory: OverDrive's entry, the global setting, apps, the saved config and the clocks. */
    static final class HeadUnit implements ServiceModePlatform {
        final List<String> calls = new ArrayList<>();
        final Map<String, JSONObject> sections = new HashMap<>();
        final Map<String, Integer> apps = new HashMap<>();
        long now = System.currentTimeMillis();
        long elapsed = 5_000_000L;
        String global = "1";
        int entry = 0;
        /** "show" answers that fail before one works. */
        int showFailures;
        /** Shell commands starting with this fail. */
        String failingCommand;
        /** The head unit's Android API level: from 10 the visit also turns the app-info icons setting off. */
        int sdk = 30;
        /** The launcher bundle's word on HOME ({state, stockHome}); null: no answer. */
        JSONObject launcherHome;
        /** When set, asking the launcher bundle about HOME throws it. */
        RuntimeException launcherHomeFailure;
        /** Nothing of OverDrive's on the cluster (true), OverDrive's takeover still on it (false); null: unknown. */
        Boolean clusterStock = Boolean.TRUE;
        /** When set, asking about the cluster throws it. */
        RuntimeException clusterFailure;

        @Override public Shell shell(String command) {
            calls.add("shell");
            if (failingCommand != null && command.startsWith(failingCommand)) return new Shell(false, "Error");
            for (Map.Entry<String, Integer> app : apps.entrySet()) {
                String quoted = ServiceModeManager.shellQuote(app.getKey());
                if (command.startsWith("pm disable-user ") && command.endsWith(quoted)) app.setValue(3);
                if (command.startsWith("pm default-state ") && command.endsWith(quoted)) app.setValue(0);
                if (command.startsWith("pm enable ") && command.endsWith(quoted)) app.setValue(1);
            }
            return new Shell(true, "");
        }

        @Override public String getGlobal(String name) {
            return global;
        }

        @Override public boolean putGlobal(String name, String value) {
            calls.add("putGlobal");
            global = value;
            return true;
        }

        @Override public boolean deleteGlobal(String name) {
            calls.add("deleteGlobal");
            global = null;
            return true;
        }

        @Override public int entryState(int user) {
            return entry;
        }

        @Override public Entry entry(int user, String action, int state) {
            calls.add("entry:" + action);
            if ("hide".equals(action)) {
                entry = 2;
            } else if (showFailures > 0) {
                showFailures--;
                return new Entry(false, entry, "the app did not answer");
            } else {
                entry = state;
            }
            return new Entry(true, entry, "");
        }

        @Override public long now() { return now; }
        @Override public long elapsedRealtime() { return elapsed; }
        @Override public long bootCount() { return 7L; }
        @Override public int sdkInt() { return sdk; }
        @Override public void requireContext(int user) { }
        @Override public int targetUser() { return -1; }
        @Override public boolean packageReadsCheap(int user) { return true; }

        @Override public int packageState(String pkg, int user) {
            Integer state = apps.get(pkg);
            if (state == null) throw new IllegalArgumentException("Unknown package: " + pkg);
            return state;
        }

        @Override public boolean packageInstalled(String pkg, int user) { return apps.containsKey(pkg); }

        @Override public JSONArray launchableApps() {
            JSONArray list = new JSONArray();
            for (String pkg : apps.keySet()) {
                if (!isLaunchable(pkg)) continue;
                try {
                    list.put(new JSONObject().put("package", pkg).put("label", pkg));
                } catch (Exception impossible) {
                    throw new AssertionError(impossible);
                }
            }
            return list;
        }

        @Override public boolean isLaunchable(String pkg) {
            Integer state = apps.get(pkg);
            return state != null && (state == 0 || state == 1);
        }

        @Override public boolean exists(String path) { return true; }

        @Override public JSONObject readSection(String name) throws org.json.JSONException {
            JSONObject section = sections.get(name);
            return section == null ? null : new JSONObject(section.toString());
        }

        @Override public boolean writeSection(String name, JSONObject value) {
            try {
                calls.add("write:" + name);
                sections.put(name, new JSONObject(value.toString()));
                return true;
            } catch (Exception impossible) {
                throw new AssertionError(impossible);
            }
        }

        @Override public void featurePauseChanged(String feature) { }
        @Override public void setAutomationsPaused(boolean paused) { }

        @Override public JSONObject launcherHome() {
            if (launcherHomeFailure != null) throw launcherHomeFailure;
            return launcherHome;
        }

        @Override public Boolean clusterStock() {
            if (clusterFailure != null) throw clusterFailure;
            return clusterStock;
        }

        /** The saved Service Mode state. */
        JSONObject saved() {
            JSONObject state = sections.get("serviceMode");
            assertNotNull("no Service Mode state was saved", state);
            return state;
        }

        /** Whether anything was written to either Service Mode section. */
        boolean wroteAnything() {
            for (String call : calls) if (call.startsWith("write:")) return true;
            return false;
        }
    }
}
