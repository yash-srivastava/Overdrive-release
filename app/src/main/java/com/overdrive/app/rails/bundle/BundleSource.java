package com.overdrive.app.rails.bundle;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;

import com.overdrive.rails.bundle.BundleContract;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The launcher the main app carries: its description read from the app's installed APK (a small properties entry,
 * so comparing versions never opens the launcher APK), and a verified copy of the launcher APK for the installer.
 * Reading the app's current APK, not the daemon's own class path, keeps this right after an update that did not
 * restart the daemon.
 */
final class BundleSource {
    private static final String INFO_ENTRY = "assets/" + BundleContract.ASSET_INFO;
    private static final String APK_ENTRY = "assets/" + BundleContract.ASSET_APK;
    /** A launcher APK is tens of megabytes; anything past this is not one. */
    private static final long MAX_APK_BYTES = 512L * 1024 * 1024;

    /** The bundled APK is not what its description says: a broken build or a tampered APK, never transient. */
    static final class Mismatch extends IOException {
        Mismatch(String message) {
            super(message);
        }
    }

    /** One bundled launcher. */
    static final class Info {
        final int versionCode;
        final String versionName;
        final String sha256;
        final long size;
        final String buildType;

        Info(int versionCode, String versionName, String sha256, long size, String buildType) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.sha256 = sha256;
            this.size = size;
            this.buildType = buildType;
        }

        @Override
        public String toString() {
            return versionCode + " (" + versionName + ", " + buildType + ", " + size + " B, sha256 "
                    + sha256.substring(0, 12) + "…)";
        }
    }

    private String cachedPath;
    private long cachedStamp;
    private Info cachedInfo;
    private boolean cachedNone;

    /**
     * The launcher the app APK at {@code appApk} carries, or null when it carries none (the open-source build) or its
     * description is unusable. Cached per APK file, so repeated status reads cost a stat.
     */
    synchronized Info read(String appApk) throws IOException {
        File f = new File(appApk);
        long stamp = f.lastModified() * 31 + f.length();
        if (appApk.equals(cachedPath) && stamp == cachedStamp) return cachedNone ? null : cachedInfo;
        Info info = null;
        try (ZipFile zip = new ZipFile(f)) {
            ZipEntry infoEntry = zip.getEntry(INFO_ENTRY);
            ZipEntry apkEntry = zip.getEntry(APK_ENTRY);
            if (infoEntry != null && apkEntry != null) {
                Properties p = new Properties();
                try (InputStream in = zip.getInputStream(infoEntry)) {
                    p.load(in);
                }
                info = parse(p);
                if (info != null && apkEntry.getSize() >= 0 && apkEntry.getSize() != info.size) info = null;
            }
        }
        cachedPath = appApk;
        cachedStamp = stamp;
        cachedInfo = info;
        cachedNone = info == null;
        return info;
    }

    private static Info parse(Properties p) {
        try {
            int code = Integer.parseInt(p.getProperty(BundleContract.INFO_VERSION_CODE, "").trim());
            String name = p.getProperty(BundleContract.INFO_VERSION_NAME, "").trim();
            String sha = p.getProperty(BundleContract.INFO_SHA256, "").trim().toLowerCase(java.util.Locale.ROOT);
            long size = Long.parseLong(p.getProperty(BundleContract.INFO_SIZE, "").trim());
            String type = p.getProperty(BundleContract.INFO_BUILD_TYPE, "").trim();
            if (code <= 0 || size <= 0 || size > MAX_APK_BYTES || !sha.matches("[0-9a-f]{64}")) return null;
            return new Info(code, name.isEmpty() ? String.valueOf(code) : name, sha, size, type);
        } catch (RuntimeException bad) {
            return null;
        }
    }

    /**
     * Copies the bundled APK out of the app APK to {@code dest}, owner-only, and checks its size and SHA-256 against
     * the description on the way. Throws when they differ; nothing is left behind then.
     */
    static void stage(String appApk, Info info, File dest) throws IOException {
        File dir = dest.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        File part = new File(dest.getPath() + ".part");
        //noinspection ResultOfMethodCallIgnored
        part.delete();
        boolean ok = false;
        try (ZipFile zip = new ZipFile(appApk)) {
            ZipEntry entry = zip.getEntry(APK_ENTRY);
            if (entry == null) throw new Mismatch("the app no longer carries the launcher");
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            long total = 0;
            try (InputStream in = zip.getInputStream(entry); FileOutputStream out = new FileOutputStream(part)) {
                //noinspection ResultOfMethodCallIgnored
                part.setReadable(false, false);
                //noinspection ResultOfMethodCallIgnored
                part.setReadable(true, true);
                byte[] buf = new byte[128 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > info.size) throw new Mismatch("bundled APK is longer than described");
                    sha.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
                out.getFD().sync();
            }
            if (total != info.size) throw new Mismatch("bundled APK is " + total + " B, described " + info.size);
            String got = hex(sha.digest());
            if (!got.equals(info.sha256)) throw new Mismatch("bundled APK SHA-256 " + got + " differs from its description");
            if (!part.renameTo(dest)) throw new IOException("cannot move the staged APK into place");
            ok = true;
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        } finally {
            if (!ok) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
            }
        }
    }

    /** The package name, version code and signers of an APK file, parsed and signature-verified in process. */
    static PackageInfo archive(PackageManager pm, File apk) {
        try {
            @SuppressWarnings("deprecation")
            PackageInfo pi = pm.getPackageArchiveInfo(apk.getPath(), PackageManager.GET_SIGNATURES);
            return pi;
        } catch (RuntimeException unparsable) {
            return null;
        }
    }

    /** The signers of an installed package, or null when it is not installed or cannot be read. */
    @SuppressWarnings("deprecation")
    static Signature[] installedSigners(PackageManager pm, String pkg) {
        try {
            PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES);
            return pi.signatures;
        } catch (PackageManager.NameNotFoundException | RuntimeException missing) {
            return null;
        }
    }

    /** Whether two non-empty signer sets are the same set. */
    static boolean sameSigners(Signature[] a, Signature[] b) {
        if (a == null || b == null || a.length == 0 || b.length == 0) return false;
        String[] x = digests(a);
        String[] y = digests(b);
        Arrays.sort(x);
        Arrays.sort(y);
        return Arrays.equals(x, y);
    }

    /** A short fingerprint of a signer set, for the journal. */
    static String fingerprint(Signature[] s) {
        if (s == null || s.length == 0) return "none";
        String[] d = digests(s);
        Arrays.sort(d);
        StringBuilder b = new StringBuilder();
        for (String x : d) {
            if (b.length() > 0) b.append(',');
            b.append(x, 0, 16);
        }
        return b.toString();
    }

    private static String[] digests(Signature[] s) {
        String[] out = new String[s.length];
        for (int i = 0; i < s.length; i++) {
            try {
                out[i] = hex(MessageDigest.getInstance("SHA-256").digest(s[i].toByteArray()));
            } catch (java.security.NoSuchAlgorithmException e) {
                out[i] = s[i].toCharsString();
            }
        }
        return out;
    }

    /** SHA-256 of a file as lower-case hex, or null when it can't be read. */
    static String sha256OfFile(String path) {
        if (path == null) return null;
        try (java.io.FileInputStream in = new java.io.FileInputStream(path)) {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[128 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) sha.update(buf, 0, n);
            return hex(sha.digest());
        } catch (IOException | java.security.NoSuchAlgorithmException | RuntimeException e) {
            return null;
        }
    }

    static String hex(byte[] b) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[b.length * 2];
        for (int i = 0; i < b.length; i++) {
            out[2 * i] = digits[(b[i] >> 4) & 0xF];
            out[2 * i + 1] = digits[b[i] & 0xF];
        }
        return new String(out);
    }
}
