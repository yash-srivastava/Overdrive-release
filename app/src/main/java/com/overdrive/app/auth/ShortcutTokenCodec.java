package com.overdrive.app.auth;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Shortcut tokens (#1483): a long-lived, single-purpose token an iPhone Shortcut can send as
 * {@code Authorization: Bearer} to start the climate. Same construction as the session JWT and the
 * thumb token (HS256 over the device secret), with header {@code typ "SCT"} and a {@code scope}.
 * {@link AuthManager#validateJwt} refuses any {@code typ} other than {@code JWT}, so a shortcut
 * token can never act as a browser session. Pure JVM, so it is unit-tested directly.
 */
public final class ShortcutTokenCodec {

    public static final String TYP = "SCT";
    public static final String SCOPE_CLIMATE = "climate";
    public static final long LIFETIME_SEC = 365L * 24 * 60 * 60;

    private ShortcutTokenCodec() {}

    /** Verified claims of a shortcut token. */
    public static final class Claims {
        public final String jti;
        public final String scope;
        public final long expSec;

        Claims(String jti, String scope, long expSec) {
            this.jti = jti;
            this.scope = scope;
            this.expSec = expSec;
        }
    }

    public static String mint(String deviceId, String secret, String jti, String scope,
                              long iatSec, long expSec) throws Exception {
        JSONObject header = new JSONObject().put("alg", "HS256").put("typ", TYP);
        JSONObject payload = new JSONObject()
                .put("sub", deviceId).put("scope", scope).put("jti", jti)
                .put("iat", iatSec).put("exp", expSec);
        String content = b64(header.toString().getBytes(StandardCharsets.UTF_8)) + "."
                + b64(payload.toString().getBytes(StandardCharsets.UTF_8));
        return content + "." + hmac(content, secret);
    }

    /**
     * Claims when the signature, {@code typ}, device, expiry and shape all check out; otherwise null.
     * Revocation (the jti) is checked by the caller against {@link ShortcutTokens}.
     */
    public static Claims verify(String token, String deviceId, String secret, long nowSec) {
        if (token == null || deviceId == null || secret == null || secret.isEmpty()) return null;
        String[] parts = token.split("\\.");
        if (parts.length != 3) return null;
        try {
            String content = parts[0] + "." + parts[1];
            if (!MessageDigest.isEqual(hmac(content, secret).getBytes(StandardCharsets.UTF_8),
                    parts[2].getBytes(StandardCharsets.UTF_8))) {
                return null;
            }
            if (!TYP.equals(typOf(token))) return null;
            JSONObject payload = new JSONObject(new String(unb64(parts[1]), StandardCharsets.UTF_8));
            if (!deviceId.equals(payload.optString("sub", null))) return null;
            long exp = payload.optLong("exp", 0L);
            if (exp <= nowSec) return null;
            String jti = payload.optString("jti", "");
            String scope = payload.optString("scope", "");
            if (jti.isEmpty() || scope.isEmpty()) return null;
            return new Claims(jti, scope, exp);
        } catch (Exception e) {
            return null;
        }
    }

    /** The header {@code typ} of a compact token, or null when it can't be read. */
    public static String typOf(String token) {
        if (token == null) return null;
        String t = token.startsWith("Bearer ") ? token.substring(7) : token;
        int dot = t.indexOf('.');
        if (dot <= 0) return null;
        try {
            JSONObject header = new JSONObject(new String(unb64(t.substring(0, dot)), StandardCharsets.UTF_8));
            return header.has("typ") ? header.optString("typ", null) : null;
        } catch (Exception e) {
            return null;
        }
    }

    static String hmac(String data, String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return b64(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
    }

    private static String b64(byte[] data) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }

    private static byte[] unb64(String data) {
        return Base64.getUrlDecoder().decode(data);
    }
}
