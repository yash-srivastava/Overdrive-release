package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.server.timeline.TimelineLedger;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/** The Events-mode count memo: served only while no write could have changed the count. */
public class RecordingsIndexEventCountMemoTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    private Connection real;
    private RecordingsIndex index;
    private Object previousInstance;
    private Path leaders, followers;
    private String c1, d0, d2;
    private int countsRun, freshRuns;
    private boolean failCounts, failOnlineUpdates;
    private String pairsVersion = "real";

    @Before
    public void setUp() throws Exception {
        Class.forName("org.h2.Driver");
        real = DriverManager.getConnection("jdbc:h2:mem:event_count_memo");
        Constructor<RecordingsIndex> make = RecordingsIndex.class.getDeclaredConstructor();
        make.setAccessible(true);
        index = make.newInstance();
        set(index, "connection", counting(real));
        set(index, "initialized", true);
        set(index, "everInitialized", true);
        call(index, "createSchema");
        // The orphan sweep reaches the index through the singleton.
        previousInstance = field("INSTANCE").get(null);
        set(null, "INSTANCE", index);
        leaders = temp.newFolder("leaders").toPath();
        followers = temp.newFolder("followers").toPath();
        clip(leaders, "cam_20261201_143200.mp4", 60);
        c1 = clip(leaders, "cam_20261201_143300.mp4", 60);
        clip(leaders, "event_20261201_142200.mp4", 30);
        d0 = clip(followers, "dvr_20261201_143206.mp4", 60);   // owned by c0
        clip(followers, "dvr_20261201_143306.mp4", 60);        // owned by c1
        clip(followers, "dvr_p_20261201_142203.mp4", 30);      // owned by e0
        d2 = clip(followers, "dvr_20261201_143000.mp4", 60);   // alone
    }

    @After
    public void tearDown() throws Exception {
        set(null, "INSTANCE", previousInstance);
        real.close();
    }

    @Test
    public void groupedCountsAreMemoizedAndVideosCountsAreNot() throws Exception {
        assertEquals(4, index.queryCount(grouped()));
        // A raw write skips invalidateQueryMemos(), so only a memoized count misses it.
        hide(d2);
        assertEquals(4, index.queryCount(grouped()));
        assertEquals(1, countsRun);
        assertEquals(6, index.queryCount(new RecordingsIndex.Filter()));
        assertEquals(6, index.queryCount(new RecordingsIndex.Filter()));
        assertEquals(3, countsRun);
        // Without recording_pairs a grouped filter runs as Videos: not memoized either.
        set(index, "pairsTableAvailable", false);
        assertEquals(6, index.queryCount(grouped()));
        assertEquals(6, index.queryCount(grouped()));
        assertEquals(5, countsRun);
    }

    @Test
    public void anUnreadablePairsVersionOnlyTurnsTheMemoOff() throws Exception {
        pairsVersion = "no row";
        assertExact(4);
        hide(d2);   // a raw write that only a memoized count would miss
        assertExact(3);
        pairsVersion = "error";
        sql("UPDATE recordings SET is_available = TRUE WHERE recording_id = '" + d2 + "'");
        assertExact(4);
        assertEquals(3, countsRun);
        assertTrue(((Map<?, ?>) field("cachedEventCounts").get(index)).isEmpty());
    }

    @Test
    public void everyRecordingsWriteThatCanChangeTheCountClearsIt() throws Exception {
        assertExact(4);
        clip(leaders, "cam_20261201_143400.mp4", 60);
        assertExact(5);
        // The reconcile removes missing files through removeById too.
        assertTrue(index.removeById(d2));
        assertExact(4);
        // The 360 volume goes offline: its followers show alone.
        roots(false, true);
        assertExact(3);
        roots(true, true);
        assertExact(4);
        int run = countsRun;
        roots(true, true);   // the hourly reconcile with nothing to change
        sql("MERGE INTO recordings_meta KEY(meta_key) VALUES ('memo_test', 'x')");
        assertExact(4);
        assertEquals(run, countsRun);
        // The 360 volume's offline UPDATE commits, then the other volume's online UPDATE fails.
        failOnlineUpdates = true;
        roots(false, true);
        failOnlineUpdates = false;
        assertExact(3);
    }

    @Test
    public void everyPairsWriteClearsItWhoeverTheWriter() throws Exception {
        assertExact(4);
        sql("UPDATE recording_timeline SET tl_start_ms = tl_start_ms + 600000,"
                + " tl_end_ms = tl_end_ms + 600000 WHERE recording_id = '" + d0 + "'");
        recompute(d0);   // d0 no longer overlaps c0
        assertExact(5);
        // A drop whose row delete then failed: c1 stays listed and its follower shows alone.
        TimelineLedger.onRowRemoving(real, c1);
        assertExact(6);
        // A writer outside RecordingPairs is caught as well.
        sql("MERGE INTO recording_pairs KEY(follower_id) VALUES ('" + d2 + "', '" + c1 + "', 0)");
        assertExact(5);
        int run = countsRun;
        sweepOrphans();   // nothing to delete: the memo survives
        assertExact(5);
        assertEquals(run, countsRun);
        sql("MERGE INTO recording_pairs KEY(follower_id) VALUES ('orphan', '" + c1 + "', 0)");
        sweepOrphans();
        assertExact(5);
    }

    @Test
    public void storeFaultsOpenAndCloseNeverServeAFailedOrStaleCount() throws Exception {
        failCounts = true;
        assertEquals(0, index.queryCount(grouped()));
        failCounts = false;
        assertExact(4);
        hide(d2);
        call(index, "createSchema");   // what init() and reopen() run on each new connection
        assertExact(3);
        index.close();
        assertEquals(0, index.queryCount(grouped()));
        assertTrue(((Map<?, ?>) field("cachedEventCounts").get(index)).isEmpty());
    }

    @Test
    public void memoKeepsTheEightMostRecentlyUsedCounts() throws Exception {
        for (long ms = 0; ms < 8; ms++) index.queryCount(since(ms));
        index.queryCount(since(0));
        index.queryCount(since(8));   // evicts since(1), the least recently used
        assertEquals(8, ((Map<?, ?>) field("cachedEventCounts").get(index)).size());
        hide(d2);
        assertEquals(4, index.queryCount(since(0)));
        assertEquals(4, index.queryCount(since(8)));
        assertEquals(3, index.queryCount(since(1)));
    }

    @Test
    public void randomWritesNeverLeaveAStaleCount() throws Exception {
        Random random = new Random(1656);
        RecordingsIndex.Filter normal = grouped(), dashcam = grouped(), sentry = grouped();
        normal.type = "normal";
        dashcam.types = Collections.singleton("oemDashcam");
        sentry.types = Collections.singleton("sentry");
        List<RecordingsIndex.Filter> filters =
                Arrays.asList(grouped(), normal, dashcam, sentry, since(tsOf(c1)));
        int calls = 0;
        for (int step = 0; step < 300; step++) {
            mutate(random);
            for (int i = random.nextInt(3); i >= 0; i--) {
                RecordingsIndex.Filter f = filters.get(random.nextInt(filters.size()));
                assertEquals("step " + step, fresh(f), index.queryCount(f));
                calls++;
            }
        }
        assertTrue(countsRun + " of " + calls, countsRun < calls);
    }

    // Real write paths; raw SQL only where the count's own invalidation must catch it.
    private void mutate(Random random) throws Exception {
        List<String> ids = ids();
        String id = ids.isEmpty() ? "none" : ids.get(random.nextInt(ids.size()));
        String other = ids.isEmpty() ? "none" : ids.get(random.nextInt(ids.size()));
        String minute = String.format(Locale.US, "14%02d", random.nextInt(20));
        switch (random.nextInt(10)) {
            case 0: clip(leaders, "cam_20261201_" + minute + "00.mp4", 60); break;
            case 1: clip(leaders, "event_20261201_" + minute + "30.mp4", 30); break;
            case 2: clip(followers, "dvr_20261201_" + minute + "06.mp4", 60); break;
            case 3: clip(followers, "dvr_p_20261201_" + minute + "36.mp4", 30); break;
            case 4: index.removeById(id); break;
            case 5:
                long shift = (random.nextInt(9) - 4) * 30_000L;
                sql("UPDATE recording_timeline SET tl_start_ms = tl_start_ms + " + shift
                        + ", tl_end_ms = tl_end_ms + " + shift
                        + " WHERE recording_id = '" + id + "'");
                recompute(id);
                break;
            case 6: TimelineLedger.onRowRemoving(real, id); break;
            case 7:
                sql(random.nextBoolean()
                        ? "DELETE FROM recording_pairs WHERE leader_id = '" + id + "'"
                        : "MERGE INTO recording_pairs KEY(follower_id) VALUES ('" + id + "', '"
                                + other + "', 0)");
                break;
            case 8: roots(random.nextInt(4) > 0, random.nextInt(4) > 0); break;
            default: sweepOrphans(); break;
        }
    }

    // Writes the file, upserts it, stores its span and pairs it as the enricher does.
    private String clip(Path dir, String name, int seconds) throws Exception {
        File file = dir.resolve(name).toFile();
        Files.write(file.toPath(), name.getBytes(StandardCharsets.UTF_8));
        assertTrue(index.upsert(file));
        String id = RecordingIdentity.fromFile(file).recordingId;
        long start = tsOf(id);
        Long end = start + seconds * 1000L;
        sql("MERGE INTO recording_timeline (recording_id, tl_start_ms, tl_end_ms, tl_failed)"
                + " KEY(recording_id) VALUES ('" + id + "', " + start + ", " + end + ", FALSE)");
        invoke("timeline.RecordingPairs", null, "afterWrite", new Class<?>[] {Connection.class,
                String.class, String.class, long.class, Long.class}, real, id, name, start, end);
        return id;
    }

    private void recompute(String id) throws Exception {
        invoke("timeline.RecordingPairs", null, "recompute",
                new Class<?>[] {Connection.class, String.class, String.class}, real, id, null);
    }

    private static void sweepOrphans() throws Exception {
        invoke("timeline.TimelineEnricher", null, "deleteOrphanPairs", new Class<?>[0]);
    }

    private static void call(Object target, String name) throws Exception {
        invoke("RecordingsIndex", target, name, new Class<?>[0]);
    }

    // applyRootAvailability as the reconcile calls it, one scan per volume.
    private void roots(boolean leadersOnline, boolean followersOnline) throws Exception {
        Constructor<?> scan = Class.forName(RecordingsIndex.class.getName() + "$RootScan")
                .getDeclaredConstructor(String.class, int.class, boolean.class, boolean.class);
        scan.setAccessible(true);
        List<Object> scans = new ArrayList<>();
        for (Path dir : Arrays.asList(leaders, followers)) {
            String root = RecordingIdentity.rootIdFor(dir.toFile());
            long rank = value("SELECT MIN(root_rank) FROM recordings"
                    + " WHERE root_id = '" + root + "'");
            boolean online = dir == leaders ? leadersOnline : followersOnline;
            scans.add(scan.newInstance(root, (int) rank, online, true));
        }
        invoke("RecordingsIndex", index, "applyRootAvailability",
                new Class<?>[] {List.class}, scans);
    }

    private void assertExact(int expected) throws Exception {
        assertEquals(expected, fresh(grouped()));
        assertEquals(expected, index.queryCount(grouped()));
    }

    // The same SQL and args on the same connection, made unique so H2 cannot reuse a result.
    private int fresh(RecordingsIndex.Filter f) throws Exception {
        StringBuilder where = new StringBuilder();
        List<Object> args = new ArrayList<>();
        invoke("RecordingsIndex", null, "buildWhere", new Class<?>[] {RecordingsIndex.Filter.class,
                StringBuilder.class, List.class}, f, where, args);
        String sql = "/* fresh " + (++freshRuns) + " */ SELECT COUNT(*) FROM recordings WHERE "
                + where;
        try (PreparedStatement ps = real.prepareStatement(sql)) {
            for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getInt(1);
            }
        }
    }

    // Counts the index's COUNT statements and can fail them, the online UPDATE or the pairs
    // version read like a store fault.
    private Connection counting(Connection delegate) {
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    String sql = method.getName().equals("prepareStatement")
                            ? String.valueOf(args[0]) : "";
                    if (sql.startsWith("SELECT COUNT(*) FROM recordings")) {
                        if (failCounts) throw new SQLException("injected count failure");
                        countsRun++;
                    }
                    if (sql.startsWith("SELECT LAST_MODIFICATION")) {
                        if (pairsVersion.equals("error")) {
                            throw new SQLException("injected column not found", "42S22", 42122);
                        }
                        if (pairsVersion.equals("no row")) {
                            return delegate.prepareStatement("SELECT 1 WHERE FALSE");
                        }
                    }
                    Object result = forward(delegate, method, args);
                    if (!sql.startsWith("UPDATE recordings SET is_available = TRUE")) return result;
                    PreparedStatement statement = (PreparedStatement) result;
                    return Proxy.newProxyInstance(getClass().getClassLoader(),
                            new Class<?>[] {PreparedStatement.class}, (p, m, a) -> {
                                if (failOnlineUpdates && m.getName().equals("executeUpdate")) {
                                    throw new SQLException("injected update failure");
                                }
                                return forward(statement, m, a);
                            });
                });
    }

    private static Object forward(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private void hide(String id) throws Exception {
        sql("UPDATE recordings SET is_available = FALSE WHERE recording_id = '" + id + "'");
    }

    private long tsOf(String id) throws Exception {
        return value("SELECT ts_ms FROM recordings WHERE recording_id = '" + id + "'");
    }

    private List<String> ids() throws Exception {
        List<String> out = new ArrayList<>();
        // abs_path, not the id: ids hash the temp folder, and the walk must replay from its seed.
        try (Statement st = real.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT recording_id FROM recordings ORDER BY abs_path")) {
            while (rs.next()) out.add(rs.getString(1));
        }
        return out;
    }

    private long value(String query) throws Exception {
        try (Statement st = real.createStatement(); ResultSet rs = st.executeQuery(query)) {
            assertTrue(rs.next());
            return rs.getLong(1);
        }
    }

    private void sql(String statement) throws Exception {
        try (Statement st = real.createStatement()) {
            st.execute(statement);
        }
    }

    private static RecordingsIndex.Filter grouped() {
        RecordingsIndex.Filter f = new RecordingsIndex.Filter();
        f.groupEvents = true;
        return f;
    }

    private static RecordingsIndex.Filter since(long ms) {
        RecordingsIndex.Filter f = grouped();
        f.fromMs = ms;
        return f;
    }

    // A non-public method of a class under com.overdrive.app.server.
    private static Object invoke(String cls, Object target, String name, Class<?>[] types,
                                 Object... args) throws Exception {
        Method m = Class.forName("com.overdrive.app.server." + cls).getDeclaredMethod(name, types);
        m.setAccessible(true);
        return m.invoke(target, args);
    }

    private static Field field(String name) throws Exception {
        Field f = RecordingsIndex.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        field(name).set(target, value);
    }
}
