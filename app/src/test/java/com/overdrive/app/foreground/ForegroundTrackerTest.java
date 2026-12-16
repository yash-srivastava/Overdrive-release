package com.overdrive.app.foreground;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * The front-app tracker runs its task watcher only while a listener is registered (none: nothing started at all), tells
 * each listener every change once with what the package manager says about the app, and stops with the last listener.
 */
public class ForegroundTrackerTest {

    /** A task watcher whose app in front the test sets; its thread is the test's. */
    static final class FakeSource implements ForegroundTracker.Source {
        String front;
        String activity;
        Runnable onChange;
        int starts;
        int stops;
        int reads;
        boolean running;

        @Override public void start(Runnable onChange) {
            this.onChange = onChange;
            starts++;
            running = true;
        }

        @Override public void stop() {
            stops++;
            running = false;
        }

        @Override public String readFront() {
            reads++;
            return front;
        }

        @Override public String frontActivity() {
            return activity;
        }

        @Override public void post(Runnable r) {
            if (running) r.run();
        }

        /** The system says the tasks changed. */
        void change(String pkg) {
            change(pkg, null);
        }

        void change(String pkg, String activity) {
            front = pkg;
            this.activity = activity;
            if (running && onChange != null) onChange.run();
        }
    }

    static final class FakePackages implements ForegroundTracker.Packages {
        @Override public boolean hasLauncherIcon(String pkg) {
            if (pkg.equals("com.broken")) throw new IllegalStateException("package service down");
            return !pkg.startsWith("com.byd.");
        }

        @Override public boolean preinstalled(String pkg) {
            return pkg.startsWith("com.byd.");
        }
    }

    static final class Heard implements ForegroundTracker.Listener {
        final List<String> heard = new ArrayList<>();

        @Override public void onFront(String pkg, boolean hasLauncherIcon, boolean preinstalled) {
            heard.add(pkg + (hasLauncherIcon ? " icon" : "") + (preinstalled ? " firmware" : ""));
        }
    }

    private final List<FakeSource> made = new ArrayList<>();
    private final ForegroundTracker tracker = new ForegroundTracker(() -> {
        FakeSource s = new FakeSource();
        s.front = "com.overdrive.launcher";
        made.add(s);
        return s;
    }, new FakePackages());

    private int starts() {
        int n = 0;
        for (FakeSource s : made) n += s.starts;
        return n;
    }

    @Test
    public void withoutAListenerNothingRuns() {
        assertFalse(tracker.running());
        assertEquals(0, starts());
        // current() still answers, with one read and no watcher started.
        assertEquals("com.overdrive.launcher", tracker.front());
        assertEquals(0, starts());
        assertFalse(tracker.running());
    }

    @Test
    public void listenersStartAndStopTheSource() {
        Heard a = new Heard();
        Heard b = new Heard();
        tracker.add(a);
        assertTrue(tracker.running());
        assertEquals(1, starts());
        // The first read is told at once.
        assertEquals(List.of("com.overdrive.launcher icon"), a.heard);

        tracker.add(b);
        assertEquals("one watcher for every listener", 1, starts());
        assertEquals(List.of("com.overdrive.launcher icon"), b.heard);

        tracker.remove(a);
        assertTrue(tracker.running());
        tracker.remove(b);
        assertFalse(tracker.running());
        FakeSource s = made.get(made.size() - 1);
        assertEquals(1, s.stops);

        // Nothing is told once stopped, and a new listener starts it afresh.
        s.change("com.example.video");
        assertEquals(1, a.heard.size());
        Heard c = new Heard();
        tracker.add(c);
        assertEquals(2, starts());
        assertEquals(1, c.heard.size());
    }

    @Test
    public void eachChangeIsToldOnceWithThePackageFacts() {
        Heard a = new Heard();
        tracker.add(a);
        FakeSource s = made.get(made.size() - 1);
        s.change("com.example.video");
        s.change("com.example.video"); // an activity change in the same app
        s.change("com.byd.avc");
        s.change(null); // unreadable: nothing told
        s.change("com.broken");
        assertEquals(List.of("com.overdrive.launcher icon", "com.example.video icon", "com.byd.avc firmware",
                "com.broken firmware"), a.heard);
        assertEquals("com.broken", tracker.front());
    }

    @Test
    public void anActivityChangeInTheSameAppIsToldWithTheActivity() {
        List<String> heard = new ArrayList<>();
        tracker.add(new ForegroundTracker.Listener() {
            @Override public void onFront(String pkg, boolean icon, boolean preinstalled) {
                heard.add("3-arg " + pkg);
            }

            @Override public void onFront(String pkg, String activity, boolean icon, boolean preinstalled) {
                heard.add(pkg + "/" + activity);
            }
        });
        Heard plain = new Heard();
        tracker.add(plain);
        FakeSource s = made.get(made.size() - 1);
        s.change("com.overdrive.app", "com.overdrive.app.navmap.RoadSenseMapActivity");
        s.change("com.overdrive.app", "com.overdrive.app.ui.MainActivity");
        s.change("com.overdrive.app", "com.overdrive.app.ui.MainActivity");
        assertEquals(List.of("com.overdrive.launcher/null", "com.overdrive.app/com.overdrive.app.navmap.RoadSenseMapActivity",
                "com.overdrive.app/com.overdrive.app.ui.MainActivity"), heard);
        // A listener that only takes the package hears each change too, through the default.
        assertEquals(3, plain.heard.size());
    }

    @Test
    public void aFailingListenerDoesNotStopTheOthers() {
        ForegroundTracker.Listener broken = (pkg, icon, preinstalled) -> {
            throw new IllegalStateException("listener bug");
        };
        Heard a = new Heard();
        tracker.add(broken);
        tracker.add(a);
        made.get(made.size() - 1).change("com.example.maps");
        assertEquals(List.of("com.overdrive.launcher icon", "com.example.maps icon"), a.heard);
    }

    @Test
    public void addingTheSameListenerTwiceAndRemovingAStrangerChangeNothing() {
        Heard a = new Heard();
        tracker.add(a);
        tracker.add(a);
        assertEquals(1, a.heard.size());
        tracker.remove(new Heard());
        assertTrue(tracker.running());
        tracker.remove(a);
        assertFalse(tracker.running());
    }
}
