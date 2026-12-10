package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;

import java.io.File;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The peer UID comes from the one live row whose local end is the peer and whose remote end is
 * the listener, in either table; anything else is UNKNOWN, so callers needing a UID fail closed.
 */
public class PeerUidTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static final String TCP6_HEADER = "  sl  local_address                         remote_address"
            + "                        st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n";
    private static final String TCP_HEADER = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when"
            + " retrnsmt   uid  timeout inode\n";
    private static final String MAPPED_LOOPBACK = "0000000000000000FFFF00000100007F";
    private static final String V6_LOOPBACK = "00000000000000000000000001000000";
    private static final String V4_LOOPBACK = "0100007F";

    private static String row(int slot, String local, int localPort, String remote, int remotePort,
                              String state, int uid, long inode) {
        return String.format("%4d: %s:%04X %s:%04X %s 00000000:00000000 00:00000000 00000000 %5d        0 %d 1"
                + " 0000000000000000 20 4 30 10 -1\n", slot, local, localPort, remote, remotePort, state, uid, inode);
    }

    private String table(String name, String content) throws Exception {
        File f = temp.newFile(name);
        Files.write(f.toPath(), content.getBytes(StandardCharsets.US_ASCII));
        return f.getPath();
    }

    @After public void restore() {
        PeerUid.setTablesForTest((String[]) null);
    }

    private static InetAddress v4() throws Exception {
        return InetAddress.getByName("127.0.0.1");
    }

    @Test public void aJavaClientIsFoundInTcp6AsItsMappedAddress() throws Exception {
        String tcp6 = TCP6_HEADER
                + row(0, "00000000000000000000000000000000", 8080, "00000000000000000000000000000000", 0, "0A", 2000, 9001)
                // The listener's accepted socket: local 8080, remote the client's port, owned by the daemon.
                + row(1, MAPPED_LOOPBACK, 8080, MAPPED_LOOPBACK, 50123, "01", 2000, 9002)
                // The client's socket: local its port, remote 8080, owned by the app.
                + row(2, MAPPED_LOOPBACK, 50123, MAPPED_LOOPBACK, 8080, "01", 10116, 9003)
                + row(3, MAPPED_LOOPBACK, 50124, MAPPED_LOOPBACK, 8080, "01", 10117, 9004);
        PeerUid.setTablesForTest(table("tcp6", tcp6), table("tcp", TCP_HEADER));
        assertEquals(10116, PeerUid.lookup(v4(), 50123, v4(), 8080));
        assertEquals(10117, PeerUid.lookup(v4(), 50124, v4(), 8080));
        assertEquals(PeerUid.UNKNOWN, PeerUid.lookup(v4(), 50125, v4(), 8080));
        // Each end is its own row: asked the other way round, the listener's accepted socket answers.
        assertEquals(2000, PeerUid.lookup(v4(), 8080, v4(), 50123));
    }

    @Test public void aNativeClientIsFoundInTcpAndAnIpv6OneAsLoopback() throws Exception {
        String tcp = TCP_HEADER + row(0, V4_LOOPBACK, 41000, V4_LOOPBACK, 19877, "01", 2000, 7001);
        String tcp6 = TCP6_HEADER + row(0, V6_LOOPBACK, 42000, V6_LOOPBACK, 8080, "01", 10200, 7002);
        PeerUid.setTablesForTest(table("tcp6", tcp6), table("tcp", tcp));
        assertEquals(2000, PeerUid.lookup(v4(), 41000, v4(), 19877));
        InetAddress v6 = InetAddress.getByName("::1");
        assertEquals(10200, PeerUid.lookup(v6, 42000, v6, 8080));
        // Another address with the same ports is not the peer.
        assertEquals(PeerUid.UNKNOWN, PeerUid.lookup(InetAddress.getByName("127.0.0.2"), 41000, v4(), 19877));
    }

    @Test public void closedAndTimeWaitRowsCarryNoOwnerAndDisagreementFailsClosed() throws Exception {
        String tcp = TCP_HEADER
                // TIME_WAIT and orphaned rows print inode 0 and uid 0.
                + row(0, V4_LOOPBACK, 43000, V4_LOOPBACK, 8080, "06", 0, 0)
                + row(1, V4_LOOPBACK, 43001, V4_LOOPBACK, 8080, "05", 0, 0)
                + row(2, V4_LOOPBACK, 43002, V4_LOOPBACK, 8080, "01", 10116, 7101)
                + row(3, V4_LOOPBACK, 43002, V4_LOOPBACK, 8080, "01", 10999, 7102);
        PeerUid.setTablesForTest(table("tcp", tcp));
        assertEquals(PeerUid.UNKNOWN, PeerUid.lookup(v4(), 43000, v4(), 8080));
        assertEquals(PeerUid.UNKNOWN, PeerUid.lookup(v4(), 43001, v4(), 8080));
        assertEquals(PeerUid.UNKNOWN, PeerUid.lookup(v4(), 43002, v4(), 8080));
    }

    @Test public void unreadableTablesAndBadInputFailClosed() throws Exception {
        PeerUid.setTablesForTest(new File(temp.getRoot(), "missing6").getPath(), new File(temp.getRoot(), "missing").getPath());
        assertEquals(PeerUid.UNKNOWN, PeerUid.lookup(v4(), 50123, v4(), 8080));
        assertEquals(PeerUid.UNKNOWN, PeerUid.of(null));
        assertEquals(PeerUid.UNKNOWN, PeerUid.lookup(null, 50123, v4(), 8080));
        assertEquals(PeerUid.UNKNOWN, PeerUid.lookup(v4(), 0, v4(), 8080));
        String garbage = "not a table\n0: zz:zz yy:yy 01 x x x 10116 0 5\n" + TCP_HEADER
                + "   0: 0100007F:C3A2 0100007F:1F90 01 00000000:00000000 00:00000000 00000000 abc 0 1\n";
        PeerUid.setTablesForTest(table("garbage", garbage));
        assertEquals(PeerUid.UNKNOWN, PeerUid.lookup(v4(), 0xC3A2, v4(), 8080));
    }

    @Test public void aLargeTableIsReadWhole() throws Exception {
        StringBuilder tcp6 = new StringBuilder(TCP6_HEADER);
        for (int i = 0; i < 3000; i++) tcp6.append(row(i, MAPPED_LOOPBACK, 20000 + i, MAPPED_LOOPBACK, 443, "01", 10050, 100 + i));
        tcp6.append(row(3000, MAPPED_LOOPBACK, 60001, MAPPED_LOOPBACK, 8080, "01", 10116, 99999));
        PeerUid.setTablesForTest(table("tcp6", tcp6.toString()));
        assertEquals(10116, PeerUid.lookup(v4(), 60001, v4(), 8080));
    }
}
