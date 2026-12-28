package com.overdrive.app.safekeep.dest;

import com.overdrive.app.safekeep.Ledger;
import com.overdrive.app.safekeep.SafeKeepConfig;
import com.overdrive.app.safekeep.SafeKeepSecrets;
import com.overdrive.app.safekeep.dest.s3.S3Destination;
import com.overdrive.app.safekeep.net.HttpFactory;

import org.json.JSONObject;

import java.util.Iterator;

/** Builds a driver for a configured destination; the signature says when to rebuild it. */
public final class DestinationFactory {

    private DestinationFactory() {}

    public static Destination create(SafeKeepConfig.Destination d, Ledger ledger) throws Exception {
        HttpFactory.ProxyMode mode = HttpFactory.ProxyMode.parse(d.proxyMode);
        String pin = d.params.optString("certSha256", "");
        switch (d.type) {
            case "gdrive":
                return new GoogleDriveDestination(d.id, HttpFactory.client(mode, null), ledger);
            case "onedrive":
                return new OneDriveDestination(d.id, HttpFactory.client(mode, null));
            case "dropbox":
                return new DropboxDestination(d.id, HttpFactory.client(mode, null));
            case "s3":
                return new S3Destination(d.id, d.params, HttpFactory.client(mode, pin));
            case "webdav":
            case "nextcloud":
                return new WebDavDestination(d.id, d.params, HttpFactory.client(mode, pin), ledger);
            case "smb":
                return new SmbDestination(d.id, d.params);
            case "sftp":
                return new SftpDestination(d.id, d.params, mode);
            default:
                return null;
        }
    }

    /** An edited identity may disappear before its best-effort session cleanup runs. */
    public static Destination forConnectionCleanup(SafeKeepConfig.Destination d, Ledger ledger) throws Exception {
        switch (d.type) {
            case "smb":
                return new SmbDestination(d.id, d.params, SafeKeepSecrets.get(d.id));
            case "sftp":
                return new SftpDestination(d.id, d.params, HttpFactory.ProxyMode.parse(d.proxyMode),
                        SafeKeepSecrets.get(d.id));
            case "s3":
                return new S3Destination(d.id, d.params, cleanupHttp(d));
            case "webdav":
                return new WebDavDestination(d.id, d.params, cleanupHttp(d), ledger);
            default:
                return null;
        }
    }

    private static okhttp3.OkHttpClient cleanupHttp(SafeKeepConfig.Destination d) {
        return HttpFactory.client(HttpFactory.ProxyMode.parse(d.proxyMode), d.params.optString("certSha256", ""))
                .newBuilder().callTimeout(3, java.util.concurrent.TimeUnit.SECONDS).build();
    }

    /** Changes when anything a driver captures at construction changes (not token refreshes). */
    public static String signature(SafeKeepConfig.Destination d) {
        StringBuilder sb = new StringBuilder(d.type).append('|').append(d.proxyMode).append('|')
                .append(d.params.toString()).append('|');
        JSONObject s = SafeKeepSecrets.get(d.id);
        Iterator<String> it = s.keys();
        java.util.TreeMap<String, String> stable = new java.util.TreeMap<>();
        while (it.hasNext()) {
            String k = it.next();
            if (k.equals("accessToken") || k.equals("expiresAt") || k.equals("refreshedAt")) continue;
            stable.put(k, String.valueOf(s.opt(k)));
        }
        sb.append(stable.toString().hashCode());
        return sb.toString();
    }
}
