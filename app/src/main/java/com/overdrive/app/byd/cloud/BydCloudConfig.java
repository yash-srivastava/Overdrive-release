package com.overdrive.app.byd.cloud;

import com.overdrive.app.byd.cloud.crypto.CredentialCipher;
import com.overdrive.app.byd.cloud.crypto.CredentialUpgrade;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONObject;

import java.util.function.UnaryOperator;

/**
 * BYD Cloud API configuration.
 * Reads credentials from the bydCloud section of UnifiedConfigManager.
 */
public final class BydCloudConfig {

    private static final DaemonLogger logger = DaemonLogger.getInstance("BydCloudConfig");

    private static final String BASE_URL_PREFIX = "https://dilinkappoversea-";
    private static final String BASE_URL_SUFFIX = ".byd.auto";
    private static final String USER_AGENT = "okhttp/4.12.0";

    // ── China (CN) stack ────────────────────────────────────────────────
    // The CN cloud stack talks to a different host and uses the WBSK transport
    // codec + /app/auth/* endpoints. Region detection by host containing
    // "cn.byd.auto". Defaults match common CN cloud builds.
    private static final String CN_BASE_URL = "https://dilinksuperappserver-cn.byd.auto";
    public static final String CN_APP_CHANNEL = "99";
    public static final String CN_APP_VERSION = "9.10.2";
    public static final String CN_APP_INNER_VERSION = "502";
    public static final String CN_TARGET_BRAND = "1";   // 1 = dynasty
    public static final String CN_VEHICLE_BRAND = "1";
    public static final String CN_NETWORK_OPERATOR = "无"; // 无
    public static final String CN_BRAND_FLAG = "dynasty";

    public final boolean enabled;
    public final String username;
    public final String loginKey;
    public final String signPassword;
    public final String commandPwd;
    public final String rawPassword;
    public final String vin;
    public final String countryCode;
    public final String language;
    public final String region;        // Server region: eu, in, sg, au, br, etc.
    public final String imeiMd5;
    public final String appInnerVersion;
    public final String appVersion;
    public final boolean cloudDataMerge; // Toggle: merge cloud telemetry into vehicle data
    public final String energyType;      // From vehicle list: PHEV/BEV identifier

    private BydCloudConfig(boolean enabled, String username, String loginKey,
                           String signPassword, String commandPwd, String rawPassword,
                           String vin, String countryCode, String language, String region,
                           boolean cloudDataMerge, String energyType) {
        this.enabled = enabled;
        this.username = username;
        this.loginKey = loginKey;
        this.signPassword = signPassword;
        this.commandPwd = commandPwd;
        this.rawPassword = rawPassword;
        this.vin = vin;
        String normalizedRegion = BydCloudRegionCatalog.normalizeRegion(region);
        String normalizedCountryCode = BydCloudRegionCatalog.normalizeCountryCode(countryCode);
        if (!normalizedCountryCode.isEmpty()
                && !BydCloudRegionCatalog.isSupportedCountryCode(normalizedCountryCode)) {
            logger.warn("Unsupported BYD countryCode=" + normalizedCountryCode
                    + "; falling back to default for region=" + normalizedRegion);
        }
        this.countryCode = BydCloudRegionCatalog.isSupportedCountryCode(normalizedCountryCode)
                ? normalizedCountryCode
                : BydCloudRegionCatalog.defaultCountryForRegion(normalizedRegion);
        this.language = (language != null && !language.trim().isEmpty())
                ? language.trim()
                : BydCloudRegionCatalog.languageForCountryCode(this.countryCode);
        this.region = BydCloudRegionCatalog.regionForCountryCode(this.countryCode);
        this.cloudDataMerge = cloudDataMerge;
        this.energyType = energyType != null ? energyType : "";
        // Device fingerprint derived from username (matches Niek/BYD-re)
        this.imeiMd5 = (username != null && !username.isEmpty())
                ? com.overdrive.app.byd.cloud.crypto.BydCryptoUtils.md5Hex(username)
                : "00000000000000000000000000000000";
        // CN app reports a different version lineage than overseas. These feed
        // the inner "version"/"appInnerVersion"/"appVersion" payload fields.
        if (BydCloudRegionCatalog.isChinaRegion(this.region)) {
            this.appInnerVersion = CN_APP_INNER_VERSION;
            this.appVersion = CN_APP_VERSION;
        } else {
            this.appInnerVersion = "323";
            this.appVersion = "3.2.3";
        }
    }

    /** The cloudDataMerge toggle alone, without the credential decrypt/migration of a full load. */
    public static boolean isCloudDataMergeEnabled() {
        JSONObject bydCloud = UnifiedConfigManager.loadConfig().optJSONObject("bydCloud");
        return bydCloud != null && bydCloud.optBoolean("cloudDataMerge", false);
    }

    /**
     * Load config from UnifiedConfigManager.
     * Handles legacy plaintext values transparently.
     */
    public static BydCloudConfig fromUnifiedConfig() {
        JSONObject config = UnifiedConfigManager.loadConfig();
        JSONObject bydCloud = config.optJSONObject("bydCloud");
        if (bydCloud == null) {
            return new BydCloudConfig(false, "", "", "", "", "", "",
                    BydCloudRegionCatalog.DEFAULT_COUNTRY_CODE,
                    BydCloudRegionCatalog.DEFAULT_LANGUAGE,
                    BydCloudRegionCatalog.DEFAULT_REGION, false, "");
        }

        String storedRawPassword = bydCloud.optString("rawPassword", "");

        // Migrate legacy plaintext to protected form on first read
        if (!storedRawPassword.isEmpty() && !CredentialCipher.isEncrypted(storedRawPassword)) {
            migrateRawPassword(bydCloud, storedRawPassword);
        } else {
            // Upgrade a legacy firmware-fingerprint-bound ciphertext to the
            // stable device-id-only key so a future OTA can't strand it (same
            // OTA-invalidation class as the Telegram token). No-op once stable.
            // Single-key-delta + CAS so a concurrent clear/rotate of other
            // bydCloud keys (or the password itself) isn't resurrected.
            CredentialUpgrade.reEncryptKeyIfLegacy("bydCloud", "rawPassword");
        }

        return fromSection(bydCloud, CredentialCipher::decrypt);
    }

    /** decrypt passes plaintext through, so each credential loads whether stored as ENC: or not. */
    static BydCloudConfig fromSection(JSONObject bydCloud, UnaryOperator<String> decrypt) {
        return new BydCloudConfig(
                bydCloud.optBoolean("enabled", false),
                bydCloud.optString("username", ""),
                decrypt.apply(bydCloud.optString("loginKey", "")),
                decrypt.apply(bydCloud.optString("signPassword", "")),
                decrypt.apply(bydCloud.optString("commandPwd", "")),
                decrypt.apply(bydCloud.optString("rawPassword", "")),
                bydCloud.optString("vin", ""),
                bydCloud.optString("countryCode", BydCloudRegionCatalog.DEFAULT_COUNTRY_CODE),
                bydCloud.optString("language", BydCloudRegionCatalog.DEFAULT_LANGUAGE),
                bydCloud.optString("region", BydCloudRegionCatalog.DEFAULT_REGION),
                bydCloud.optBoolean("cloudDataMerge", false),
                bydCloud.optString("energyType", "")
        );
    }

    /**
     * Migrate a legacy plaintext value to protected form.
     */
    private static void migrateRawPassword(JSONObject bydCloud, String plainPassword) {
        try {
            String encrypted = CredentialCipher.encrypt(plainPassword);
            if (!CredentialCipher.isEncrypted(encrypted)) return;  // fail-open guard: never write plaintext back
            // Single-key delta, NOT the whole (read-earlier, now-stale) section:
            // updateSection merges per-key under its file lock, so writing only
            // rawPassword preserves a concurrent clearCredentials()/saveCredentials()
            // on other keys (no resurrect of a just-cleared enabled/username).
            JSONObject delta = new JSONObject();
            delta.put("rawPassword", encrypted);
            UnifiedConfigManager.updateSection("bydCloud", delta);
        } catch (Exception e) {
            // Best-effort — plaintext still works, will migrate on next save
        }
    }

    /**
     * Check if all required credentials are configured.
     */
    public boolean isConfigured() {
        return enabled
                && !username.isEmpty()
                && !loginKey.isEmpty()
                && !signPassword.isEmpty()
                && !commandPwd.isEmpty();
    }

    /**
     * Check if credentials have been verified (login + VIN + PIN all succeeded).
     */
    public boolean isVerified() {
        return isConfigured() && !vin.isEmpty();
    }

    /** Whether this config uses the China (CN) DiLink stack. */
    public boolean isChinaRegion() {
        return BydCloudRegionCatalog.isChinaRegion(region);
    }

    public String getBaseUrl() {
        // `region` is already normalized at construction time, so no extra
        // normalize() needed here. China uses a distinct host; every other
        // region keeps the unchanged dilinkappoversea-<region> pattern.
        if (isChinaRegion()) {
            return CN_BASE_URL;
        }
        return BASE_URL_PREFIX + region + BASE_URL_SUFFIX;
    }

    public String getUserAgent() {
        return USER_AGENT;
    }

    /** An account to check before it is saved; nothing is read from or written to the config. */
    public static BydCloudConfig forSetup(String username, String loginKey, String signPassword,
                                          String commandPwd, String rawPassword,
                                          String countryCode, String language, String region) {
        return new BydCloudConfig(true, username, loginKey, signPassword, commandPwd, rawPassword,
                "", countryCode, language, region, false, "");
    }

    /**
     * Save credentials to UnifiedConfigManager.
     * @return false when nothing was saved
     */
    public static boolean saveCredentials(String username, String loginKey,
                                          String signPassword, String commandPwd,
                                          String rawPassword,
                                          String vin, String countryCode, String language,
                                          String region, String energyType) {
        JSONObject bydCloud = new JSONObject();
        try {
            bydCloud.put("enabled", true);
            bydCloud.put("username", username);
            bydCloud.put("loginKey", loginKey);
            bydCloud.put("signPassword", signPassword);
            bydCloud.put("commandPwd", commandPwd);
            String encPw = CredentialCipher.encrypt(rawPassword);
            // Never persist a non-empty password in cleartext (encrypt() is
            // fail-open on a JCE error). An empty password legitimately stays
            // "" (encrypt passes empties through), so only abort when a real
            // secret failed to encrypt. Skip the write entirely
            // (losing the save beats writing a bare password to the 0666 store).
            if (rawPassword != null && !rawPassword.isEmpty()
                    && !CredentialCipher.isEncrypted(encPw)) {
                logger.warn("Credential encryption failed; aborting BYD-cloud save (not persisting plaintext)");
                return false;
            }
            bydCloud.put("rawPassword", encPw);
            bydCloud.put("vin", vin);
            String normalizedCountryCode = BydCloudRegionCatalog.normalizeCountryCode(countryCode);
            if (!BydCloudRegionCatalog.isSupportedCountryCode(normalizedCountryCode)) {
                normalizedCountryCode = BydCloudRegionCatalog.defaultCountryForRegion(region);
            }
            String normalizedRegion = BydCloudRegionCatalog.regionForCountryCode(normalizedCountryCode);
            bydCloud.put("countryCode", normalizedCountryCode);
            bydCloud.put("language", (language != null && !language.trim().isEmpty())
                    ? language.trim()
                    : BydCloudRegionCatalog.languageForCountryCode(normalizedCountryCode));
            bydCloud.put("region", normalizedRegion);
            if (energyType != null && !energyType.isEmpty()) {
                bydCloud.put("energyType", energyType);
            }
        } catch (Exception e) {
            throw new RuntimeException("Failed to build config JSON", e);
        }
        return UnifiedConfigManager.updateSection("bydCloud", bydCloud);
    }

    private static int clears;

    /** Grows at each removal of the account: a sign-in that started before one must not save after it. */
    public static synchronized int clearCount() {
        return clears;
    }

    /**
     * Clear stored credentials.
     * @return false when they could not be removed.
     */
    public static synchronized boolean clearCredentials() {
        clears++;
        JSONObject bydCloud = new JSONObject();
        try {
            bydCloud.put("enabled", false);
            bydCloud.put("username", "");
            bydCloud.put("loginKey", "");
            bydCloud.put("signPassword", "");
            bydCloud.put("commandPwd", "");
            bydCloud.put("rawPassword", "");
            bydCloud.put("vin", "");
        } catch (Exception ignored) {}
        return UnifiedConfigManager.updateSection("bydCloud", bydCloud);
    }
}
