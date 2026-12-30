package com.overdrive.app.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/** The activity log: newest first, a ring of 500, clipped and redacted text, debounced owner-only writes. */
public class McpAuditTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private File file;
    private final List<Runnable> tasks = new ArrayList<>();
    private final List<Long> delays = new ArrayList<>();
    private final List<String> chmodded = new ArrayList<>();

    @Before
    public void setUp() {
        file = new File(tmp.getRoot(), "audit.json");
        McpAudit.useForTest(file.getPath());
        McpAudit.scheduler = (task, delayMs) -> {
            tasks.add(task);
            delays.add(delayMs);
        };
        McpAudit.chmod = chmodded::add;
    }

    @After
    public void tearDown() {
        McpAudit.useForTest(null);
    }

    private static void call(int i) {
        McpAudit.record("0123456789ab", "Phone", "tools/call", "get_location", true, null, 12L, "zrok",
                "call " + i);
    }

    /** Runs what was scheduled so far, as the worker would. */
    private void runTasks() {
        List<Runnable> now = new ArrayList<>(tasks);
        tasks.clear();
        for (Runnable r : now) r.run();
    }

    private static String randomToken() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return McpStore.TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    @Test
    public void newestFirstWithEveryField() throws Exception {
        long before = System.currentTimeMillis();
        call(1);
        McpAudit.record(null, null, "tools/call", "lock_car", false, "stepup_required", 40L, "cloudflared", null);
        JSONArray list = McpAudit.list(10);
        assertEquals(2, list.length());
        JSONObject newest = list.getJSONObject(0);
        assertEquals("lock_car", newest.getString("tool"));
        assertFalse(newest.getBoolean("ok"));
        assertEquals("stepup_required", newest.getString("code"));
        assertEquals(40L, newest.getLong("ms"));
        assertEquals("cloudflared", newest.getString("link"));
        assertTrue(newest.isNull("id"));
        assertTrue(newest.isNull("label"));
        assertTrue(newest.isNull("s"));
        JSONObject older = list.getJSONObject(1);
        assertEquals("0123456789ab", older.getString("id"));
        assertEquals("Phone", older.getString("label"));
        assertEquals("tools/call", older.getString("m"));
        assertEquals("call 1", older.getString("s"));
        assertTrue(older.isNull("code"));
        long t = older.getLong("t");
        assertTrue("epoch milliseconds", t >= before && t <= System.currentTimeMillis());
    }

    @Test
    public void aRingOfFiveHundred() throws Exception {
        for (int i = 0; i < McpAudit.CAPACITY + 10; i++) call(i);
        JSONArray all = McpAudit.list(McpAudit.CAPACITY);
        assertEquals(McpAudit.CAPACITY, all.length());
        assertEquals("call " + (McpAudit.CAPACITY + 9), all.getJSONObject(0).getString("s"));
        assertEquals("call 10", all.getJSONObject(McpAudit.CAPACITY - 1).getString("s"));
        assertEquals(3, McpAudit.list(3).length());
        assertEquals(0, McpAudit.list(0).length());
        assertEquals(0, McpAudit.list(-5).length());
        assertEquals(McpAudit.CAPACITY, McpAudit.list(10_000).length());
    }

    @Test
    public void textIsCleanedClippedAndNeverATokenOrNewline() throws Exception {
        StringBuilder longer = new StringBuilder();
        for (int i = 0; i < 300; i++) longer.append('x');
        String token = randomToken();
        McpAudit.record("0123456789ab", "Label\u0000 with a much longer name than forty characters allows",
                "tools/call", "set_climate", true, null, 1L, "zrok", longer.toString());
        McpAudit.record("0123456789ab", "Phone", "tools/call", "set_climate", true, null, 1L, "zrok",
                "on\nwith " + token + " inside");
        JSONArray list = McpAudit.list(2);
        String summary = list.getJSONObject(0).getString("s");
        assertFalse(summary.contains(token));
        assertFalse(summary.contains(token.substring(4, 20)));
        assertEquals("on with odm_… inside", summary);
        JSONObject clipped = list.getJSONObject(1);
        assertEquals(McpAudit.MAX_SUMMARY, clipped.getString("s").length());
        assertTrue(clipped.getString("s").endsWith("…"));
        assertEquals(McpStore.MAX_LABEL, clipped.getString("label").length());
        assertTrue(clipped.getString("label").startsWith("Label with"));

        assertEquals("odm_short stays", McpAudit.redactTokens("odm_short stays"));
        assertEquals("a odm_… b odm_…", McpAudit.redactTokens("a " + token + " b " + randomToken()));
    }

    @Test
    public void writesAreDebouncedOwnerOnlyAndReadBack() throws Exception {
        call(1);
        assertEquals("nothing written yet: soon", 1, tasks.size());
        assertEquals(Long.valueOf(0L), delays.get(0));
        call(2);
        assertEquals("one pending write at a time", 1, tasks.size());
        runTasks();
        assertTrue(file.isFile());
        assertEquals(1, chmodded.size());
        assertEquals(file.getPath() + ".tmp", chmodded.get(0));
        assertFalse(new File(file.getPath() + ".tmp").exists());

        call(3);
        assertEquals(1, tasks.size());
        long delay = delays.get(delays.size() - 1);
        assertTrue("waits out the interval, got " + delay,
                delay > McpAudit.WRITE_INTERVAL_MS - 5_000L && delay <= McpAudit.WRITE_INTERVAL_MS);
        String onDisk = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        assertFalse(onDisk.contains("call 3"));
        // Run early, the write waits for the rest of the interval instead.
        runTasks();
        assertEquals(onDisk, new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        assertEquals("rescheduled", 1, tasks.size());
        McpAudit.flush(true);

        McpAudit.resetForTest();
        JSONArray back = McpAudit.list(10);
        assertEquals(3, back.length());
        assertEquals("call 3", back.getJSONObject(0).getString("s"));
        assertEquals("call 1", back.getJSONObject(2).getString("s"));
        assertEquals("Phone", back.getJSONObject(2).getString("label"));
    }

    @Test
    public void clearEmptiesMemoryAndDiskAtOnce() throws Exception {
        call(1);
        McpAudit.flush(true);
        assertTrue(McpAudit.clear());
        assertEquals(0, McpAudit.list(10).length());
        McpAudit.resetForTest();
        assertEquals(0, McpAudit.list(10).length());
        JSONObject disk = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        assertEquals(0, disk.getJSONArray("entries").length());
    }

    @Test
    public void aDamagedFileStartsANewLog() throws Exception {
        Files.write(file.toPath(), "{\"entries\":[{\"t\":".getBytes(StandardCharsets.UTF_8));
        assertEquals(0, McpAudit.list(10).length());
        call(1);
        McpAudit.flush(true);
        McpAudit.resetForTest();
        assertEquals(1, McpAudit.list(10).length());

        JSONArray rows = new JSONArray()
                .put(new JSONObject().put("t", 5).put("ok", true).put("s", "kept"))
                .put(new JSONObject().put("t", "soon").put("ok", true))
                .put("junk");
        Files.write(file.toPath(), new JSONObject().put("entries", rows).toString().getBytes(StandardCharsets.UTF_8));
        McpAudit.resetForTest();
        JSONArray back = McpAudit.list(10);
        assertEquals("bad rows are skipped", 1, back.length());
        assertEquals("kept", back.getJSONObject(0).getString("s"));
    }

    @Test
    public void aFailedWriteIsRetriedWithTheNextEntry() throws Exception {
        McpAudit.chmod = path -> {
            throw new IllegalStateException("no");
        };
        call(1);
        runTasks();
        assertFalse(file.exists());
        assertTrue("no retry loop", tasks.isEmpty());
        McpAudit.chmod = chmodded::add;
        call(2);
        McpAudit.flush(true);
        McpAudit.resetForTest();
        assertEquals(2, McpAudit.list(10).length());
    }

    @Test
    public void recordNeverThrows() {
        McpAudit.scheduler = (task, delayMs) -> {
            throw new IllegalStateException("no worker");
        };
        call(1);
        McpAudit.record(null, null, null, null, false, null, -5L, null, null);
        JSONArray list = McpAudit.list(5);
        assertEquals(2, list.length());
        assertNotEquals(-5L, list.optJSONObject(0).optLong("ms", -5L));
    }

    @Test
    public void concurrentRecordsAreAllKept() throws Exception {
        final java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        Thread[] threads = new Thread[8];
        for (int i = 0; i < threads.length; i++) {
            final int n = i;
            threads[i] = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    return;
                }
                for (int j = 0; j < 50; j++) {
                    call(n * 1000 + j);
                    if (j % 10 == 0) McpAudit.flush(true);
                }
            });
            threads[i].start();
        }
        start.countDown();
        for (Thread t : threads) t.join(30_000L);
        assertEquals(400, McpAudit.list(McpAudit.CAPACITY).length());
        McpAudit.flush(true);
        McpAudit.resetForTest();
        assertEquals(400, McpAudit.list(McpAudit.CAPACITY).length());
    }

    @Test
    public void writeDelay() {
        assertEquals(0L, McpAudit.delayMs(false, 0L));
        assertEquals(McpAudit.WRITE_INTERVAL_MS, McpAudit.delayMs(true, 0L));
        assertEquals(20_000L, McpAudit.delayMs(true, 10_000L));
        assertEquals(0L, McpAudit.delayMs(true, McpAudit.WRITE_INTERVAL_MS));
        assertEquals(0L, McpAudit.delayMs(true, -1L));
    }
}
