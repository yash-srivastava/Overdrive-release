package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** #2337: a DiLink 5 payload can carry a 4-byte clock in front of the CAN data. */
public class DriveModeReportClockPrefixTest {

    private static byte[] report(byte[] payload) {
        byte[] frame = new byte[6 + payload.length];
        frame[2] = 3;
        frame[3] = 0x42;
        System.arraycopy(payload, 0, frame, 6, payload.length);
        return frame;
    }

    @Test
    public void theModeIsReadFromTheDataAfterTheClock() {
        // Data byte 2, high nibble: 1 Eco, 2 Sport, 3/4 Normal.
        byte[] classic = {0, 0, 0x20, 0, 0, 0, 0, 0};
        assertEquals(3, DriveModeReport.decode(report(classic)));
        // The clock's own byte 2 says Eco (0x1x); the data says Sport.
        byte[] prefixed = {0x1E, 0x7D, 0x10, 0x12, 0, 0, 0x20, 0, 0, 0, 0, 0};
        assertEquals(3, DriveModeReport.decode(report(prefixed)));
        byte[] prefixedEco = {0x1E, 0x7D, 0x40, 0x12, 0, 0, 0x10, 0, 0, 0, 0, 0};
        assertEquals(2, DriveModeReport.decode(report(prefixedEco)));
        // A short payload is still unknown, with or without a prefix.
        assertEquals(DriveModeReport.UNKNOWN, DriveModeReport.decode(report(new byte[7])));
        assertEquals(DriveModeReport.UNKNOWN, DriveModeReport.decode(report(new byte[11])));
    }
}
