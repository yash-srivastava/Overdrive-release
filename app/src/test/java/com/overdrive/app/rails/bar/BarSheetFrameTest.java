package com.overdrive.app.rails.bar;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * portrait: the open sheet follows the screen turning (BYD's rotating centre screens): shown again over the turned
 * display, so the launcher's climate panel, Seat memory picker and the top band's panels lay out for it, instead of
 * keeping the landscape frame they opened with. Only while it is open, and only when something changed.
 */
public class BarSheetFrameTest {
    @Test
    public void aTurnWhileOpen_showsItAgainOverTheTurnedDisplay() {
        BarSheetFrame f = new BarSheetFrame();
        f.opened(1920, 1080, 0, 0);
        assertTrue(f.follow(1080, 1920, 0, 0));
        // once: the band's relayout and the display listener both look
        assertFalse(f.follow(1080, 1920, 0, 0));
        // and back again
        assertTrue(f.follow(1920, 1080, 0, 0));
    }

    @Test
    public void nothingChanged_nothingToDo() {
        BarSheetFrame f = new BarSheetFrame();
        f.opened(1920, 1080, 0, 0);
        // the band laid out again for its own reasons (auto-hide, a reveal): the sheet stays as it is
        assertFalse(f.follow(1920, 1080, 0, 0));
    }

    @Test
    public void aBydBarWriteThatMovesTheOrigin_movesTheSheetToo() {
        BarSheetFrame f = new BarSheetFrame();
        f.opened(1920, 1080, 0, 0);
        // turned: Android turned the overscan to a side with the screen
        assertTrue(f.follow(1080, 1920, 44, 0));
        // the band's overscan written to the screen's bottom: the windows are placed from there now
        assertTrue(f.follow(1080, 1920, 0, 0));
    }

    @Test
    public void closed_followsNothing_andOpensOnTheDisplayAsItStands() {
        BarSheetFrame f = new BarSheetFrame();
        assertFalse(f.follow(1080, 1920, 0, 0)); // never opened
        f.opened(1920, 1080, 0, 0);
        f.closed();
        // turned while closed: the next open is shown over the turned display anyway
        assertFalse(f.follow(1080, 1920, 0, 0));
        f.opened(1080, 1920, 0, 0);
        assertFalse(f.follow(1080, 1920, 0, 0));
        assertTrue(f.follow(1920, 1080, 0, 0));
    }
}
