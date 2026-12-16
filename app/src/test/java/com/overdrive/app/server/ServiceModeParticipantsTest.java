package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Features that pause for a Service Mode visit: many named participants, called back off the manager's lock. */
public class ServiceModeParticipantsTest {
    private final List<String> calls = new CopyOnWriteArrayList<>();

    @Before
    public void setUp() {
        ServiceModeParticipants.resetForTest();
    }

    @After
    public void tearDown() {
        ServiceModeParticipants.resetForTest();
    }

    private ServiceModeParticipants.Participant recorder(String name) {
        return new ServiceModeParticipants.Participant() {
            @Override public void onVisitChanged(boolean active, boolean hidden) {
                calls.add(name + ":" + active + ":" + hidden);
            }
        };
    }

    @Test
    public void registerCallsBackWithCurrentState() {
        ServiceModeParticipants.register("a", recorder("a"));
        ServiceModeParticipants.drainForTest();
        assertEquals(List.of("a:false:false"), calls);

        ServiceModeParticipants.dispatch(true, true);
        ServiceModeParticipants.register("b", recorder("b"));
        ServiceModeParticipants.drainForTest();
        assertEquals(List.of("a:false:false", "a:true:true", "b:true:true"), calls);
    }

    @Test
    public void dispatchOnlyOnChange() {
        ServiceModeParticipants.register("a", recorder("a"));
        ServiceModeParticipants.dispatch(true, false);
        ServiceModeParticipants.dispatch(true, false);
        ServiceModeParticipants.dispatch(true, true);
        ServiceModeParticipants.dispatch(false, false);
        ServiceModeParticipants.drainForTest();
        assertEquals(List.of("a:false:false", "a:true:false", "a:true:true", "a:false:false"), calls);
    }

    @Test
    public void refusalInRegistrationOrder() {
        ServiceModeParticipants.register("quiet", new ServiceModeParticipants.Participant() {});
        ServiceModeParticipants.register("first", refusing("first says no"));
        ServiceModeParticipants.register("second", refusing("second says no"));
        assertEquals("first says no", ServiceModeParticipants.firstRefusal());
        ServiceModeParticipants.unregister("first");
        assertEquals("second says no", ServiceModeParticipants.firstRefusal());
        ServiceModeParticipants.unregister("second");
        assertNull(ServiceModeParticipants.firstRefusal());
    }

    @Test
    public void blankRefusalMeansAllowed() {
        ServiceModeParticipants.register("blank", refusing("   "));
        assertNull(ServiceModeParticipants.firstRefusal());
    }

    @Test
    public void throwingParticipantIgnored() {
        ServiceModeParticipants.register("bad", new ServiceModeParticipants.Participant() {
            @Override public String refusal() { throw new IllegalStateException("boom"); }
            @Override public void onVisitChanged(boolean active, boolean hidden) { throw new IllegalStateException("boom"); }
        });
        ServiceModeParticipants.register("good", recorder("good"));
        assertNull(ServiceModeParticipants.firstRefusal());
        ServiceModeParticipants.dispatch(true, true);
        ServiceModeParticipants.drainForTest();
        assertEquals(List.of("good:false:false", "good:true:true"), calls);
    }

    @Test
    public void sameNameReplaces() {
        ServiceModeParticipants.register("x", refusing("old"));
        ServiceModeParticipants.register("x", refusing("new"));
        assertEquals("new", ServiceModeParticipants.firstRefusal());
    }

    @Test
    public void invalidRegistrationsIgnored() {
        ServiceModeParticipants.register(null, refusing("no"));
        ServiceModeParticipants.register("", refusing("no"));
        ServiceModeParticipants.register("n", null);
        assertNull(ServiceModeParticipants.firstRefusal());
    }

    @Test
    public void participantsResetDrainsPendingCalls() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<String> before = new CopyOnWriteArrayList<>();
        ServiceModeParticipants.register("held", new ServiceModeParticipants.Participant() {
            @Override public void onVisitChanged(boolean active, boolean hidden) {
                before.add(active + ":" + hidden);
                if (!hidden) return;
                inside.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        // One call is running (held), and one more is queued behind it, when the reset comes.
        ServiceModeParticipants.dispatch(true, true);
        assertTrue(inside.await(5, TimeUnit.SECONDS));
        ServiceModeParticipants.dispatch(false, false);
        Thread reset = new Thread(ServiceModeParticipants::resetForTest, "reset");
        reset.start();
        reset.join(300);
        release.countDown();
        reset.join(10_000);
        assertFalse(reset.isAlive());

        // Every call was delivered before the reset finished: none dropped, none left to run into the next test.
        assertEquals(List.of("false:false", "true:true", "false:false"), before);
        ServiceModeParticipants.register("next", recorder("next"));
        ServiceModeParticipants.drainForTest();
        assertEquals("only what happened after the reset", List.of("next:false:false"), calls);
    }

    @Test
    public void startGuardWrapperUsesRegistry() {
        ServiceModeManager.setStartGuard(() -> "no");
        assertEquals("no", ServiceModeParticipants.firstRefusal());
        ServiceModeManager.setStartGuard(() -> "changed");
        assertEquals("changed", ServiceModeParticipants.firstRefusal());
        ServiceModeManager.setStartGuard(null);
        assertNull(ServiceModeParticipants.firstRefusal());
    }

    private static ServiceModeParticipants.Participant refusing(String why) {
        return new ServiceModeParticipants.Participant() {
            @Override public String refusal() { return why; }
        };
    }
}
