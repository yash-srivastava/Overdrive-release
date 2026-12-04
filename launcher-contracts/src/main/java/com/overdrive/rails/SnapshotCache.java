package com.overdrive.rails;

import android.os.Build;
import android.os.Parcel;
import android.util.AtomicFile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * The client's last snapshot on disk, so a cold start paints the car's last known state at once. The body is the
 * snapshot's own parcel form; a header ties it to this format and to the OS build, whose Parcel encoding it relies on,
 * so a file from another build is ignored.
 */
final class SnapshotCache {
    private static final int MAGIC = 0x4F445253; // "ODRS"
    private static final int FORMAT = 1;
    private static final int MAX_BYTES = 64 * 1024;

    private SnapshotCache() {}

    /** Reads the cache into {@code into}; false (and {@code into} untouched or reset) when there is none usable. */
    static boolean load(File file, VehicleSnapshot into) {
        AtomicFile atomic = new AtomicFile(file);
        byte[] bytes;
        try (FileInputStream in = atomic.openRead()) {
            long length = file.length();
            if (length <= 16 || length > MAX_BYTES) return false;
            bytes = new byte[(int) length];
            int read = 0;
            while (read < bytes.length) {
                int n = in.read(bytes, read, bytes.length - read);
                if (n < 0) break;
                read += n;
            }
            if (read != bytes.length) return false;
        } catch (IOException | RuntimeException missing) {
            return false;
        }
        Parcel p = Parcel.obtain();
        try {
            p.unmarshall(bytes, 0, bytes.length);
            p.setDataPosition(0);
            if (p.readInt() != MAGIC || p.readInt() != FORMAT || p.readInt() != buildStamp()) return false;
            into.readGroups(p);
            into.changed = VehicleSnapshot.GROUPS_ALL;
            into.live = false;
            return true;
        } catch (RuntimeException corrupt) {
            into.reset();
            return false;
        } finally {
            p.recycle();
        }
    }

    /** Writes {@code from} (every group) atomically. */
    static void save(File file, VehicleSnapshot from) {
        Parcel p = Parcel.obtain();
        byte[] bytes;
        try {
            p.writeInt(MAGIC);
            p.writeInt(FORMAT);
            p.writeInt(buildStamp());
            from.writeGroups(p, VehicleSnapshot.GROUPS_ALL);
            bytes = p.marshall();
        } catch (RuntimeException failed) {
            return;
        } finally {
            p.recycle();
        }
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return;
        AtomicFile atomic = new AtomicFile(file);
        FileOutputStream out = null;
        try {
            out = atomic.startWrite();
            out.write(bytes);
            atomic.finishWrite(out);
        } catch (IOException | RuntimeException failed) {
            if (out != null) atomic.failWrite(out);
        }
    }

    private static int buildStamp() {
        String fp = Build.FINGERPRINT;
        return fp != null ? fp.hashCode() : 0;
    }
}
