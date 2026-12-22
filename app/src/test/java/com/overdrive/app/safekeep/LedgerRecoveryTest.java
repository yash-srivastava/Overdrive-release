package com.overdrive.app.safekeep;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Calendar;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * A SafeKeep ledger that no longer opens is replaced instead of keeping SafeKeep off, and the loss is
 * marked for the owner's policy: evidence is checked again over its backfill, driving footage only from
 * the loss on, and the loss period's mobile data counts as used up until its reset day.
 */
public class LedgerRecoveryTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static final long DAY = 86_400_000L;

    private String url() {
        return "jdbc:h2:file:" + new File(temp.getRoot(), "safekeep").getAbsolutePath()
                + ";FILE_LOCK=FS;TRACE_LEVEL_FILE=0;DB_CLOSE_ON_EXIT=FALSE";
    }

    /** A ledger with a record, then both header copies gone: H2 answers 90030. */
    private void corruptLedger() throws Exception {
        Ledger seed = new Ledger(url());
        assertTrue(seed.open());
        seed.putKv("since.archive.d1", "123");
        seed.close();
        try (RandomAccessFile f = new RandomAccessFile(new File(temp.getRoot(), "safekeep.mv.db"), "rw")) {
            f.write(new byte[8192]);
        }
    }

    private File incident() {
        File[] found = temp.getRoot().listFiles((d, n) -> n.startsWith("safekeep.corrupt-"));
        assertTrue(found != null && found.length >= 1);
        return found[0];
    }

    private static long at(int year, int month, int day) {
        Calendar c = Calendar.getInstance();
        c.clear();
        c.set(year, month - 1, day, 12, 0, 0);
        return c.getTimeInMillis();
    }

    @Test
    public void aReplacedLedgerIsMarkedWithTheTimeOfTheLoss() throws Exception {
        corruptLedger();
        Ledger ledger = new Ledger(url());
        assertTrue(ledger.open());
        File incident = incident();
        String lossMs = incident.getName().substring("safekeep.corrupt-".length());
        assertEquals(lossMs, ledger.kv(Ledger.RESET_ARCHIVE));
        assertEquals(lossMs, ledger.kv(Ledger.RESET_BUDGET));
        assertEquals(incident.getName(), ledger.kv(Ledger.RESET_SEEN));
        ledger.close();
    }

    @Test
    public void marksLostBeforeTheyWereWrittenAreWrittenByTheNextOpen() throws Exception {
        corruptLedger();
        Ledger first = new Ledger(url());
        assertTrue(first.open());
        // As if the process died between the file swap and the marks.
        first.putKv(Ledger.RESET_ARCHIVE, "");
        first.putKv(Ledger.RESET_BUDGET, "");
        first.putKv(Ledger.RESET_SEEN, "");
        first.close();

        Ledger next = new Ledger(url());
        assertTrue(next.open());
        assertEquals(incident().getName(), next.kv(Ledger.RESET_SEEN));
        assertTrue(!next.kv(Ledger.RESET_BUDGET).isEmpty());
        next.close();
    }

    @Test
    public void anAcknowledgedLossIsNotMarkedAgain() throws Exception {
        corruptLedger();
        Ledger first = new Ledger(url());
        assertTrue(first.open());
        first.putKv(Ledger.RESET_BUDGET, "");
        first.close();

        Ledger next = new Ledger(url());
        assertTrue(next.open());
        assertEquals("", next.kv(Ledger.RESET_BUDGET));
        next.close();
    }

    @Test
    public void aNewLossIsMarkedWhateverTheTimeInItsCopysName() throws Exception {
        corruptLedger();
        Ledger first = new Ledger(url());
        assertTrue(first.open());
        String acknowledged = incident().getName();
        first.putKv(Ledger.RESET_ARCHIVE, "");
        first.putKv(Ledger.RESET_BUDGET, "");
        first.close();
        // A later replacement under the pre-2026 boot clock names its copy with that clock.
        File early = new File(temp.getRoot(), "safekeep.corrupt-1577836800000");
        assertTrue(early.mkdir());

        Ledger next = new Ledger(url());
        assertTrue(next.open());
        assertEquals("1", next.kv(Ledger.RESET_ARCHIVE));
        assertEquals("1", next.kv(Ledger.RESET_BUDGET));
        assertTrue(next.kv(Ledger.RESET_SEEN).contains(early.getName()));
        assertTrue(next.kv(Ledger.RESET_SEEN).contains(acknowledged));
        next.close();
    }

    @Test
    public void aLossWithAnUnsetClockIsNotTimedByAnOlderCopy() throws Exception {
        // An empty replacement also loses the acknowledgements: an October copy looks new again.
        assertTrue(new File(temp.getRoot(), "safekeep.corrupt-" + at(2026, 10, 15)).mkdir());
        assertTrue(new File(temp.getRoot(), "safekeep.corrupt-1577836800000").mkdir());
        Ledger ledger = new Ledger(url());
        assertTrue(ledger.open());
        assertEquals("1", ledger.kv(Ledger.RESET_BUDGET));
        assertEquals("1", ledger.kv(Ledger.RESET_ARCHIVE));
        ledger.close();
    }

    @Test
    public void aHealthyLedgerIsNotMarked() throws Exception {
        Ledger ledger = new Ledger(url());
        assertTrue(ledger.open());
        assertNull(ledger.kv(Ledger.RESET_ARCHIVE));
        assertNull(ledger.kv(Ledger.RESET_BUDGET));
        ledger.close();
    }

    @Test
    public void drivingFootageIsOnlyFetchedFromTheLossOn() {
        long now = 1_790_000_000_000L;
        // A fresh ledger anchors at now: the 7-day backfill reaches back a week...
        assertEquals(now - 7 * DAY, Maintenance.windowStart(now, 7, now, 0L));
        // ...but not past the moment the ledger was lost.
        assertEquals(now - 3_600_000L, Maintenance.windowStart(now, 7, now, now - 3_600_000L));
        // An old anchor with no backfill still stops at the 30-day floor.
        assertEquals(now - 30 * DAY, Maintenance.windowStart(now - 100 * DAY, 0, now, 0L));
    }

    @Test
    public void theMonthOfTheLossCountsAsUsedUpUntilItsReset() {
        long now = at(2026, 12, 22);
        String period = "2026-12-01";
        assertTrue(Engine.lostPeriodHold(Long.toString(at(2026, 12, 5)), period, now, 1, true));
        assertTrue(Engine.lostPeriodHold("1", period, now, 1, true));
        // Until the clock is set the period is unknown: it holds.
        assertTrue(Engine.lostPeriodHold("1", period, now, 1, false));
        // The next period counts normally, and the mark is cleared.
        assertTrue(!Engine.lostPeriodHold(Long.toString(at(2026, 11, 20)), period, now, 1, true));
        assertTrue(!Engine.lostPeriodHold("", period, now, 1, true));
    }

    @Test
    public void theRepairHoldIsNamedOnThePageAndInTheLanes() throws Exception {
        String engine = read("app/src/main/java/com/overdrive/app/safekeep/Engine.java");
        assertTrue(engine.contains("return mobileHeldAfterLoss() ? \"mobile_repair\" : \"mobile_cap\";"));
        assertTrue(engine.contains(".put(\"heldAfterRepair\", c.limits.mobileCapMb > 0 && mobileHeldAfterLoss())"));
        for (String js : new String[] {"safekeep-common.js", "safekeep-badges.js"}) {
            assertTrue(js, read("app/src/main/assets/web/shared/" + js)
                    .contains("mobile_repair: t('safekeep.r_mobile_repair'"));
        }
        assertTrue(read("app/src/main/assets/web/shared/safekeep.js").contains("if (mob.heldAfterRepair) {"));
        String en = read("app/src/main/assets/web/i18n/en.json");
        assertTrue(en.contains("\"r_mobile_repair\"") && en.contains("\"mobile_held_repair\""));
    }

    private static String read(String relative) throws Exception {
        Path p = Paths.get(relative);
        if (!Files.exists(p)) p = Paths.get("..").resolve(relative);
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    @Test
    public void theLossBelongsToItsOwnPeriod() {
        long now = at(2026, 12, 22);
        assertEquals("", Engine.lostPeriod("", now, 1, true));
        assertEquals("", Engine.lostPeriod(null, now, 1, true));
        // The clock is not set yet: the period cannot be known.
        assertNull(Engine.lostPeriod("1", now, 1, false));
        // A loss under an unset clock belongs to the period of the first set clock.
        assertEquals("2026-12-01", Engine.lostPeriod("1", now, 1, true));
        assertEquals("2026-12-01", Engine.lostPeriod(Long.toString(at(2026, 12, 5)), now, 1, true));
        // A loss in an earlier period: the current period's count is its own.
        assertEquals("2026-11-01", Engine.lostPeriod(Long.toString(at(2026, 11, 20)), now, 1, true));
    }
}
