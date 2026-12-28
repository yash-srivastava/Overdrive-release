package com.overdrive.app.telenav;

import android.util.Log;

import com.overdrive.app.auth.AuthManager;
import com.overdrive.app.server.OverDriveApps;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The camera daemon's side of 127.0.0.1:19882 ({@link TelenavIpcServer}): a request goes only to a port
 * whose listening socket belongs to OverDrive's own app (another app that took the port gets nothing),
 * and carries a short-lived token signed with the device secret, bound to that request
 * ({@link NavIpcGate}), because the app can't tell the daemon from adb shell by UID alone. Daemon side.
 */
public final class NavIpcClient {

    private static final String TAG = "NavIpc";
    private static final String[] TABLES = {"/proc/net/tcp6", "/proc/net/tcp"};
    private static final int CONNECT_TIMEOUT_MS = 2000;
    private static final int MAX_TABLE_BYTES = 4 * 1024 * 1024;

    private NavIpcClient() {}

    /** One request line to the app's listener and its one-line answer; null when unreachable, not OverDrive's, or silent. */
    public static String exchange(String request, int readTimeoutMs) {
        String refusal = listenerRefusal();
        if (refusal != null) {
            if (NavIpcGate.logNow(refusal.hashCode(), System.currentTimeMillis())) {
                Log.w(TAG, "not sending to 127.0.0.1:" + TelenavIpcServer.PORT + ": " + refusal);
            }
            return null;
        }
        String token = null;
        try {
            token = AuthManager.signThumbToken(NavIpcGate.subjectFor(request), NavIpcGate.TOKEN_TTL_SEC);
        } catch (Throwable unavailable) {
            // sent unsigned: the app refuses it from this UID, and says so in its log
        }
        String line = token != null ? NavIpcGate.wrap(request, token) : request;
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", TelenavIpcServer.PORT), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(readTimeoutMs);
            Writer out = new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8);
            out.write(line);
            out.write('\n');
            out.flush();
            return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                    .readLine();
        } catch (Exception e) {
            return null;
        } finally {
            try { socket.close(); } catch (Exception ignore) {}
        }
    }

    /** Null when the port's listening socket is OverDrive's main app's; otherwise why not. */
    static String listenerRefusal() {
        List<Integer> uids = new ArrayList<Integer>();
        boolean read = false;
        for (String table : TABLES) {
            String text = readTable(table);
            if (text == null) continue;
            read = true;
            uids.addAll(NavIpcGate.listenUids(text, TelenavIpcServer.PORT));
        }
        if (!read) return "the socket tables can't be read";
        if (uids.isEmpty()) return "nothing listens (is the OverDrive app running?)";
        for (int uid : uids) {
            if (!OverDriveApps.isMainApp(uid)) return "uid " + uid + " holds the port, not OverDrive's app";
        }
        return null;
    }

    private static String readTable(String path) {
        try (FileInputStream in = new FileInputStream(path)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream(16 * 1024);
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
                if (buf.size() > MAX_TABLE_BYTES) return null;
            }
            return new String(buf.toByteArray(), StandardCharsets.US_ASCII);
        } catch (Exception e) {
            return null;
        }
    }
}
