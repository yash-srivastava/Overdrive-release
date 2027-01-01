package com.overdrive.app.server;

import com.overdrive.app.byd.cloud.BydCloudClient;
import com.overdrive.app.byd.cloud.BydCloudConfig;
import com.overdrive.app.byd.cloud.BydCloudDeterrent;
import com.overdrive.app.byd.cloud.BydCloudRegionCatalog;
import com.overdrive.app.byd.cloud.crypto.BydCryptoUtils;
import com.overdrive.app.byd.routing.VehicleCommandRouter;
import com.overdrive.app.byd.routing.VehicleCommandRouter.CommandResult;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * HTTP API handler for BYD Cloud account setup and testing.
 * 
 * Endpoints:
 *   GET  /api/bydcloud/status  — connection state and stored config
 *   POST /api/bydcloud/setup   — check an account (login, car, PIN), then save it
 *   POST /api/bydcloud/test    — test a command (flash lights)
 *   POST /api/bydcloud/clear   — clear stored credentials
 */
public class BydCloudApiHandler {

    private static final String TAG = "BydCloudApi";
    private static final DaemonLogger logger = DaemonLogger.getInstance(TAG);

    /** Held while /setup or /signin-again runs: two at once would each start a cloud runtime. */
    private static final AtomicBoolean signInRunning = new AtomicBoolean();

    /**
     * Handle BYD Cloud API requests.
     * @return true if handled
     */
    public static boolean handle(String method, String path, String body, OutputStream out) throws Exception {
        String cleanPath = path.contains("?") ? path.substring(0, path.indexOf("?")) : path;

        if (cleanPath.equals("/api/bydcloud/status") && method.equals("GET")) {
            handleStatus(out);
            return true;
        }
        boolean setup = cleanPath.equals("/api/bydcloud/setup");
        if (method.equals("POST") && (setup || cleanPath.equals("/api/bydcloud/signin-again"))) {
            if (!signInRunning.compareAndSet(false, true)) {
                JSONObject response = new JSONObject();
                response.put("success", false);
                response.put("error", Messages.get("errors.bydcloud_signin_in_progress"));
                response.put("reason", "in_progress");
                HttpResponse.sendJson(out, response.toString());
                return true;
            }
            try {
                if (setup) handleSetup(out, body);
                else handleSignInAgain(out);
            } finally {
                signInRunning.set(false);
            }
            return true;
        }
        if (cleanPath.equals("/api/bydcloud/settings") && method.equals("POST")) {
            handleSettings(out, body);
            return true;
        }
        if (cleanPath.equals("/api/bydcloud/test") && method.equals("POST")) {
            handleTest(out, body);
            return true;
        }
        if (cleanPath.equals("/api/bydcloud/clear") && method.equals("POST")) {
            handleClear(out);
            return true;
        }
        return false;
    }

    /**
     * GET /api/bydcloud/status — return current BYD Cloud config state.
     */
    private static void handleStatus(OutputStream out) throws Exception {
        JSONObject response = new JSONObject();
        response.put("success", true);

        BydCloudConfig config = BydCloudConfig.fromUnifiedConfig();
        JSONObject status = new JSONObject();
        status.put("configured", config.isConfigured());
        status.put("verified", config.isVerified());
        status.put("enabled", config.enabled);
        status.put("username", config.username);
        status.put("vin", config.vin);
        status.put("countryCode", config.countryCode);
        status.put("region", config.region);
        // Never return derived keys to the UI
        status.put("hasLoginKey", !config.loginKey.isEmpty());
        status.put("hasCommandPwd", !config.commandPwd.isEmpty());

        // #1600: another device (the BYD app) took the session; OverDrive waits for the user.
        status.put("signedOutElsewhere",
                com.overdrive.app.byd.cloud.CloudSignOutState.isSignedOutElsewhere());
        status.put("signedOutElsewhereAt",
                com.overdrive.app.byd.cloud.CloudSignOutState.signedOutAt());

        // Cloud push status
        status.put("cloudPush", com.overdrive.app.byd.cloud.BydCloudDataProvider.getInstance().getStatusJson());

        response.put("status", status);
        HttpResponse.sendJson(out, response.toString());
    }

    /**
     * POST /api/bydcloud/settings — update toggle settings (cloudDataMerge).
     */
    private static void handleSettings(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        try {
            JSONObject req = new JSONObject(body);

            JSONObject fullConfig = UnifiedConfigManager.loadConfig();
            JSONObject bydCloud = fullConfig.optJSONObject("bydCloud");
            if (bydCloud == null) {
                response.put("success", false);
                response.put("error", Messages.get("errors.bydcloud_not_configured"));
                HttpResponse.sendJson(out, response.toString());
                return;
            }

            JSONObject delta = new JSONObject();
            if (req.has("cloudDataMerge")) {
                delta.put("cloudDataMerge", req.optBoolean("cloudDataMerge", false));
            }

            boolean persisted = UnifiedConfigManager.updateSection("bydCloud", delta);
            if (!persisted) {
                response.put("success", false);
                response.put("error", Messages.get("errors.bydcloud_settings_save_failed"));
                HttpResponse.sendJson(out, response.toString());
                return;
            }

            // Sync poller state based on new toggle value
            com.overdrive.app.byd.cloud.BydCloudDataProvider.getInstance().syncPollerState();

            response.put("success", true);
        } catch (Exception e) {
            response.put("success", false);
            response.put("error", e.getMessage());
        }
        HttpResponse.sendJson(out, response.toString());
    }

    /**
     * POST /api/bydcloud/setup — derive keys from raw credentials, test login, save.
     * Nothing is saved until every step passed, so a failed change keeps the account that worked.
     * A failed BYD step carries a {@code reason}: signin, busy, no_answer, no_car, car_list, pin_rejected,
     * pin_refused or not_saved. While another sign-in runs, the reason is in_progress.
     * 
     * Request body:
     * {
     *   "username": "user@example.com",
     *   "password": "rawPassword",
     *   "controlPin": "123456",
     *   "countryCode": "GB",   // optional, maps to server region
     *   "language": "en"       // optional, defaults from country
     * }
     */
    private static void handleSetup(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();
        boolean restart = false;

        try {
            int clears = BydCloudConfig.clearCount();
            JSONObject req = new JSONObject(body);
            String username = req.optString("username", "").trim();
            String password = req.optString("password", "").trim();
            String controlPin = req.optString("controlPin", "").trim();
            String countryCode = BydCloudRegionCatalog.normalizeCountryCode(req.optString("countryCode", ""));
            String language = req.optString("language", "").trim();
            String requestedRegion = BydCloudRegionCatalog.normalizeRegion(req.optString("region", ""));

            // Country is the source of truth. Multiple country codes can share
            // one BYD node, so derive region from the same catalog used by the UI.
            if (countryCode.isEmpty()) {
                countryCode = BydCloudRegionCatalog.defaultCountryForRegion(requestedRegion);
            }
            if (!BydCloudRegionCatalog.isSupportedCountryCode(countryCode)) {
                logger.warn("Unsupported BYD countryCode=" + countryCode + "; falling back to default");
                countryCode = BydCloudRegionCatalog.DEFAULT_COUNTRY_CODE;
            }
            String region = BydCloudRegionCatalog.regionForCountryCode(countryCode);
            if (language.isEmpty()) {
                language = BydCloudRegionCatalog.languageForCountryCode(countryCode);
            }

            // Validate inputs
            if (username.isEmpty()) {
                response.put("success", false);
                response.put("error", Messages.get("errors.bydcloud_email_required"));
                return;
            }

            // For updates: if password/PIN are empty, reuse existing derived keys
            BydCloudConfig existing = BydCloudConfig.fromUnifiedConfig();
            String loginKey;
            String signPassword;
            String commandPwd;
            String rawPasswordForSave;

            if (!password.isEmpty()) {
                loginKey = BydCryptoUtils.pwdLoginKey(password);
                signPassword = BydCryptoUtils.md5Hex(password);
                rawPasswordForSave = password;
            } else if (existing.isConfigured()) {
                loginKey = existing.loginKey;
                signPassword = existing.signPassword;
                rawPasswordForSave = existing.rawPassword;
            } else {
                response.put("success", false);
                response.put("error", Messages.get("errors.bydcloud_password_required_first_setup"));
                return;
            }

            if (!controlPin.isEmpty()) {
                if (!controlPin.matches("\\d{4,6}")) {
                    response.put("success", false);
                    response.put("error", Messages.get("errors.bydcloud_pin_format"));
                    return;
                }
                commandPwd = BydCryptoUtils.md5Hex(controlPin);
            } else if (existing.isConfigured()) {
                commandPwd = existing.commandPwd;
            } else {
                response.put("success", false);
                response.put("error", Messages.get("errors.bydcloud_pin_required_first_setup"));
                return;
            }

            logger.info("Testing BYD Cloud login for: " + maskAccount(username));
            logger.info("  countryCode=" + countryCode + ", language=" + language + ", region=" + region);
            logger.info("  loginKey derived: [redacted]");
            logger.info("  commandPwd derived: [redacted]");

            // Test login
            BydCloudConfig config = BydCloudConfig.forSetup(username, loginKey, signPassword,
                    commandPwd, rawPasswordForSave, countryCode, language, region);
            BydCloudClient client = BydCloudClient.forSetup(config);

            InputStream tablesStream = getTablesStream(config);
            if (tablesStream == null) {
                logger.error("  FAILED: transport tables not found at /data/local/tmp/ or in assets");
                response.put("success", false);
                response.put("error", Messages.get("errors.bydcloud_bangcle_tables_missing_reinstall"));
                return;
            }

            try {
                client.init(tablesStream);
                logger.info("  Bangcle tables loaded successfully");
            } finally {
                try { tablesStream.close(); } catch (Exception ignored) {}
            }

            // Login
            logger.info("  Step 1/3: Logging in to BYD cloud...");
            client.login();
            // Only the saved credentials on the saved node replaced the running session. After any
            // other login, the runtime and a "signed out elsewhere" pause stay as they were.
            restart = existing.isVerified() && existing.username.equalsIgnoreCase(username)
                    && existing.region.equals(region) && existing.loginKey.equals(loginKey);
            logger.info("  Step 1/3: Login succeeded");

            // Fetch VIN and vehicle type
            String vin;
            String energyType = "";
            logger.info("  Step 2/3: Fetching vehicle list...");
            try {
                String[] vinAndType = client.fetchFirstVinAndEnergyType();
                vin = vinAndType[0];
                energyType = vinAndType[1];
                logger.info("  Step 2/3: Found VIN=***" + vin.substring(Math.max(0, vin.length() - 4))
                        + " energyType=" + energyType);
            } catch (Exception e) {
                logger.warn("  Step 2/3: FAILED to fetch vehicles: " + e.getMessage());
                response.put("success", false);
                response.put("error", e instanceof BydCloudClient.NoVehicleException
                        ? Messages.get("errors.bydcloud_login_no_vehicles")
                        : e instanceof BydCloudClient.ReplyCodeException
                                && "1009".equals(((BydCloudClient.ReplyCodeException) e).code)
                        ? Messages.get("errors.bydcloud_temporarily_unavailable")
                        : Messages.get("errors.bydcloud_vehicle_list_failed"));
                response.put("reason", carListReason(e));
                return;
            }

            // Verify control PIN
            logger.info("  Step 3/3: Verifying control PIN...");
            try {
                client.verifyControlPassword(vin);
                logger.info("  Step 3/3: Control PIN verified");
            } catch (Exception e) {
                logger.warn("  Step 3/3: FAILED to verify PIN: " + e.getMessage());
                response.put("success", false);
                response.put("error", pinStepErrorText(e));
                response.put("reason", pinStepReason(e));
                return;
            }

            // A pending OPENAIR session belongs to the previous cloud identity.
            // Clear it before replacing the stored account/VIN configuration.
            VehicleCommandRouter.getInstance().clearRemoteClimateSession();

            // An account removed while this ran stays removed.
            boolean saved;
            synchronized (BydCloudConfig.class) {
                saved = BydCloudConfig.clearCount() == clears
                        && BydCloudConfig.saveCredentials(username, loginKey, signPassword,
                        commandPwd, rawPasswordForSave, vin, countryCode, language, region,
                        energyType);
            }
            if (!saved) {
                response.put("success", false);
                response.put("error", Messages.get("errors.bydcloud_settings_save_failed"));
                response.put("reason", "not_saved");
                return;
            }

            // Reset deterrent so it picks up new credentials
            BydCloudDeterrent.getInstance().reset();
            restart = true;

            logger.info("BYD Cloud setup complete: VIN=***" + vin.substring(Math.max(0, vin.length() - 4)));

            response.put("success", true);
            response.put("vin", vin);
            if (!energyType.isEmpty()) response.put("energyType", energyType);
            response.put("message", Messages.get("messages.bydcloud_connected"));

        } catch (Exception e) {
            logger.warn("BYD Cloud setup failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", signInErrorText(e));
            response.put("reason", signInReason(e));
        } finally {
            // Every exit, and before the answer: the page reads the status as soon as it has it.
            if (restart) restartCloudRuntime();
            HttpResponse.sendJson(out, response.toString());
        }
    }

    /**
     * Runs the cloud on the saved account after the user signed in, which ends a "signed out
     * elsewhere" pause (#1600). reset() only stops the push subscriber, the poller and the DI5
     * parked heartbeat, so each is started again here instead of at the next car start.
     */
    private static void restartCloudRuntime() {
        com.overdrive.app.byd.cloud.BydCloudDataProvider provider =
                com.overdrive.app.byd.cloud.BydCloudDataProvider.getInstance();
        provider.reset();
        // After reset(): the old session's last answer can still be "signed out elsewhere".
        com.overdrive.app.byd.cloud.CloudSignOutState.clear();
        provider.startSubscriberIfConfigured();
        CameraDaemon.reconcileDi5CloudKeepAliveFromConfig();
    }

    /** BYD's wrong or locked PIN codes: 5005/5006/5011 abroad, 3/15/16 on the China host. */
    private static final java.util.Set<String> PIN_REJECTED_CODES = new java.util.HashSet<>(
            java.util.Arrays.asList("5005", "5006", "5011", "3", "15", "16"));

    /**
     * What the BYD Cloud card shows when the control PIN step fails. Only a wrong or locked PIN
     * says "check the PIN"; any other refusal (240 on the China host) shows BYD's own reason.
     */
    static String pinStepErrorText(Exception e) {
        if (!(e instanceof BydCloudClient.ReplyCodeException)) return signInErrorText(e);
        BydCloudClient.ReplyCodeException reply = (BydCloudClient.ReplyCodeException) e;
        if ("1009".equals(reply.code)) return signInErrorText(e);
        if (PIN_REJECTED_CODES.contains(reply.code)) {
            return Messages.get("errors.bydcloud_login_pin_rejected", reply.code);
        }
        return reply.serverMessage.isEmpty()
                ? Messages.get("errors.bydcloud_login_pin_step_refused", reply.code)
                : Messages.get("errors.bydcloud_login_pin_step_refused_with_detail",
                        reply.code, reply.serverMessage);
    }

    /** Machine-readable twin of {@link #pinStepErrorText}. */
    static String pinStepReason(Exception e) {
        if (!(e instanceof BydCloudClient.ReplyCodeException)
                || "1009".equals(((BydCloudClient.ReplyCodeException) e).code)) return signInReason(e);
        return PIN_REJECTED_CODES.contains(((BydCloudClient.ReplyCodeException) e).code)
                ? "pin_rejected" : "pin_refused";
    }

    /** Machine-readable reason of a failed vehicle list. */
    static String carListReason(Exception e) {
        if (e instanceof BydCloudClient.NoVehicleException) return "no_car";
        return "busy".equals(signInReason(e)) ? "busy" : "car_list";
    }

    /** Machine-readable twin of {@link #signInErrorText}. */
    static String signInReason(Exception e) {
        if (!(e instanceof BydCloudClient.ReplyCodeException)) return "no_answer";
        return "1009".equals(((BydCloudClient.ReplyCodeException) e).code) ? "busy" : "signin";
    }

    /**
     * Login id for the log. An email keeps its first letter and domain. Anything else (China
     * accounts sign in with a phone number) keeps only its last two characters.
     */
    static String maskAccount(String username) {
        if (username == null || username.isEmpty()) return "***";
        int at = username.indexOf('@');
        if (at > 0) return username.charAt(0) + "***" + username.substring(at);
        return username.length() > 4 ? "***" + username.substring(username.length() - 2) : "***";
    }

    /** What the BYD Cloud card shows for a failed sign-in; the English exception text stays in the log. */
    static String signInErrorText(Exception e) {
        if (e instanceof BydCloudClient.ReplyCodeException) {
            String code = ((BydCloudClient.ReplyCodeException) e).code;
            return "1009".equals(code) ? Messages.get("errors.bydcloud_temporarily_unavailable")
                    : Messages.get("errors.bydcloud_login_failed", code);
        }
        return Messages.get("errors.bydcloud_signin_failed");
    }

    /**
     * POST /api/bydcloud/test — test a command (flash lights by default).
     */
    private static void handleTest(OutputStream out, String body) throws Exception {
        JSONObject response = new JSONObject();

        try {
            BydCloudConfig config = BydCloudConfig.fromUnifiedConfig();
            if (!config.isConfigured()) {
                response.put("success", false);
                response.put("confirmed", false);
                response.put("error", Messages.get("errors.bydcloud_not_configured_setup_required"));
                HttpResponse.sendJson(out, response.toString());
                return;
            }

            String action = "flash_lights";
            if (body != null && !body.isEmpty()) {
                JSONObject req = new JSONObject(body);
                action = req.optString("action", "flash_lights");
            }
            if (!"find_car".equals(action) && !"flash_lights".equals(action)) {
                response.put("success", false);
                response.put("confirmed", false);
                response.put("error", Messages.get("errors.bydcloud_unsupported_test_action"));
                HttpResponse.sendJson(out, response.toString());
                return;
            }

            // Cloud-only: the local remote-key rail must not answer a test of the account.
            VehicleCommandRouter.VehicleCommand command;
            switch (action) {
                case "find_car":
                    command = new VehicleCommandRouter.FindCarCommand(true);
                    break;
                case "flash_lights":
                    command = new VehicleCommandRouter.FlashLightsCommand(true);
                    break;
                default:
                    throw new IllegalStateException("validated cloud test action was not dispatched");
            }

            // The router owns capability discovery, serialization, terminal
            // confirmation, and timeout cancellation for every cloud action.
            CommandResult result = VehicleCommandRouter.getInstance().execute(command);
            boolean confirmed = result.outcome == VehicleCommandRouter.Outcome.SUCCESS;
            response.put("success", confirmed);
            response.put("confirmed", confirmed);
            response.put("commandSuccess", confirmed);
            response.put("action", action);
            response.put("path", result.pathString());
            response.put("message", confirmed
                    ? Messages.get("messages.bydcloud_command_executed")
                    : (result.displayMessage.isEmpty()
                            ? "Command was not confirmed" : result.displayMessage));
            // The page reads "error"; an empty reason leaves it its own text.
            if (!confirmed) response.put("error", result.displayMessage);

        } catch (Exception e) {
            logger.warn("BYD Cloud test failed: " + e.getMessage());
            response.put("success", false);
            response.put("confirmed", false);
            response.put("error", e.getMessage());
        }

        HttpResponse.sendJson(out, response.toString());
    }

    /**
     * POST /api/bydcloud/clear — clear stored credentials.
     */
    /**
     * POST /api/bydcloud/signin-again — the user signs OverDrive in again after the BYD app took
     * the session (#1600). This signs the BYD app out, which is why it is never done automatically.
     */
    private static void handleSignInAgain(OutputStream out) throws Exception {
        JSONObject response = new JSONObject();
        BydCloudConfig config = BydCloudConfig.fromUnifiedConfig();
        if (!config.isVerified()) {
            response.put("success", false);
            response.put("error", Messages.get("errors.bydcloud_not_configured_setup_required"));
            HttpResponse.sendJson(out, response.toString());
            return;
        }
        com.overdrive.app.byd.cloud.BydCloudDataProvider provider =
                com.overdrive.app.byd.cloud.BydCloudDataProvider.getInstance();
        // reset() drops the shared client: sign in on the new one, which the subscriber then reuses.
        provider.reset();
        try {
            BydCloudClient client = provider.getSharedClient();
            if (client == null) {
                response.put("success", false);
                response.put("error", Messages.get("errors.bydcloud_signin_failed"));
                response.put("reason", "no_answer");
            } else {
                client.signInAgainByUser();
                response.put("success", true);
                response.put("message", Messages.get("messages.bydcloud_signed_in_again"));
            }
        } catch (Exception e) {
            logger.warn("Sign in again failed: " + e.getMessage());
            response.put("success", false);
            response.put("error", signInErrorText(e));
            response.put("reason", signInReason(e));
        } finally {
            // While the pause still holds, the subscriber stays idle.
            provider.startSubscriberIfConfigured();
            CameraDaemon.reconcileDi5CloudKeepAliveFromConfig();
        }
        HttpResponse.sendJson(out, response.toString());
    }

    private static void handleClear(OutputStream out) throws Exception {
        VehicleCommandRouter.getInstance().clearRemoteClimateSession();
        JSONObject response = new JSONObject();
        if (!BydCloudConfig.clearCredentials()) {
            response.put("success", false);
            response.put("error", Messages.get("errors.bydcloud_settings_save_failed"));
            HttpResponse.sendJson(out, response.toString());
            return;
        }
        BydCloudDeterrent.getInstance().reset();
        // Tear down a live MQTT subscriber too — clearCredentials() flips the
        // enabled flag but the running subscriber captured its credentials by
        // value and never re-reads config, so without this it keeps a
        // 5s→300s reconnect loop + 25-min session-refresh churning against
        // now-stale creds until daemon exit. reset() → stopSubscriber()
        // cancels the scheduler, disconnects Paho, and stops the REST poller.
        // Mirrors the setup path which already calls reset() before re-arming.
        com.overdrive.app.byd.cloud.BydCloudDataProvider.getInstance().reset();
        // Last: until the account is gone, ending the pause would let it sign in again.
        com.overdrive.app.byd.cloud.CloudSignOutState.clear();

        response.put("success", true);
        response.put("message", Messages.get("messages.bydcloud_credentials_cleared"));
        HttpResponse.sendJson(out, response.toString());
    }

    private static InputStream getTablesStream(BydCloudConfig config) {
        return com.overdrive.app.byd.cloud.crypto.EnvelopeCodecFactory.openTablesStream(
                config.isChinaRegion(),
                com.overdrive.app.daemon.DaemonBootstrap.getContext());
    }
}
