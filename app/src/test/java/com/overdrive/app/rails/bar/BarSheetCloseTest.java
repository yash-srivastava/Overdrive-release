package com.overdrive.app.rails.bar;

import static org.junit.Assert.assertEquals;

import com.overdrive.rails.bar.BarContract;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * The bar's sheet closing: kept for a fast reopen while its launcher draws it, and with none to (the launcher died,
 * detached or hangs) taking no touch at once and gone, so a touch on the app under it is never swallowed.
 */
public class BarSheetCloseTest {
    private static final int SHEET = BarContract.SURFACE_SHEET;

    /** The window calls, in order. */
    private static final class Calls implements BarClose.Windows {
        final List<String> made = new ArrayList<>();

        @Override public void setTouchable(int id, boolean touchable) { made.add("touchable " + id + " " + touchable); }
        @Override public void hide(int id) { made.add("hide " + id); }
        @Override public void remove(int id) { made.add("remove " + id); }
    }

    @Test
    public void launcherGone_untouchableThenRemovedAtOnce() {
        Calls c = new Calls();
        BarClose.close(c, SHEET, true);
        assertEquals("[touchable " + SHEET + " false, remove " + SHEET + "]", c.made.toString());
    }

    @Test
    public void launcherAlive_hiddenForAFastReopen() {
        Calls c = new Calls();
        BarClose.close(c, SHEET, false);
        assertEquals("[hide " + SHEET + "]", c.made.toString());
    }
}
