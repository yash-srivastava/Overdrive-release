package com.overdrive.app.automation.condition;

import static com.overdrive.app.automation.condition.PhoneLinkArbiter.Action.NONE;
import static com.overdrive.app.automation.condition.PhoneLinkArbiter.Action.PUBLISH;
import static com.overdrive.app.automation.condition.PhoneLinkArbiter.Action.SEED;
import static org.junit.Assert.assertEquals;

import com.overdrive.app.monitor.PhoneLink;

import org.junit.Test;

import java.util.Collections;

/** The daemon's read publishes only what the app's relay can't: edges it missed, or everything once it is gone. */
public class PhoneLinkArbiterTest {
    private static final String PHONE = "AA:BB:CC:DD:EE:01";
    private static final long POLL = BluetoothEvent.POLL_MS;

    private long now = 1_000_000L;
    private final PhoneLinkArbiter arbiter = new PhoneLinkArbiter(now);

    @Test
    public void anEdgeTheLiveAppAlreadyRelayedIsNotPublishedAgain() {
        appRelayed();
        assertEquals(NONE, read(off(), "off", ""));
        appRelayed();
        assertEquals(NONE, read(on("Pixel 8"), "on", "Pixel 8"));
        assertEquals(NONE, read(on("Pixel 8"), "on", "Pixel 8"));
    }

    @Test
    public void anEdgeTheLiveAppMissedIsPublishedAfterTheGrace() {
        appRelayed();
        assertEquals(NONE, read(off(), "off", ""));
        assertEquals("one read is not a change", NONE, read(on("Pixel 8"), "off", ""));
        assertEquals(NONE, read(on("Pixel 8"), "off", ""));
        assertEquals(PUBLISH, readAfter(PhoneLinkArbiter.GRACE_MS, on("Pixel 8"), "off", ""));
        assertEquals("app did not relay it", arbiter.reason());
    }

    @Test
    public void theAppRelayingAfterTheEdgeWinsEvenWhenItDisagrees() {
        appRelayed();
        assertEquals(NONE, read(on("Pixel 8"), "on", "Pixel 8"));
        read(off(), "on", "Pixel 8");
        assertEquals(NONE, read(off(), "on", "Pixel 8"));
        appRelayed(); // the app restates its value during the grace
        assertEquals(NONE, readAfter(PhoneLinkArbiter.GRACE_MS, off(), "on", "Pixel 8"));
        assertEquals("no flip-flop against the app", NONE, readAfter(60_000L, off(), "on", "Pixel 8"));
    }

    @Test
    public void aStandingDisagreementWithTheAppIsLeftAlone() {
        appRelayed();
        for (int i = 0; i < 10; i++) assertEquals(NONE, read(off(), "on", "Pixel 8"));
        // Even after the app goes quiet: no edge was read, so nothing to publish.
        assertEquals(NONE, readAfter(PhoneLinkArbiter.APP_LIVE_MS, off(), "on", "Pixel 8"));
    }

    @Test
    public void onceTheAppIsSilentTheDaemonPublishesItsEdgesAtOnce() {
        appRelayed();
        assertEquals(NONE, read(on("Pixel 8"), "on", "Pixel 8"));
        now += PhoneLinkArbiter.APP_LIVE_MS + 1;
        assertEquals(NONE, read(on("Pixel 8"), "on", "Pixel 8"));
        read(off(), "on", "Pixel 8");
        assertEquals(PUBLISH, read(off(), "on", "Pixel 8"));
        assertEquals("app silent", arbiter.reason());
        assertEquals(NONE, read(off(), "off", ""));
        read(on("Pixel 8"), "off", "");
        assertEquals(PUBLISH, read(on("Pixel 8"), "off", ""));
    }

    @Test
    public void anEdgeStillWaitingWhenTheAppGoesSilentIsPublished() {
        appRelayed();
        assertEquals(NONE, read(off(), "off", ""));
        read(on("Pixel 8"), "off", "");
        assertEquals(NONE, read(on("Pixel 8"), "off", ""));
        now += PhoneLinkArbiter.APP_LIVE_MS;
        assertEquals(PUBLISH, read(on("Pixel 8"), "off", ""));
    }

    @Test
    public void unreadableReadsNeverPublishOrBreakTheConfirmation() {
        assertEquals(NONE, readAfter(PhoneLinkArbiter.STARTUP_WAIT_MS, PhoneLink.unknown("x"), null, null));
        assertEquals(NONE, read(off(), "off", ""));
        assertEquals(NONE, read(on("Pixel 8"), "off", ""));
        assertEquals(NONE, read(PhoneLink.unknown("x"), "off", ""));
        assertEquals(PUBLISH, read(on("Pixel 8"), "off", ""));
    }

    @Test
    public void withNothingPublishedTheDaemonSeedsOnlyAfterGivingTheAppItsChance() {
        assertEquals(NONE, read(on("Pixel 8"), null, null));
        assertEquals(NONE, readAfter(PhoneLinkArbiter.STARTUP_WAIT_MS - 2 * POLL, on("Pixel 8"), null, null));
        assertEquals(SEED, readAfter(2 * POLL, on("Pixel 8"), null, null));

        PhoneLinkArbiter fresh = new PhoneLinkArbiter(now);
        fresh.onAppRelay(now); // a live app is about to publish its own value
        assertEquals(NONE, fresh.decide(on("Pixel 8"), null, null, now + PhoneLinkArbiter.STARTUP_WAIT_MS));
    }

    @Test
    public void theFirstReadCorrectsAStaleValueSilentlyOnlyWhenTheAppIsGone() {
        appRelayed();
        now += PhoneLinkArbiter.APP_LIVE_MS + 1;
        arbiter.reset(now);
        assertEquals(SEED, read(off(), "on", "Pixel 8"));
        assertEquals("baseline, app silent", arbiter.reason());

        appRelayed();
        arbiter.reset(now);
        assertEquals(NONE, read(off(), "on", "Pixel 8"));
    }

    @Test
    public void namesFollowTheDaemonOnlyWhileTheAppIsSilentAndNeverToABareAddress() {
        assertEquals(NONE, readAfter(PhoneLinkArbiter.STARTUP_WAIT_MS, on(null), "on", "Pixel 8"));
        read(on("Pixel 8 Pro"), "on", "Pixel 8");
        assertEquals(PUBLISH, read(on("Pixel 8 Pro"), "on", "Pixel 8"));
        assertEquals("name changed, app silent", arbiter.reason());
        read(on(null), "on", "Pixel 8 Pro");
        assertEquals("a bare address never replaces a name", NONE, read(on(null), "on", "Pixel 8 Pro"));

        appRelayed();
        read(on("Pixel 8"), "on", "Pixel 8 Pro");
        assertEquals("a live app owns the name", NONE, read(on("Pixel 8"), "on", "Pixel 8 Pro"));
    }

    @Test
    public void aRestartDropsAnEdgeLeftWaitingFromBefore() {
        appRelayed();
        assertEquals(NONE, read(off(), "off", ""));
        read(on("Pixel 8"), "off", "");
        assertEquals(NONE, read(on("Pixel 8"), "off", ""));
        now += PhoneLinkArbiter.APP_LIVE_MS + 1;
        arbiter.reset(now);
        assertEquals("seen before the rule came back: a baseline, not a trigger",
                SEED, read(on("Pixel 8"), "off", ""));
    }

    private void appRelayed() {
        arbiter.onAppRelay(now);
    }

    private PhoneLinkArbiter.Action read(PhoneLink.Snapshot s, String state, String name) {
        return readAfter(POLL, s, state, name);
    }

    private PhoneLinkArbiter.Action readAfter(long ms, PhoneLink.Snapshot s, String state, String name) {
        now += ms;
        return arbiter.decide(s, state, name, now);
    }

    private static PhoneLink.Snapshot on(String name) {
        PhoneLink.Inputs in = new PhoneLink.Inputs();
        in.radio = PhoneLink.RADIO_ON;
        in.proxies.put(PhoneLink.HEADSET_CLIENT, Collections.singletonList(new PhoneLink.Device(PHONE, name)));
        return PhoneLink.resolve(in);
    }

    private static PhoneLink.Snapshot off() {
        PhoneLink.Inputs in = new PhoneLink.Inputs();
        in.radio = PhoneLink.RADIO_OFF;
        return PhoneLink.resolve(in);
    }
}
