package com.overdrive.app.safekeep.dest;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.mserref.NtStatus;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import com.hierynomus.msfscc.fileinformation.ShareInfo;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2CreateOptions;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.mssmb2.SMBApiException;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.File;
import com.overdrive.app.safekeep.SafeKeepSecrets;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Direct, authenticated SMB2/3 disk shares; paths remain relative to the configured root. */
public final class SmbDestination implements Destination {
    private final String id, host, share, root;
    private final int port;
    private final ConcurrentHashMap<Long, Conn> transfers = new ConcurrentHashMap<>();

    private final JSONObject cleanupSecrets;

    public SmbDestination(String id, JSONObject params) {
        this(id, params, null);
    }

    SmbDestination(String id, JSONObject params, JSONObject cleanupSecrets) {
        this.id = id;
        this.cleanupSecrets = cleanupSecrets;
        host = params.optString("host", "").trim();
        port = params.optInt("port", 445);
        share = params.optString("share", "").trim();
        root = relative(params.optString("rootPath", ""));
        if (host.isEmpty() || host.contains("/") || host.contains("\\")
                || port < 1 || port > 65535 || share.isEmpty() || !share.equals(relative(share))
                || share.contains("\\")) {
            throw new IllegalArgumentException("Invalid SMB host, port or share");
        }
    }

    static String relative(String path) {
        StringBuilder result = new StringBuilder();
        for (String part : path.replace('\\', '/').split("/")) {
            if (part.isEmpty()) continue;
            if (part.equals(".") || part.equals("..") || part.endsWith(".") || part.endsWith(" ")
                    || part.matches(".*[:*?\"<>|\\p{Cntrl}].*")) {
                throw new IllegalArgumentException("Invalid SMB path");
            }
            if (result.length() > 0) result.append('\\');
            result.append(part);
        }
        return result.toString();
    }

    private String path(String ref) {
        String rel = relative(ref);
        return root.isEmpty() ? rel : rel.isEmpty() ? root : root + "\\" + rel;
    }

    private static final class Conn implements AutoCloseable {
        final SMBClient client;
        final DiskShare disk;

        Conn(SMBClient client, DiskShare disk) {
            this.client = client;
            this.disk = disk;
        }

        @Override public void close() {
            try {
                client.close();
            } catch (Exception ignored) {
            }
        }
    }

    private Conn open() throws DestError {
        JSONObject secret = cleanupSecrets != null ? cleanupSecrets : SafeKeepSecrets.get(id);
        String user = secret.optString("username", "");
        if (user.isEmpty()) throw new DestError(DestError.Kind.AUTH_EXPIRED, "SMB username required");
        SMBClient client = null;
        String stage = "initialize client";
        try {
            boolean cleanup = cleanupSecrets != null;
            // A transfer's socket timeout outlasts the 30 s recorder wait: smbj drops a connection whose read times out.
            client = new SMBClient(SmbConfig.builder().withSigningRequired(true)
                    .withTimeout(cleanup ? 2 : 15, TimeUnit.SECONDS)
                    .withSoTimeout(cleanup ? 2 : 60, TimeUnit.SECONDS).build());
            stage = "connect/negotiate";
            Connection connection = client.connect(host, port);
            stage = "authenticate";
            Session session = connection.authenticate(new AuthenticationContext(user,
                    secret.optString("password", "").toCharArray(), secret.optString("domain", "")));
            stage = "connect share";
            DiskShare disk = (DiskShare) session.connectShare(share);
            return new Conn(client, disk);
        } catch (Exception e) {
            if (client != null) {
                try {
                    client.close();
                } catch (Exception ignored) {
                }
            }
            throw map(stage, e);
        }
    }

    private DiskShare disk(UploadJob job) throws DestError {
        Conn c = transfers.get(job.itemId);
        if (c == null) {
            c = open();
            transfers.put(job.itemId, c);
        }
        return c.disk;
    }

    @Override public void release(UploadJob job) {
        Conn c = transfers.remove(job.itemId);
        if (c != null) c.close();
    }

    private static DestError map(Exception e) {
        return map("file operation", e);
    }

    static DestError map(String stage, Exception e) {
        if (e instanceof DestError) return (DestError) e;
        String prefix = "SMB " + stage + " failed: ";
        if (e instanceof IllegalArgumentException || e instanceof ClassCastException) {
            return new DestError(DestError.Kind.PERMANENT, prefix + "Invalid SMB share or path");
        }
        // SMBJ can wrap a protocol or transport failure. Never copy exception messages.
        Throwable cause = e;
        StringBuilder types = new StringBuilder();
        for (int depth = 0; cause != null && depth < 8; depth++, cause = cause.getCause()) {
            if (cause instanceof SMBApiException) {
                NtStatus status = ((SMBApiException) cause).getStatus();
                String message = prefix + status;
                switch (status) {
                    case STATUS_LOGON_FAILURE:
                    case STATUS_PASSWORD_EXPIRED:
                    case STATUS_ACCOUNT_DISABLED:
                        return new DestError(DestError.Kind.AUTH_EXPIRED, message);
                    case STATUS_DISK_FULL:
                        return new DestError(DestError.Kind.QUOTA_FULL, message);
                    case STATUS_ACCESS_DENIED:
                    case STATUS_BAD_NETWORK_NAME:
                    case STATUS_OBJECT_NAME_INVALID:
                        return new DestError(DestError.Kind.PERMANENT, message);
                    default:
                        return new DestError(DestError.Kind.NETWORK, message);
                }
            }
            if (depth > 0) types.append(" -> ");
            types.append(cause.getClass().getSimpleName());
        }
        return new DestError(DestError.Kind.NETWORK, prefix + types);
    }

    private static long size(DiskShare disk, String name) {
        return disk.fileExists(name) ? disk.getFileInformation(name).getStandardInformation().getEndOfFile() : -1;
    }

    private static void mkdirs(DiskShare disk, String dir) {
        String cur = "";
        for (String part : dir.split("\\\\")) {
            if (part.isEmpty()) continue;
            cur = cur.isEmpty() ? part : cur + "\\" + part;
            if (!disk.folderExists(cur)) {
                try {
                    disk.mkdir(cur);
                } catch (SMBApiException e) {
                    if (!disk.folderExists(cur)) throw e;
                }
            }
        }
    }

    private static File file(DiskShare disk, String name, AccessMask access, SMB2CreateDisposition disposition) {
        return disk.openFile(name, EnumSet.of(access), EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                SMB2ShareAccess.ALL, disposition, EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE));
    }

    private String temp(UploadJob job) {
        return path(job.remotePath + "." + UUID.fromString(job.state.optString("smbPart")) + ".odpart");
    }

    @Override public Caps caps() {
        return new Caps("size", true, true, false, true);
    }

    @Override public void begin(UploadJob job) throws DestError {
        try {
            DiskShare disk = disk(job);
            String target = path(job.remotePath);
            int sep = target.lastIndexOf('\\');
            if (sep >= 0) mkdirs(disk, target.substring(0, sep));
            if (!job.state.has("smbPart")) {
                job.state.put("smbPart", UUID.randomUUID().toString());
                job.saveState(0);
            }
            String part = temp(job);
            if (!job.state.optBoolean("committing") && !disk.fileExists(part)) {
                try (File f = file(disk, part, AccessMask.GENERIC_WRITE, SMB2CreateDisposition.FILE_CREATE)) {
                    // Also creates a temporary file for a zero-length object.
                }
            }
        } catch (Exception e) {
            throw map(e);
        }
    }

    @Override public long confirmed(UploadJob job) throws DestError {
        try {
            DiskShare disk = disk(job);
            long bytes = size(disk, temp(job));
            if (bytes < 0 && job.state.optBoolean("committing")
                    && size(disk, path(job.remotePath)) == job.length) return job.length;
            if (bytes < 0 || bytes > job.length) {
                throw new DestError(DestError.Kind.SESSION_GONE, "SMB temporary file missing or oversized");
            }
            return bytes;
        } catch (Exception e) {
            throw map(e);
        }
    }

    @Override public int chunkSize(UploadJob job, long offset, int suggested) {
        return suggested;
    }

    @Override public long put(UploadJob job, long offset, int len) throws DestError {
        try {
            DiskShare disk = disk(job);
            String part = temp(job);
            long remote = size(disk, part);
            if (remote < 0 || remote > job.length) {
                throw new DestError(DestError.Kind.SESSION_GONE, "SMB temporary file missing or oversized");
            }
            if (remote != offset) return remote;
            try (File f = file(disk, part, AccessMask.GENERIC_WRITE, SMB2CreateDisposition.FILE_OPEN)) {
                job.copyChunk(offset, len, new OutputStream() {
                    private long position = offset;

                    @Override public void write(int b) throws IOException {
                        write(new byte[]{(byte) b}, 0, 1);
                    }

                    @Override public void write(byte[] bytes, int start, int count) throws IOException {
                        long written = f.write(bytes, position, start, count);
                        if (written != count) throw new IOException("Short SMB write");
                        position += written;
                    }
                });
            }
            return offset + len;
        } catch (Exception e) {
            if (job.cancelled()) throw DestError.aborted();
            throw map(e);
        }
    }

    @Override public RemoteRef finish(UploadJob job) throws DestError {
        try {
            DiskShare disk = disk(job);
            String part = temp(job);
            String target = path(job.remotePath);
            long bytes = size(disk, part);
            if (bytes < 0 && job.state.optBoolean("committing") && size(disk, target) == job.length) {
                return new RemoteRef(job.remotePath, job.length, null, null, null);
            }
            if (bytes != job.length) throw new DestError(DestError.Kind.SESSION_GONE, "SMB size mismatch");
            job.state.put("committing", true);
            job.saveState(job.length);
            try (File f = file(disk, part, AccessMask.DELETE, SMB2CreateDisposition.FILE_OPEN)) {
                f.rename(target, true);
            }
            return new RemoteRef(job.remotePath, size(disk, target), null, null, null);
        } catch (Exception e) {
            throw map(e);
        }
    }

    @Override public void abandon(UploadJob job) {
        if (!job.state.has("smbPart")) return;
        try (Conn c = open()) {
            c.disk.rm(temp(job));
        } catch (Exception ignored) {
        }
    }

    @Override public void delete(String remoteRef) throws DestError {
        try (Conn c = open()) {
            // Already gone (removed on the share) counts as deleted, or retention would stall on it.
            String target = path(remoteRef);
            if (c.disk.fileExists(target)) c.disk.rm(target);
        } catch (Exception e) {
            throw map(e);
        }
    }

    static AutoCloseable probeCleanup(Runnable delete) {
        return () -> {
            try {
                delete.run();
            } catch (Exception e) {
                throw map("delete test file", e);
            }
        };
    }

    @Override public JSONObject test() throws DestError {
        long start = System.currentTimeMillis();
        String stage = "create test directory";
        try (Conn c = open()) {
            String dir = path("OverDrive");
            mkdirs(c.disk, dir);
            String probe = dir + "\\.overdrive-probe-" + UUID.randomUUID();
            stage = "create test file";
            File probeFile = file(c.disk, probe, AccessMask.GENERIC_WRITE, SMB2CreateDisposition.FILE_CREATE);
            // Close the file before deleting it; cleanup must not replace a write/close failure.
            try (AutoCloseable cleanup = probeCleanup(() -> c.disk.rm(probe));
                 File f = probeFile) {
                stage = "write test file";
                byte[] bytes = "OverDrive SafeKeep test".getBytes(StandardCharsets.UTF_8);
                if (f.write(bytes, 0) != bytes.length) throw new IOException("Short SMB probe write");
                stage = "close test file";
            }
            stage = "report test result";
            return new JSONObject().put("latencyMs", System.currentTimeMillis() - start);
        } catch (Exception e) {
            throw map(stage, e);
        }
    }

    @Override public Quota quota() throws DestError {
        try (Conn c = open()) {
            ShareInfo info = c.disk.getShareInformation();
            long total = info.getTotalSpace();
            return total > 0 ? new Quota(Math.max(0, total - info.getCallerFreeSpace()), total) : null;
        } catch (Exception e) {
            throw map(e);
        }
    }

    @Override public String shareLink(String remoteRef, boolean anyone) {
        return null;
    }

    @Override public List<RemoteEntry> list(String dirPath) throws DestError {
        try (Conn c = open()) {
            List<RemoteEntry> result = new ArrayList<>();
            String dir = path(dirPath);
            if (!dir.isEmpty() && !c.disk.folderExists(dir)) return result;
            String prefix = dirPath.replaceAll("/+$", "");
            for (FileIdBothDirectoryInformation entry : c.disk.list(dir)) {
                String name = entry.getFileName();
                if (".".equals(name) || "..".equals(name) || name.endsWith(".odpart")) continue;
                boolean folder = (entry.getFileAttributes() & FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue()) != 0;
                result.add(new RemoteEntry(name, (prefix.isEmpty() ? "" : prefix + "/") + name,
                        entry.getEndOfFile(), folder));
            }
            return result;
        } catch (Exception e) {
            throw map(e);
        }
    }

    @Override public byte[] download(String remoteRef, long maxBytes) throws DestError {
        try (Conn c = open();
             File f = file(c.disk, path(remoteRef), AccessMask.GENERIC_READ, SMB2CreateDisposition.FILE_OPEN);
             InputStream in = f.getInputStream();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                if ((long) out.size() + n > maxBytes) {
                    throw new DestError(DestError.Kind.PERMANENT, "SMB file too large to restore");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (Exception e) {
            throw map(e);
        }
    }
}
