package com.overdrive.app.daemon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayDeque;
import java.util.Arrays;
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
    public void recognisesDropboxEntryHeaders() {
        assertTrue(BootReasonLog.isEntryHeader("2026-12-20 08:40:30 SYSTEM_LAST_KMSG (text, 524288 bytes)"));
        assertTrue(!BootReasonLog.isEntryHeader("[  12.345] reboot: Restarting system"));
        assertTrue(!BootReasonLog.isEntryHeader(null));
    }
}
