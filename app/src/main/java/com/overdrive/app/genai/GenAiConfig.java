package com.overdrive.app.genai;

import com.overdrive.app.byd.cloud.crypto.CredentialCipher;
import com.overdrive.app.byd.cloud.crypto.CredentialUpgrade;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONObject;

import java.net.URI;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Typed access to the {@code genAi} section of UnifiedConfigManager.
 *
 * <p>The API key follows the exact BYD Cloud credential path: device-bound
 * AES-GCM via {@link CredentialCipher}, transparent plaintext migration, and
 * stable-key upgrade after firmware changes.
 */
public final class GenAiConfig {

    public static final String SECTION = "genAi";

    public static final String PROVIDER_OPENAI = "openai";
    public static final String PROVIDER_ANTHROPIC = "anthropic";
    public static final String PROVIDER_GEMINI = "gemini";
    public static final String PROVIDER_OPENAI_COMPATIBLE = "openai_compatible";

    public static final String INSIGHT_SCHEDULE_OFF = "off";
    public static final String INSIGHT_SCHEDULE_DAILY = "daily";
    public static final String INSIGHT_SCHEDULE_WEEKLY = "weekly";
    public static final String DEFAULT_INSIGHT_MODE = GenAiContext.OVERVIEW;
    public static final int DEFAULT_INSIGHT_HOUR = 20;
    public static final int DEFAULT_INSIGHT_MINUTE = 0;
    public static final int DEFAULT_INSIGHT_DAY = 7;

    /** #2373: reasoning models (GLM, others) spend output tokens on thinking; 1200 cut their replies short. */
    public static final int DEFAULT_MAX_OUTPUT_TOKENS = 4096;
    /**
     * The old default. The settings field steps by 64 from 64, so 1200 can only have come from that default,
     * never from an owner's choice: a saved 1200 reads as the current default.
     */
    static final int LEGACY_DEFAULT_MAX_OUTPUT_TOKENS = 1200;
    public static final String DEFAULT_OPENAI_VOICE = "marin";
    public static final String DEFAULT_GEMINI_VOICE = "Kore";
    static final List<String> OPENAI_VOICES = Collections.unmodifiableList(Arrays.asList(
            "marin", "cedar", "alloy", "ash", "ballad", "coral",
            "echo", "sage", "shimmer", "verse"));
    static final List<String> GEMINI_VOICES = Collections.unmodifiableList(Arrays.asList(
            "Kore", "Zephyr", "Puck", "Charon", "Fenrir", "Leda", "Orus",
            "Aoede", "Callirrhoe", "Autonoe", "Enceladus", "Iapetus",
            "Umbriel", "Algieba", "Despina", "Erinome", "Algenib",
            "Rasalgethi", "Laomedeia", "Achernar", "Alnilam", "Schedar",
            "Gacrux", "Pulcherrima", "Achird", "Zubenelgenubi",
            "Vindemiatrix", "Sadachbia", "Sadaltager", "Sulafat"));
    private static final int MIN_OUTPUT_TOKENS = 64;
    private static final int MAX_OUTPUT_TOKENS = 8192;
    static final int MAX_API_KEY_CHARS = 8192;
    private static final int MAX_MODEL_CHARS = 200;
    private static final int MAX_BASE_URL_CHARS = 2048;
    static final int MAX_CUSTOM_HEADERS = 16;
    private static final int MAX_HEADER_NAME_CHARS = 64;
    private static final int MAX_HEADER_VALUE_CHARS = 2048;
    private static final int MAX_HEADER_TOTAL_CHARS = 8192;
    private static final Pattern HEADER_NAME =
            Pattern.compile("[A-Za-z0-9-]+");
    /** Transport headers the runtime owns; a custom value here would corrupt the request. */
    private static final Set<String> RESERVED_HEADERS = new HashSet<>(Arrays.asList(
            "accept", "accept-encoding", "authorization", "connection",
            "content-length", "content-type", "host", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade"));

    private static final DaemonLogger logger =
            DaemonLogger.getInstance("GenAiConfig");

    public final boolean enabled;
    public final String provider;
    public final String baseUrl;
    public final String model;
    public final String realtimeModel;
    /** Optional realtime model for one setup retry when the main one is busy or out of quota; "" = none. */
    public final String realtimeFallbackModel;
    /** Optional realtime voice; "" = the provider's default voice. */
    public final String realtimeVoice;
    public final String apiKey;
    /** Extra request headers for OpenAI-compatible endpoints (name to value); never blank. */
    public final JSONObject customHeaders;
    public final int maxOutputTokens;
    public final String insightSchedule;
    public final int insightHour;
    public final int insightMinute;
    public final int insightDay;
    public final String insightMode;
    public final boolean insightDashboard;
    public final boolean insightNotifications;
    public final boolean routineLearningEnabled;
    /** Opt-in: Google Search grounding on Gemini text chat; may use paid search allowance. */
    public final boolean geminiTextGroundingEnabled;
    /** Cloud speech settings; used only with the openai_compatible provider. */
    public final CloudVoiceSettings cloudVoice;

    GenAiConfig(boolean enabled, String provider, String baseUrl, String model,
                String realtimeModel, String apiKey, int maxOutputTokens) {
        this(enabled, provider, baseUrl, model, realtimeModel, apiKey,
                maxOutputTokens, INSIGHT_SCHEDULE_OFF,
                DEFAULT_INSIGHT_HOUR, DEFAULT_INSIGHT_MINUTE,
                DEFAULT_INSIGHT_DAY,
                DEFAULT_INSIGHT_MODE, false, false, false);
    }

    GenAiConfig(boolean enabled, String provider, String baseUrl, String model,
                String realtimeModel, String apiKey, int maxOutputTokens,
                String insightSchedule, int insightHour, int insightMinute,
                int insightDay, String insightMode,
                boolean insightDashboard, boolean insightNotifications) {
        this(enabled, provider, baseUrl, model, realtimeModel, apiKey,
                maxOutputTokens, insightSchedule, insightHour, insightMinute,
                insightDay, insightMode, insightDashboard,
                insightNotifications, false);
    }

    GenAiConfig(boolean enabled, String provider, String baseUrl, String model,
                String realtimeModel, String apiKey, int maxOutputTokens,
                String insightSchedule, int insightHour, int insightMinute,
                int insightDay, String insightMode,
                boolean insightDashboard, boolean insightNotifications,
                boolean routineLearningEnabled) {
        this(enabled, provider, baseUrl, model, realtimeModel, apiKey,
                maxOutputTokens, insightSchedule, insightHour, insightMinute,
                insightDay, insightMode, insightDashboard,
                insightNotifications, routineLearningEnabled, "");
    }

    GenAiConfig(boolean enabled, String provider, String baseUrl, String model,
                String realtimeModel, String apiKey, int maxOutputTokens,
                String insightSchedule, int insightHour, int insightMinute,
                int insightDay, String insightMode,
                boolean insightDashboard, boolean insightNotifications,
                boolean routineLearningEnabled, String realtimeFallbackModel) {
        this(enabled, provider, baseUrl, model, realtimeModel, apiKey,
                maxOutputTokens, insightSchedule, insightHour, insightMinute,
                insightDay, insightMode, insightDashboard,
                insightNotifications, routineLearningEnabled,
                realtimeFallbackModel, null);
    }

    GenAiConfig(boolean enabled, String provider, String baseUrl, String model,
                String realtimeModel, String apiKey, int maxOutputTokens,
                String insightSchedule, int insightHour, int insightMinute,
                int insightDay, String insightMode,
                boolean insightDashboard, boolean insightNotifications,
                boolean routineLearningEnabled, String realtimeFallbackModel,
                Object customHeaders) {
        this(enabled, provider, baseUrl, model, realtimeModel, apiKey,
                maxOutputTokens, insightSchedule, insightHour, insightMinute,
                insightDay, insightMode, insightDashboard,
                insightNotifications, routineLearningEnabled,
                realtimeFallbackModel, customHeaders, "");
    }

    GenAiConfig(boolean enabled, String provider, String baseUrl, String model,
                String realtimeModel, String apiKey, int maxOutputTokens,
                String insightSchedule, int insightHour, int insightMinute,
                int insightDay, String insightMode,
                boolean insightDashboard, boolean insightNotifications,
                boolean routineLearningEnabled, String realtimeFallbackModel,
                Object customHeaders, String realtimeVoice) {
        this(enabled, provider, baseUrl, model, realtimeModel, apiKey,
                maxOutputTokens, insightSchedule, insightHour, insightMinute,
                insightDay, insightMode, insightDashboard,
                insightNotifications, routineLearningEnabled,
                realtimeFallbackModel, customHeaders, realtimeVoice,
                CloudVoiceSettings.EMPTY);
    }

    GenAiConfig(boolean enabled, String provider, String baseUrl, String model,
                String realtimeModel, String apiKey, int maxOutputTokens,
                String insightSchedule, int insightHour, int insightMinute,
                int insightDay, String insightMode,
                boolean insightDashboard, boolean insightNotifications,
                boolean routineLearningEnabled, String realtimeFallbackModel,
                Object customHeaders, String realtimeVoice,
                CloudVoiceSettings cloudVoice) {
        this(enabled, provider, baseUrl, model, realtimeModel, apiKey,
                maxOutputTokens, insightSchedule, insightHour, insightMinute,
                insightDay, insightMode, insightDashboard,
                insightNotifications, routineLearningEnabled,
                realtimeFallbackModel, customHeaders, realtimeVoice,
                cloudVoice, false);
    }

    GenAiConfig(boolean enabled, String provider, String baseUrl, String model,
                String realtimeModel, String apiKey, int maxOutputTokens,
                String insightSchedule, int insightHour, int insightMinute,
                int insightDay, String insightMode,
                boolean insightDashboard, boolean insightNotifications,
                boolean routineLearningEnabled, String realtimeFallbackModel,
                Object customHeaders, String realtimeVoice,
                CloudVoiceSettings cloudVoice,
                boolean geminiTextGroundingEnabled) {
        this.enabled = enabled;
        this.provider = normalizeProvider(provider);
        this.baseUrl = normalizeBaseUrlOrDefault(baseUrl, this.provider);
        this.model = cleanModel(model);
        this.realtimeModel = cleanModel(realtimeModel);
        this.realtimeFallbackModel = cleanModel(realtimeFallbackModel);
        this.realtimeVoice = cleanVoice(this.provider, realtimeVoice);
        this.apiKey = apiKey == null ? "" : apiKey;
        this.customHeaders = normalizeCustomHeaders(customHeaders);
        this.maxOutputTokens = clampTokens(maxOutputTokens);
        this.insightSchedule = normalizeInsightSchedule(insightSchedule);
        this.insightHour = insightHour;
        this.insightMinute = insightMinute;
        this.insightDay = insightDay;
        this.insightMode = normalizeInsightMode(insightMode);
        this.insightDashboard = insightDashboard;
        this.insightNotifications = insightNotifications;
        this.routineLearningEnabled = routineLearningEnabled;
        this.geminiTextGroundingEnabled = geminiTextGroundingEnabled;
        this.cloudVoice = cloudVoice == null
                ? CloudVoiceSettings.EMPTY : cloudVoice;
    }

    /** Load and decrypt the current configuration. */
    public static GenAiConfig fromUnifiedConfig() {
        JSONObject root = UnifiedConfigManager.loadConfig();
        JSONObject section = root.optJSONObject(SECTION);
        if (section == null) section = new JSONObject();

        String storedKey = section.optString("apiKey", "");
        String apiKey = CredentialCipher.decrypt(storedKey);
        if (!storedKey.isEmpty() && !CredentialCipher.isEncrypted(storedKey)) {
            migratePlaintextKey(apiKey);
        } else {
            CredentialUpgrade.reEncryptKeyIfLegacy(SECTION, "apiKey");
        }
        // Cloud speech keys follow the same stable-key upgrade.
        CredentialUpgrade.reEncryptKeyIfLegacy(SECTION, "sttApiKey");
        CredentialUpgrade.reEncryptKeyIfLegacy(SECTION, "ttsApiKey");
        CredentialUpgrade.reEncryptKeyIfLegacy(SECTION, "searchApiKey");

        String provider = normalizeProvider(
                section.optString("provider", PROVIDER_OPENAI));
        return new GenAiConfig(
                section.optBoolean("enabled", false),
                provider,
                section.optString("baseUrl", defaultBaseUrl(provider)),
                section.optString("model", ""),
                section.optString("realtimeModel", ""),
                apiKey,
                outputTokens(section.optInt("maxOutputTokens", DEFAULT_MAX_OUTPUT_TOKENS)),
                section.optString(
                        "insightSchedule", INSIGHT_SCHEDULE_OFF),
                section.optInt("insightHour", DEFAULT_INSIGHT_HOUR),
                section.optInt(
                        "insightMinute", DEFAULT_INSIGHT_MINUTE),
                section.optInt("insightDay", DEFAULT_INSIGHT_DAY),
                section.optString("insightMode", DEFAULT_INSIGHT_MODE),
                section.optBoolean("insightDashboard", false),
                section.optBoolean("insightNotifications", false),
                section.optBoolean("routineLearningEnabled", false),
                section.optString("realtimeFallbackModel", ""),
                decryptCustomHeaders(section.optJSONObject("customHeaders")),
                section.optString("realtimeVoice", ""),
                CloudVoiceSettings.fromSection(section, CredentialCipher::decrypt),
                section.optBoolean("geminiTextGroundingEnabled", false)
        );
    }

    /**
     * Persist a complete user-facing configuration update.
     *
     * <p>An omitted or blank {@code apiKey} preserves the current secret only
     * while the provider is unchanged. Switching providers without supplying a
     * new key clears the old provider's credential instead of accidentally
     * sending it to a different vendor. {@code clearApiKey=true} explicitly
     * erases it.
     */
    public static SaveResult save(JSONObject input) {
        if (input == null) return SaveResult.error("Missing configuration.");

        JSONObject currentRoot = UnifiedConfigManager.loadConfig();
        JSONObject existing = currentRoot.optJSONObject(SECTION);
        if (existing == null) existing = new JSONObject();

        try {
            existing = new JSONObject(existing.toString());
            String oldProvider = normalizeProvider(
                    existing.optString("provider", PROVIDER_OPENAI));
            String oldBaseUrl = normalizeBaseUrlOrDefault(
                    existing.optString("baseUrl", ""), oldProvider);
            String provider = input.has("provider")
                    ? normalizeProvider(input.optString("provider", oldProvider))
                    : oldProvider;
            if (!isKnownProvider(provider)) {
                return SaveResult.error(GenAiText.get(
                        "genai.config_unsupported_provider", "Unsupported provider."));
            }

            String baseUrl;
            if (input.has("baseUrl")) {
                baseUrl = normalizeBaseUrlOrDefault(
                        input.optString("baseUrl", ""), provider);
            } else if (!provider.equals(oldProvider)) {
                baseUrl = defaultBaseUrl(provider);
            } else {
                baseUrl = normalizeBaseUrlOrDefault(
                        existing.optString("baseUrl", ""), provider);
            }

            String model = input.has("model")
                    ? cleanModel(input.optString("model", ""))
                    : cleanModel(existing.optString("model", ""));
            String realtimeModel = input.has("realtimeModel")
                    ? cleanModel(input.optString("realtimeModel", ""))
                    : cleanModel(existing.optString("realtimeModel", ""));
            String realtimeFallbackModel = input.has("realtimeFallbackModel")
                    ? cleanModel(input.optString("realtimeFallbackModel", ""))
                    : cleanModel(existing.optString("realtimeFallbackModel", ""));
            String realtimeVoice = input.has("realtimeVoice")
                    ? input.optString("realtimeVoice", "")
                    : existing.optString("realtimeVoice", "");
            int maxOutputTokens = input.has("maxOutputTokens")
                    ? clampTokens(outputTokens(input.optInt(
                            "maxOutputTokens", DEFAULT_MAX_OUTPUT_TOKENS)))
                    : clampTokens(outputTokens(existing.optInt(
                            "maxOutputTokens", DEFAULT_MAX_OUTPUT_TOKENS)));
            String insightSchedule = input.has("insightSchedule")
                    ? normalizeInsightSchedule(input.optString(
                            "insightSchedule", INSIGHT_SCHEDULE_OFF))
                    : normalizeInsightSchedule(existing.optString(
                            "insightSchedule", INSIGHT_SCHEDULE_OFF));
            int insightHour = input.has("insightHour")
                    ? input.optInt("insightHour", -1)
                    : existing.optInt(
                            "insightHour", DEFAULT_INSIGHT_HOUR);
            int insightMinute = input.has("insightMinute")
                    ? input.optInt("insightMinute", -1)
                    : existing.optInt(
                            "insightMinute", DEFAULT_INSIGHT_MINUTE);
            int insightDay = input.has("insightDay")
                    ? input.optInt("insightDay", -1)
                    : existing.optInt("insightDay", DEFAULT_INSIGHT_DAY);
            String insightMode = input.has("insightMode")
                    ? normalizeInsightMode(input.optString(
                            "insightMode", DEFAULT_INSIGHT_MODE))
                    : normalizeInsightMode(existing.optString(
                            "insightMode", DEFAULT_INSIGHT_MODE));
            boolean insightDashboard =
                    input.has("insightDashboard")
                            ? input.optBoolean("insightDashboard", false)
                            : existing.optBoolean(
                                    "insightDashboard", false);
            boolean insightNotifications =
                    input.has("insightNotifications")
                            ? input.optBoolean(
                                    "insightNotifications", false)
                            : existing.optBoolean(
                                    "insightNotifications", false);
            boolean routineLearningEnabled =
                    input.has("routineLearningEnabled")
                            ? input.optBoolean(
                                    "routineLearningEnabled", false)
                            : existing.optBoolean(
                                    "routineLearningEnabled", false);
            boolean geminiTextGroundingEnabled =
                    input.has("geminiTextGroundingEnabled")
                            ? input.optBoolean(
                                    "geminiTextGroundingEnabled", false)
                            : existing.optBoolean(
                                    "geminiTextGroundingEnabled", false);
            boolean enabled = input.has("enabled")
                    ? input.optBoolean("enabled", false)
                    : existing.optBoolean("enabled", false);
            JSONObject savedHeaders = savedHeadersForTarget(
                    decryptCustomHeaders(existing.optJSONObject("customHeaders")),
                    oldProvider, oldBaseUrl, provider, baseUrl);
            JSONObject customHeaders = input.has("customHeaders")
                    ? mergeCustomHeaders(input.opt("customHeaders"), savedHeaders)
                    : savedHeaders;

            String storedKey = existing.optString("apiKey", "");
            if ((!provider.equals(oldProvider)
                    || !sameCredentialOrigin(oldBaseUrl, baseUrl))
                    && !hasNewApiKey(input)) {
                storedKey = "";
            }
            if (input.optBoolean("clearApiKey", false)) {
                storedKey = "";
            } else if (input.has("apiKey")) {
                String plain = input.optString("apiKey", "").trim();
                if (plain.length() > MAX_API_KEY_CHARS) {
                    return SaveResult.error(GenAiText.get(
                            "genai.config_api_key_too_long", "API key is too long."));
                }
                if (!plain.isEmpty()) {
                    String encrypted = CredentialCipher.encrypt(plain);
                    if (!CredentialCipher.isEncrypted(encrypted)
                            || !plain.equals(CredentialCipher.decrypt(encrypted))) {
                        logger.warn("Credential encryption failed; GenAI config was not saved");
                        return SaveResult.error(GenAiText.get("genai.config_api_key_unprotected",
                                "Could not protect the API key on this device."));
                    }
                    storedKey = encrypted;
                }
            }

            // The keys are decided on the stored text (see CloudVoiceSettings.merge):
            // an untouched key is carried through byte for byte, so an undecryptable
            // stored key survives a save that does not mention it.
            CloudVoiceSettings.MergeResult cloudVoice = CloudVoiceSettings.merge(
                    input, existing, CredentialCipher::encrypt,
                    CredentialCipher::decrypt);
            if (cloudVoice.sttStoredKey == null
                    || cloudVoice.ttsStoredKey == null
                    || cloudVoice.searchStoredKey == null) {
                logger.warn("Credential encryption failed; GenAI config was not saved");
                return SaveResult.error(GenAiText.get("genai.config_api_key_unprotected",
                        "Could not protect the API key on this device."));
            }

            String plainKey = CredentialCipher.decrypt(storedKey);
            GenAiConfig candidate = new GenAiConfig(
                    enabled, provider, baseUrl, model, realtimeModel,
                    plainKey, maxOutputTokens, insightSchedule,
                    insightHour, insightMinute, insightDay, insightMode,
                    insightDashboard, insightNotifications,
                    routineLearningEnabled, realtimeFallbackModel,
                    customHeaders, realtimeVoice, cloudVoice.settings,
                    geminiTextGroundingEnabled);
            String validationError = candidate.validationError();
            if (validationError != null) return SaveResult.error(validationError);

            JSONObject section = new JSONObject();
            section.put("enabled", candidate.enabled);
            section.put("provider", candidate.provider);
            section.put("baseUrl", candidate.baseUrl);
            section.put("model", candidate.model);
            section.put("realtimeModel", candidate.realtimeModel);
            // Always written: updateSection merges per key, so omitting it would keep the old voice.
            section.put("realtimeVoice", candidate.realtimeVoice);
            if (!candidate.realtimeFallbackModel.isEmpty()) {
                section.put("realtimeFallbackModel", candidate.realtimeFallbackModel);
            }
            if (candidate.customHeaders.length() > 0) {
                JSONObject storedHeaders =
                        encryptCustomHeaders(candidate.customHeaders);
                if (storedHeaders == null) {
                    logger.warn("Header value encryption failed; GenAI config was not saved");
                    return SaveResult.error(GenAiText.get(
                            "genai.config_headers_unprotected",
                            "Could not protect the header values on this device."));
                }
                section.put("customHeaders", storedHeaders);
            }
            section.put("apiKey", storedKey);
            // These are always written: updateSection merges per key, so
            // omitting one would keep a value the save just erased.
            candidate.cloudVoice.putInto(section, cloudVoice.sttStoredKey,
                    cloudVoice.ttsStoredKey);
            candidate.cloudVoice.search.putInto(section,
                    cloudVoice.searchStoredKey);
            section.put("maxOutputTokens", candidate.maxOutputTokens);
            section.put("insightSchedule", candidate.insightSchedule);
            section.put("insightHour", candidate.insightHour);
            section.put("insightMinute", candidate.insightMinute);
            section.put("insightDay", candidate.insightDay);
            section.put("insightMode", candidate.insightMode);
            section.put("insightDashboard",
                    candidate.insightDashboard);
            section.put(
                    "insightNotifications",
                    candidate.insightNotifications);
            section.put(
                    "routineLearningEnabled",
                    candidate.routineLearningEnabled);
            section.put("geminiTextGroundingEnabled",
                    candidate.geminiTextGroundingEnabled);

            if (!UnifiedConfigManager.updateSection(SECTION, section)) {
                return SaveResult.error(GenAiText.get(
                        "genai.config_save_failed", "Could not save GenAI settings."));
            }
            return SaveResult.success(candidate);
        } catch (InvalidSetting e) {
            return SaveResult.error(e.localized);
        } catch (IllegalArgumentException e) {
            return SaveResult.error(e.getMessage());
        } catch (Exception e) {
            logger.warn("GenAI config save failed: " + e.getMessage());
            return SaveResult.error(GenAiText.get(
                    "genai.config_save_failed", "Could not save GenAI settings."));
        }
    }

    public boolean isConfigured() {
        if (model.isEmpty() || baseUrl.isEmpty()) return false;
        return !providerRequiresApiKey(provider) || !apiKey.isEmpty();
    }

    public boolean supportsNativeRealtimeAudio() {
        return PROVIDER_OPENAI.equals(provider)
                || PROVIDER_GEMINI.equals(provider);
    }

    public boolean isRealtimeConfigured() {
        return enabled && isConfigured()
                && supportsNativeRealtimeAudio()
                && !realtimeModel.isEmpty();
    }

    /**
     * Cloud speech is ready: GenAI is on and configured, the provider is
     * openai_compatible, and the speech-to-text model, speech model and voice
     * are all filled in.
     */
    public boolean isCloudVoiceConfigured() {
        return enabled && isConfigured()
                && PROVIDER_OPENAI_COMPATIBLE.equals(provider)
                && !cloudVoice.sttModel.isEmpty()
                && !cloudVoice.ttsModel.isEmpty()
                && !cloudVoice.ttsVoice.isEmpty();
    }

    /**
     * The config a transcription request goes to. A blank speech-to-text base URL
     * means "use the provider above", so this config itself (its URL, key and
     * headers) is returned. A base URL of its own is a separate host: only its own
     * key is used (a local server needs none) and the main key and headers never
     * cross to it.
     */
    GenAiConfig transcribeTarget() {
        if (cloudVoice.sttBaseUrl.isEmpty()) return this;
        return speechTarget(cloudVoice.sttBaseUrl, cloudVoice.sttApiKey);
    }

    /** The config a speech request goes to; see {@link #transcribeTarget()}. */
    GenAiConfig speakTarget() {
        if (cloudVoice.ttsBaseUrl.isEmpty()) return this;
        return speechTarget(cloudVoice.ttsBaseUrl, cloudVoice.ttsApiKey);
    }

    /** A separate speech host: openai_compatible, its own URL and key, no custom headers. */
    private GenAiConfig speechTarget(String baseUrl, String apiKey) {
        return new GenAiConfig(enabled, PROVIDER_OPENAI_COMPATIBLE, baseUrl, model,
                realtimeModel, apiKey, maxOutputTokens, insightSchedule, insightHour,
                insightMinute, insightDay, insightMode, insightDashboard,
                insightNotifications, routineLearningEnabled, realtimeFallbackModel,
                new JSONObject(), realtimeVoice, CloudVoiceSettings.EMPTY);
    }

    /**
     * The config a web search request goes to, or null when web search is off
     * or runs on the owner's own SearXNG server: that server is not an AI
     * provider, so it has no config here (see {@link GenAiRuntime#cloudWebSearch}).
     * The main key, headers and address never go there, and the search key goes
     * only to its own vendor: the vendor is the search provider and the address
     * is that vendor's default, so a stored compatible URL is never reused.
     */
    GenAiConfig searchTarget() {
        CloudSearchSettings search = cloudVoice.search;
        if (!search.isConfigured()
                || CloudSearchSettings.PROVIDER_SEARXNG.equals(search.provider)) {
            return null;
        }
        String model = PROVIDER_GEMINI.equals(search.provider)
                ? GenAiRuntime.GEMINI_SEARCH_MODELS[0]
                : GenAiRuntime.WEB_SEARCH_FALLBACK_MODEL;
        return new GenAiConfig(enabled, search.provider,
                defaultBaseUrl(search.provider), model,
                realtimeModel, search.apiKey, maxOutputTokens, insightSchedule,
                insightHour, insightMinute, insightDay, insightMode,
                insightDashboard, insightNotifications, routineLearningEnabled,
                realtimeFallbackModel, new JSONObject(), realtimeVoice,
                CloudVoiceSettings.EMPTY, geminiTextGroundingEnabled);
    }

    /** Public shape; the decrypted key and encrypted blob never leave the daemon. */
    public JSONObject toPublicJson() {
        JSONObject json = new JSONObject();
        try {
            json.put("enabled", enabled);
            json.put("provider", provider);
            json.put("baseUrl", baseUrl);
            json.put("model", model);
            json.put("realtimeModel", realtimeModel);
            json.put("realtimeFallbackModel", realtimeFallbackModel);
            json.put("realtimeVoice", realtimeVoice);
            // Values are credentials: only the names leave the daemon.
            JSONObject headerNames = new JSONObject();
            Iterator<String> names = customHeaders.keys();
            while (names.hasNext()) {
                headerNames.put(names.next(), "");
            }
            json.put("customHeaders", headerNames);
            json.put("maxOutputTokens", maxOutputTokens);
            json.put("apiKeyConfigured", !apiKey.isEmpty());
            json.put("configured", isConfigured());
            json.put("nativeRealtimeAudioCapable",
                    supportsNativeRealtimeAudio());
            // Cloud speech values, flat like the rest; the two keys stay on
            // the daemon, only their presence crosses the wire.
            cloudVoice.writePublicJson(json);
            json.put("cloudVoiceConfigured", isCloudVoiceConfigured());
            json.put("insightSchedule", insightSchedule);
            json.put("insightHour", insightHour);
            json.put("insightMinute", insightMinute);
            json.put("insightDay", insightDay);
            json.put("insightMode", insightMode);
            json.put("insightDashboard", insightDashboard);
            json.put("insightNotifications", insightNotifications);
            json.put("routineLearningEnabled", routineLearningEnabled);
            json.put("geminiTextGroundingEnabled",
                    geminiTextGroundingEnabled);
            json.put("insightScheduleActive",
                    enabled && !INSIGHT_SCHEDULE_OFF.equals(
                            insightSchedule));
        } catch (Exception ignored) {
        }
        return json;
    }

    /** The save error shown in the settings, in the app language, or null. */
    private String validationError() {
        if (!isKnownInsightSchedule(insightSchedule)) {
            return GenAiText.get("genai.config_unsupported_schedule", "Unsupported insight schedule.");
        }
        if (insightHour < 0 || insightHour > 23) {
            return GenAiText.get("genai.config_hour_range", "Insight hour must be between 0 and 23.");
        }
        if (insightMinute < 0 || insightMinute > 59) {
            return GenAiText.get("genai.config_minute_range", "Insight minute must be between 0 and 59.");
        }
        if (insightDay < 1 || insightDay > 7) {
            return GenAiText.get("genai.config_day_range", "Insight day must be between 1 and 7.");
        }
        if (!GenAiContext.isInsightMode(insightMode)) {
            return GenAiText.get("genai.config_unsupported_insight_type", "Unsupported insight type.");
        }
        if (!enabled) return null;
        if (!isKnownProvider(provider)) {
            return GenAiText.get("genai.config_unsupported_provider", "Unsupported provider.");
        }
        if (model.isEmpty()) {
            return GenAiText.get("genai.config_model_required",
                    "Choose a text model before enabling GenAI.");
        }
        if (providerRequiresApiKey(provider) && apiKey.isEmpty()) {
            return GenAiText.get("genai.config_api_key_required",
                    "Add the provider API key before enabling GenAI.");
        }
        return null;
    }

    static String normalizeInsightSchedule(String raw) {
        String value = raw == null
                ? "" : raw.trim().toLowerCase(Locale.US);
        return value.isEmpty() ? INSIGHT_SCHEDULE_OFF : value;
    }

    static boolean isKnownInsightSchedule(String value) {
        return INSIGHT_SCHEDULE_OFF.equals(value)
                || INSIGHT_SCHEDULE_DAILY.equals(value)
                || INSIGHT_SCHEDULE_WEEKLY.equals(value);
    }

    static String normalizeInsightMode(String raw) {
        String value = raw == null
                ? "" : raw.trim().toLowerCase(Locale.US);
        return value.isEmpty() ? DEFAULT_INSIGHT_MODE : value;
    }

    public static boolean isKnownProvider(String provider) {
        return PROVIDER_OPENAI.equals(provider)
                || PROVIDER_ANTHROPIC.equals(provider)
                || PROVIDER_GEMINI.equals(provider)
                || PROVIDER_OPENAI_COMPATIBLE.equals(provider);
    }

    public static boolean providerRequiresApiKey(String provider) {
        return !PROVIDER_OPENAI_COMPATIBLE.equals(
                normalizeProvider(provider));
    }

    /**
     * Cheap dashboard gate that deliberately avoids decrypting credentials or
     * touching the provider runtime.
     */
    public static boolean isDashboardPresentationEnabled() {
        try {
            JSONObject section = UnifiedConfigManager.loadConfig()
                    .optJSONObject(SECTION);
            return section != null
                    && section.optBoolean("enabled", false)
                    && section.optBoolean("insightDashboard", false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean hasNewApiKey(JSONObject input) {
        return input != null && input.has("apiKey")
                && !input.optString("apiKey", "").trim().isEmpty();
    }

    public static String normalizeProvider(String raw) {
        String value = raw == null ? "" : raw.trim().toLowerCase(Locale.US);
        if ("custom".equals(value) || "compatible".equals(value)
                || "openai-compatible".equals(value)) {
            return PROVIDER_OPENAI_COMPATIBLE;
        }
        return value.isEmpty() ? PROVIDER_OPENAI : value;
    }

    public static String defaultBaseUrl(String provider) {
        String normalized = normalizeProvider(provider);
        if (PROVIDER_ANTHROPIC.equals(normalized)) {
            return "https://api.anthropic.com";
        }
        if (PROVIDER_GEMINI.equals(normalized)) {
            return "https://generativelanguage.googleapis.com";
        }
        if (PROVIDER_OPENAI_COMPATIBLE.equals(normalized)) {
            return "";
        }
        return "https://api.openai.com";
    }

    static String normalizeBaseUrlOrDefault(String raw, String provider) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) value = defaultBaseUrl(provider);
        if (value.isEmpty()) return "";
        if (value.length() > MAX_BASE_URL_CHARS) {
            throw new InvalidSetting("config_url_too_long", "Provider URL is too long.");
        }
        try {
            URI uri = new URI(value);
            String scheme = uri.getScheme();
            if (!"https".equalsIgnoreCase(scheme)
                    && !"http".equalsIgnoreCase(scheme)) {
                throw new InvalidSetting("config_url_scheme",
                        "Provider URL must use HTTP or HTTPS.");
            }
            if (uri.getHost() == null || uri.getHost().trim().isEmpty()) {
                throw new InvalidSetting("config_url_host",
                        "Provider URL must include a host.");
            }
            if (uri.getUserInfo() != null) {
                throw new InvalidSetting("config_url_credentials",
                        "Provider URL must not contain credentials.");
            }
            if (uri.getQuery() != null || uri.getFragment() != null) {
                throw new InvalidSetting("config_url_query",
                        "Provider URL must not contain a query or fragment.");
            }
            if ("http".equalsIgnoreCase(scheme)) {
                if (!PROVIDER_OPENAI_COMPATIBLE.equals(
                        normalizeProvider(provider))) {
                    throw new InvalidSetting("config_url_https_required",
                            "OpenAI, Anthropic, and Gemini require HTTPS.");
                }
                if (!isPrivateHttpHost(uri.getHost())) {
                    throw new InvalidSetting("config_url_private_http",
                            "HTTP compatible endpoints must use localhost or a private IP address.");
                }
            }
            while (value.endsWith("/")) {
                value = value.substring(0, value.length() - 1);
            }
            return value;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new InvalidSetting("config_url_invalid", "Provider URL is invalid.");
        }
    }

    /**
     * Validates the optional extra-header map sent with every provider request
     * (for OpenAI-compatible endpoints that need routing or session headers).
     * Blank values drop the entry; transport headers cannot be overridden.
     */
    static JSONObject normalizeCustomHeaders(Object raw) {
        JSONObject out = new JSONObject();
        JSONObject input = parseCustomHeaders(raw);
        if (input.length() > MAX_CUSTOM_HEADERS) {
            throw new InvalidSetting("config_headers_too_many",
                    "Too many additional headers (maximum " + MAX_CUSTOM_HEADERS + ").");
        }
        int total = 0;
        Iterator<String> keys = input.keys();
        while (keys.hasNext()) {
            String name = keys.next();
            String value = input.optString(name, "");
            value = value == null ? "" : value.trim();
            if (value.isEmpty()) continue;
            String cleanName = name == null ? "" : name.trim();
            if (cleanName.isEmpty() || cleanName.length() > MAX_HEADER_NAME_CHARS
                    || !HEADER_NAME.matcher(cleanName).matches()) {
                throw new InvalidSetting("config_header_name_invalid",
                        "Header names may contain only letters, digits and hyphens.");
            }
            if (RESERVED_HEADERS.contains(cleanName.toLowerCase(Locale.US))) {
                throw new InvalidSetting("config_header_reserved",
                        "Authorization, Content-Type and other transport headers are set automatically.");
            }
            if (value.length() > MAX_HEADER_VALUE_CHARS) {
                throw new InvalidSetting("config_header_value_too_long",
                        "A header value is too long.");
            }
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                // OkHttp 4 rejects anything outside tab and printable ASCII.
                if (c != '\t' && (c < 0x20 || c > 0x7E)) {
                    throw new InvalidSetting("config_header_value_invalid",
                            "A header value contains unsupported characters.");
                }
            }
            total += cleanName.length() + value.length();
            try {
                out.put(cleanName, value);
            } catch (Exception e) {
                throw new InvalidSetting("config_header_name_invalid",
                        "Header names may contain only letters, digits and hyphens.");
            }
        }
        if (total > MAX_HEADER_TOTAL_CHARS) {
            throw new InvalidSetting("config_headers_too_large",
                    "Additional headers are too long.");
        }
        return out;
    }

    private static JSONObject parseCustomHeaders(Object raw) {
        if (raw == null || raw == JSONObject.NULL) return new JSONObject();
        if (raw instanceof JSONObject) return (JSONObject) raw;
        try {
            return new JSONObject(String.valueOf(raw));
        } catch (Exception e) {
            throw new InvalidSetting("config_headers_invalid",
                    "Additional headers must be a JSON object of names and values.");
        }
    }

    /**
     * Resolves the map posted by the settings form against the saved values:
     * an entry with a blank value keeps the saved value for that name, and a
     * name that is not posted is removed.
     */
    static JSONObject mergeCustomHeaders(Object raw, JSONObject savedPlain) {
        JSONObject input = parseCustomHeaders(raw);
        JSONObject out = new JSONObject();
        Iterator<String> keys = input.keys();
        while (keys.hasNext()) {
            String name = keys.next();
            String cleanName = name == null ? "" : name.trim();
            String value = input.optString(name, "");
            value = value == null ? "" : value.trim();
            if (value.isEmpty() && savedPlain != null) {
                value = savedPlain.optString(cleanName, "");
            }
            if (cleanName.isEmpty() || value.isEmpty()) continue;
            try {
                out.put(cleanName, value);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /**
     * Saved header values belong to the provider and origin they were entered
     * for, like the API key: a different provider or origin starts empty, so
     * only newly typed values are kept.
     */
    static JSONObject savedHeadersForTarget(JSONObject savedPlain,
            String oldProvider, String oldBaseUrl,
            String provider, String baseUrl) {
        if (!normalizeProvider(provider).equals(normalizeProvider(oldProvider))
                || !sameCredentialOrigin(oldBaseUrl, baseUrl)) {
            return new JSONObject();
        }
        return savedPlain == null ? new JSONObject() : savedPlain;
    }

    /** Decrypts saved header values for runtime use; unreadable entries are dropped. */
    static JSONObject decryptCustomHeaders(JSONObject stored) {
        JSONObject out = new JSONObject();
        if (stored == null) return out;
        Iterator<String> keys = stored.keys();
        while (keys.hasNext()) {
            String name = keys.next();
            String value = CredentialCipher.decrypt(stored.optString(name, ""));
            if (value == null || value.isEmpty()) continue;
            try {
                out.put(name, value);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** Encrypts every header value for storage; null when one cannot be protected. */
    private static JSONObject encryptCustomHeaders(JSONObject plain) {
        JSONObject out = new JSONObject();
        Iterator<String> keys = plain.keys();
        while (keys.hasNext()) {
            String name = keys.next();
            String value = plain.optString(name, "");
            String encrypted = CredentialCipher.encrypt(value);
            if (!CredentialCipher.isEncrypted(encrypted)
                    || !value.equals(CredentialCipher.decrypt(encrypted))) {
                return null;
            }
            try {
                out.put(name, encrypted);
            } catch (Exception e) {
                return null;
            }
        }
        return out;
    }

    private static boolean isPrivateHttpHost(String rawHost) {
        String host = rawHost == null
                ? "" : rawHost.trim().toLowerCase(Locale.ROOT);
        if ("localhost".equals(host) || "::1".equals(host)
                || host.startsWith("127.")) {
            return true;
        }
        String[] octets = host.split("\\.");
        if (octets.length != 4) return false;
        try {
            int first = Integer.parseInt(octets[0]);
            int second = Integer.parseInt(octets[1]);
            for (String octet : octets) {
                int value = Integer.parseInt(octet);
                if (value < 0 || value > 255) return false;
            }
            return first == 10
                    || (first == 172 && second >= 16 && second <= 31)
                    || (first == 192 && second == 168)
                    || (first == 169 && second == 254);
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    static boolean sameCredentialOrigin(String first, String second) {
        String left = first == null ? "" : first.trim();
        String right = second == null ? "" : second.trim();
        if (left.equals(right)) return true;
        try {
            URI a = new URI(left);
            URI b = new URI(right);
            return a.getScheme().equalsIgnoreCase(b.getScheme())
                    && a.getHost().equalsIgnoreCase(b.getHost())
                    && effectivePort(a) == effectivePort(b);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() >= 0) return uri.getPort();
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    static String cleanModel(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.length() > MAX_MODEL_CHARS) {
            throw new InvalidSetting("config_model_too_long", "Model name is too long.");
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                throw new InvalidSetting("config_model_invalid_chars",
                        "Model name contains invalid characters.");
            }
        }
        return value;
    }

    /** Exact, case-sensitive match; a voice of one provider never reaches the other. */
    static String cleanVoice(String provider, String voice) {
        String value = voice == null ? "" : voice.trim();
        if (PROVIDER_OPENAI.equals(provider)) {
            return OPENAI_VOICES.contains(value) ? value : "";
        }
        if (PROVIDER_GEMINI.equals(provider)) {
            return GEMINI_VOICES.contains(value) ? value : "";
        }
        return "";
    }

    /** The saved voice, or the provider's default when none is saved. */
    public String realtimeVoiceOrDefault() {
        if (!realtimeVoice.isEmpty()) return realtimeVoice;
        return PROVIDER_GEMINI.equals(provider)
                ? DEFAULT_GEMINI_VOICE : DEFAULT_OPENAI_VOICE;
    }

    /** A saved {@link #LEGACY_DEFAULT_MAX_OUTPUT_TOKENS} is the old default, not a choice (#2373). */
    static int outputTokens(int saved) {
        return saved == LEGACY_DEFAULT_MAX_OUTPUT_TOKENS ? DEFAULT_MAX_OUTPUT_TOKENS : saved;
    }

    private static int clampTokens(int value) {
        if (value < MIN_OUTPUT_TOKENS) return MIN_OUTPUT_TOKENS;
        return Math.min(value, MAX_OUTPUT_TOKENS);
    }

    private static void migratePlaintextKey(String plain) {
        if (plain == null || plain.isEmpty()) return;
        try {
            String encrypted = CredentialCipher.encrypt(plain);
            if (!CredentialCipher.isEncrypted(encrypted)) return;
            UnifiedConfigManager.updateSection(
                    SECTION, new JSONObject().put("apiKey", encrypted));
        } catch (Exception ignored) {
            // Legacy plaintext remains readable; retry on the next load.
        }
    }

    public static final class SaveResult {
        public final boolean success;
        public final String error;
        public final GenAiConfig config;

        private SaveResult(boolean success, String error, GenAiConfig config) {
            this.success = success;
            this.error = error;
            this.config = config;
        }

        static SaveResult success(GenAiConfig config) {
            return new SaveResult(true, null, config);
        }

        static SaveResult error(String error) {
            return new SaveResult(false,
                    error == null || error.trim().isEmpty()
                            ? GenAiText.get("genai.config_invalid", "Invalid GenAI configuration.")
                            : error,
                    null);
        }
    }

    /** A rejected setting: English {@code getMessage()} for logs, the app language for the save reply. */
    static final class InvalidSetting extends IllegalArgumentException {
        final String localized;

        InvalidSetting(String key, String english) {
            super(english);
            localized = GenAiText.get("genai." + key, english);
        }
    }
}
