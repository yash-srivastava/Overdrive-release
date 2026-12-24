package com.overdrive.app.genai;

import com.overdrive.app.byd.cloud.crypto.CredentialCipher;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;
import java.util.function.UnaryOperator;

/**
 * The optional web search of cloud voice: its own provider and key, off by
 * default. The key follows the same credential path as the other AI keys:
 * device-bound encryption, erased when its provider goes blank or changes
 * without a new key.
 */
public final class CloudSearchSettings {

    public static final String PROVIDER = "searchProvider";
    public static final String API_KEY = "searchApiKey";

    public static final CloudSearchSettings EMPTY = new CloudSearchSettings("", "");

    /** "" = web search off; otherwise {@link GenAiConfig#PROVIDER_OPENAI} or Gemini. */
    public final String provider;
    public final String apiKey;

    CloudSearchSettings(String provider, String apiKey) {
        this.provider = cleanProvider(provider);
        this.apiKey = apiKey == null ? "" : apiKey;
    }

    /** Web search is ready when a provider is chosen and its key is filled in. */
    public boolean isConfigured() {
        return !provider.isEmpty() && !apiKey.isEmpty();
    }

    /**
     * Load the stored values. The key is decrypted with {@code decrypt}; a
     * stored provider that is not supported loads as off so one corrupt field
     * cannot take the whole section down.
     */
    public static CloudSearchSettings fromSection(JSONObject section,
            UnaryOperator<String> decrypt) {
        JSONObject s = section == null ? new JSONObject() : section;
        return new CloudSearchSettings(
                lenientProvider(s.optString(PROVIDER, "")),
                decrypt.apply(s.optString(API_KEY, "")));
    }

    /**
     * Resolve a save input against the stored values. An absent provider keeps
     * the stored one; a blank one turns web search off and drops its key. A
     * posted provider is validated (an unsupported one fails the save).
     *
     * <p>The key is decided on the STORED text, like the other AI keys: the
     * stored ENC: value is carried through untouched unless the clear flag is
     * set, the provider goes blank, the provider changes without a new key, or
     * a new non-blank key is typed. Only a newly typed key is encrypted (with a
     * round-trip check). {@code storedKey} is null when a typed key could not
     * be protected; the caller must abort the save.
     */
    public static MergeResult merge(JSONObject input, JSONObject existing,
            UnaryOperator<String> encrypt, UnaryOperator<String> decrypt) {
        JSONObject in = input == null ? new JSONObject() : input;
        JSONObject ex = existing == null ? new JSONObject() : existing;
        CloudSearchSettings stored = fromSection(ex, decrypt);

        String provider = in.has(PROVIDER)
                ? cleanProvider(in.optString(PROVIDER, "")) : stored.provider;
        boolean providerMoved = !stored.provider.equals(provider);
        String storedKey = resolveStoredKey(in, ex, provider, providerMoved,
                encrypt, decrypt);

        CloudSearchSettings settings = new CloudSearchSettings(provider,
                storedKey == null ? "" : decrypt.apply(storedKey));
        return new MergeResult(settings, storedKey);
    }

    /**
     * The stored key text to write. Kept byte for byte when untouched; ""
     * when erased; the encrypted new key when one was typed; null when that
     * encryption could not be verified.
     */
    private static String resolveStoredKey(JSONObject input, JSONObject existing,
            String provider, boolean providerMoved,
            UnaryOperator<String> encrypt, UnaryOperator<String> decrypt) {
        if (input.optBoolean("clearSearchApiKey", false)) return "";
        boolean hasNew = input.has(API_KEY)
                && !input.optString(API_KEY, "").trim().isEmpty();
        // A key typed while no provider is chosen would be sent nowhere.
        if (hasNew && provider.isEmpty()) {
            throw new GenAiConfig.InvalidSetting("config_search_key_needs_provider",
                    "Choose a web search provider for its API key.");
        }
        // Web search is off without a provider, so its key is dropped; a
        // provider change keeps the key only when a new one is typed.
        if (provider.isEmpty() || (providerMoved && !hasNew)) return "";
        if (!hasNew) return existing.optString(API_KEY, "");
        String plain = input.optString(API_KEY, "").trim();
        if (plain.length() > GenAiConfig.MAX_API_KEY_CHARS) {
            throw new GenAiConfig.InvalidSetting("config_api_key_too_long",
                    "API key is too long.");
        }
        String encrypted = encrypt.apply(plain);
        if (!CredentialCipher.isEncrypted(encrypted)
                || !plain.equals(decrypt.apply(encrypted))) {
            return null;
        }
        return encrypted;
    }

    /** Write both values; the section writer merges per key. */
    public void putInto(JSONObject section, String storedKey) throws JSONException {
        section.put(PROVIDER, provider);
        section.put(API_KEY, storedKey);
    }

    /**
     * Write the public values straight into {@code out}; the decrypted key
     * never leaves the daemon, only its presence.
     */
    public void writePublicJson(JSONObject out) {
        try {
            out.put(PROVIDER, provider);
            out.put(API_KEY + "Configured", !apiKey.isEmpty());
            out.put("webSearchConfigured", isConfigured());
        } catch (Exception ignored) {
        }
    }

    /**
     * Trimmed, lower case; null, "" and "off" mean off; only OpenAI and Gemini
     * keep their name, anything else is refused.
     */
    static String cleanProvider(String raw) {
        String value = raw == null ? "" : raw.trim().toLowerCase(Locale.US);
        if (value.isEmpty() || "off".equals(value)) return "";
        if (GenAiConfig.PROVIDER_OPENAI.equals(value)
                || GenAiConfig.PROVIDER_GEMINI.equals(value)) {
            return value;
        }
        throw new GenAiConfig.InvalidSetting("config_search_provider_invalid",
                "Unsupported web search provider.");
    }

    /** Load path: a stored provider that no longer validates loads as off. */
    private static String lenientProvider(String raw) {
        try {
            return cleanProvider(raw);
        } catch (Exception e) {
            return "";
        }
    }

    /** A resolved save: the plain settings plus the stored key text. */
    public static final class MergeResult {
        public final CloudSearchSettings settings;
        /** null when a typed key could not be protected; the save must abort. */
        public final String storedKey;

        MergeResult(CloudSearchSettings settings, String storedKey) {
            this.settings = settings;
            this.storedKey = storedKey;
        }
    }
}
