package com.overdrive.app.remoteaccess;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.remoteaccess.ParkedPhoneAudioGuard.Link;

import org.junit.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * Whatever happens while the car is parked, a drive gets the phone's calls and music back exactly as they were (#2661):
 * random crashes, Bluetooth outages, failed saves, option and power changes, arrivals and refusals.
 */
public class ParkedPhoneAudioGuardRandomTest {
    private static final String PHONE = "AA:BB:CC:DD:EE:FF";
    private static final int[] PRIORITIES = {-1, 0, 100, 1000};

    @Test public void everyParkEndsWithCallsAndMusicAsTheyWere() {
        for (int seed = 0; seed < 4_000; seed++) new Car(seed).run();
    }

    private static final class Car implements ParkedPhoneAudioGuard.Platform, ParkedPhoneAudioGuard.Store {
        final Random random;
        final String name;
        final int callsBefore, musicBefore;
        int calls, music, power;
        boolean callsUp, musicUp, near = true, ready = true, readyAnswers, savesFail, option = true, collector = true;
        Link link = Link.NONE;
        long now = 100_000L;
        Map<String, ParkedPhoneAudioGuard.Record> saved = new HashMap<>();
        ParkedPhoneAudioGuard guard = process();

        Car(int seed) {
            random = new Random(seed);
            name = "seed " + seed;
            calls = callsBefore = PRIORITIES[random.nextInt(PRIORITIES.length)];
            music = musicBefore = PRIORITIES[random.nextInt(PRIORITIES.length)];
        }

        ParkedPhoneAudioGuard process() {
            return new ParkedPhoneAudioGuard(this, this, () -> now, line -> {}, null);
        }

        void run() {
            for (int drive = 0; drive < 3; drive++) {
                for (int step = 0; step < 40; step++) park();
                heldForAWhile();
                drive();
            }
        }

        void park() {
            switch (random.nextInt(14)) {
                case 0: crash(); break;
                case 1: ready = !ready; readyAnswers = random.nextBoolean(); break;
                case 2: savesFail = !savesFail; break;
                case 3: option = !option; break;
                case 4: stopCollector(); break;
                case 5: near = !near; break;
                case 6: power = new int[]{0, 0, 1, 2, -1}[random.nextInt(5)]; break;
                default: collector = true;
            }
            tick(Link.values()[random.nextInt(3)]);
        }

        /** Parked with the plain link up for half a minute: no calls, and no music that only the car asks for. */
        void heldForAWhile() {
            ready = option = collector = near = true;
            savesFail = false;
            power = 2;
            for (int i = 0; i < 4; i++) tick(Link.NONE);
            power = 0;
            for (int i = 0; i < 10; i++) tick(Link.HELD);
            assertFalse(name, callsUp);
            assertEquals(name, 0, calls);
            assertEquals(name, 0, music);
        }

        void drive() {
            int trouble = random.nextInt(4);
            if (trouble == 0) crash();
            if (trouble == 1) stopCollector();
            if (trouble == 2) near = false;
            power = 1 + random.nextInt(2);
            ready = random.nextBoolean();
            carConnects();
            if (link == Link.HELD && collector) guard.handBack(PHONE);
            for (int i = 0; i < 3; i++) tick(Link.NONE);
            if (!ready) {
                ready = true;
                carConnects();
            }
            savesFail = false;
            for (int i = 0; i < 12; i++) tick(Link.NONE);
            assertEquals(name, callsBefore, calls);
            assertEquals(name, musicBefore, music);
            assertTrue(name, saved.isEmpty());
            assertEquals(name, near && callsBefore != 0, callsUp);
            near = collector = true;
        }

        /** The car's one attempt of its own when it or its Bluetooth comes on; refused while calls are off. */
        void carConnects() {
            if (ready && near && calls != 0) callsUp = true;
        }

        void tick(Link next) {
            now += 3_000L;
            link = ready && near ? next : Link.NONE;
            if (!ready || !near) callsUp = musicUp = false;
            // The car connects whatever is switched on, by itself, most of the time.
            else if (power <= 0 && random.nextBoolean()) {
                callsUp |= calls != 0;
                musicUp |= music != 0;
            }
            if (collector) guard.tick(PHONE, option, true, () -> power, ready && near, link);
            // Without a collector, the retry that outlives it.
            else guard.restoreAll(() -> false);
        }

        void crash() {
            saved = AndroidParkedPhoneAudio.decode(AndroidParkedPhoneAudio.encode(saved));
            guard = process();
            collector = random.nextBoolean();
        }

        void stopCollector() {
            collector = false;
            guard.restoreAll(() -> false);
        }

        void bluetooth() {
            if (!ready && !readyAnswers) throw new IllegalStateException("Bluetooth is off");
        }

        @Override public int priority(String address, boolean ofCalls) {
            bluetooth();
            return !ready ? -1 : ofCalls ? calls : music;
        }

        @Override public boolean setPriority(String address, boolean ofCalls, int priority) {
            bluetooth();
            if (!ready) return false;
            assertTrue(name + ": nothing changes without a record", saved.containsKey(PHONE));
            if (ofCalls) calls = priority;
            else music = priority;
            return true;
        }

        @Override public boolean callsConnected(String address) { bluetooth(); return callsUp; }
        @Override public void disconnectCalls(String address) { bluetooth(); callsUp = false; }
        @Override public void requestCalls(String address) {
            bluetooth();
            if (power > 0 && ready && near && calls != 0) callsUp = true;
        }
        @Override public boolean mediaConnected(String address) { bluetooth(); return musicUp; }
        @Override public boolean disconnectMedia(String address) { bluetooth(); musicUp = false; return true; }
        @Override public boolean connectMedia(String address) { bluetooth(); return musicUp = near && music != 0; }
        @Override public boolean callAudioAllowed(String address) { bluetooth(); return false; }
        @Override public void setCallAudioAllowed(String address, boolean allowed) { bluetooth(); }
        @Override public boolean unpaired(String address) { return false; }
        @Override public void release() {}

        @Override public Map<String, ParkedPhoneAudioGuard.Record> load() { return new HashMap<>(saved); }
        @Override public boolean save(Map<String, ParkedPhoneAudioGuard.Record> records) {
            if (!savesFail) saved = new HashMap<>(records);
            return !savesFail;
        }
    }
}
