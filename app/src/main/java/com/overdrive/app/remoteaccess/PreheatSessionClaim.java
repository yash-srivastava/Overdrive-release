package com.overdrive.app.remoteaccess;

import com.overdrive.app.util.ScratchRoot;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/** One decision owns both transport legs after reserving the OEM session durably. */
public final class PreheatSessionClaim {
    private long ownedSession;

    public synchronized boolean reserve(long session) {
        if (session <= 0) return false;
        if (ownedSession == session) return true;
        try {
            String boot = new String(Files.readAllBytes(Paths.get("/proc/sys/kernel/random/boot_id")),
                    StandardCharsets.US_ASCII).trim();
            if (!UUID.fromString(boot).toString().equals(boot)) return false;
            return reserve(ScratchRoot.file("preheat_unlock_session").toPath(), boot, session);
        } catch (IOException | RuntimeException unavailable) {
            return false;
        }
    }

    synchronized boolean reserve(Path ledger, String boot, long session) throws IOException {
        if (session <= 0) return false;
        if (ownedSession != 0) return ownedSession == session;
        if (!claimOnDisk(ledger, boot, session)) return false;
        ownedSession = session;
        return true;
    }

    // The JVM monitor covers threads. The stable lock inode covers overlapping daemon processes.
    private static synchronized boolean claimOnDisk(Path ledger, String boot, long session) throws IOException {
        Path lock = ledger.resolveSibling(ledger.getFileName() + ".lock");
        try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock held = channel.lock()) {
            try {
                String record = new String(Files.readAllBytes(ledger), StandardCharsets.US_ASCII);
                String[] parts = record.split(" ", -1);
                if (parts.length != 2 || !UUID.fromString(parts[0]).toString().equals(parts[0])) return false;
                long last = Long.parseLong(parts[1]);
                if (last <= 0 || boot.equals(parts[0]) && session <= last) return false;
            } catch (NoSuchFileException firstUse) {
                // All other read errors leave the session unavailable.
            } catch (IllegalArgumentException corrupt) {
                return false;
            }
            Path next = ledger.resolveSibling(ledger.getFileName() + ".next");
            try (FileOutputStream stream = new FileOutputStream(next.toFile())) {
                stream.write((boot + " " + session).getBytes(StandardCharsets.US_ASCII));
                stream.getFD().sync();
            }
            Files.move(next, ledger, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return true;
        }
    }
}
