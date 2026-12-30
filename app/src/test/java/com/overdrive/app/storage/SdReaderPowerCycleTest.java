package com.overdrive.app.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

public class SdReaderPowerCycleTest {
    /** The kernel cuts the reader's power {@link #cutAfterMs} after the screen went off. */
    private static final class FakeScreen implements SdReaderPowerCycle.Screen {
        final List<String> calls = new ArrayList<>();
        long now = 1_000L;
        long offAt = -1L;
        long cutAfterMs = 11_000L;
        int wakeFailures;

        @Override public void sleep() { calls.add("sleep"); offAt = now; }
        @Override public boolean isOn() { return offAt < 0; }
        @Override public void wake() {
            calls.add("wake");
            if (wakeFailures-- > 0) throw new IllegalStateException("busy");
            offAt = -1L;
        }
        @Override public void darken() { calls.add("darken"); }
        @Override public long nowMs() { return now; }
        @Override public void pause(long ms) { now += ms; }

        boolean readerThere() { return offAt < 0 || now - offAt < cutAfterMs; }
    }

    @Test
    public void theScreenSleepsUntilTheReaderHasLostItsPower() throws Exception {
        FakeScreen screen = new FakeScreen();
        assertEquals(11_000L, SdReaderPowerCycle.run(screen, screen::readerThere, () -> true));
        assertEquals(Arrays.asList("sleep", "wake", "darken"), screen.calls);
    }

    @Test
    public void aReaderThatKeepsItsPowerIsGivenUpOn() {
        FakeScreen screen = new FakeScreen();
        screen.cutAfterMs = Long.MAX_VALUE;
        assertThrows(SdReaderPowerCycle.StillPoweredException.class,
                () -> SdReaderPowerCycle.run(screen, screen::readerThere, () -> true));
        assertEquals(1_000L + SdReaderPowerCycle.LIMIT_MS, screen.now);
        assertEquals(Arrays.asList("sleep", "wake", "darken"), screen.calls);
    }

    /** The driver is back: the screen comes on at once, and stays lit. */
    @Test
    public void switchingTheCarOnEndsIt() {
        FakeScreen screen = new FakeScreen();
        IOException e = assertThrows(IOException.class,
                () -> SdReaderPowerCycle.run(screen, screen::readerThere, () -> screen.now < 5_000L));
        assertFalse(e instanceof SdReaderPowerCycle.StillPoweredException);
        assertEquals(5_000L, screen.now);
        assertEquals(Arrays.asList("sleep", "wake"), screen.calls);
    }

    @Test
    public void aScreenThatComesOnEndsIt() {
        FakeScreen screen = new FakeScreen();
        IOException e = assertThrows(IOException.class, () -> SdReaderPowerCycle.run(screen, () -> {
            if (screen.now >= 4_000L) screen.offAt = -1L;
            return true;
        }, () -> true));
        assertFalse(e instanceof SdReaderPowerCycle.StillPoweredException);
        assertEquals(4_000L, screen.now);
        assertFalse("it may be the driver's", screen.calls.contains("darken"));
    }

    @Test
    public void wakingIsTriedAgain() throws Exception {
        FakeScreen screen = new FakeScreen();
        screen.wakeFailures = 2;
        SdReaderPowerCycle.run(screen, screen::readerThere, () -> true);
        assertTrue(screen.isOn());
    }

    @Test
    public void aCardThatKeepsFailingIsLeftAlone() {
        SdReaderPowerCycle.Budget budget = new SdReaderPowerCycle.Budget();
        long now = 5_000L;
        for (int i = 0; i < SdReaderPowerCycle.Budget.TRIES; i++) {
            assertTrue(budget.take(now));
            assertFalse(budget.take(now + SdReaderPowerCycle.Budget.GAP_MS - 1));
            now += SdReaderPowerCycle.Budget.GAP_MS;
        }
        assertTrue(budget.isSpent(now));
        assertFalse(budget.take(now));
        assertFalse(budget.isSpent(5_000L + SdReaderPowerCycle.Budget.WINDOW_MS));
        assertTrue(budget.take(5_000L + SdReaderPowerCycle.Budget.WINDOW_MS));
    }

    /** The screen never sleeps in a car that is on, and the head unit restarts only when this has failed. */
    @Test
    public void onlyAParkedCarsScreenSleeps() throws Exception {
        String src = new String(Files.readAllBytes(Paths.get("src/main/java/com/overdrive/app/storage/StorageManager.java")), StandardCharsets.UTF_8);
        int ask = src.indexOf("private void restartStuckReader()");
        int may = src.indexOf("if (!mayRestartReader())", ask);
        int take = src.indexOf("readerRestartBudget.take(now)", ask);
        assertTrue(ask > 0 && may > ask && take > may);
        int conditions = src.indexOf("private boolean mayRestartReader()");
        String body = src.substring(conditions, src.indexOf("\n    }", conditions));
        assertTrue(body.contains("return isCarOff() &&") && body.contains("StealthPanel.isPanelOff("));
        int run = src.indexOf("private boolean runReaderRestart(String volumeId)");
        int unmount = src.indexOf("unmountStuckCard(volumeId);", run);
        assertTrue(run > 0 && unmount > run && src.indexOf("SdReaderPowerCycle.run(screen, partition::exists, StorageManager::isCarOff)", run) > unmount);
        assertTrue(src.indexOf("!sdStuckTold", src.indexOf("private void checkStuckCardRestart()")) > 0);
    }
}
