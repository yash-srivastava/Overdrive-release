package com.overdrive.app.telenav;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

/** Who may reach the destination card and the Telenav bridge on 127.0.0.1:19882, and with what. */
public class DeferredNavIpcGateTest {

    private static final int ME = 10123;            // this app, user 0
    private static final int LAUNCHER_UID = 10200;
    private static final int OTHER_APP = 10300;
    private static final long NOW = 1_000_000L;

    /** A package service with the launcher installed as LAUNCHER_UID, signed like this app when {@code signed}. */
    private static final class FakePackages implements NavIpcGate.Packages {
        final boolean signed;
        int asked;

        FakePackages(boolean signed) {
            this.signed = signed;
        }

        @Override
        public String[] packagesFor(int uid) {
            asked++;
            if (uid == LAUNCHER_UID) return new String[] {"com.overdrive.launcher"};
            if (uid == OTHER_APP) return new String[] {"com.example.squatter"};
            return null;
        }

        @Override
        public boolean signedLikeThisApp(int uid) {
            return signed;
        }
    }

    /** Accepts exactly the token "signed:" + subject, like a token the daemon signed for that request. */
    private static final NavIpcGate.Tokens TOKENS = (subject, token) -> ("signed:" + subject).equals(token);

    private static String signed(String request) {
        return NavIpcGate.wrap(request, "signed:" + NavIpcGate.subjectFor(request));
    }

    @Before
    @After
    public void reset() {
        NavIpcGate.resetForTest();
    }

    @Test
    public void thisAppAndTheLauncherAreKnownByUid() throws Exception {
        FakePackages pm = new FakePackages(true);
        assertEquals(NavIpcGate.Caller.OWN, NavIpcGate.callerOf(ME, ME, pm, NOW));
        assertEquals(NavIpcGate.Caller.OWN, NavIpcGate.callerOf(1_010_123, ME, pm, NOW)); // user 10
        assertEquals(0, pm.asked);
        assertEquals(NavIpcGate.Caller.OWN, NavIpcGate.callerOf(LAUNCHER_UID, ME, pm, NOW));
        NavIpcGate.resetForTest();
        assertEquals(NavIpcGate.Caller.REFUSED,
                NavIpcGate.callerOf(LAUNCHER_UID, ME, new FakePackages(false), NOW));
    }

    @Test
    public void theShellUidAndAnUnreadableOneNeedTheToken() throws Exception {
        FakePackages pm = new FakePackages(true);
        // The shell UID is the daemon, but also adb shell and tunnel helpers.
        assertEquals(NavIpcGate.Caller.TOKEN, NavIpcGate.callerOf(2000, ME, pm, NOW));
        // Socket tables unreadable: nobody is locked out, everybody needs the token.
        assertEquals(NavIpcGate.Caller.TOKEN, NavIpcGate.callerOf(-1, ME, pm, NOW));
        // Some head units run the daemon as root or system: still only with the token.
        assertEquals(NavIpcGate.Caller.TOKEN, NavIpcGate.callerOf(0, ME, pm, NOW));
        assertEquals(NavIpcGate.Caller.TOKEN, NavIpcGate.callerOf(1000, ME, pm, NOW));
        assertNull(NavIpcGate.requestOf(NavIpcGate.Caller.TOKEN, "{\"op\":\"stopNav\"}", TOKENS));
        assertEquals(0, pm.asked);
    }

    @Test
    public void everyOtherUidIsRefused() throws Exception {
        FakePackages pm = new FakePackages(true);
        assertEquals(NavIpcGate.Caller.REFUSED, NavIpcGate.callerOf(1041, ME, pm, NOW));    // audioserver
        assertEquals(NavIpcGate.Caller.REFUSED, NavIpcGate.callerOf(9999, ME, pm, NOW));
        assertEquals(NavIpcGate.Caller.REFUSED, NavIpcGate.callerOf(OTHER_APP, ME, pm, NOW));
        assertEquals(NavIpcGate.Caller.REFUSED, NavIpcGate.callerOf(99_001, ME, pm, NOW));  // isolated
        assertEquals(NavIpcGate.Caller.REFUSED, NavIpcGate.callerOf(10_555, ME, null, NOW));
        NavIpcGate.Packages broken = new NavIpcGate.Packages() {
            @Override
            public String[] packagesFor(int uid) {
                throw new SecurityException("not allowed");
            }

            @Override
            public boolean signedLikeThisApp(int uid) {
                return true;
            }
        };
        assertEquals(NavIpcGate.Caller.REFUSED, NavIpcGate.callerOf(LAUNCHER_UID, ME, broken, NOW));
    }

    @Test
    public void launcherVerdictsAreCachedForAMinute() throws Exception {
        FakePackages pm = new FakePackages(true);
        NavIpcGate.callerOf(LAUNCHER_UID, ME, pm, NOW);
        NavIpcGate.callerOf(LAUNCHER_UID, ME, pm, NOW + 59_000L);
        assertEquals(1, pm.asked);
        NavIpcGate.callerOf(LAUNCHER_UID, ME, pm, NOW + 61_000L);
        assertEquals(2, pm.asked);
        // A refusal is cached too: a refused app's connections don't each cost two binder calls.
        NavIpcGate.callerOf(OTHER_APP, ME, pm, NOW);
        NavIpcGate.callerOf(OTHER_APP, ME, pm, NOW + 1_000L);
        assertEquals(3, pm.asked);
    }

    @Test
    public void ownAppRequestsNeedNoToken() throws Exception {
        String request = "{\"op\":\"navState\"}";
        assertEquals("navState",
                NavIpcGate.requestOf(NavIpcGate.Caller.OWN, request, TOKENS).getString("op"));
        assertEquals("navState",
                NavIpcGate.requestOf(NavIpcGate.Caller.OWN, signed(request), TOKENS).getString("op"));
        assertEquals(0, NavIpcGate.requestOf(NavIpcGate.Caller.OWN, "", TOKENS).length());
        assertEquals(0, NavIpcGate.requestOf(NavIpcGate.Caller.OWN, null, null).length());
    }

    @Test
    public void tokenCallersNeedATokenForThatExactRequest() throws Exception {
        String show = "{\"op\":\"showNavPrompt\",\"lat\":1.5,\"lng\":2.5}";
        JSONObject ok = NavIpcGate.requestOf(NavIpcGate.Caller.TOKEN, signed(show), TOKENS);
        assertNotNull(ok);
        assertEquals("showNavPrompt", ok.getString("op"));
        // Plain, unsigned, signed for another request, or with nothing to check it against: refused.
        assertNull(NavIpcGate.requestOf(NavIpcGate.Caller.TOKEN, show, TOKENS));
        assertNull(NavIpcGate.requestOf(NavIpcGate.Caller.TOKEN,
                new JSONObject().put("body", show).toString(), TOKENS));
        String other = "{\"op\":\"navigate\",\"lat\":1.5,\"lng\":2.5}";
        assertNull(NavIpcGate.requestOf(NavIpcGate.Caller.TOKEN,
                NavIpcGate.wrap(other, "signed:" + NavIpcGate.subjectFor(show)), TOKENS));
        assertNull(NavIpcGate.requestOf(NavIpcGate.Caller.TOKEN, signed(show), null));
        assertNull(NavIpcGate.requestOf(NavIpcGate.Caller.TOKEN, signed(show), (s, t) -> {
            throw new IllegalStateException("no access code");
        }));
        assertNull(NavIpcGate.requestOf(NavIpcGate.Caller.TOKEN, "", TOKENS));
        assertNull(NavIpcGate.requestOf(NavIpcGate.Caller.REFUSED, signed(show), TOKENS));
        assertNull(NavIpcGate.requestOf(null, signed(show), TOKENS));
    }

    @Test
    public void aSubjectIsBoundToTheRequestText() {
        String a = NavIpcGate.subjectFor("{\"op\":\"stopNav\"}");
        assertTrue(a.startsWith(NavIpcGate.TOKEN_PREFIX));
        assertEquals(NavIpcGate.TOKEN_PREFIX.length() + 43, a.length()); // base64url SHA-256, no padding
        assertFalse(a.contains("="));
        assertEquals(a, NavIpcGate.subjectFor("{\"op\":\"stopNav\"}"));
        assertNotEquals(a, NavIpcGate.subjectFor("{\"op\":\"stopNav\" }"));
        assertEquals(NavIpcGate.subjectFor(""), NavIpcGate.subjectFor(null));
    }

    @Test
    public void theDaemonSendsOnlyToOverDrivesListener() {
        // Port 19882 is 4DAA. A LISTEN row (st 0A), a connection on the same port, another listener.
        String tcp = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n"
                + "   0: 0100007F:4DAA 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10123        0 51234 1 0\n"
                + "   1: 0100007F:4DAA 0100007F:9C40 01 00000000:00000000 00:00000000 00000000  2000        0 51240 1 0\n"
                + "   2: 0100007F:1F90 00000000:0000 0A 00000000:00000000 00:00000000 00000000  2000        0 40000 1 0\n"
                + "garbage\n";
        assertEquals(Collections.singletonList(10123), NavIpcGate.listenUids(tcp, 19882));
        String tcp6 = "  sl  local_address                         remote_address                        st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n"
                + "   0: 0000000000000000FFFF00000100007F:4DAA 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000 10300        0 61234 1 0\n";
        assertEquals(Arrays.asList(10300), NavIpcGate.listenUids(tcp6, 19882));
        assertTrue(NavIpcGate.listenUids(tcp, 19883).isEmpty());
        assertTrue(NavIpcGate.listenUids(null, 19882).isEmpty());
        assertTrue(NavIpcGate.listenUids("", 19882).isEmpty());
    }

    @Test
    public void onlyListenersAConnectTo127001ReachesCount() {
        String header = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n";
        String rest = " 00000000:0000 0A 00000000:00000000 00:00000000 00000000 ";
        // 0.0.0.0 counts; 127.0.0.2 does not (another app there must not make the daemon refuse).
        String tcp = header
                + "   0: 0200007F:4DAA" + rest + "10300        0 51234 1 0\n"
                + "   1: 00000000:4DAA" + rest + "10123        0 51235 1 0\n";
        assertEquals(Collections.singletonList(10123), NavIpcGate.listenUids(tcp, 19882));
        String rest6 = " 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000 ";
        // ::ffff:127.0.0.1 counts (lower-case hex too). ::1 does not, nor [::]: an IPv6-only listener
        // there sits beside ours and never gets a connect to 127.0.0.1.
        String tcp6 = header
                + "   0: 00000000000000000000000001000000:4DAA" + rest6 + "10300        0 61230 1 0\n"
                + "   1: 00000000000000000000000000000000:4DAA" + rest6 + "10301        0 61231 1 0\n"
                + "   2: 0000000000000000ffff00000100007f:4DAA" + rest6 + "10124        0 61232 1 0\n";
        assertEquals(Collections.singletonList(10124), NavIpcGate.listenUids(tcp6, 19882));
    }

    @Test
    public void refusalsAreLoggedOnceAMinutePerKey() {
        assertTrue(NavIpcGate.logNow(OTHER_APP, NOW));
        assertFalse(NavIpcGate.logNow(OTHER_APP, NOW + 30_000L));
        assertTrue(NavIpcGate.logNow(OTHER_APP + 1, NOW + 30_000L));
        assertTrue(NavIpcGate.logNow(OTHER_APP, NOW + 60_000L));
    }
}
