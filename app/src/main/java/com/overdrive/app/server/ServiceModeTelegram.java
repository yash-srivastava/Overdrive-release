package com.overdrive.app.server;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.rails.bundle.LauncherBundle;
import com.overdrive.app.telegram.TelegramCommands;
import com.overdrive.app.telegram.TelegramMessages;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Telegram {@code /service}: the owner's Service Mode from the paired chat. Camera daemon, registered beside
 * ServiceModeManager's start; the bot relays the command over its session-checked IPC.
 *
 * <ul>
 *   <li>{@code /service}, {@code /service status}: what Service Mode is doing.</li>
 *   <li>{@code /service on [days]}: a visit with the preset (the Service Mode page's choices) for {@link #MIN_DAYS}
 *       to {@link #MAX_DAYS} days, {@link #DEFAULT_DAYS} when left out.</li>
 *   <li>{@code /service off}: the reply comes at once and the End runs on this command's own thread; the visit's
 *       alert reports the result.</li>
 *   <li>Anything else: the command's help.</li>
 * </ul>
 *
 * <p>The bot waits 8 s for an answer, so nothing here waits long: a start still busy after {@link #START_WAIT_MS}
 * answers that it is starting. Text from the head unit (package names, errors) is Markdown-escaped, because the
 * bot sends Telegram Markdown and package names contain "_".</p>
 */
public final class ServiceModeTelegram {
    private ServiceModeTelegram() {}

    static final String NAME = "service";
    static final int DEFAULT_DAYS = 7;
    static final int MIN_DAYS = 1;
    static final int MAX_DAYS = 30;
    /** The longest /service on waits for the start before it answers. */
    static final long START_WAIT_MS = 4_000L;
    private static final int MAX_LISTED_APPS = 12;
    private static final int MAX_DETAIL_CHARS = 600;
    private static final DaemonLogger logger = DaemonLogger.getInstance("ServiceModeTelegram");

    /** Service Mode as the command uses it: ServiceModeManager on the head unit, a fake in tests. */
    interface Visits {
        JSONObject status() throws Exception;

        JSONObject preset() throws Exception;

        JSONObject start(String endDate, JSONArray packages, JSONArray features, JSONObject options) throws Exception;

        JSONObject end(String reason) throws Exception;

        /** The head unit's local date. */
        LocalDate today();
    }

    private static final Visits MANAGER = new Visits() {
        @Override public JSONObject status() throws Exception {
            return ServiceModeManager.getStatus();
        }

        @Override public JSONObject preset() throws Exception {
            return ServiceModeManager.getPreset();
        }

        @Override public JSONObject start(String endDate, JSONArray packages, JSONArray features,
                                          JSONObject options) throws Exception {
            return ServiceModeManager.startServiceMode(endDate, packages, features, options);
        }

        @Override public JSONObject end(String reason) throws Exception {
            return ServiceModeManager.endServiceMode(reason);
        }

        @Override public LocalDate today() {
            return Instant.now().atZone(TimeZone.getDefault().toZoneId()).toLocalDate();
        }
    };

    private static volatile Visits visits = MANAGER;
    private static volatile ExecutorService worker = newWorker();
    private static volatile long startWaitMs = START_WAIT_MS;

    /** Answers {@code /service} from now on. Idempotent. */
    public static void register() {
        TelegramCommands.register(NAME, ServiceModeTelegram::handle);
    }

    /** {@code args[0]} is the command itself. Never throws (TelegramCommands answers a failure for it anyway). */
    static String handle(String[] args) {
        String sub = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "status";
        switch (sub) {
            case "status":
                return status();
            case "off":
                return args.length > 2 ? help() : off();
            case "on":
                return on(args);
            default:
                return help();
        }
    }

    private static String status() {
        JSONObject s;
        try {
            s = visits.status();
        } catch (Throwable error) {
            return failed(error);
        }
        StringBuilder reply = new StringBuilder();
        if (!s.optBoolean("enabled", false)) {
            reply.append(tr("service_state_off"));
        } else {
            boolean hidden = s.optBoolean("hidden", false);
            boolean restoring = s.optBoolean("restoring", false);
            if (restoring) {
                reply.append(tr("service_state_restoring"));
            } else {
                reply.append(tr(hidden ? "service_state_on_hidden" : "service_state_on", until(s)));
            }
            if (hidden) {
                // While it ends, the icon is either back or still being brought back.
                boolean entryHidden = s.optBoolean("entryHidden", false);
                reply.append('\n').append(tr(restoring
                        ? (entryHidden ? "service_icon_not_back" : "service_icon_back")
                        : (entryHidden ? "service_icon_hidden" : "service_icon_pending")));
                String home = homeKey(s.optJSONObject("home"), restoring);
                if (home != null) reply.append('\n').append(tr(home));
                // While the visit holds: as it ends, the cluster is OverDrive's to take back.
                String cluster = restoring ? null : clusterKey(s.opt("cluster"));
                if (cluster != null) reply.append('\n').append(tr(cluster));
            }
            JSONArray apps = s.optJSONArray("hiddenPackages");
            if (apps != null && apps.length() > 0) reply.append('\n').append(tr("service_apps", appList(apps)));
            JSONArray features = s.optJSONArray("disabledFeatures");
            // A hidden visit pauses every feature: saying so would only repeat that OverDrive is hidden.
            if (!hidden && features != null && features.length() > 0) {
                reply.append('\n').append(tr("service_features", features.length()));
            }
            String error = s.optString("lastError", "");
            if (!error.isEmpty()) reply.append('\n').append(tr("service_error", md(clip(error))));
        }
        return reply.append("\n\n").append(tr("service_usage")).toString();
    }

    /**
     * Who has HOME during a hidden visit, from the status' {@code home} (the launcher bundle's word): the line's
     * key, or null when that isn't known.
     */
    static String homeKey(JSONObject home, boolean restoring) {
        if (home == null) return null;
        Object stock = home.opt("stockHome");
        switch (home.optString("state", "")) {
            case LauncherBundle.VisitHome.KEPT:
                return "service_home_kept";
            case LauncherBundle.VisitHome.HANDING:
                return "service_home_handing";
            case LauncherBundle.VisitHome.RESTORING:
                return "service_home_restoring";
            case LauncherBundle.VisitHome.DEFERRED:
                return "service_home_deferred";
            default:
                if (Boolean.TRUE.equals(stock)) return "service_home_byd";
                if (Boolean.FALSE.equals(stock)) return restoring ? "service_home_launcher" : "service_home_handing";
                return null;
        }
    }

    /** The status' {@code cluster} ("stock" or "overdrive") as a line's key; null when it isn't known. */
    static String clusterKey(Object cluster) {
        if ("stock".equals(cluster)) return "service_cluster_stock";
        if ("overdrive".equals(cluster)) return "service_cluster_overdrive";
        return null;
    }

    private static String off() {
        boolean on;
        try {
            on = visits.status().optBoolean("enabled", false);
        } catch (Throwable unreadable) {
            // End anyway: with nothing on, it only says so.
            on = true;
        }
        if (!on) return tr("service_already_off");
        try {
            worker.execute(() -> {
                try {
                    JSONObject result = visits.end(ServiceModeManager.END_TELEGRAM);
                    logger.info("Service Mode ended from Telegram: " + (result.optBoolean("success", false)
                            ? "everything restored" : "still restoring, " + result.optString("error", "")));
                } catch (Throwable error) {
                    logger.warn("Service Mode end from Telegram failed: " + error.getMessage());
                }
            });
        } catch (RejectedExecutionException stopped) {
            return failed(stopped);
        }
        return tr("service_ending");
    }

    private static String on(String[] args) {
        if (args.length > 3) return tr("service_days_invalid", MIN_DAYS, MAX_DAYS);
        int days = DEFAULT_DAYS;
        if (args.length == 3) {
            String given = args[2].trim();
            if (!given.matches("\\d{1,2}")) return tr("service_days_invalid", MIN_DAYS, MAX_DAYS);
            days = Integer.parseInt(given);
            if (days < MIN_DAYS || days > MAX_DAYS) return tr("service_days_invalid", MIN_DAYS, MAX_DAYS);
        }
        JSONObject status;
        JSONObject preset;
        try {
            status = visits.status();
            preset = visits.preset();
        } catch (Throwable error) {
            return failed(error);
        }
        if (status.optBoolean("enabled", false)) {
            return tr(status.optBoolean("restoring", false) ? "service_still_restoring" : "service_already_on");
        }
        boolean hidden = preset.optBoolean("hidden", false);
        JSONArray packages = copy(preset.optJSONArray("hiddenPackages"));
        JSONArray features = copy(preset.optJSONArray("disabledFeatures"));
        if (!hidden && packages.length() == 0 && features.length() == 0) return tr("service_nothing_set");

        String endDate = visits.today().plusDays(days).toString();
        Future<JSONObject> started;
        try {
            JSONObject options = new JSONObject().put("hidden", hidden);
            JSONObject keep = preset.optJSONObject("keep");
            if (keep != null) options.put("keep", keep);
            started = worker.submit(() -> visits.start(endDate, packages, features, options));
        } catch (Throwable error) {
            return failed(error);
        }
        try {
            JSONObject result = started.get(startWaitMs, TimeUnit.MILLISECONDS);
            if (result.optBoolean("success", false)) {
                return tr(result.optBoolean("hidden", hidden) ? "service_started_hidden" : "service_started",
                        until(result));
            }
            return tr("service_start_failed", md(clip(result.optString("error", ""))));
        } catch (TimeoutException busy) {
            return tr("service_starting");
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            return tr("service_start_failed", md(clip(message(cause))));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return tr("service_starting");
        }
    }

    private static String help() {
        return tr("service_help");
    }

    private static String failed(Throwable error) {
        return tr("service_failed", md(clip(message(error))));
    }

    /** When the visit ends, in the head unit's time zone. */
    private static String until(JSONObject status) {
        long endsAt = status.optLong("endsAtEpochMs", 0L);
        if (endsAt <= 0L) return "?";
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
        String zone = status.optString("timeZoneId", "");
        format.setTimeZone(zone.isEmpty() ? TimeZone.getDefault() : TimeZone.getTimeZone(zone));
        return format.format(new Date(endsAt));
    }

    /** The first apps, escaped, and how many more. */
    private static String appList(JSONArray apps) {
        StringBuilder list = new StringBuilder();
        int shown = Math.min(apps.length(), MAX_LISTED_APPS);
        for (int i = 0; i < shown; i++) {
            if (i > 0) list.append(", ");
            list.append(md(apps.optString(i, "")));
        }
        if (apps.length() > shown) list.append(", +").append(apps.length() - shown);
        return list.toString();
    }

    private static String message(Throwable error) {
        if (error instanceof ServiceModeManager.LocalizedFailure) {
            return ((ServiceModeManager.LocalizedFailure) error).localized;
        }
        String text = error.getMessage();
        return text == null || text.trim().isEmpty() ? error.getClass().getSimpleName() : text;
    }

    private static String clip(String text) {
        String value = text == null ? "" : text.trim();
        return value.length() <= MAX_DETAIL_CHARS ? value : value.substring(0, MAX_DETAIL_CHARS) + "…";
    }

    /** Telegram Markdown: the characters it would read as formatting, escaped. */
    static String md(String text) {
        if (text == null) return "";
        StringBuilder escaped = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '_' || c == '*' || c == '`' || c == '[') escaped.append('\\');
            escaped.append(c);
        }
        return escaped.toString();
    }

    private static JSONArray copy(JSONArray values) {
        JSONArray copy = new JSONArray();
        for (int i = 0; values != null && i < values.length(); i++) copy.put(values.opt(i));
        return copy;
    }

    private static String tr(String key, Object... args) {
        return TelegramMessages.get(key, args);
    }

    private static ExecutorService newWorker() {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ServiceModeTelegram");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Tests: [test] in place of ServiceModeManager; null restores it. */
    static void visitsForTest(Visits test) {
        visits = test == null ? MANAGER : test;
    }

    /** Tests: how long /service on waits for its start. */
    static void startWaitMsForTest(long ms) {
        startWaitMs = ms;
    }

    /** Tests: ServiceModeManager again, a fresh thread and the usual wait. */
    static void resetForTest() {
        worker.shutdownNow();
        worker = newWorker();
        visits = MANAGER;
        startWaitMs = START_WAIT_MS;
    }
}
