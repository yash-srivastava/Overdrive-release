package com.overdrive.app.remoteaccess;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Iterator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.json.JSONObject;
import org.junit.Test;

/** Pins the display-only translation codes to the English catalogs the page and notifications render them with. */
public class RemoteAccessMessageCodesTest {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(\\w+)\\}");

    /** English sentences the Java code produces, one or more per catalog key. door_* parts are not classified:
     *  the page and RemoteAccessReasonText map them from the {doors} list. */
    private static final String[][] JAVA_SENTENCES = {
            {"no_parked_position", "Automatic action paused because the GPS fix is stale; no parked position (odometer unavailable)"},
            {"no_parked_position_driven", "Automatic action paused because the GPS fix is stale; no parked position (car has driven 7.3 km since its last GPS fix)"},
            {"phrase_parked_no_fix", "no GPS fix recorded since OverDrive started"},
            {"phrase_parked_no_odometer", "no odometer reading before the last GPS fix"},
            {"phrase_parked_odometer_unavailable", "odometer unavailable"},
            {"phrase_parked_odometer_lower", "odometer reads lower than at the last GPS fix"},
            {"shared_bluetooth_on", "Shared parked Bluetooth on (collector started/refreshed; active=true)"},
            {"shared_bluetooth_off", "Shared parked Bluetooth off (collector started/refreshed; active=true)"},
            {"monitoring_start_failed", "Monitoring could not start; master switch is off"},
            {"monitoring_enabled", "Proximity monitoring enabled"},
            {"master_switch_off", "Master switch off"},
            {"stable_arrival", "Stable arrival"},
            {"stable_departure", "Stable departure"},
            {"keyfob_arrival", "Fresh physical key fob arrival"},
            {"keyfob_departure", "Fresh physical key fob departure"},
            {"keyfob_absence", "Confirmed physical key fob absence"},
            {"local_action_interrupted", "Local action interrupted or unavailable"},
            {"keyfob_action_interrupted", "Local key fob action interrupted or unavailable"},
            {"key_search_action_interrupted", "Local physical key search action interrupted or unavailable"},
            {"auto_unlock_disabled", "Automatic unlock is disabled"},
            {"auto_lock_disabled", "Automatic lock is disabled"},
            {"safe_zone_paused", "Safe-zone restriction paused this action"},
            {"safe_zone_changed", "Safe-zone selection or geometry changed before the command"},
            {"safe_zone_inside", "Automatic action paused inside a selected safe zone"},
            {"safe_zone_boundary", "Automatic action paused near a safe-zone boundary"},
            {"safe_zone_missing", "A selected safe zone was removed; review the safe-zone selection"},
            {"safe_zone_invalid", "Selected safe-zone geometry is unavailable or invalid"},
            {"safe_zone_none_selected", "Choose a safe zone before restricting automatic actions"},
            {"gps_fix_stale", "Automatic action paused because the GPS fix is stale"},
            {"gps_accuracy_poor", "Automatic action paused because GPS accuracy is insufficient"},
            {"proximity_disabled", "Proximity is disabled"},
            {"gps_unavailable", "Automatic action paused until a fresh, reliable GPS position is available"},
            {"keyfob_search_paused_locked", "Driver door is already locked; the key fob search is paused while locked"},
            {"phones_must_confirm_away", "Every active Bluetooth phone must confirm Away; a nearby key prevents locking"},
            {"keyfob_departure_required", "Fresh confirmed keyfob departure is required"},
            {"keyfob_lock_phone_near", "A trusted phone is near the car; phone priority blocks keyfob locking"},
            {"keyfob_unlock_key_inside", "The key was left inside after a phone lock; unlock with a trusted phone"},
            {"keyfob_d50f_experiment_no_lock", "D50F keyfob experiment: key absence confirmed, but this experiment never locks the car from the key alone"},
            {"newer_signal_revoked", "Newer signal revoked this transition"},
            {"learning_mode_no_command", "Learning mode: no vehicle command sent"},
            {"approach_expired", "Approach reading expired before the command"},
            {"vehicle_must_be_off", "Vehicle must be confirmed off"},
            {"lock_state_unknown", "Local lock state is unknown"},
            {"signal_expired_readback", "Signal expired during driver-door readback"},
            {"already_unlocked", "Driver door is already unlocked (rail=r1)"},
            {"already_locked", "Driver door is already locked (rail=r1)"},
            {"cooldown_active", "Cooldown active"},
            {"relock_grace", "Relock grace: a door must open or 10 s must pass after the proximity unlock"},
            {"doors_unavailable", "Door and lid state unavailable"},
            {"close_all_doors", "Close all doors, hood and trunk: hood open, trunk unknown"},
            {"state_changed_before_command", "Signal or vehicle state changed before command"},
            {"lock_state_expired_before_command", "Signal or lock state expired before command"},
            {"insufficient_lease", "Insufficient lease left for local actuation"},
            {"command_in_progress", "Command already in progress"},
            {"local_accepted_awaiting", "Local command accepted; awaiting driver-door readback (rail=r1)"},
            {"sent_confirmation_off", "Command sent; vehicle confirmation off"},
            {"lock_state_confirmed", "Driver-door lock state confirmed"},
            {"unlock_state_confirmed", "Driver-door unlock state confirmed"},
            {"unlocked_by_key_button", "Driver door was unlocked with the key's button, not by OverDrive"},
            {"unlocked_by_door_handle", "Driver door was unlocked at the door handle, not by OverDrive"},
            {"unlock_confirmed_local_cloud_not_sent", "Driver-door unlock state confirmed via local command; cloud command not sent (rail=r1)"},
            {"unlock_confirmed_without_command_cloud_not_sent", "Driver-door unlock state confirmed without a command (local command failed: bus error); cloud command not sent (rail=r1)"},
            {"unlock_confirmed_via_cloud", "Driver-door unlock state confirmed via cloud command (rail=r1)"},
            {"unlock_confirmed_local_cloud_failed", "Driver-door unlock state confirmed via local command; cloud command failed: timeout (rail=r1)"},
            {"unlock_confirmed_without_command_cloud_failed", "Driver-door unlock state confirmed without a command (local command failed: bus error); cloud command failed: timeout (rail=r1)"},
            {"accepted_unconfirmed", "Command accepted; driver-door change could not be confirmed"},
            {"still_locked_resent", "Driver door still locked; local command re-sent"},
            {"cloud_accepted_awaiting", "Cloud command accepted; awaiting driver-door readback (rail=r1)"},
            {"confirmed_local_cloud_not_sent", "Driver-door lock state confirmed via local command; cloud command not sent (rail=r1)"},
            {"confirmed_without_command_cloud_not_sent", "Driver-door lock state confirmed without a command (local command failed: bus error); cloud command not sent (rail=r1)"},
            {"confirmed_via_cloud", "Driver-door lock state confirmed via cloud command (rail=r1)"},
            {"confirmed_local_cloud_failed", "Driver-door lock state confirmed via local command; cloud command failed: timeout (rail=r1)"},
            {"confirmed_without_command_cloud_failed", "Driver-door lock state confirmed without a command (local command failed: bus error); cloud command failed: timeout (rail=r1)"},
            {"cloud_acknowledged_unconfirmed", "Cloud command acknowledged; driver-door change could not be confirmed locally (rail=r1)"},
            {"accepted_unconfirmed_cloud_not_sent", "Command accepted; driver-door change could not be confirmed; cloud command not sent: cloud fallback switched off (rail=r1)"},
            {"local_failed_cloud_not_sent", "Local command failed (bus error); cloud command not sent: cloud fallback switched off (rail=r1)"},
            {"local_unconfirmed_cloud_failed", "Local command unconfirmed; cloud command failed: timeout (rail=r1)"},
            {"local_failed_cloud_failed", "Local command failed (bus error); cloud command failed: timeout (rail=r1)"},
            {"cloud_acknowledged_superseded_lock", "Cloud command acknowledged; local confirmation stopped by a newer lock decision"},
            {"cloud_acknowledged_superseded_unlock", "Cloud command acknowledged; local confirmation stopped by a newer unlock decision"},
            {"accepted_superseded_lock", "Command accepted; confirmation stopped by a newer lock decision"},
            {"accepted_superseded_unlock", "Command accepted; confirmation stopped by a newer unlock decision"},
            {"local_failed_superseded_lock", "Local command failed (bus error); cloud command abandoned for a newer lock decision"},
            {"local_failed_superseded_unlock", "Local command failed (bus error); cloud command abandoned for a newer unlock decision"},
            {"car_app_unavailable", "The car app is unavailable. Open OverDrive and retry."},
            {"temporarily_unavailable", "Remote access is temporarily unavailable"},
            {"select_enabled_phone", "Select an enabled trusted phone"},
            {"calibration_needs_advanced", "Enable Advanced mode to capture calibration values"},
            {"choose_near_or_away", "Choose near or away"},
            {"calibration_needs_readings", "Wait for at least three fresh connected readings"},
            {"near_above_away", "Near threshold must be higher than away threshold"},
            {"keyfob_window_steps", "Key fob locking window must use 5-second steps"},
            {"keyfob_detection_first", "Enable key fob detection before key fob locking"},
            {"select_safe_zone", "Select at least one safe zone for the proximity restriction"},
            {"select_paired_device", "Select a valid paired Bluetooth device"},
            {"phone_not_trusted", "Selected phone must be in the trusted list"},
            {"needs_keyfob_or_phone", "Enable key fob detection or add and enable a trusted paired phone"},
            {"select_reading_phone", "Select a trusted phone for Bluetooth readings"},
            {"too_many_phones", "At most eight trusted phones are supported"},
            {"phone_address_invalid", "Each trusted phone needs a unique valid Bluetooth address"},
            {"phone_name_too_long", "Phone name is too long"},
            {"phone_thresholds_invalid", "Each phone's near threshold must exceed away within [-127,20]"},
            {"too_many_safe_zones", "At most ten proximity safe zones are supported"},
            {"safe_zone_ids_invalid", "Select unique valid safe zone IDs"},
            {"open_car_app_first", "Open the car app before enabling monitoring"},
            {"phones_must_be_paired", "Every enabled trusted phone must be paired with the car"},
            {"phone_never_connected_min", "Pixel 8 has not connected since 3 min; bring it to the car once or disable it"},
            {"phone_never_connected_s", "Pixel 8 has not connected since 10 s; bring it to the car once or disable it"},
            {"phone_connected_not_away", "Pixel 8 is connected but not confirmed away"},
            {"phone_disconnected_not_away", "Pixel 8 is disconnected but not confirmed away"},
            {"phone_is_near", "Pixel 8 is near"},
            {"phrase_cloud_not_configured", "cloud not configured"},
            {"phrase_cloud_not_available", "cloud leg not available for this command"},
            {"phrase_no_network", "no network"},
            {"phrase_not_parked", "vehicle not confirmed parked"},
            {"phrase_not_parked", "blocked: vehicle not confirmed parked"},
            {"phrase_acknowledged", "acknowledged"},
            {"phrase_timeout", "timeout"},
            {"phrase_car_offline", "car offline in BYD cloud"},
            {"phrase_settings_changed", "settings changed"},
            {"phrase_cloud_fallback_off", "cloud fallback switched off"},
            {"phrase_learning_mode", "Learning mode"},
            {"phrase_decision_revoked", "decision revoked"},
            {"phrase_vehicle_not_off", "vehicle no longer off"},
            {"phrase_doors_unavailable", "door and lid state unavailable"},
            {"phrase_local_at_target", "local state already at target"},
            {"phrase_budget_exhausted", "decision budget exhausted"},
            {"phrase_master_switch_off", "master switch off"},
            {"phrase_collector_active", "collector started/refreshed; active=true"},
            {"phrase_collector_inactive", "collector started/refreshed; active=false"},
            {"phrase_collector_no_app", "collector not started: car app unavailable"},
            {"phrase_collector_unpaired", "collector not started: A trusted phone is no longer paired"},
            {"phrase_collector_stopping", "collector not started: Previous monitor is still stopping"}
    };

    @Test
    public void everyJavaSentenceClassifiesToItsKeyWithTheCatalogPlaceholders() throws Exception {
        JSONObject server = catalog("web/i18n", "en").getJSONObject("remote_access").getJSONObject("server");
        java.util.Set<String> covered = new java.util.TreeSet<>();
        for (String[] row : JAVA_SENTENCES) {
            String key = row[0], sentence = row[1];
            assertTrue(key, server.has(key));
            if (key.startsWith("phrase_")) {
                assertEquals(sentence, key, RemoteAccessMessageCodes.phraseKey(sentence));
            } else {
                RemoteAccessMessageCodes.Code code = RemoteAccessMessageCodes.classify(sentence);
                assertNotNull(sentence, code);
                assertEquals(sentence, key, code.key);
                assertEquals(sentence, placeholders(server.getString(key)),
                        new java.util.TreeSet<>(code.args.keySet()).toString());
            }
            covered.add(key);
        }
        java.util.Set<String> catalogKeys = new java.util.TreeSet<>();
        for (Iterator<String> keys = server.keys(); keys.hasNext(); ) {
            String key = keys.next();
            if (!key.startsWith("door_")) catalogKeys.add(key);
        }
        assertEquals(catalogKeys, covered);
    }

    @Test
    public void serverCatalogHasEveryPageKeyWithTheSamePlaceholders() throws Exception {
        JSONObject page = catalog("web/i18n", "en").getJSONObject("remote_access").getJSONObject("server");
        JSONObject server = catalog("server-i18n", "en").getJSONObject("remote_access").getJSONObject("server");
        for (Iterator<String> keys = page.keys(); keys.hasNext(); ) {
            String key = keys.next();
            assertTrue(key, server.has(key));
            assertEquals(key, placeholders(page.getString(key)), placeholders(server.getString(key)));
        }
        assertEquals(page.length(), server.length());
    }

    @Test
    public void hebrewCatalogHasEveryServerKeyWithTheSamePlaceholders() throws Exception {
        JSONObject en = catalog("web/i18n", "en").getJSONObject("remote_access").getJSONObject("server");
        JSONObject he = catalog("web/i18n", "he").getJSONObject("remote_access").getJSONObject("server");
        for (Iterator<String> keys = en.keys(); keys.hasNext(); ) {
            String key = keys.next();
            assertTrue(key, he.has(key));
            assertEquals(key, placeholders(en.getString(key)), placeholders(he.getString(key)));
        }
    }

    @Test
    public void nestedPhrasesAndDetailAreReported() throws Exception {
        RemoteAccessMessageCodes.Code code = RemoteAccessMessageCodes.classify(
                "Local command failed (bus error); cloud command not sent: settings changed (path=a rail=b)");
        assertNotNull(code);
        assertEquals("local_failed_cloud_not_sent", code.key);
        assertEquals("bus error", code.args.get("failure"));
        assertEquals("settings changed", code.args.get("skipped"));
        assertEquals(" (path=a rail=b)", code.args.get("detail"));
        assertEquals("phrase_settings_changed", code.argKeys.get("skipped"));
        assertFalse(code.argKeys.containsKey("failure"));

        code = RemoteAccessMessageCodes.classify("Local command failed (timeout); cloud command not sent: no network");
        assertNotNull(code);
        assertEquals("phrase_no_network", code.argKeys.get("skipped"));

        code = RemoteAccessMessageCodes.classify(
                "Shared parked Bluetooth on (collector not started: A trusted phone is no longer paired)");
        assertNotNull(code);
        assertEquals("shared_bluetooth_on", code.key);
        assertEquals("phrase_collector_unpaired", code.argKeys.get("outcome"));

        code = RemoteAccessMessageCodes.classify("Local command unconfirmed; cloud command failed: "
                + DiLink5GateActuationPolicy.CLOUD_LEG_SKIP_LOCAL_AT_TARGET);
        assertNotNull(code);
        assertEquals("", code.args.get("detail"));
        assertEquals("phrase_local_at_target", code.argKeys.get("cloud"));
    }

    @Test
    public void annotateAddsFieldsOnlyForKnownTexts() throws Exception {
        JSONObject known = RemoteAccessMessageCodes.annotate(new JSONObject().put("reason", "Cooldown active"),
                "reason", "Cooldown active");
        assertEquals("Cooldown active", known.getString("reason"));
        assertEquals("cooldown_active", known.getString("reasonKey"));
        assertFalse(known.has("reasonArgs"));

        JSONObject relock = RemoteAccessMessageCodes.annotate(new JSONObject(), "message",
                "Relock grace: a door must open or 45 s must pass after the proximity unlock");
        assertEquals("relock_grace", relock.getString("messageKey"));
        assertEquals("45", relock.getJSONObject("messageArgs").getString("seconds"));
        assertFalse(relock.has("messageArgCodes"));

        JSONObject unknown = RemoteAccessMessageCodes.annotate(new JSONObject(), "error", "Rate limited, retry in 3 s");
        assertEquals(0, unknown.length());
        assertNull(RemoteAccessMessageCodes.classify(null));
        assertNull(RemoteAccessMessageCodes.annotate(null, "error", "Cooldown active"));
    }

    @Test
    public void parkedPositionPauseInsideACloudOutcomeKeepsTheOutcomeCode() throws Exception {
        String pause = "Automatic action paused because the GPS fix is stale; no parked position (odometer unavailable)";
        RemoteAccessMessageCodes.Code direct = RemoteAccessMessageCodes.classify(pause);
        assertEquals("no_parked_position", direct.key);
        assertEquals("gps_fix_stale", direct.argKeys.get("message"));
        assertEquals("phrase_parked_odometer_unavailable", direct.argKeys.get("reason"));

        JSONObject outcome = RemoteAccessMessageCodes.annotate(new JSONObject(), "message",
                "Command accepted; driver-door change could not be confirmed; cloud command not sent: "
                        + pause + " (path=sdk rail=carsvc)");
        assertEquals("accepted_unconfirmed_cloud_not_sent", outcome.getString("messageKey"));
        assertEquals(pause, outcome.getJSONObject("messageArgs").getString("skipped"));
        assertEquals(" (path=sdk rail=carsvc)", outcome.getJSONObject("messageArgs").getString("detail"));
        JSONObject skipped = outcome.getJSONObject("messageArgCodes").getJSONObject("skipped");
        assertEquals("no_parked_position", skipped.getString("key"));
        assertEquals("odometer unavailable", skipped.getJSONObject("args").getString("reason"));
        assertEquals("gps_fix_stale", skipped.getJSONObject("argKeys").getString("message"));

        String driven = "Automatic action paused because GPS accuracy is insufficient; "
                + "no parked position (car has driven 7.3 km since its last GPS fix)";
        RemoteAccessMessageCodes.Code failed = RemoteAccessMessageCodes.classify(
                "Local command failed (timeout); cloud command not sent: " + driven + " (path=sdk)");
        assertEquals("local_failed_cloud_not_sent", failed.key);
        assertEquals(driven, failed.args.get("skipped"));
        assertEquals(" (path=sdk)", failed.args.get("detail"));
        RemoteAccessMessageCodes.Code inner = RemoteAccessMessageCodes.classify(driven);
        assertEquals("no_parked_position_driven", inner.key);
        assertEquals("7.3", inner.args.get("km"));
        assertEquals("gps_accuracy_poor", inner.argKeys.get("message"));
    }

    private static String placeholders(String text) {
        java.util.TreeSet<String> names = new java.util.TreeSet<>();
        Matcher matcher = PLACEHOLDER.matcher(text);
        while (matcher.find()) names.add(matcher.group(1));
        return names.toString();
    }

    private static JSONObject catalog(String folder, String locale) throws Exception {
        String relative = "app/src/main/assets/" + folder + "/" + locale + ".json";
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            for (Path candidate : new Path[] {current.resolve(relative), current.resolve(relative.substring(4))}) {
                if (Files.isRegularFile(candidate)) {
                    return new JSONObject(new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8));
                }
            }
            current = current.getParent();
        }
        throw new java.io.FileNotFoundException(relative);
    }
}
