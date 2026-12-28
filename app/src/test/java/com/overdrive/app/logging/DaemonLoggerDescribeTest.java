package com.overdrive.app.logging;

import static org.junit.Assert.assertEquals;

import java.lang.reflect.InvocationTargetException;
import org.junit.Test;

public class DaemonLoggerDescribeTest {
    @Test
    public void reflectedFailureReportsCauseInsteadOfNull() {
        assertEquals("SecurityException: denied", DaemonLogger.describe(
                new InvocationTargetException(new SecurityException("denied"))));
        assertEquals("IllegalStateException", DaemonLogger.describe(
                new InvocationTargetException(new IllegalStateException())));
    }

    @Test
    public void directFailureWithoutMessageReportsType() {
        assertEquals("IllegalStateException", DaemonLogger.describe(new IllegalStateException()));
        assertEquals("failed", DaemonLogger.describe(new IllegalStateException("failed")));
    }
}
