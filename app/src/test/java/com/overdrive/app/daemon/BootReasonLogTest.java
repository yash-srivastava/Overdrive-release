package com.overdrive.app.daemon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayDeque;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.junit.Test;

public class BootReasonLogTest {

    @Test
    public void formatsOneLineWithAllFields() {
        String line = BootReasonLog.formatLine("camera",
                new String[] {"kernel_panic", "", null},
                "kernel_panic,1766190000\nreboot,ota,1766100000\nshutdown,1766000000\ncold,1765900000\n",
                95.6, 97_400);
        assertEquals("BootReason: camera sys.boot.reason=kernel_panic ro.boot.bootreason=- "
                + "persist.sys.boot.reason=- history=[kernel_panic,1766190000 | reboot,ota,1766100000 | "
                + "shutdown,1766000000] uptime=96s elapsed=97s", line);
        assertTrue(!line.contains("\n"));
    }

    @Test
    public void emptyHistoryAndUnknownUptime() {
        String line = BootReasonLog.formatLine(null, null, "  ", -1, 0);
        assertTrue(line, line.contains("history=[-]"));
        assertTrue(line, line.contains("uptime=?"));
        assertTrue(line, line.startsWith("BootReason: daemon "));
    }

    @Test
    public void clipsLongValues() {
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 500; i++) big.append('x');
        String c = BootReasonLog.clean(big.toString());
        assertEquals(BootReasonLog.VALUE_CHARS + 1, c.length());
        assertEquals("a b", BootReasonLog.clean(" a\n b "));
    }

    @Test
    public void parsesProcUptime() {
        assertEquals(1234.56, BootReasonLog.parseUptime("1234.56 9876.54\n"), 1e-9);
        assertEquals(-1, BootReasonLog.parseUptime("garbage"), 0);
        assertEquals(-1, BootReasonLog.parseUptime(null), 0);
    }

    @Test
    public void tailKeepsLastNonBlankLinesClipped() {
        ArrayDeque<String> ring = new ArrayDeque<>();
        for (String l : Arrays.asList("a", "", "  ", "b", "c", "dddddd", null)) {
            BootReasonLog.pushTail(ring, l, 3, 4);
        }
        assertEquals(Arrays.asList("b", "c", "dddd…"), Arrays.asList(ring.toArray()));
    }

    @Test
    public void kernelLinesLoseAddresses() {
        String s = BootReasonLog.scrub("[ 12.3] wlan0: associated with 0a:1b:2c:3d:4e:5f bssid 0A1B2C3D4E5F");
        assertTrue(s, !s.contains("0a:1b") && !s.contains("0A1B2C3D4E5F"));
        assertTrue(s, s.contains("[REDACTED_MAC]"));
    }

    @Test
    public void preambleOnlyIsNotLabelledKernelLog() {
        BootReasonLog.KmsgRead r = BootReasonLog.parse(Arrays.asList(
                "Drop box contents: 0 entries", "(No entries found.)"));
        List<String> out = BootReasonLog.describe(r, 0);
        assertEquals(1, out.size());
        assertEquals("BootReason: previous kernel log not in dropbox; dumpsys said: Drop box contents: 0 entries",
                out.get(0));
    }

    @Test
    public void keepsOnlyNewestEntryTail() {
        BootReasonLog.KmsgRead r = BootReasonLog.parse(Arrays.asList(
                "Drop box contents: 2 entries",
                "========================================",
                "2026-12-19 10:00:00 SYSTEM_LAST_KMSG (text, 10 bytes)",
                "old line",
                "========================================",
                "2026-12-20 08:41:00 SYSTEM_LAST_KMSG (text, 10 bytes)",
                "[ 1.0] new line"));
        assertEquals("2026-12-20 08:41:00 SYSTEM_LAST_KMSG (text, 10 bytes)", r.header);
        assertEquals(Arrays.asList("[ 1.0] new line"), r.tail);
        List<String> out = BootReasonLog.describe(r, 0);
        assertTrue(out.get(0), out.get(0).startsWith("BootReason: kernel log entry 2026-12-20 08:41:00"));
        assertEquals("BootReason:   [ 1.0] new line", out.get(1));
    }

    @Test
    public void timeoutIsSaidPlainly() {
        BootReasonLog.KmsgRead r = BootReasonLog.parse(Arrays.asList(
                "2026-12-20 08:41:00 SYSTEM_LAST_KMSG (text, 10 bytes)", "partial"));
        r.timedOut = true;
        assertEquals(Arrays.asList("BootReason: previous kernel log: dumpsys timed out after 8 s"),
                BootReasonLog.describe(r, 0));
    }

    @Test
    public void entryAgeAgainstBootStart() throws Exception {
        long at = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).parse("2026-12-20 08:41:00").getTime();
        String h = "2026-12-20 08:41:00 SYSTEM_LAST_KMSG (text, 1 bytes)";
        assertEquals("written 60 s after this boot started", BootReasonLog.entryAge(h, at - 60_000));
        assertEquals("written 3600 s BEFORE this boot started: an earlier boot's",
                BootReasonLog.entryAge(h, at + 3_600_000));
        assertEquals("entry time unknown", BootReasonLog.entryAge("junk", 0));
    }

    @Test
    public void recognisesDropboxEntryHeaders() {
        assertTrue(BootReasonLog.isEntryHeader("2026-12-20 08:40:30 SYSTEM_LAST_KMSG (text, 524288 bytes)"));
        assertTrue(!BootReasonLog.isEntryHeader("[  12.345] reboot: Restarting system"));
        assertTrue(!BootReasonLog.isEntryHeader(null));
    }
}
