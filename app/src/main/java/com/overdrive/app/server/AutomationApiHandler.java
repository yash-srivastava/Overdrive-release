package com.overdrive.app.server;

import com.overdrive.app.automation.ActionGroups;
import com.overdrive.app.automation.Automation;
import com.overdrive.app.automation.AutomationRunHistory;
import com.overdrive.app.automation.Automations;
import com.overdrive.app.byd.routing.DrivingSafetyGuard;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.OutputStream;
import java.util.Iterator;

/**
 * HTTP routes for automations.
 *
 * Endpoints:
 * - GET    /api/automations/list            → List all automations, each with its lastRun summary
 * - GET    /api/automations/history/{id}    → Recent runs of one automation (?limit=1..20)
 * - GET    /api/automations/schema          → Get the automation schema
 * - POST   /api/automations/automation      → Create a new automation
 * - PUT    /api/automations/automation/{id} → Update an existing automation by id
 * - DELETE /api/automations/automation/{id} → Delete an existing automation by id
 * - POST   /api/automations/test/{id}       → Run the actions for an automation by id
 * - POST   /api/automations/mode/{id}       → Set automatic/manual/disabled mode
 * - POST   /api/automations/disable/{id}    → Disable an existing automation by id
 * - GET    /api/automations/state           → Live value of every observed signal (editor hints)
 * - GET    /api/automations/export          → Download all automations as a JSON backup
 * - POST   /api/automations/import          → Restore an automation backup (merge or replace)
 * - POST   /api/action-groups/{id}/run      → Run a reusable action group's actions now
 * - GET    /api/action-groups/export        → Download all action groups as a JSON backup
 * - POST   /api/action-groups/import        → Restore an action-group backup (merge or replace)
 */
public final class AutomationApiHandler {

    private static final com.overdrive.app.logging.DaemonLogger logger =
            com.overdrive.app.logging.DaemonLogger.getInstance("AutomationApi");

    private static final String AUTOMATION_ID_PREFIX = "/api/automations/automation/";
    private static final String TEST_PREFIX = "/api/automations/test/";
    private static final String MODE_PREFIX = "/api/automations/mode/";
    private static final String DISABLE_PREFIX = "/api/automations/disable/";
    private static final String HISTORY_PREFIX = "/api/automations/history/";
    private static final String GROUP_ID_PREFIX = "/api/action-groups/";
    private static final String RUN_SUFFIX = "/run";

    public static boolean handle(String method, String path, String body, OutputStream out) throws Exception {
        switch (method) {
            case "GET":
                return handleGet(path, out);
            case "POST":
                return handlePost(path, body, out);
            case "PUT":
            case "DELETE":
                return handleIdMutation(method, path, body, out);
            default:
                return false;
        }
    }

    private static boolean handleGet(String path, OutputStream out) throws Exception {
        switch (path) {
            case "/api/automations/list": return getAutomations(out);
            case "/api/automations/schema": return getSchema(null, out);
            case "/api/automations/state": return getState(out);
            case "/api/automations/settings": return getSettings(out);
            case "/api/automations/export": return exportBackup(BackupKind.AUTOMATIONS, out);
            case "/api/action-groups/export": return exportBackup(BackupKind.ACTION_GROUPS, out);
            case "/api/action-groups/list":
                HttpResponse.sendJson(out, ActionGroups.listJson().toString());
                return true;
            case "/api/action-groups":
                HttpResponse.sendJson(out, ActionGroups.toJson().toString());
                return true;
            default:
                break;
        }
        if (path.startsWith("/api/automations/schema?")) {
            return getSchema(queryParam(path, "lang"), out);
        }
        if (path.startsWith(HISTORY_PREFIX)) {
            int q = path.indexOf('?');
            String id = decodeId(path.substring(HISTORY_PREFIX.length(), q < 0 ? path.length() : q));
            return getRunHistory(id, q < 0 ? null : queryParam(path, "limit"), out);
        }
        // Preserve the picker's existing prefix match and malformed-escape fallback.
        if (path.startsWith("/api/automations/picker")) {
            int q = path.indexOf("?self=");
            String self = q < 0 ? null : decodeId(path.substring(q + "?self=".length()));
            HttpResponse.sendJson(out, Automations.listForPicker(self).toString());
            return true;
        }
        return false;
    }

    private static boolean handlePost(String path, String body, OutputStream out) throws Exception {
        switch (path) {
            case "/api/automations/automation": return addOrUpdateAutomation(null, body, out);
            case "/api/automations/settings": return saveSettings(body, out);
            case "/api/automations/import": return importBackup(BackupKind.AUTOMATIONS, body, out);
            case "/api/automations/event": return publishExternalEvent(body, out);
            case "/api/action-groups/import": return importBackup(BackupKind.ACTION_GROUPS, body, out);
            case "/api/action-groups": return saveActionGroup(null, body, out);
            default:
                break;
        }
        String prefix;
        if (path.startsWith(TEST_PREFIX)) prefix = TEST_PREFIX;
        else if (path.startsWith(MODE_PREFIX)) prefix = MODE_PREFIX;
        else if (path.startsWith(DISABLE_PREFIX)) prefix = DISABLE_PREFIX;
        else if (path.startsWith(GROUP_ID_PREFIX) && path.endsWith(RUN_SUFFIX)
                && path.length() >= GROUP_ID_PREFIX.length() + RUN_SUFFIX.length()) {
            // The length guard distinguishes /run from //run (an empty id, rejected below).
            String id = decodeId(path.substring(GROUP_ID_PREFIX.length(), path.length() - RUN_SUFFIX.length()));
            if (isBlankId(id)) return rejectBlankId(out);
            return runActionGroup(id, out);
        } else {
            return false;
        }
        String id = decodeId(path.substring(prefix.length()));
        if (isBlankId(id)) return rejectBlankId(out);
        switch (prefix) {
            case TEST_PREFIX: return testAutomation(id, out);
            case MODE_PREFIX: return setAutomationMode(id, body, out);
            case DISABLE_PREFIX: return disableAutomation(id, body, out);
            default: throw new AssertionError(prefix);
        }
    }

    private static boolean handleIdMutation(String method, String path, String body, OutputStream out)
            throws Exception {
        boolean update = "PUT".equals(method);
        if (path.startsWith(AUTOMATION_ID_PREFIX)) {
            String id = decodeId(path.substring(AUTOMATION_ID_PREFIX.length()));
            if (isBlankId(id)) return rejectBlankId(out);
            if (!update) return deleteAutomation(id, out);
            // Only POST creates a new automation; PUT must target an existing id.
            if (!Automations.exists(id)) {
                HttpResponse.sendError(out, 404, Messages.get("errors.automation_not_found"));
                return true;
            }
            return addOrUpdateAutomation(id, body, out);
        }
        if (path.startsWith(GROUP_ID_PREFIX)) {
            String id = decodeId(path.substring(GROUP_ID_PREFIX.length()));
            if (isBlankId(id)) return rejectBlankId(out);
            return update ? saveActionGroup(id, body, out) : deleteActionGroup(id, out);
        }
        return false;
    }

    private static boolean deleteActionGroup(String id, OutputStream out) throws Exception {
        if (!StepUpGate.requireBundle("config", Messages.get("stepup.change_action_groups"), out)) return true;
        ActionGroups.SaveResult removed = ActionGroups.deleteWithResult(id);
        if (!removed.isValid()) {
            HttpResponse.sendError(out, 404, Messages.get("errors.action_group_not_found"));
        } else if (!removed.persisted) {
            HttpResponse.sendJsonError(out, Messages.get("errors.action_group_delete_persist_failed"));
        } else {
            HttpResponse.sendJsonSuccess(out);
        }
        return true;
    }

    /** Parse a mutation body, writing the existing error response before returning null. */
    private static JSONObject parseMutationBody(String body, OutputStream out) throws Exception {
        if (body == null || body.isEmpty()) {
            HttpResponse.sendError(out, 400, "Missing body.");
            return null;
        }
        return parseJsonBody(body, out);
    }

    /** Imports and the event feed historically return a JSON error for blank input. */
    private static JSONObject parseBackupOrEventBody(String body, OutputStream out) throws Exception {
        if (body == null || body.isBlank()) {
            HttpResponse.sendJsonError(out, "Empty request body");
            return null;
        }
        return parseJsonBody(body, out);
    }

    private static JSONObject parseJsonBody(String body, OutputStream out) throws Exception {
        try {
            return new JSONObject(body);
        } catch (JSONException e) {
            HttpResponse.sendError(out, 400, "Malformed JSON body.");
            return null;
        }
    }

    /** Create/update an action group from { name, actions:[...] }. */
    private static boolean saveActionGroup(String id, String body, OutputStream out) throws Exception {
        JSONObject json = parseMutationBody(body, out);
        if (json == null) return true;
        if (!StepUpGate.requireBundle("config", Messages.get("stepup.change_action_groups"), out)) return true;
        ActionGroups.SaveResult saved =
                ActionGroups.saveWithResult(id, json);
        if (saved.isValid()) {
            // Valid group, but the write may not have landed — report that rather than
            // confirming a save that vanishes at the next restart (Invariant 7). The result is
            // per-call, so a concurrent mutation on another request thread cannot mask this.
            if (!saved.persisted) {
                // sendJsonError (200 + {success:false,error}) rather than sendError: sendError
                // puts the text in the HTTP STATUS LINE with a text/plain body, so the frontend's
                // resp.json() rejects and the user gets a generic toast instead of this reason.
                HttpResponse.sendJsonError(out,
                        Messages.get("errors.action_group_persist_failed"));
                return true;
            }
            JSONObject resp = new JSONObject();
            resp.put("success", true);
            resp.put("id", saved.id);
            HttpResponse.sendJson(out, resp.toString());
        } else {
            HttpResponse.sendError(out, 400, "Invalid action group (need a name and valid actions).");
        }
        return true;
    }

    /**
     * Whitelisted external-event ingress. Body: { "event": "&lt;key&gt;", "value": "&lt;string&gt;" }.
     * Only the keys in {@link Automations#publishExternalEvent} are accepted; anything
     * else is rejected. This is the app→daemon bridge for signals the daemon can't read
     * directly (call state today; a small, curated set going forward).
     */
    private static boolean publishExternalEvent(String body, OutputStream out) throws Exception {
        if (!StepUpGate.carOnlyFeed(out)) return true;
        JSONObject json = parseBackupOrEventBody(body, out);
        if (json == null) return true;
        String event = json.optString("event", "");
        String value = json.optString("value", "");
        // Rules this feed triggers are the owner's automations: in-process, never asked.
        boolean ok = StepUpGate.callWithExemption(true, () -> Automations.publishExternalEvent(event, value));
        JSONObject resp = new JSONObject();
        resp.put("success", ok);
        if (!ok) resp.put("error", "Unknown or unsupported external event: " + event);
        HttpResponse.sendJson(out, resp.toString());
        return true;
    }

    private enum BackupKind {
        AUTOMATIONS("automations", "stepup.change_automations", "errors.automation_import_none_valid"),
        ACTION_GROUPS("actionGroups", "stepup.change_action_groups", "errors.automation_import_no_groups_valid");

        final String key;
        final String stepUpMessage;
        final String emptyError;

        BackupKind(String key, String stepUpMessage, String emptyError) {
            this.key = key;
            this.stepUpMessage = stepUpMessage;
            this.emptyError = emptyError;
        }
    }

    /** Keep distinct envelope keys; the exported timestamp is informational. */
    private static boolean exportBackup(BackupKind kind, OutputStream out) throws Exception {
        JSONObject resp = new JSONObject();
        resp.put("version", 1);
        resp.put("exportedAt", System.currentTimeMillis());
        resp.put(kind.key, kind == BackupKind.ACTION_GROUPS ? ActionGroups.toJson() : Automations.toJson());
        HttpResponse.sendJson(out, resp.toString());
        return true;
    }

    /** Accept the wrapped backup or a bare id map; each store retains its own validation. */
    private static boolean importBackup(BackupKind kind, String body, OutputStream out) throws Exception {
        JSONObject json = parseBackupOrEventBody(body, out);
        if (json == null) return true;
        JSONObject map = json.optJSONObject(kind.key);
        boolean replace = json.optBoolean("replace", false);
        if (map == null) map = json;
        if (!StepUpGate.requireBundle("config", Messages.get(kind.stepUpMessage), out)) return true;
        int count;
        if (kind == BackupKind.ACTION_GROUPS) {
            count = ActionGroups.importGroups(map, replace);
            // Only the action-group store exposes a separate persistence-failure sentinel.
            if (count < 0) {
                HttpResponse.sendJsonError(out, Messages.get("errors.action_groups_import_persist_failed"));
                return true;
            }
        } else {
            count = Automations.importAutomations(map, replace);
        }
        JSONObject resp = new JSONObject();
        resp.put("success", count > 0);
        resp.put("imported", count);
        if (count == 0) resp.put("error", Messages.get(kind.emptyError));
        HttpResponse.sendJson(out, resp.toString());
        return true;
    }

    /**
     * GET {@code { success, state:{ "<signal address>": value, … } }} — the live value of every
     * signal the daemon has observed, keyed by the same {@code ${signal:…}} address the editor
     * emits. Backs the "reads X right now" hint next to a signal picker, so a user does not have
     * to guess whether {@code gear} says {@code p} or {@code park}.
     *
     * <p>Read-only and side-effect-free: it does not seed, publish, or expire anything, so polling
     * it while the editor is open cannot perturb rule evaluation. Signals that have never been
     * observed (or whose value has expired) are simply absent, which the UI renders as "unknown"
     * rather than inventing a default.
     */
    private static boolean getState(OutputStream out) throws Exception {
        // Open the seed window FIRST: with no automation enabled, Automations.update() stores
        // nothing, so without this every signal read "not reported yet on this car" — worst of all
        // on a user's first automation. This lets the next telemetry snapshot store (never fire),
        // and the window lapses shortly after the editor stops polling.
        Automations.markEditorSeedActive();
        // Publish from the CURRENT snapshot right now rather than waiting for the next telemetry
        // build: that runs every 5s with ACC on but only every 90s parked, which is exactly when a
        // user sits in the car building a rule — a 90s blank hint reads as "my car doesn't report
        // this". getData() is the already-collected snapshot (no HAL round-trip), and the publish
        // is store-only while nothing is enabled, so this cannot fire a rule.
        try {
            com.overdrive.app.byd.BydVehicleData snapshot =
                    com.overdrive.app.byd.BydDataCollector.getInstance().getData();
            // seedForEditor, not bydEvent: the snapshot path DROPS every FAST_POLL_OWNED key
            // (gear, driveMode, seatbelt, turn signal, seat climate, beams, AC setpoint) because a
            // fast poller owns it — and those pollers only run once a rule references the key. In
            // the editor they therefore had no publisher at all, which is why gear read "not
            // reported yet on this car" whatever the car was doing. seedForEditor also drives each
            // owned key's live poller.
            com.overdrive.app.byd.BydDataCollector.getInstance()
                    .runWithDiLink5AutomationFreshness(() -> {
                        com.overdrive.app.automation.condition.BydEvent
                                .seedForEditor(snapshot);
                        com.overdrive.app.automation.condition.DynamicsEvent
                                .seedForEditor();
                        com.overdrive.app.automation.condition.BlindSpotEvent
                                .seedForEditor();
                        com.overdrive.app.automation.condition.EnergyRegenEvent
                                .seedForEditor();
                        com.overdrive.app.automation.condition.DoorEvent
                                .seedForEditor();
                    });
            com.overdrive.app.automation.condition.TimeEvent.seedForEditor();
            com.overdrive.app.automation.condition.NetworkEvent.seedForEditor();
        } catch (Throwable t) {
            // Best-effort: fall back to whatever the state map already holds.
            logger.warn("state seed publish failed: " + t.getMessage());
        }
        JSONObject resp = new JSONObject();
        resp.put("success", true);
        resp.put("state", Automations.stateSnapshotJson());
        HttpResponse.sendJson(out, resp.toString());
        return true;
    }

    /** GET automation-wide settings. Fresh read for cross-UID. */
    private static boolean getSettings(OutputStream out) throws Exception {
        com.overdrive.app.config.UnifiedConfigManager.forceReload();
        JSONObject resp = new JSONObject();
        resp.put("success", true);
        resp.put("allowShell", com.overdrive.app.config.UnifiedConfigManager.isAutomationShellAllowed());
        resp.put("drivingSafety", DrivingSafetyGuard.getGuardSettings());
        HttpResponse.sendJson(out, resp.toString());
        return true;
    }

    /** POST a partial automation-wide settings update. */
    private static boolean saveSettings(String body, OutputStream out) throws Exception {
        if (body == null || body.isBlank()) { HttpResponse.sendJsonError(out, "Empty request body"); return true; }
        JSONObject request;
        try {
            request = new JSONObject(body);
        } catch (Exception e) { HttpResponse.sendJsonError(out, "Invalid JSON"); return true; }

        Boolean allowShell = null;
        if (request.has("allowShell")) {
            Object allow = request.opt("allowShell");
            if (!(allow instanceof Boolean)) {
                HttpResponse.sendJsonError(out, "allowShell must be a boolean");
                return true;
            }
            allowShell = (Boolean) allow;
        }

        JSONObject safetyUpdate = null;
        if (request.has("drivingSafety")) {
            JSONObject requested = request.optJSONObject("drivingSafety");
            if (requested == null || requested.length() == 0) {
                HttpResponse.sendJsonError(out, "drivingSafety must be a non-empty object");
                return true;
            }
            safetyUpdate = new JSONObject();
            Iterator<String> keys = requested.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                Object enabled = requested.opt(key);
                if (!DrivingSafetyGuard.isKnownGuard(key)) {
                    HttpResponse.sendJsonError(out, "Unknown drivingSafety setting: " + key);
                    return true;
                }
                if (!(enabled instanceof Boolean)) {
                    HttpResponse.sendJsonError(out, "drivingSafety." + key + " must be a boolean");
                    return true;
                }
                safetyUpdate.put(key, enabled);
            }
        }

        if (allowShell == null && safetyUpdate == null) {
            HttpResponse.sendJsonError(out, "No supported automation settings supplied");
            return true;
        }
        if (allowShell != null && safetyUpdate != null) {
            HttpResponse.sendJsonError(out, "Update allowShell or drivingSafety, not both");
            return true;
        }

        // Arming unattended shell needs a JWT-authenticated non-tunnel caller; the loopback
        // safety net is every local app. Disabling it, or re-saving the current value, is
        // always allowed. Mirrors the keymap allowAdvanced gate.
        if (allowShell != null && allowShell.booleanValue()
                && !HttpServer.canGrantShellAccess()) {
            // Fresh read only on the refusal candidate, so a stale cross-UID cache can't
            // reject a re-save of an already-enabled gate.
            com.overdrive.app.config.UnifiedConfigManager.forceReload();
            if (!com.overdrive.app.config.UnifiedConfigManager.isAutomationShellAllowed()) {
                HttpResponse.sendJson(out, 403, new JSONObject()
                        .put("success", false)
                        .put("error", "Automation shell needs a signed-in local session. "
                                + "Sign in again on the car, or reload this page; it "
                                + "cannot be enabled over a tunnel.")
                        .toString());
                return true;
            }
        }

        if (!StepUpGate.requireBundle("config", Messages.get("stepup.change_safety_settings"), out)) return true;
        boolean ok = allowShell == null
                || com.overdrive.app.config.UnifiedConfigManager
                        .setAutomationShellAllowed(allowShell.booleanValue());
        if (ok && safetyUpdate != null) {
            ok = com.overdrive.app.config.UnifiedConfigManager.updateSection(
                    "drivingSafety", safetyUpdate);
        }
        JSONObject resp = new JSONObject();
        resp.put("success", ok);
        resp.put("allowShell",
                com.overdrive.app.config.UnifiedConfigManager.isAutomationShellAllowed());
        resp.put("drivingSafety", DrivingSafetyGuard.getGuardSettings());
        if (!ok) resp.put("error", Messages.get("errors.automation_settings_persist_failed"));
        HttpResponse.sendJson(out, resp.toString());
        return true;
    }

    /**
     * Whether a path-derived automation id is missing or blank.
     * A trailing-slash route (e.g. PUT /api/automations/automation/) yields an empty id; without this
     * guard PUT would silently create a NEW random-UUID automation and DELETE would report success
     * while removing nothing. Only path-derived ids are validated here — the create route (POST with a
     * null id) intentionally leaves the id unset so a UUID is generated.
     *
     * @param id The id extracted from the request path
     * @return true if the id is null or blank and the request must be rejected
     */
    private static boolean isBlankId(String id) {
        return id == null || id.isBlank();
    }

    /**
     * Percent-decode a path-derived id. The UI always sends {@code encodeURIComponent(id)}, and ids
     * are not guaranteed to be UUIDs — a community import keeps the shared map's keys verbatim, so
     * an id can legally contain a space or a {@code #}. Without decoding, the lookup misses and the
     * automation/group 404s on every PUT, DELETE and test: permanently uneditable and undeletable
     * from the UI. Never throws: a malformed escape returns the raw id (which then simply 404s)
     * rather than propagating out of handle(), which would close the socket with no response.
     */
    private static String decodeId(String id) {
        if (id == null || id.indexOf('%') < 0) return id;
        try {
            return java.net.URLDecoder.decode(id, "UTF-8");
        } catch (Exception e) {
            return id;
        }
    }

    /** Read one percent-decoded query parameter without letting malformed input escape routing. */
    private static String queryParam(String path, String name) {
        if (path == null || name == null) return null;
        int q = path.indexOf('?');
        if (q < 0 || q + 1 >= path.length()) return null;
        String[] pairs = path.substring(q + 1).split("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            String rawKey = eq >= 0 ? pair.substring(0, eq) : pair;
            String rawValue = eq >= 0 ? pair.substring(eq + 1) : "";
            try {
                String key = java.net.URLDecoder.decode(rawKey, "UTF-8");
                if (name.equals(key)) {
                    return java.net.URLDecoder.decode(rawValue, "UTF-8");
                }
            } catch (Exception ignored) {
                return null;
            }
        }
        return null;
    }

    /**
     * Send a 400 for a request that carried a missing/blank automation id.
     *
     * @param out The output stream to write the response to
     * @return true so the router treats the request as handled
     */
    private static boolean rejectBlankId(OutputStream out) throws Exception {
        HttpResponse.sendError(out, 400, "Missing automation id.");
        return true;
    }

    /** The name of row {@code id} in an [{id, name}] list, or the id itself when absent. */
    // The prompt text is built only when a prompt is actually needed.
    private static String automationName(String id) {
        try {
            return nameOf(Automations.listForPicker(null), id);
        } catch (Throwable t) {
            return id;
        }
    }

    private static String groupName(String id) {
        try {
            return nameOf(ActionGroups.listJson(), id);
        } catch (Throwable t) {
            return id;
        }
    }

    private static String nameOf(JSONArray rows, String id) {
        if (rows == null) return id;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null && id.equals(row.optString("id"))) {
                String name = row.optString("name", "");
                return name.isEmpty() ? id : name;
            }
        }
        return id;
    }

    private static boolean getAutomations(OutputStream out) throws Exception {
        // Built per request: the summaries never reach toJson(), so the export, the saved config
        // and a community share stay without them.
        JSONObject automations = Automations.toJson();
        AutomationRunHistory.attachSummaries(automations);
        HttpResponse.sendJson(out, automations.toString());
        return true;
    }

    /**
     * GET {@code { success, id, entries:[…] }}: the automation's recent runs, newest first, with
     * their steps. {@code limit} is clamped to 1..20 (default 20). 400 for a missing or malformed
     * id, 404 for an unknown one.
     */
    private static boolean getRunHistory(String id, String limitParam, OutputStream out) throws Exception {
        if (isBlankId(id)) return rejectBlankId(out);
        if (id.length() > 200 || hasControlChar(id)) {
            HttpResponse.sendError(out, 400, "Invalid automation id.");
            return true;
        }
        if (!Automations.exists(id)) {
            HttpResponse.sendError(out, 404, Messages.get("errors.automation_not_found"));
            return true;
        }
        int limit = HISTORY_LIMIT;
        if (limitParam != null) {
            try {
                limit = Math.max(1, Math.min(HISTORY_LIMIT, Integer.parseInt(limitParam.trim())));
            } catch (NumberFormatException ignored) {
                // Keep the default.
            }
        }
        JSONObject resp = new JSONObject();
        resp.put("success", true);
        resp.put("id", id);
        resp.put("entries", AutomationRunHistory.historyJson(id, limit));
        HttpResponse.sendJson(out, resp.toString());
        return true;
    }

    private static final int HISTORY_LIMIT = 20;

    private static boolean hasControlChar(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) return true;
        }
        return false;
    }

    private static boolean getSchema(String locale, OutputStream out) throws Exception {
        JSONArray schema = LocaleManager.isSupported(locale)
                ? Messages.withLocale(locale, Automations::schemaJson)
                : Automations.schemaJson();
        HttpResponse.sendJson(out, schema.toString());
        return true;
    }

    /**
     * Create (id == null) or update (non-blank id) an automation from the request body.
     * The body is parsed inside a try/catch so malformed JSON returns a 400 rather than propagating a
     * JSONException out of handle() — the server's outer catch only logs and closes the socket, which
     * would leave the client hanging with no HTTP response.
     *
     * @param id   The id of the automation to update, or null to create a new one
     * @param body The raw request body expected to contain the automation JSON
     * @param out  The output stream to write the response to
     * @return true so the router treats the request as handled
     */
    private static boolean addOrUpdateAutomation(String id, String body, OutputStream out) throws Exception {
        JSONObject json = parseMutationBody(body, out);
        if (json == null) return true;
        // Parse first so a schema error stays a 400, then use the Automation overload, whose result
        // is the PERSISTENCE outcome: a validated automation that fails to write is a 500, never a
        // success — reporting "saved" for a write that never landed loses the user's edits at the
        // next boot with no signal at all.
        Automation parsed =
                Automation.fromJson(json);
        if (parsed == null) {
            HttpResponse.sendError(out, 400, Messages.get("errors.automation_invalid"));
            return true;
        }
        if (Automations.hasInvalidMqttChannel(parsed)) {
            HttpResponse.sendError(out, 400, Messages.get("errors.automation_mqtt_channel_invalid"));
            return true;
        }
        if (!StepUpGate.requireBundle("config", Messages.get("stepup.change_automations"), out)) return true;
        if (Automations.updateAutomation(id, parsed)) {
            HttpResponse.sendJsonSuccess(out);
        } else {
            HttpResponse.sendError(out, 500, Messages.get("errors.automation_persist_failed"));
        }
        return true;
    }

    /**
     * Delete an automation by id, returning 404 when no automation with that id exists so the client
     * is not told a delete succeeded when nothing was removed.
     *
     * @param id  The id of the automation to delete
     * @param out The output stream to write the response to
     * @return true so the router treats the request as handled
     */
    private static boolean deleteAutomation(String id, OutputStream out) throws Exception {
        if (!StepUpGate.requireBundle("config", Messages.get("stepup.change_automations"), out)) return true;
        if (Automations.deleteAutomation(id)) {
            HttpResponse.sendJsonSuccess(out);
        } else {
            HttpResponse.sendError(out, 404, Messages.get("errors.automation_not_found"));
        }
        return true;
    }

    // Off-HTTP-thread executor for running tested action chains. A test fires the
    // chain which may now contain blocking steps (pause up to 5 min, waitUntil up to
    // 10 min); running it inline would tie up an HttpServer pool thread for that whole
    // time (and repeated tests could exhaust the fixed pool and stall the web UI /
    // telemetry serving). So /test returns as soon as it confirms the automation
    // EXISTS and dispatches the actual firing here. Daemon thread so it never blocks
    // process exit; single-thread so two tests queue rather than pile up.
    private static final java.util.concurrent.ExecutorService TEST_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "AutomationTest");
                t.setDaemon(true);
                return t;
            });

    /**
     * Run an automation's primary actions without checking its conditions so a user can test them.
     * Automatic and manual-only modes execute; fully disabled remains an accepted no-op for
     * compatibility with the previous endpoint contract. Unknown ids return 404.
     *
     * <p>The action chain is fired on {@link #TEST_EXECUTOR}, NOT inline, so a chain
     * containing a blocking {@code pause}/{@code waitUntil} step cannot hold the
     * HttpServer pool thread for minutes (which would risk pool exhaustion). The
     * response reports that the test was ACCEPTED (the automation exists); the actions
     * then run in the background exactly as an event-triggered fire would.
     *
     * @param id  The id of the automation to test
     * @param out The output stream to write the response to
     * @return true so the router treats the request as handled
     */
    private static boolean testAutomation(String id, OutputStream out) throws Exception {
        if (Automations.isServiceModeDisabled()) {
            HttpResponse.sendJson(out, 403, new JSONObject()
                    .put("success", false)
                    .put("error", Messages.get("errors.automation_run_paused_service_mode"))
                    .toString());
            return true;
        }
        if (!Automations.exists(id)) {
            HttpResponse.sendError(out, 404, Messages.get("errors.automation_not_found"));
            return true;
        }
        if (StepUpGate.anyGated() && !StepUpGate.callerExempt()
                && !StepUpGate.requireBundle("run", Messages.get("stepup.run_named", automationName(id)), out)) {
            return true;
        }
        // Fire off-thread; triggerExplicitActions already wraps action execution in
        // catch(Throwable), so a misbehaving action can't kill the test executor.
        dispatchExplicitAutomation(id, false);
        HttpResponse.sendJsonSuccess(out);
        return true;
    }

    /**
     * Shared serialized dispatcher for explicit automation runs. Package-private so
     * KeymapApiHandler can route manual-only key bindings through the exact same
     * single worker as Run now; long pause/wait actions therefore cannot block an HTTP
     * thread or race another explicit automation chain.
     */
    static void dispatchExplicitAutomation(String id, boolean recordStats) {
        submitExplicit(() -> Automations.triggerExplicitActions(id, recordStats));
    }

    /** {@link #dispatchExplicitAutomation(String, boolean)} naming what started the run. */
    static void dispatchExplicitAutomation(String id, boolean recordStats, String source) {
        submitExplicit(() -> Automations.triggerExplicitActions(id, recordStats, source));
    }

    // The owner's explicit runs on TEST_EXECUTOR (Run now, keys, voice, action groups), queued or running.
    private static final java.util.concurrent.atomic.AtomicInteger EXPLICIT_IN_FLIGHT =
            new java.util.concurrent.atomic.AtomicInteger();
    // Held across each count or agent-slot change and its submit, so nothing slips in between.
    private static final Object EXPLICIT_LOCK = new Object();
    // Agents' runs have their own thread, so an owner's run never waits behind one (and stops it).
    private static final java.util.concurrent.ExecutorService AGENT_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "AutomationAgent");
                t.setDaemon(true);
                return t;
            });
    // The agent's run queued or running on AGENT_EXECUTOR, or null. Guarded by EXPLICIT_LOCK.
    private static AgentTask agentRun;

    /** Every owner's explicit run is submitted here, counted until it ends. It stops an agent's run. */
    private static void submitExplicit(Runnable run) {
        java.util.concurrent.atomic.AtomicBoolean released = new java.util.concurrent.atomic.AtomicBoolean();
        synchronized (EXPLICIT_LOCK) {
            EXPLICIT_IN_FLIGHT.incrementAndGet();
            try {
                TEST_EXECUTOR.submit(() -> {
                    try {
                        run.run();
                    } finally {
                        releaseExplicit(released);
                    }
                });
            } catch (Throwable notSubmitted) {
                releaseExplicit(released);
                throw notSubmitted;
            }
            stopAgentRunLocked();
        }
    }

    /** Once per run, whichever of the run or a failed submit gets there first. */
    private static void releaseExplicit(java.util.concurrent.atomic.AtomicBoolean released) {
        if (released.compareAndSet(false, true)) EXPLICIT_IN_FLIGHT.decrementAndGet();
    }

    /** {@link AgentRun#skippedBecause} when the owner's lock has any action on, or Service Mode pauses automations. */
    public static final String AGENT_SKIP_LOCK = "lock_on";
    public static final String AGENT_SKIP_PAUSED = "service_visit";
    /** {@link AgentRun#skippedBecause} of a run that the owner's own run stopped. */
    public static final String AGENT_STOPPED_FOR_OWNER = "owner_run";

    /** Refusals this handler makes itself for an agent's run, whatever its caller checked. */
    private static String agentRunRefusal() {
        if (StepUpGate.anyGated()) return AGENT_SKIP_LOCK;
        if (Automations.isServiceModeDisabled()) return AGENT_SKIP_PAUSED;
        return null;
    }

    /**
     * How {@link #runForAgent} went: {@code started}, {@code queued}, {@code busy}, {@code skipped} or
     * {@code cancelled} (the owner's own run stopped it).
     */
    public static final class AgentRun {
        public final String state;
        /** Why it was skipped or cancelled, else null. */
        public final String skippedBecause;

        AgentRun(String state, String skippedBecause) {
            this.state = state;
            this.skippedBecause = skippedBecause;
        }
    }

    /** One agent run on AGENT_EXECUTOR. */
    private static final class AgentTask implements Runnable {
        final String id;
        final java.util.function.Supplier<String> refusalAtStart;
        final java.util.function.Function<com.overdrive.app.automation.AutomationAction, String> stepRefusal;
        final java.util.concurrent.CountDownLatch decided = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicReference<String> skipped =
                new java.util.concurrent.atomic.AtomicReference<>();
        // Taken by the run when it starts or by a stop before that, whichever comes first.
        final java.util.concurrent.atomic.AtomicBoolean claimed = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean released = new java.util.concurrent.atomic.AtomicBoolean();
        volatile boolean stopped;
        // Set right before its first step may run: such a run is reported started, never cancelled.
        volatile boolean began;
        // The thread running it, so every owner stop can interrupt it again (a step may swallow one).
        volatile Thread runner;
        // Guarded by EXPLICIT_LOCK.
        java.util.concurrent.Future<?> future;

        // Why a step check ended the run, when it wasn't the owner's stop.
        volatile String stoppedBecause;

        AgentTask(String id, java.util.function.Supplier<String> refusalAtStart,
                  java.util.function.Function<com.overdrive.app.automation.AutomationAction, String> stepRefusal) {
            this.id = id;
            this.refusalAtStart = refusalAtStart;
            this.stepRefusal = stepRefusal;
        }

        /** Asked about each step right before it runs: not after an owner stop or a refusal (fails closed). */
        private boolean mayRunStep(com.overdrive.app.automation.AutomationAction step) {
            if (stopped) return false;
            String refusal;
            try {
                refusal = agentRunRefusal();
                if (refusal == null) refusal = stepRefusal.apply(step);
            } catch (Throwable t) {
                refusal = "error";
            }
            if (refusal != null) stoppedBecause = refusal;
            return refusal == null;
        }

        @Override
        public void run() {
            // Stopped before it started: the stop already freed the slot.
            if (!claimed.compareAndSet(false, true)) return;
            runner = Thread.currentThread();
            ON_AGENT_RUN.set(Boolean.TRUE);
            try {
                String refusal = agentRunRefusal();
                if (refusal == null) refusal = refusalAtStart.get();
                if (refusal == null && stopped) refusal = AGENT_STOPPED_FOR_OWNER;
                if (refusal != null) {
                    skipped.set(refusal);
                    logger.warn("Agent run of automation " + id + " skipped at start: " + refusal);
                    return;
                }
                began = true;
                decided.countDown();
                // Never exempt: every gated step (routes, router) refuses while the owner's lock is on,
                // mid-run too; each step is checked right before it runs (an owner stop, the switches, and
                // the step itself), and a refusal aborts the chain.
                StepUpGate.callWithExemption(false,
                        () -> Automations.triggerExplicitActionsForAgent(id, this::mayRunStep));
                if (stopped) logger.info("Agent run of automation " + id + " stopped for the owner's run");
                String midRun = stoppedBecause;
                if (midRun != null) logger.warn("Agent run of automation " + id + " stopped mid-run: " + midRun);
            } catch (Throwable t) {
                if (!began) skipped.set("error");
                logger.error("Agent run of automation " + id + " failed", t);
            } finally {
                ON_AGENT_RUN.remove();
                runner = null;
                decided.countDown();
                releaseAgent(this);
            }
        }
    }

    // True only on the thread running an agent's chain: routes treat its steps as a remote caller's.
    private static final ThreadLocal<Boolean> ON_AGENT_RUN = new ThreadLocal<>();

    /** Whether this thread is running an agent's automation (never the owner's runs). */
    public static boolean onAgentRun() {
        return Boolean.TRUE.equals(ON_AGENT_RUN.get());
    }

    /**
     * For an owner's run that doesn't go through {@link #submitExplicit} (a key's automatic automation or
     * action group): call it right after the run is queued or marked running, so it stops an agent's run.
     */
    static void stopAgentRunForOwner() {
        synchronized (EXPLICIT_LOCK) {
            stopAgentRunLocked();
        }
    }

    /** The owner always wins: an agent's run is cancelled (its chain ends at its next step) and its slot freed. */
    private static void stopAgentRunLocked() {
        AgentTask a = agentRun;
        if (a == null) return;
        a.stopped = true;
        boolean neverStarted = a.claimed.compareAndSet(false, true);
        if (a.future != null) a.future.cancel(true);
        Thread runner = a.runner;
        if (runner != null) runner.interrupt();
        logger.info("Owner's run takes priority: stopping the agent's run of automation " + a.id
                + (neverStarted ? " before it started" : ""));
        if (neverStarted) {
            a.skipped.set(AGENT_STOPPED_FOR_OWNER);
            a.decided.countDown();
            releaseAgent(a);
        }
    }

    /** Once per agent run: frees the agent slot if this run still holds it. */
    private static void releaseAgent(AgentTask a) {
        if (!a.released.compareAndSet(false, true)) return;
        synchronized (EXPLICIT_LOCK) {
            if (agentRun == a) agentRun = null;
        }
    }

    /**
     * Run now for an agent tool, which has already checked the lock and the automation. Skipped while the
     * owner's lock has any action on or automations are paused; busy while any other automation is running or
     * due now. It runs on its own thread; an owner's run started meanwhile cancels it. Right before the run
     * those and {@code refusalAtStart} are asked again (null = go), and {@code stepRefusal} is asked about each
     * step as it is about to run, so a kill switch, the lock, or the owner editing, switching off or deleting
     * the automation meanwhile stops it (the tool's step check compares it with the start). Waits up to
     * {@code waitMs} to report started, skipped or cancelled; queued after that.
     */
    public static AgentRun runForAgent(String id, java.util.function.Supplier<String> refusalAtStart,
                                       java.util.function.Function<com.overdrive.app.automation.AutomationAction,
                                               String> stepRefusal, long waitMs) {
        String refused = agentRunRefusal();
        if (refused != null) return new AgentRun("skipped", refused);
        AgentTask task = new AgentTask(id, refusalAtStart, stepRefusal);
        synchronized (EXPLICIT_LOCK) {
            // Any other automation running or due now: the owner's explicit runs, a key's action group, the queue.
            if (EXPLICIT_IN_FLIGHT.get() > 0 || agentRun != null || KeymapApiHandler.actionGroupsRunning()
                    || com.overdrive.app.automation.AutomationQueue.isRunningOrDue()) {
                return new AgentRun("busy", null);
            }
            agentRun = task;
            try {
                task.future = AGENT_EXECUTOR.submit(task);
            } catch (Throwable notSubmitted) {
                task.claimed.set(true);
                releaseAgent(task);
                throw notSubmitted;
            }
        }
        boolean decided;
        try {
            decided = task.decided.await(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            decided = false;
        }
        if (task.began) return new AgentRun("started", null);
        if (task.stopped) return new AgentRun("cancelled", AGENT_STOPPED_FOR_OWNER);
        if (!decided) return new AgentRun("queued", null);
        String reason = task.skipped.get();
        return reason == null ? new AgentRun("started", null) : new AgentRun("skipped", reason);
    }

    /**
     * Run a reusable action group's actions immediately, with no automation wrapper — the
     * missing counterpart to the group CRUD, so a group can be a first-class one-tap action
     * (quick-control button, physical key, or a direct call) instead of requiring a dummy
     * automation whose only job is to invoke it.
     *
     * <p>Fired on {@link #TEST_EXECUTOR} for the SAME reason {@link #testAutomation} is: a
     * group may contain a blocking {@code pause}/{@code waitUntil} step, and running it inline
     * would hold an HttpServer pool thread for minutes. Sharing that single-thread executor
     * also means a group and an automation test queue behind each other rather than racing.
     *
     * <p>{@code runActionList} applies the same depth cap the automation path uses, but it has NO
     * per-action {@code catch(Throwable)} — a throwing action unwinds the whole remaining chain. The
     * executor survives only because of this method's own outer catch below, so keep it. Note the
     * ActionGroupAction cycle guard is thread-local to the executing thread, which is exactly
     * where it is needed.
     */
    private static boolean runActionGroup(String id, OutputStream out) throws Exception {
        if (Automations.isServiceModeDisabled()) {
            HttpResponse.sendJson(out, 403, new JSONObject()
                    .put("success", false)
                    .put("error", Messages.get("errors.action_group_run_paused_service_mode"))
                    .toString());
            return true;
        }
        if (!ActionGroups.exists(id)) {
            HttpResponse.sendError(out, 404, Messages.get("errors.action_group_not_found"));
            return true;
        }
        if (StepUpGate.anyGated() && !StepUpGate.callerExempt()
                && !StepUpGate.requireBundle("run", Messages.get("stepup.run_named", groupName(id)), out)) {
            return true;
        }
        submitExplicit(() -> {
            try {
                Automations.runActionListExplicitly(ActionGroups.getActions(id));
            } catch (Throwable t) {
                logger.error("Action group " + id + " failed", t);
            }
        });
        HttpResponse.sendJsonSuccess(out);
        return true;
    }

    /**
     * Enable or disable an automation by id from the request body's "disabled" flag.
     * The body is parsed inside a try/catch so malformed JSON returns a 400 instead of propagating a
     * JSONException out of handle() (see addOrUpdateAutomation).
     *
     * @param id   The id of the automation to enable/disable
     * @param body The raw request body expected to contain the "disabled" boolean
     * @param out  The output stream to write the response to
     * @return true so the router treats the request as handled
     */
    private static boolean disableAutomation(String id, String body, OutputStream out) throws Exception {
        JSONObject json = parseMutationBody(body, out);
        if (json == null) return true;
        // Require a real boolean rather than defaulting. optBoolean("disabled", false) turned a
        // missing or non-boolean value into an ENABLE — the opposite of what a caller sending
        // {"disabled":"yes"} intends, and the unsafe direction for a flag that governs autonomous
        // vehicle actuation.
        if (!(json.opt("disabled") instanceof Boolean)) {
            HttpResponse.sendError(out, 400, "Body must contain a boolean \"disabled\" field.");
            return true;
        }
        if (!StepUpGate.requireBundle("config", Messages.get("stepup.change_automations"), out)) return true;
        if (Automations.disableAutomation(id, json.getBoolean("disabled"))) {
            HttpResponse.sendJsonSuccess(out);
        } else {
            HttpResponse.sendError(out, 404, Messages.get("errors.automation_not_found"));
        }
        return true;
    }

    /**
     * Set automatic/manual/disabled mode. Kept separate from the legacy disable
     * endpoint so existing clients retain their exact boolean enable/disable contract.
     */
    private static boolean setAutomationMode(String id, String body, OutputStream out) throws Exception {
        JSONObject json = parseMutationBody(body, out);
        if (json == null) return true;
        Object rawMode = json.opt("mode");
        if (!(rawMode instanceof String)
                || !Automation.isValidMode((String) rawMode)) {
            HttpResponse.sendError(out, 400,
                    "Body must contain mode \"automatic\", \"manual\", or \"disabled\".");
            return true;
        }
        if (!StepUpGate.requireBundle("config", Messages.get("stepup.change_automations"), out)) return true;
        if (Automations.setAutomationMode(id, (String) rawMode)) {
            HttpResponse.sendJsonSuccess(out);
        } else {
            HttpResponse.sendError(out, 404, Messages.get("errors.automation_not_found"));
        }
        return true;
    }
}
