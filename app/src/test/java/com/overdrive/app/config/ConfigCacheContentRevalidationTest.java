package com.overdrive.app.config;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicLong;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Content revalidation keeps the cache only for the exact bytes it was parsed from. */
public class ConfigCacheContentRevalidationTest {

    private static final String TEXT = "{\"surveillance\":{\"enabled\":true}}";
    private File file;
    private JSONObject cached;

    @Before
    public void setUp() throws Exception {
        file = File.createTempFile("overdrive_config", ".json");
        write(TEXT);
        cached = new JSONObject();
        publish(cached, TEXT, System.nanoTime());
    }

    @After
    public void tearDown() throws Exception {
        field("cacheSource").set(null, null);
        ((AtomicLong) field("lastModified").get(null)).set(0L);
        ((AtomicLong) field("lastFreshnessCheckNanos").get(null)).set(0L);
        field("corruptionDetected").setBoolean(null, false);
        file.delete();
    }

    @Test
    public void unchangedTextKeepsTheCacheAndRestampsTheTtl() throws Exception {
        AtomicLong checked = (AtomicLong) field("lastFreshnessCheckNanos").get(null);
        checked.set(1L);
        assertTrue(revalidate(cached));
        assertTrue(checked.get() > 1L);
    }

    @Test
    public void changedTextWithAPreservedMtimeIsReparsed() throws Exception {
        long mtime = file.lastModified();
        write("{\"surveillance\":{\"enabled\":false}}");
        assertTrue(file.setLastModified(mtime));
        assertFalse(revalidate(cached));
    }

    @Test
    public void anotherCachedObjectOrANewerStampIsReparsed() throws Exception {
        assertFalse(revalidate(new JSONObject()));
        ((AtomicLong) field("freshnessGeneration").get(null)).incrementAndGet();
        assertFalse(revalidate(cached));
    }

    @Test
    public void aCorruptionLatchOrAnOldParseIsReparsed() throws Exception {
        field("corruptionDetected").setBoolean(null, true);
        assertFalse(revalidate(cached));
        field("corruptionDetected").setBoolean(null, false);
        publish(cached, TEXT, System.nanoTime() - 61_000_000_000L);
        assertFalse(revalidate(cached));
    }

    @Test
    public void aParseIsReusedForUpToAMinuteWhileTheBytesMatch() throws Exception {
        publish(cached, TEXT, System.nanoTime() - 30_000_000_000L);
        assertTrue(revalidate(cached));
    }

    @Test
    public void theByteComparisonCatchesEveryDifferenceAcrossChunks() throws Exception {
        byte[] big = new byte[50_000];
        for (int i = 0; i < big.length; i++) big[i] = (byte) ('a' + i % 26);
        Files.write(file.toPath(), big);
        assertTrue(UnifiedConfigManager.fileHoldsExactly(file, big.clone()));
        byte[] lastByte = big.clone();
        lastByte[lastByte.length - 1] ^= 1;
        assertFalse(UnifiedConfigManager.fileHoldsExactly(file, lastByte));
        byte[] secondChunk = big.clone();
        secondChunk[9000] ^= 1;
        assertFalse(UnifiedConfigManager.fileHoldsExactly(file, secondChunk));
        assertFalse(UnifiedConfigManager.fileHoldsExactly(file, java.util.Arrays.copyOf(big, big.length - 1)));
        assertFalse(UnifiedConfigManager.fileHoldsExactly(file, java.util.Arrays.copyOf(big, big.length + 1)));
    }

    @Test
    public void aWriteWithANewMtimeIsReparsed() throws Exception {
        assertTrue(file.setLastModified(file.lastModified() + 2_000L));
        assertFalse(revalidate(cached));
    }

    @Test
    public void theAppProcessRevalidatesByContentToo() throws Exception {
        String src = null;
        String rel = "src/main/java/com/overdrive/app/config/UnifiedConfigManager.kt";
        for (java.nio.file.Path dir = java.nio.file.Paths.get(System.getProperty("user.dir")).toAbsolutePath();
                dir != null && src == null; dir = dir.getParent()) {
            for (java.nio.file.Path p : new java.nio.file.Path[] {dir.resolve(rel), dir.resolve("app").resolve(rel)}) {
                if (src == null && Files.isRegularFile(p)) src = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
            }
        }
        assertTrue("source not found", src != null);
        int start = src.indexOf("fun loadConfig(): JSONObject {");
        int end = src.indexOf("val loaded = try {", start);
        assertTrue("loadConfig not found", start >= 0 && end > start);
        String hit = src.substring(start, end);
        assertTrue(hit.contains(
                "if (pendingRootPromotion == null && revalidateCacheByContent(configFile, cached)) {"));
        assertFalse(hit.contains("SHELL_DAEMON_UID"));
    }

    private void write(String text) throws Exception {
        Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
        // An mtime in an earlier wall-clock second, as after the same-second guard.
        assertTrue(file.setLastModified((System.currentTimeMillis() / 1000L - 5L) * 1000L));
    }

    private void publish(JSONObject config, String text, long parsedAtNanos) throws Exception {
        long generation = ((AtomicLong) field("freshnessGeneration").get(null)).incrementAndGet();
        ((AtomicLong) field("lastModified").get(null)).set(file.lastModified());
        Class<?> type = Class.forName("com.overdrive.app.config.UnifiedConfigManager$CacheSource");
        Constructor<?> ctor = type.getDeclaredConstructor(
                long.class, JSONObject.class, byte[].class, long.class);
        ctor.setAccessible(true);
        field("cacheSource").set(null, ctor.newInstance(
                generation, config, text.getBytes(StandardCharsets.UTF_8), parsedAtNanos));
    }

    private boolean revalidate(JSONObject config) throws Exception {
        Method m = UnifiedConfigManager.class.getDeclaredMethod(
                "revalidateCacheByContent", File.class, JSONObject.class);
        m.setAccessible(true);
        return (Boolean) m.invoke(UnifiedConfigManager.INSTANCE, file, config);
    }

    private static Field field(String name) throws Exception {
        Field f = UnifiedConfigManager.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }
}
