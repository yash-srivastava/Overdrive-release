package com.overdrive.app.camera;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * BYD's camera app read back from the events log: its view's create, relaunch and finish, and BYD's own exit broadcast
 * (AUTO_EXIT_PANO, which the activity manager logs as am_wtf because BYD sends it unprotected from the system user).
 * The lines are the DiLink 3 Seal's (logcat 2026-12-04 16:11, R to D), in {@code -v epoch} form.
 */
public class BydCameraViewLogTest {
    /** 16:11:00.000 on that day, as wall-clock ms (any fixed number does). */
    private static final long BASE = 1_733_300_000_000L;

    private static String at(long msAfterBase, String rest) {
        long t = BASE + msAfterBase;
        return String.format(java.util.Locale.US, "%d.%03d   625  1645 I %s", t / 1000L, t % 1000L, rest);
    }

    private static final String CREATE = "am_create_activity: [0,177169446,10,com.byd.avc/.AutoVideoActivity,NULL,NULL,"
            + "NULL,276824064]";
    private static final String PANO = "am_wtf  : [0,625,system_server,-1,ActivityManager,Sending non-protected broadcast"
            + " byd.intent.action.pano from system 3770:com.byd.avc/1000 pkg com.byd.avc]";
    private static final String VIDEO_ON = "am_wtf  : [0,625,system_server,-1,ActivityManager,Sending non-protected"
            + " broadcast byd.intent.action.AUTO_VIDEO_ON from system 3770:com.byd.avc/1000 pkg com.byd.avc]";
    private static final String EXIT_PANO = "am_wtf  : [0,625,system_server,-1,ActivityManager,Sending non-protected"
            + " broadcast byd.intent.action.AUTO_EXIT_PANO from system 3770:com.byd.avc/1000 pkg com.byd.avc]";
    private static final String FINISH = "am_finish_activity: [0,177169446,10,com.byd.avc/.AutoVideoActivity,app-request]";
    private static final String RELAUNCH = "am_relaunch_resume_activity: [0,177169446,10,com.byd.avc/.AutoVideoActivity]";
    private static final String OTHER_RELAUNCH =
            "am_relaunch_resume_activity: [0,58024942,5,com.jazibkhan.equalizer/.ui.activities.MainActivity]";

    @Test
    public void aViewBydClosedItselfReadsAsCreatedExitAndFinish() {
        BydCameraViewLog log = new BydCameraViewLog();
        log.add(at(27_499L, CREATE));
        log.add(at(28_657L, PANO));
        log.add(at(28_769L, VIDEO_ON));
        log.add(at(28_783L, VIDEO_ON));
        log.add(at(31_633L, EXIT_PANO));
        log.add(at(31_637L, EXIT_PANO));
        log.add(at(31_664L, FINISH));
        log.add(at(31_700L, "am_pss  : [3770,1000,com.byd.avc,48000000,40000000,0,52000000,0,1,8]"));

        assertEquals(1, log.count(BydCameraViewLog.CREATED));
        assertEquals("the doubled broadcast is one exit", 1, log.count(BydCameraViewLog.EXIT_PANO));
        assertEquals(1, log.count(BydCameraViewLog.FINISHED));
        assertEquals(0, log.count(BydCameraViewLog.RELAUNCHED));
        assertEquals(8, log.lines());
        // R to D was heard at 16:11:27.633.
        assertEquals("view created (-0.1 s), AUTO_EXIT_PANO (+4.0 s), finished (+4.0 s)",
                log.describe(BASE + 27_633L));
    }

    @Test
    public void aRelaunchOfBydsViewIsNamedButAnotherAppsIsNot() {
        BydCameraViewLog log = new BydCameraViewLog();
        log.add(at(1_000L, CREATE));
        log.add(at(4_000L, OTHER_RELAUNCH));
        log.add(at(5_900L, RELAUNCH));
        log.add(at(9_000L, RELAUNCH));
        assertEquals(2, log.count(BydCameraViewLog.RELAUNCHED));
        assertEquals(BASE + 5_900L, log.firstAt(BydCameraViewLog.RELAUNCHED));
        assertEquals("view created (-2.0 s), relaunched 2x (first +2.9 s), no AUTO_EXIT_PANO",
                log.describe(BASE + 3_000L));
    }

    @Test
    public void bydsAppProcessStartingAndDyingIsCounted() {
        BydCameraViewLog log = new BydCameraViewLog();
        log.add(at(0L, "am_proc_start: [0,3770,1000,com.byd.avc,activity,{com.byd.avc/com.byd.avc.AutoVideoActivity}]"));
        log.add(at(10_000L, "am_proc_died: [0,3770,com.byd.avc,900,17]"));
        log.add(at(20_000L, "am_proc_start: [0,4100,10067,com.overdrive.launcher,activity,{x/y}]"));
        assertEquals(1, log.count(BydCameraViewLog.PROCESS_STARTED));
        assertEquals(1, log.count(BydCameraViewLog.PROCESS_DIED));
        assertEquals("no AUTO_EXIT_PANO, app process started (+0.0 s), app process died (+10.0 s)",
                log.describe(BASE));
    }

    @Test
    public void nothingFromBydStillSaysThereWasNoExit() {
        BydCameraViewLog log = new BydCameraViewLog();
        log.add(at(0L, OTHER_RELAUNCH));
        assertEquals(1, log.lines());
        assertEquals("no AUTO_EXIT_PANO", log.describe(BASE));
    }

    @Test
    public void linesThatAreNotTheLogsCountAsUnreadable() {
        BydCameraViewLog log = new BydCameraViewLog();
        log.add("logcat: Invalid filter expression");
        log.add("--------- beginning of events");
        log.add(null);
        assertEquals(0, log.lines());
        log.add(at(0L, CREATE));
        assertEquals(1, log.lines());
        log.clear();
        assertEquals(0, log.lines());
        assertEquals(0, log.count(BydCameraViewLog.CREATED));
    }

    @Test
    public void theTimeIsReadFromTheEpochColumn() {
        assertEquals(1_733_300_491_633L, BydCameraViewLog.epochMsOf("1733300491.633   625  1645 I am_wtf  : [x]"));
        assertEquals(1_733_300_491_633L, BydCameraViewLog.epochMsOf("   1733300491.633 625 I x"));
        assertEquals(1_733_300_491_600L, BydCameraViewLog.epochMsOf("1733300491.6 x"));
        assertEquals(1_733_300_491_633L, BydCameraViewLog.epochMsOf("1733300491.633999 x"));
        assertEquals(-1L, BydCameraViewLog.epochMsOf("12-04 16:11:31.633   625  1645 I am_wtf"));
        assertEquals(-1L, BydCameraViewLog.epochMsOf("1733300491 x"));
        assertEquals(-1L, BydCameraViewLog.epochMsOf(""));
    }

    @Test
    public void theKindIsTakenFromTheTag() {
        assertEquals(BydCameraViewLog.EXIT_PANO, BydCameraViewLog.kindOf(at(0L, EXIT_PANO)));
        assertEquals(-1, BydCameraViewLog.kindOf(at(0L, PANO)));
        assertEquals(-1, BydCameraViewLog.kindOf(at(0L, VIDEO_ON)));
        assertEquals(BydCameraViewLog.CREATED, BydCameraViewLog.kindOf(at(0L, CREATE)));
        assertEquals(BydCameraViewLog.FINISHED, BydCameraViewLog.kindOf(at(0L, FINISH)));
        assertEquals(BydCameraViewLog.RELAUNCHED, BydCameraViewLog.kindOf(at(0L, RELAUNCH)));
        assertEquals(BydCameraViewLog.RELAUNCHED, BydCameraViewLog.kindOf(at(0L,
                "am_relaunch_activity: [0,1,2,com.byd.avc/.AutoVideoActivity]")));
        assertEquals("BYD's other screens' broadcasts are not its view's exit", -1, BydCameraViewLog.kindOf(at(0L,
                "am_wtf  : [0,625,system_server,-1,ActivityManager,Sending non-protected broadcast"
                        + " byd.intent.action.APP_BRIGHTNESS from system 3770:com.byd.avc/1000 pkg com.byd.avc]")));
    }

    @Test
    public void secondsAreSigned() {
        assertEquals("+2.0 s", BydCameraViewLog.signedSeconds(2_000L));
        assertEquals("-0.3 s", BydCameraViewLog.signedSeconds(-300L));
        assertEquals("+0.0 s", BydCameraViewLog.signedSeconds(0L));
    }
}
