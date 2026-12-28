package com.overdrive.app.automation.action;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class OpenAppWindowActionTest {
    @Test public void startResultsThatStartedTheApp() {
        for (int r : new int[] {0, 1, 2, 3}) assertFalse("result " + r, OpenAppWindowAction.notStarted(r));
    }

    @Test public void errorsAndCancelledStartsCountAsNotStarted() {
        for (int r : new int[] {-1, -96, 100, 101, 102}) assertTrue("result " + r, OpenAppWindowAction.notStarted(r));
    }
}
