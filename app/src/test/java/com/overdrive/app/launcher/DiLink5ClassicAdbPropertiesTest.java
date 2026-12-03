package com.overdrive.app.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Test;

public class DiLink5ClassicAdbPropertiesTest {

    private static final String WIRELESS = DiLink5ClassicAdbProperties.WIRELESS_SWITCH;
    private static final String PERSIST_PORT = DiLink5ClassicAdbProperties.PERSIST_TCP_PORT;
    private static final String SERVICE_PORT = DiLink5ClassicAdbProperties.SERVICE_TCP_PORT;
    private static final String TRIGGER = DiLink5ClassicAdbProperties.TRIGGER;
    private static final DiLink5ClassicAdbProperties.Scope PERSISTENT =
            DiLink5ClassicAdbProperties.Scope.PERSISTENT;
    private static final DiLink5ClassicAdbProperties.Scope VOLATILE =
            DiLink5ClassicAdbProperties.Scope.VOLATILE;

    /** Map-backed property service that records every write. */
    private static final class FakeService implements DiLink5ClassicAdbProperties.Properties {
        final Map<String, String> values = new HashMap<>();
        final List<String> writes = new ArrayList<>();
        final Set<String> ignoredWrites = new HashSet<>();
        final Set<String> unreadable = new HashSet<>();
        String failOnceOnWrite;
        /** Like failOnceOnWrite, but the write lands before the reply is lost. */
        String applyThenFailOnceOnWrite;
        boolean failed;

        @Override
        public String get(String key) {
            return unreadable.contains(key) ? null : values.getOrDefault(key, "");
        }

        @Override
        public void set(String key, String value) throws Exception {
            String write = key + "=" + value;
            writes.add(write);
            if (write.equals(failOnceOnWrite) && !failed) {
                failed = true;
                throw new IllegalStateException("transport lost");
            }
            if (!ignoredWrites.contains(write)) values.put(key, value);
            if (write.equals(applyThenFailOnceOnWrite) && !failed) {
                failed = true;
                throw new IllegalStateException("reply lost");
            }
        }
    }

    private static final class RecordingSleeper implements DiLink5ClassicAdbProperties.Sleeper {
        final List<Long> sleeps = new ArrayList<>();
        boolean interruptFirst;

        @Override
        public void sleep(long ms) throws InterruptedException {
            sleeps.add(ms);
            if (interruptFirst && sleeps.size() == 1) throw new InterruptedException();
        }
    }

    private static FakeService configuredUnit() {
        FakeService service = new FakeService();
        service.values.put(WIRELESS, "true");
        service.values.put(PERSIST_PORT, "5555");
        service.values.put(SERVICE_PORT, "5555");
        service.values.put(TRIGGER, "1");
        return service;
    }

    @Test
    public void freshUnitGetsConfigWritesThenARisingEdge() throws Exception {
        FakeService service = new FakeService();
        RecordingSleeper sleeper = new RecordingSleeper();

        DiLink5ClassicAdbProperties.Outcome outcome =
                DiLink5ClassicAdbProperties.apply(service, sleeper, PERSISTENT);

        assertSame(DiLink5ClassicAdbProperties.Status.VERIFIED, outcome.status);
        assertEquals(Arrays.asList(
                WIRELESS + "=true", PERSIST_PORT + "=5555", SERVICE_PORT + "=5555", TRIGGER + "=1"),
                service.writes);
        assertEquals(Arrays.asList(DiLink5ClassicAdbProperties.TRIGGER_ON_SETTLE_MS), sleeper.sleeps);
        assertEquals(Arrays.asList(WIRELESS, PERSIST_PORT, SERVICE_PORT, TRIGGER), outcome.written);
    }

    @Test
    public void configuredUnitOnlyPulsesTheTrigger() throws Exception {
        FakeService service = configuredUnit();
        RecordingSleeper sleeper = new RecordingSleeper();

        DiLink5ClassicAdbProperties.Outcome outcome =
                DiLink5ClassicAdbProperties.apply(service, sleeper, PERSISTENT);

        assertSame(DiLink5ClassicAdbProperties.Status.VERIFIED, outcome.status);
        assertEquals(Arrays.asList(TRIGGER + "=0", TRIGGER + "=1"), service.writes);
        assertEquals(Arrays.asList(
                DiLink5ClassicAdbProperties.TRIGGER_OFF_SETTLE_MS,
                DiLink5ClassicAdbProperties.TRIGGER_ON_SETTLE_MS), sleeper.sleeps);
        assertEquals("verified wrote trigger", outcome.detail);
    }

    @Test
    public void ignoredOffWriteLeavesTheTriggerOnAndSkipsThePulse() throws Exception {
        FakeService service = configuredUnit();
        service.ignoredWrites.add(TRIGGER + "=0");
        RecordingSleeper sleeper = new RecordingSleeper();

        DiLink5ClassicAdbProperties.Outcome outcome =
                DiLink5ClassicAdbProperties.apply(service, sleeper, PERSISTENT);

        assertSame(DiLink5ClassicAdbProperties.Status.TRIGGER_STUCK, outcome.status);
        assertEquals("1", service.values.get(TRIGGER));
        assertEquals(Arrays.asList(TRIGGER + "=0", TRIGGER + "=1"), service.writes);
        assertTrue(sleeper.sleeps.isEmpty());
    }

    @Test
    public void propertyThatDoesNotStickIsReportedNotVerified() throws Exception {
        FakeService service = new FakeService();
        service.ignoredWrites.add(PERSIST_PORT + "=5555");

        DiLink5ClassicAdbProperties.Outcome outcome =
                DiLink5ClassicAdbProperties.apply(service, new RecordingSleeper(), PERSISTENT);

        assertSame(DiLink5ClassicAdbProperties.Status.NOT_VERIFIED, outcome.status);
        assertEquals("not verified: persistPort=''", outcome.detail);
    }

    @Test
    public void unreadableReadBackIsNeverVerified() throws Exception {
        FakeService service = new FakeService();
        service.unreadable.add(TRIGGER);

        DiLink5ClassicAdbProperties.Outcome outcome =
                DiLink5ClassicAdbProperties.apply(service, new RecordingSleeper(), PERSISTENT);

        assertSame(DiLink5ClassicAdbProperties.Status.NOT_VERIFIED, outcome.status);
        assertTrue(outcome.detail, outcome.detail.contains("trigger='?'"));
    }

    @Test
    public void interruptAfterTheOffWritePutsTheTriggerBackOn() {
        FakeService service = configuredUnit();
        RecordingSleeper sleeper = new RecordingSleeper();
        sleeper.interruptFirst = true;

        try {
            DiLink5ClassicAdbProperties.apply(service, sleeper, PERSISTENT);
            fail("interrupt must propagate");
        } catch (Exception expected) {
            assertTrue(expected instanceof InterruptedException);
        }
        assertEquals("1", service.values.get(TRIGGER));
        assertEquals(Arrays.asList(TRIGGER + "=0", TRIGGER + "=1"), service.writes);
    }

    @Test
    public void failedOnWriteIsRetriedOnceSoTheTriggerIsNotLeftOff() {
        FakeService service = configuredUnit();
        service.failOnceOnWrite = TRIGGER + "=1";

        try {
            DiLink5ClassicAdbProperties.apply(service, new RecordingSleeper(), PERSISTENT);
            fail("transport failure must propagate");
        } catch (Exception expected) {
            assertEquals("transport lost", expected.getMessage());
        }
        assertEquals("1", service.values.get(TRIGGER));
        assertEquals(Arrays.asList(TRIGGER + "=0", TRIGGER + "=1", TRIGGER + "=1"), service.writes);
    }

    @Test
    public void triggerThatIsAlreadyOffIsNotSwitchedOffAgain() throws Exception {
        FakeService service = configuredUnit();
        service.values.put(TRIGGER, "0");

        DiLink5ClassicAdbProperties.Outcome outcome =
                DiLink5ClassicAdbProperties.apply(service, new RecordingSleeper(), PERSISTENT);

        assertSame(DiLink5ClassicAdbProperties.Status.VERIFIED, outcome.status);
        assertEquals(Arrays.asList(TRIGGER + "=1"), service.writes);
    }

    @Test
    public void onlyTheFourBydKeysAreEverWritten() throws Exception {
        Set<String> allowed = new HashSet<>(Arrays.asList(
                WIRELESS + "=true", PERSIST_PORT + "=5555", SERVICE_PORT + "=5555",
                TRIGGER + "=1", TRIGGER + "=0"));
        for (FakeService service : Arrays.asList(new FakeService(), configuredUnit())) {
            DiLink5ClassicAdbProperties.apply(service, new RecordingSleeper(), PERSISTENT);
            DiLink5ClassicAdbProperties.apply(service, new RecordingSleeper(), VOLATILE);
            for (String write : service.writes) {
                assertTrue("unexpected write " + write, allowed.contains(write));
            }
            assertFalse(service.writes.contains(TRIGGER + "=0") && service.writes.indexOf(TRIGGER + "=0")
                    > service.writes.lastIndexOf(TRIGGER + "=1"));
        }
    }

    @Test
    public void volatileScopeNeverWritesAPersistentProperty() throws Exception {
        FakeService service = new FakeService();
        RecordingSleeper sleeper = new RecordingSleeper();

        DiLink5ClassicAdbProperties.Outcome outcome =
                DiLink5ClassicAdbProperties.apply(service, sleeper, VOLATILE);

        assertSame(DiLink5ClassicAdbProperties.Status.VERIFIED, outcome.status);
        assertEquals(Arrays.asList(SERVICE_PORT + "=5555", TRIGGER + "=1"), service.writes);
        for (String write : service.writes) {
            assertFalse(write, write.startsWith("persist."));
        }
    }

    @Test
    public void volatileScopeVerifiesOnlyItsOwnKeys() throws Exception {
        FakeService service = new FakeService();
        service.values.put(SERVICE_PORT, "5555");
        service.values.put(TRIGGER, "1");

        DiLink5ClassicAdbProperties.Outcome outcome =
                DiLink5ClassicAdbProperties.apply(service, new RecordingSleeper(), VOLATILE);

        assertSame(DiLink5ClassicAdbProperties.Status.VERIFIED, outcome.status);
        assertEquals(Arrays.asList(TRIGGER + "=0", TRIGGER + "=1"), service.writes);
    }

    @Test
    public void offWriteThatLandsButLosesItsReplyIsStillUndone() {
        FakeService service = configuredUnit();
        service.applyThenFailOnceOnWrite = TRIGGER + "=0";

        try {
            DiLink5ClassicAdbProperties.apply(service, new RecordingSleeper(), PERSISTENT);
            fail("lost reply must propagate");
        } catch (Exception expected) {
            assertEquals("reply lost", expected.getMessage());
        }
        assertEquals("1", service.values.get(TRIGGER));
        assertEquals(Arrays.asList(TRIGGER + "=0", TRIGGER + "=1"), service.writes);
    }
}
