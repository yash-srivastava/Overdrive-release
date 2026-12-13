package com.overdrive.app.notifications;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.List;

/**
 * Per-event delivery proof of the boot buffer: what isBuffered still queues, what the
 * seal flushed (and what it did not), for callers that record a delivery promise per
 * event — the tyre latch being the reference caller.
 */
public class NotificationBusBootBufferTest {

    private static NotificationEvent event(String tag) {
        return new NotificationEvent("a", NotificationEvent.Severity.WARN, tag, "b", "tag-" + tag, null, null);
    }

    private static NotificationEvent eventAt(int i) {
        return event("e" + i);
    }

    /** NotificationBus is a singleton with a private constructor; a fresh instance for tests. */
    private static NotificationBus freshBus() throws Exception {
        Constructor<NotificationBus> c = NotificationBus.class.getDeclaredConstructor();
        c.setAccessible(true);
        return c.newInstance();
    }

    @Test
    public void isBufferedTracksTheQueueAndGoesFalseAtTheSeal() throws Exception {
        NotificationBus bus = freshBus();
        NotificationEvent a = eventAt(0);
        bus.publish(a);
        assertTrue("queued while unsealed", bus.isBuffered(a));
        bus.sealPreSubscribeBuffer();
        assertFalse("the seal empties the buffer; isBuffered no longer applies", bus.isBuffered(a));
    }

    @Test
    public void theSealRecordsExactlyWhatItFlushed() throws Exception {
        NotificationBus bus = freshBus();
        NotificationEvent kept = eventAt(0);
        NotificationEvent evicted = eventAt(1);
        bus.publish(kept);
        bus.publish(evicted);
        // Force exactly one eviction: the 17th publish into a cap-16 buffer.
        for (int i = 2; i <= 16; i++) bus.publish(eventAt(i));
        assertFalse("the oldest was evicted", bus.isBuffered(kept));
        assertTrue("the later one is still queued", bus.isBuffered(evicted));
        bus.sealPreSubscribeBuffer();
        assertTrue("the seal flushed the queued one", bus.isFlushedAtSeal(evicted));
        assertFalse("the evicted one never reached the seal", bus.isFlushedAtSeal(kept));
    }

    @Test
    public void aSealedBusAnswersFlushedNotBuffered() throws Exception {
        NotificationBus bus = freshBus();
        List<NotificationEvent> sink = new ArrayList<>();
        bus.subscribe(sink::add);
        NotificationEvent live = eventAt(0);
        bus.publish(live);
        bus.sealPreSubscribeBuffer();
        assertFalse(bus.isBuffered(live));
        assertTrue("the buffered-then-flushed event counts as flushed", bus.isFlushedAtSeal(live));
    }


    @Test
    public void anEvictedThenSealedFireIsAbsentFromBothProofs() throws Exception {
        // The delivery accounting for an evicted-then-sealed fire: not in the
        // buffer (the seal emptied it) and not in the flush record (it was evicted
        // before the seal). A caller therefore leaves it unsaved — the file stores
        // it un-latched and a restart replays — and never rolls back after the
        // seal (the maintainer's rule: a rollback there would re-send a push the
        // seal may still deliver).
        NotificationBus bus = freshBus();
        NotificationEvent evicted = eventAt(0);
        bus.publish(evicted);                       // queued
        for (int i = 1; i <= 16; i++) bus.publish(eventAt(i));  // force the eviction
        assertFalse("evicted before the seal", bus.isBuffered(evicted));
        bus.sealPreSubscribeBuffer();
        assertFalse("not queued at the sealed bus", bus.isBuffered(evicted));
        assertFalse("not flushed by the seal", bus.isFlushedAtSeal(evicted));
    }

    @Test
    public void dropBufferedRemovesAQueuedEventAndReportsIt() throws Exception {
        NotificationBus bus = freshBus();
        NotificationEvent a = eventAt(0);
        bus.publish(a);
        assertTrue(bus.dropBuffered(a));
        assertFalse("gone from the queue", bus.isBuffered(a));
        assertFalse("dropping a second time reports false", bus.dropBuffered(a));
    }
}
