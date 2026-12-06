package com.overdrive.app.server;

import java.io.FileInputStream;
import java.net.InetAddress;
import java.net.Socket;

/**
 * The Linux UID that owns the other end of a TCP connection on this device, read from the kernel's
 * socket tables ({@code /proc/net/tcp6}, {@code /proc/net/tcp}): the live row whose local end is the
 * peer's address and port and whose remote end is this socket's. A loopback client's row carries the
 * UID of the process that opened it, which is how a listener tells OverDrive's apps from other apps,
 * the shell and tunnel helpers. {@link #UNKNOWN} when the tables cannot be read, no live row matches
 * (the peer already closed, or it is not on this device), or rows disagree: callers that need a known
 * UID refuse then.
 *
 * <p>Rows are parsed in place from a reused per-thread buffer, so a lookup allocates almost nothing.
 * Addresses are printed in the CPU's byte order per 32-bit word; Android devices are little-endian.
 */
public final class PeerUid {

    public static final int UNKNOWN = -1;
    /** Tables larger than this are not read (a lookup then fails closed). */
    static final int MAX_TABLE_BYTES = 4 * 1024 * 1024;

    private static final String[] TABLES = {"/proc/net/tcp6", "/proc/net/tcp"};
    private static volatile String[] tablesForTest;
    private static final ThreadLocal<byte[]> BUFFER = ThreadLocal.withInitial(() -> new byte[64 * 1024]);

    private PeerUid() {}

    /** The UID owning the far end of {@code socket}, or {@link #UNKNOWN}. Never throws. */
    public static int of(Socket socket) {
        try {
            if (socket == null) return UNKNOWN;
            return lookup(socket.getInetAddress(), socket.getPort(), socket.getLocalAddress(), socket.getLocalPort());
        } catch (Throwable t) {
            return UNKNOWN;
        }
    }

    /** The UID owning the socket at {@code peer:peerPort} connected to {@code local:localPort}. */
    static int lookup(InetAddress peer, int peerPort, InetAddress local, int localPort) {
        if (peer == null || local == null || peerPort <= 0 || peerPort > 65535 || localPort <= 0 || localPort > 65535) {
            return UNKNOWN;
        }
        byte[] peerAddress = canonical(peer.getAddress());
        byte[] localAddress = canonical(local.getAddress());
        String[] tables = tablesForTest != null ? tablesForTest : TABLES;
        int uid = UNKNOWN;
        for (String table : tables) {
            byte[] buffer = BUFFER.get();
            int length;
            while ((length = read(table, buffer)) == GROW) {
                buffer = new byte[Math.min(buffer.length * 4, MAX_TABLE_BYTES)];
                BUFFER.set(buffer);
            }
            if (length < 0) continue;
            int found = find(buffer, length, peerAddress, peerPort, localAddress, localPort);
            if (found == AMBIGUOUS) return UNKNOWN;
            if (found == UNKNOWN) continue;
            if (uid != UNKNOWN && uid != found) return UNKNOWN;
            uid = found;
        }
        return uid;
    }

    /** Tests: the tables to read instead of the kernel's; null restores them. */
    static void setTablesForTest(String... paths) {
        tablesForTest = paths;
    }

    private static final int GROW = -2;
    static final int AMBIGUOUS = -3;

    /**
     * Reads {@code path} into {@code buffer}: its length; {@link #GROW} when it did not fit and a bigger
     * buffer may; -1 when it cannot be read or is over {@link #MAX_TABLE_BYTES}.
     */
    private static int read(String path, byte[] buffer) {
        try (FileInputStream in = new FileInputStream(path)) {
            int n = 0;
            while (n < buffer.length) {
                int r = in.read(buffer, n, buffer.length - n);
                if (r < 0) return n;
                n += r;
            }
            if (in.read() < 0) return n;
            return buffer.length < MAX_TABLE_BYTES ? GROW : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** One connection's peer UID, looked up the first time it is asked for. */
    public static final class Memo implements java.util.function.IntSupplier {
        private final Socket socket;
        private boolean looked;
        private int uid = UNKNOWN;

        public Memo(Socket socket) {
            this.socket = socket;
        }

        @Override
        public synchronized int getAsInt() {
            if (!looked) {
                uid = of(socket);
                looked = true;
            }
            return uid;
        }
    }

    /**
     * The UID of the one live row in {@code table[0, length)} whose local end is {@code peer:peerPort}
     * and whose remote end is {@code local:localPort}: {@link #UNKNOWN} with none, {@link #AMBIGUOUS}
     * when live rows disagree. A row with inode 0 (TIME_WAIT, or orphaned after its owner closed it)
     * is not live: its UID column is the kernel's, not the caller's.
     */
    static int find(byte[] table, int length, byte[] peer, int peerPort, byte[] local, int localPort) {
        int uid = UNKNOWN;
        int i = 0;
        while (i < length) {
            int end = i;
            while (end < length && table[end] != '\n') end++;
            int found = row(table, i, end, peer, peerPort, local, localPort);
            if (found >= 0) {
                if (uid != UNKNOWN && uid != found) return AMBIGUOUS;
                uid = found;
            }
            i = end + 1;
        }
        return uid;
    }

    /** The UID of the row [from, to) when it is the peer's live row, else -1. */
    private static int row(byte[] t, int from, int to, byte[] peer, int peerPort, byte[] local, int localPort) {
        int[] field = FIELDS.get();
        int count = 0;
        int i = from;
        while (i < to && count < field.length / 2) {
            while (i < to && t[i] == ' ') i++;
            if (i >= to) break;
            int start = i;
            while (i < to && t[i] != ' ') i++;
            field[2 * count] = start;
            field[2 * count + 1] = i;
            count++;
        }
        // sl, local, remote, st, tx:rx, tr:when, retrnsmt, uid, timeout, inode
        if (count < 10) return -1;
        if (t[field[1] - 1] != ':') return -1; // the "sl:" slot number; the header line has none
        int localEnd = endpoint(t, field[2], field[3], peer, peerPort);
        if (localEnd < 0) return -1;
        int remoteEnd = endpoint(t, field[4], field[5], local, localPort);
        if (remoteEnd < 0) return -1;
        long inode = decimal(t, field[18], field[19]);
        if (inode <= 0) return -1;
        long uid = decimal(t, field[14], field[15]);
        return uid >= 0 && uid <= Integer.MAX_VALUE ? (int) uid : -1;
    }

    /** 0 when "HEX:PORT" at [from, to) is {@code address:port}, else -1. */
    private static int endpoint(byte[] t, int from, int to, byte[] address, int port) {
        int colon = -1;
        for (int i = from; i < to; i++) {
            if (t[i] == ':') { colon = i; break; }
        }
        if (colon < 0 || to - colon - 1 != 4) return -1;
        long p = hex(t, colon + 1, to);
        if (p != port) return -1;
        int hexDigits = colon - from;
        if (hexDigits != 8 && hexDigits != 32) return -1;
        byte[] row = ADDRESS.get();
        int bytes = hexDigits / 2;
        // Each 8-digit word is a little-endian u32: its bytes in memory order are its digits reversed.
        for (int w = 0; w < bytes / 4; w++) {
            long word = hex(t, from + w * 8, from + w * 8 + 8);
            if (word < 0) return -1;
            row[w * 4] = (byte) word;
            row[w * 4 + 1] = (byte) (word >>> 8);
            row[w * 4 + 2] = (byte) (word >>> 16);
            row[w * 4 + 3] = (byte) (word >>> 24);
        }
        return sameAddress(row, bytes, address) ? 0 : -1;
    }

    /** Whether {@code row[0, n)} (4 or 16 bytes) is {@code address} (4 or 16 canonical bytes). */
    static boolean sameAddress(byte[] row, int n, byte[] address) {
        int offset = 0;
        if (n == 16 && isMapped(row)) {
            offset = 12;
            n = 4;
        }
        if (n != address.length) return false;
        for (int k = 0; k < n; k++) {
            if (row[offset + k] != address[k]) return false;
        }
        return true;
    }

    /** IPv4-mapped IPv6 addresses as their 4 IPv4 bytes; anything else unchanged. */
    static byte[] canonical(byte[] address) {
        if (address != null && address.length == 16 && isMapped(address)) {
            return new byte[]{address[12], address[13], address[14], address[15]};
        }
        return address;
    }

    private static boolean isMapped(byte[] a) {
        for (int k = 0; k < 10; k++) {
            if (a[k] != 0) return false;
        }
        return a[10] == (byte) 0xff && a[11] == (byte) 0xff;
    }

    private static long hex(byte[] t, int from, int to) {
        long v = 0;
        for (int i = from; i < to; i++) {
            int c = t[i];
            int d;
            if (c >= '0' && c <= '9') d = c - '0';
            else if (c >= 'A' && c <= 'F') d = c - 'A' + 10;
            else if (c >= 'a' && c <= 'f') d = c - 'a' + 10;
            else return -1;
            v = (v << 4) | d;
        }
        return v;
    }

    private static long decimal(byte[] t, int from, int to) {
        if (to <= from || to - from > 12) return -1;
        long v = 0;
        for (int i = from; i < to; i++) {
            int c = t[i];
            if (c < '0' || c > '9') return -1;
            v = v * 10 + (c - '0');
        }
        return v;
    }

    private static final ThreadLocal<int[]> FIELDS = ThreadLocal.withInitial(() -> new int[20]);
    private static final ThreadLocal<byte[]> ADDRESS = ThreadLocal.withInitial(() -> new byte[16]);
}
