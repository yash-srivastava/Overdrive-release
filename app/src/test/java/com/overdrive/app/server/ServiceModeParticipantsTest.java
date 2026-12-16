package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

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
