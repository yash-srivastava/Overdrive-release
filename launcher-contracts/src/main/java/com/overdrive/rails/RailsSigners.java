package com.overdrive.rails;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * lv2-contribcore: signing certificates, for the checks core and the launcher make on each other. Both are normally
 * signed with one key. The official launcher also runs with a core its owner built with a key the launcher trusts (a
 * contributor's build), and such a core accepts the launcher by the official certificate.
 */
public final class RailsSigners {
    /** SHA-256 of the official release certificate, lower-case hex, as {@code apksigner verify --print-certs} shows it. */
    public static final String OFFICIAL_SHA256 = "c4469339686b54b0696e62764586213e06b542cb23fc7e8bc249046b8fd410e5";

    private RailsSigners() {}

    /**
     * The SHA-256 of each certificate the installed package {@code pkg} is signed with now (its APK's own signers: a key
     * it rotated away from doesn't count), or null when it isn't installed or can't be read.
     */
    @Nullable
    public static String[] current(@NonNull PackageManager pm, @NonNull String pkg) {
        try {
            PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
            SigningInfo info = pi != null ? pi.signingInfo : null;
            Signature[] signers = info != null ? info.getApkContentsSigners() : null;
            if (signers == null || signers.length == 0) return null;
            String[] out = new String[signers.length];
            for (int i = 0; i < signers.length; i++) out[i] = sha256(signers[i].toByteArray());
            return out;
        } catch (PackageManager.NameNotFoundException | RuntimeException missing) {
            return null;
        }
    }

    /** Whether {@code certs} is the one certificate {@code sha256} and no other. */
    public static boolean only(@Nullable String[] certs, @NonNull String sha256) {
        return certs != null && certs.length == 1 && certs[0] != null && sha256.equalsIgnoreCase(certs[0]);
    }

    /** Lower-case hex SHA-256 of a certificate's DER bytes. */
    @NonNull
    public static String sha256(@NonNull byte[] der) {
        byte[] d;
        try {
            d = MessageDigest.getInstance("SHA-256").digest(der);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[d.length * 2];
        for (int i = 0; i < d.length; i++) {
            out[2 * i] = hex[(d[i] >> 4) & 0xF];
            out[2 * i + 1] = hex[d[i] & 0xF];
        }
        return new String(out);
    }
}
