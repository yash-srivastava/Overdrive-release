package com.overdrive.app.surveillance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.logging.DaemonLogger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * The static shared pre-record ring (tens of MB of Java heap) used to stay allocated for the
 * life of the daemon after the cameras stopped. It is now dropped once no encoder has held it
 * for SHARED_RING_IDLE_RELEASE_MS; the next init() allocates it again.
 */
public class HardwareEventRecorderGpuSharedRingIdleReleaseTest {
    private static final int BUDGET = 8 * 1024 * 1024;
    private static final long IDLE_SINCE = 1_000L;
    private static final String ENCODER =
            "app/src/main/java/com/overdrive/app/surveillance/HardwareEventRecorderGpu.java";

    private DaemonLogger.Config originalLoggerConfig;

    @Before
    public void setUp() throws Exception {
        originalLoggerConfig = DaemonLogger.getConfig();
        DaemonLogger.configure(DaemonLogger.Config.defaults()
                .withConsoleLog(false)
                .withFileLog(false));
        reset();
    }

    @After
    public void tearDown() throws Exception {
        reset();
        DaemonLogger.configure(originalLoggerConfig);
    }

    @Test
    public void releasesOnlyAfterTheIdlePeriodWithNoEncoder() throws Exception {
        H264ByteRingBuffer ring = install();
        long due = IDLE_SINCE + HardwareEventRecorderGpu.SHARED_RING_IDLE_RELEASE_MS;

        assertFalse(HardwareEventRecorderGpu.releaseIdleSharedRing(due - 1));
        assertSame(ring, staticField("sharedPreRecordBuffer"));

        assertTrue(HardwareEventRecorderGpu.releaseIdleSharedRing(due));
        assertNull(staticField("sharedPreRecordBuffer"));
        assertEquals(0, staticField("sharedPreRecordBudgetBytes"));
    }

    @Test
    public void keepsTheRingWhileAnEncoderHoldsIt() throws Exception {
        H264ByteRingBuffer ring = install();
        setStaticField("sharedRingUsers", 1);
        long muchLater = IDLE_SINCE + 10 * HardwareEventRecorderGpu.SHARED_RING_IDLE_RELEASE_MS;

        assertFalse(HardwareEventRecorderGpu.releaseIdleSharedRing(muchLater));
        assertSame(ring, staticField("sharedPreRecordBuffer"));
    }

    @Test
    public void nothingToReleaseWithoutARing() throws Exception {
        long muchLater = IDLE_SINCE + 10 * HardwareEventRecorderGpu.SHARED_RING_IDLE_RELEASE_MS;
        assertFalse(HardwareEventRecorderGpu.releaseIdleSharedRing(muchLater));
    }

    @Test
    public void theLastDetachStartsTheIdlePeriod() throws Exception {
        install();
        HardwareEventRecorderGpu.noteSharedRingAttached();
        HardwareEventRecorderGpu.noteSharedRingAttached();

        assertFalse(HardwareEventRecorderGpu.noteSharedRingDetached(5_000L));
        assertEquals(1, staticField("sharedRingUsers"));
        assertTrue(HardwareEventRecorderGpu.noteSharedRingDetached(6_000L));
        assertEquals(0, staticField("sharedRingUsers"));
        assertEquals(6_000L, staticField("sharedRingIdleSinceMs"));
        // A stray detach never underflows.
        HardwareEventRecorderGpu.noteSharedRingDetached(7_000L);
        assertEquals(0, staticField("sharedRingUsers"));
    }

    @Test
    public void aRestartDuringTheIdlePeriodKeepsTheRing() throws Exception {
        H264ByteRingBuffer ring = install();
        HardwareEventRecorderGpu.noteSharedRingAttached();
        assertTrue(HardwareEventRecorderGpu.noteSharedRingDetached(IDLE_SINCE));
        HardwareEventRecorderGpu.noteSharedRingAttached();  // cameras back before the deadline

        long due = IDLE_SINCE + HardwareEventRecorderGpu.SHARED_RING_IDLE_RELEASE_MS;
        assertFalse(HardwareEventRecorderGpu.releaseIdleSharedRing(due));
        assertSame(ring, staticField("sharedPreRecordBuffer"));

        // Stopped again later: the earlier deadline no longer applies.
        assertTrue(HardwareEventRecorderGpu.noteSharedRingDetached(due - 1_000L));
        assertFalse(HardwareEventRecorderGpu.releaseIdleSharedRing(due));
    }

    @Test
    public void releaseDetachesTheEncoderFromTheCount() throws IOException {
        String src = readRepositoryFile(ENCODER);
        assertTrue(src.contains("if (holdsSharedRing) {\n"
                + "            holdsSharedRing = false;\n"
                + "            onSharedRingDetached("));
    }

    private static H264ByteRingBuffer install() throws Exception {
        H264ByteRingBuffer ring = new H264ByteRingBuffer(BUDGET, 17);
        setStaticField("sharedPreRecordBuffer", ring);
        setStaticField("sharedPreRecordBudgetBytes", ring.getBudgetBytes());
        setStaticField("sharedRingUsers", 0);
        setStaticField("sharedRingIdleSinceMs", IDLE_SINCE);
        return ring;
    }

    private static void reset() throws Exception {
        setStaticField("sharedPreRecordBuffer", null);
        setStaticField("sharedPreRecordBudgetBytes", 0);
        setStaticField("sharedRingUsers", 0);
        setStaticField("sharedRingIdleSinceMs", 0L);
    }

    private static Object staticField(String name) throws Exception {
        Field field = HardwareEventRecorderGpu.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }

    private static void setStaticField(String name, Object value) throws Exception {
        Field field = HardwareEventRecorderGpu.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    private static String readRepositoryFile(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate " + relativePath);
    }
}
