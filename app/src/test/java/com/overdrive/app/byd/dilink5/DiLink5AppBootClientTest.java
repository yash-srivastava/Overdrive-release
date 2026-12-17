package com.overdrive.app.byd.dilink5;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

public class DiLink5AppBootClientTest {

    @Test
    public void listingSaysWhereThePackageSits() {
        assertEquals("listed, off (of 42)", DiLink5AppBootClient.describeListing(42, 7, false));
        assertEquals("listed, on (of 3)", DiLink5AppBootClient.describeListing(3, 0, true));
        assertEquals("not listed (of 42)", DiLink5AppBootClient.describeListing(42, -1, false));
        assertEquals("no list", DiLink5AppBootClient.describeListing(-1, -1, false));
    }

    @Test
    public void detailIsOneShortLineForTheDaemonLog() {
        assertEquals("unknown", DiLink5AppBootClient.oneLine(null));
        assertEquals("unknown", DiLink5AppBootClient.oneLine(""));
        assertEquals("SecurityException denied by uid 1000",
                DiLink5AppBootClient.oneLine("SecurityException denied\n\tby uid 1000\r\n"));
        String longText = new String(new char[400]).replace('\0', 'x');
        assertEquals(160, DiLink5AppBootClient.oneLine(longText).length());
        assertFalse(DiLink5AppBootClient.oneLine("a\nb").contains("\n"));
    }
}
