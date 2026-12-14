package com.overdrive.app.logging;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Set;
import java.util.function.LongFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DaemonLoggerSinkTest {
    private static final String TAG = "DaemonLoggerSinkTest";
    private static final String TIMESTAMP = "(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3})";
    private static final Pattern STDOUT_LINE = Pattern.compile(TAG + ": \\[" + TIMESTAMP + "\\] (.*)");
    private static final Pattern FILE_LINE = Pattern.compile("\\[" + TIMESTAMP
            + "\\] \\[([A-Z]+)\\] \\[" + TAG + "\\] (.*)");

    @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    private DaemonLogger.Config previousConfig;
    private Field persistedMinLevel;
    private DaemonLogger.Level previousPersistedMinLevel;
    private ThreadLocal<LongFunction<String>> formats;
    private PrintStream previousStdout;
    private ByteArrayOutputStream stdout;
    private Set<String> enabledTags;
    private boolean tagWasEnabled;
    private DaemonLogger logger;
    private Path logFile;
    private int timestampFormats;

    @Before
    @SuppressWarnings("unchecked")
    public void setUp() throws Exception {
        previousConfig = DaemonLogger.getConfig();
        previousStdout = System.out;
        persistedMinLevel = DaemonLogger.class.getDeclaredField("persistedMinLevel");
        persistedMinLevel.setAccessible(true);
        previousPersistedMinLevel = (DaemonLogger.Level) persistedMinLevel.get(null);
        persistedMinLevel.set(null, null);
        stdout = new ByteArrayOutputStream();
        System.setOut(new PrintStream(stdout, true, StandardCharsets.UTF_8));
        logger = DaemonLogger.getInstance(TAG, temporaryFolder.getRoot().getPath());
        logFile = Path.of(logger.getLogFilePath());

        Field tags = DaemonLogConfig.class.getDeclaredField("ENABLED_TAGS");
        tags.setAccessible(true);
        enabledTags = (Set<String>) tags.get(null);
        tagWasEnabled = enabledTags.contains(TAG);

        Field format = DaemonLogger.class.getDeclaredField("timestampFormat");
        format.setAccessible(true);
        formats = (ThreadLocal<LongFunction<String>>) format.get(logger);
        LongFunction<String> original = formats.get();
        formats.set(time -> {
            timestampFormats++;
            return original.apply(time);
        });
        configure(false, false, false);
    }

    @After
    public void restoreState() throws IllegalAccessException {
        if (previousStdout != null) System.setOut(previousStdout);
        if (formats != null) formats.remove();
        if (enabledTags != null && !tagWasEnabled) enabledTags.remove(TAG);
        if (logger != null) logger.close();
        if (previousConfig != null) DaemonLogger.configure(previousConfig);
        if (persistedMinLevel != null) persistedMinLevel.set(null, previousPersistedMinLevel);
    }

    private void configure(boolean console, boolean stdout, boolean file) {
        DaemonLogger.configure(DaemonLogger.Config.defaults()
                .withConsoleLog(console).withStdoutLog(stdout).withFileLog(file));
    }

    private List<String> stdoutLines() {
        return stdout.toString(StandardCharsets.UTF_8).lines().collect(Collectors.toList());
    }

    private static Matcher match(String line, Pattern pattern) {
        Matcher match = pattern.matcher(line);
        assertTrue(line, match.matches());
        return match;
    }

    @Test
    public void disabledAndConsoleOnlyPathsSkipTimestampFormatting() {
        logger.info("disabled");
        configure(true, false, false);
        logger.error("console only");
        assertEquals(0, timestampFormats);
        assertTrue(stdoutLines().isEmpty());
        assertFalse(Files.exists(logFile));
    }

    @Test
    public void globalFileFlagStillHonorsTagPolicy() throws Exception {
        boolean enabledByBuild = DaemonLogConfig.isFileLoggingEnabled(TAG);
        configure(false, false, true);
        logger.info("tag policy");
        assertTrue(stdoutLines().isEmpty());
        assertEquals(enabledByBuild, Files.exists(logFile));
        assertEquals(enabledByBuild ? 1 : 0, timestampFormats);
        if (enabledByBuild) {
            assertEquals("tag policy", match(Files.readAllLines(logFile).get(0), FILE_LINE).group(3));
        }
    }

    @Test
    public void stdoutOnlyFormatsAndWritesEveryEnabledLineWithoutOpeningFile() {
        configure(false, true, false);
        logger.info("first");
        logger.warn("second é");
        List<String> lines = stdoutLines();
        assertEquals(2, lines.size());
        assertEquals("first", match(lines.get(0), STDOUT_LINE).group(2));
        assertEquals("second é", match(lines.get(1), STDOUT_LINE).group(2));
        assertEquals(2, timestampFormats);
        assertFalse(Files.exists(logFile));
    }

    @Test
    public void existingFileWriterTracksRuntimeSinkAndLevelChanges() throws Exception {
        enabledTags.add(TAG);
        configure(false, false, true);
        DaemonLogger.setMinLevel(DaemonLogger.Level.INFO);
        logger.info("first é");
        assertEquals("first é", match(Files.readAllLines(logFile).get(0), FILE_LINE).group(3));

        configure(false, false, false);
        logger.info("file disabled");
        configure(false, false, true);
        DaemonLogger.setMinLevel(DaemonLogger.Level.WARN);
        logger.info("below level");
        logger.warn("second");

        List<String> lines = Files.readAllLines(logFile);
        assertEquals(2, lines.size());
        Matcher second = match(lines.get(1), FILE_LINE);
        assertEquals("WARN", second.group(2));
        assertEquals("second", second.group(3));
        assertEquals(2, timestampFormats);
        assertTrue(stdoutLines().isEmpty());
    }

    @Test
    public void fileBlockedByUidSkipsFormattingUntilStdoutNeedsIt() throws Exception {
        enabledTags.add(TAG);
        // The JVM Android stub throws from Process.myUid(). Exercise the state after rejection.
        Field blocked = DaemonLogger.class.getDeclaredField("fileBlockedForUid");
        blocked.setAccessible(true);
        blocked.setBoolean(logger, true);
        configure(true, false, true);
        logger.info("app console only");
        assertEquals(0, timestampFormats);
        assertFalse(Files.exists(logFile));

        configure(false, true, true);
        logger.warn("app stdout");
        assertEquals(1, timestampFormats);
        assertEquals("app stdout", match(stdoutLines().get(0), STDOUT_LINE).group(2));
        assertFalse(Files.exists(logFile));
    }

    @Test
    public void aTransientOpenFailureDoesNotDisableTheFileSink() throws Exception {
        enabledTags.add(TAG);
        configure(false, false, true);
        Files.createDirectory(logFile);
        logger.info("unwritable");
        assertTrue(Files.isDirectory(logFile));

        Files.delete(logFile);
        logger.info("retry");
        List<String> file = Files.readAllLines(logFile);
        assertEquals(1, file.size());
        assertEquals("retry", match(file.get(0), FILE_LINE).group(3));
        assertEquals(2, timestampFormats);
    }

    @Test
    public void stdoutPrecedesFileAndBothSinksShareTheFormattedTimestamp() throws Exception {
        enabledTags.add(TAG);
        System.setOut(new PrintStream(stdout, true, StandardCharsets.UTF_8) {
            @Override
            public void println(String line) {
                assertFalse(Files.exists(logFile));
                super.println(line);
                configure(false, false, true);
            }
        });
        configure(false, true, false);
        logger.info("same event");

        Matcher console = match(stdoutLines().get(0), STDOUT_LINE);
        Matcher file = match(Files.readAllLines(logFile).get(0), FILE_LINE);
        assertEquals(console.group(1), file.group(1));
        assertEquals(console.group(2), file.group(3));
        assertEquals("INFO", file.group(2));
        assertEquals(1, timestampFormats);
    }

    @Test
    public void exceptionDetailsAndStackTraceStayWithTheirOriginalSinks() throws Exception {
        enabledTags.add(TAG);
        configure(false, true, true);
        Exception failure = new InvocationTargetException(new IllegalStateException("leaf"));
        logger.error("operation failed", failure);
        logger.error("no exception", null);

        List<String> console = stdoutLines();
        List<String> file = Files.readAllLines(logFile);
        String failureMessage = "operation failed: IllegalStateException: leaf";
        assertEquals(2, console.size());
        assertEquals(failureMessage, match(console.get(0), STDOUT_LINE).group(2));
        Matcher line = match(file.get(0), FILE_LINE);
        assertEquals("ERROR", line.group(2));
        assertEquals(failureMessage, line.group(3));
        assertTrue(file.get(1).contains("java.lang.reflect.InvocationTargetException"));
        assertTrue(file.contains("Caused by: java.lang.IllegalStateException: leaf"));
        assertEquals("no exception", match(file.get(file.size() - 1), FILE_LINE).group(3));
        assertEquals(2, timestampFormats);

        configure(false, false, false);
        logger.error("disabled exception", failure);
        assertEquals(file, Files.readAllLines(logFile));
        assertEquals(console, stdoutLines());
        assertEquals(2, timestampFormats);
    }

    @Test
    public void belowLevelCaptureKeepsBoundedLinesAndNestedCaptureWithoutFormatting() {
        enabledTags.add(TAG);
        configure(false, true, true);
        DaemonLogger.setMinLevel(DaemonLogger.Level.WARN);
        ArrayDeque<String> outer = DaemonLogger.beginThreadCapture();
        String captured;
        try {
            for (int i = 0; i < 8; i++) logger.debug("line " + i);
            ArrayDeque<String> inner = DaemonLogger.beginThreadCapture();
            String nested;
            try {
                logger.info("inner");
            } finally {
                nested = DaemonLogger.endThreadCapture(inner);
            }
            assertEquals(TAG + ": inner", nested);
            logger.info("x".repeat(300));
        } finally {
            captured = DaemonLogger.endThreadCapture(outer);
        }
        String[] lines = captured.split(" \\| ");
        assertEquals(8, lines.length);
        assertEquals(TAG + ": line 1", lines[0]);
        assertEquals(TAG + ": line 7", lines[6]);
        assertEquals((TAG + ": " + "x".repeat(300)).substring(0, 240), lines[7]);
        assertTrue(stdoutLines().isEmpty());
        assertFalse(Files.exists(logFile));
        assertEquals(0, timestampFormats);
    }
}
