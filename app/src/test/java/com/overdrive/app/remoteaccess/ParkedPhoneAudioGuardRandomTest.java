package com.overdrive.app.remoteaccess;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.remoteaccess.ParkedPhoneAudioGuard.Link;

import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Whatever happens while the car is parked, a drive gets its phones' hands-free back exactly as it was (#2661): random
 * crashes, Bluetooth outages, failed saves, settings and power changes, arrivals and refusals, for one or two trusted
 * phones on a model of BYD's Bluetooth service. It connects by itself only when Bluetooth comes on or a door opens, has
 * one hands-free state, and refuses an app that would move that to another phone.
 */
public class ParkedPhoneAudioGuardRandomTest {
    private static final int[] PRIORITIES = {0, 100, 1000};

    @Test public void everyDriveGetsHandsFreeBackAsItWas() {
        for (int seed = 0; seed < 6_000; seed++) new Car(seed).run();
    }

    private static final class Phone {
        final String address;
        final int before;
        int calls;
        boolean near = true, trusted = true;
        Link link = Link.AWAY;

        Phone(String address, int calls) {
            this.address = address;
            this.calls = before = calls;
        }
    }

    private static final class Car implements ParkedPhoneAudioGuard.Platform, ParkedPhoneAudioGuard.Store {
        final Random random;
        final String name;
        final Phone[] phones;
        int power;
        boolean ready = true, readyAnswers, savesFail, option = true, collector = true;
        /** BYD's one hands-free state, and the phone connected through it. */
        Phone state, connected;
        /** While the car looks for a phone that isn't here, nothing else can connect. */
        long tryingUntil;
        long now = 100_000L;
        Map<String, ParkedPhoneAudioGuard.Record> saved = new HashMap<>();
        /** What this process has scheduled, by when it is due. */
        final TreeMap<Long, List<Runnable>> scheduled = new TreeMap<>();
        ParkedPhoneAudioGuard guard = process();

        Car(int seed) {
            random = new Random(seed);
            name = "seed " + seed;
            phones = new Phone[1 + random.nextInt(2)];
            for (int i = 0; i < phones.length; i++)
                phones[i] = new Phone("AA:BB:CC:DD:EE:0" + i, PRIORITIES[random.nextInt(PRIORITIES.length)]);
        }

        ParkedPhoneAudioGuard process() {
            scheduled.clear();
            return new ParkedPhoneAudioGuard(this, this, () -> now, line -> {},
                    (ScheduledExecutorService) Proxy.newProxyInstance(getClass().getClassLoader(),
                            new Class<?>[]{ScheduledExecutorService.class}, (proxy, method, args) -> {
                                scheduled.computeIfAbsent(now + (Long) args[1], due -> new ArrayList<>())
                                        .add((Runnable) args[0]);
                                return null;
                            }));
        }

        void run() {
            for (int drive = 0; drive < 3; drive++) {
                for (int step = 0; step < 40; step++) park();
                heldForAWhile(phones[random.nextInt(phones.length)], random.nextBoolean());
                drive(phones[random.nextInt(phones.length)]);
            }
        }

        void park() {
            Phone phone = phones[random.nextInt(phones.length)];
            switch (random.nextInt(16)) {
                case 0: crash(); break;
                case 1:
                    ready = !ready;
                    readyAnswers = random.nextBoolean();
                    if (!ready) state = connected = null;
                    else reconnect();
                    break;
                case 2: savesFail = !savesFail; break;
                case 3: option = !option; restart(); break;
                case 4: stopCollector(); break;
                case 5: phone.trusted = !phone.trusted; restart(); break;
                case 6: phone.near = !phone.near; break;
                case 7: power = new int[]{0, 0, 1, 2, -1}[random.nextInt(5)]; break;
                case 8: reconnect(); break; // a door opens
                default: collector = true;
            }
            for (Phone each : phones) each.link = Link.values()[random.nextInt(Link.values().length)];
            tick();
        }

        /**
         * Parked with the plain link up for half a minute, or first away with a phone known to come back through it,
         * and a door opening now and then: no hands-free.
         */
        void heldForAWhile(Phone held, boolean leavesFirst) {
            ready = option = collector = held.trusted = held.near = true;
            savesFail = false;
            for (Phone phone : phones) phone.link = Link.AWAY;
            power = 2;
            for (int i = 0; i < 4; i++) tick();
            power = 0;
            if (leavesFirst) {
                held.near = false;
                held.link = Link.KNOWN;
                tick();
                held.near = true;
                reconnect(); // it returns, and the car would have it back at once
                assertFalse(name, connected == held);
            }
            held.link = Link.HELD;
            for (int i = 0; i < 12; i++) {
                if (random.nextInt(3) == 0) reconnect();
                tick();
            }
            assertFalse(name, connected == held);
            assertEquals(name, 0, held.calls);
        }

        void drive(Phone driver) {
            for (Phone phone : phones) phone.near = phone == driver;
            driver.trusted = true;
            reconnect(); // the driver opens a door to get in, while everything is still switched off
            int trouble = random.nextInt(4);
            if (trouble == 0) crash();
            if (trouble == 1) stopCollector();
            power = 1 + random.nextInt(2);
            // Only the process that made the plain link still has it.
            if (driver.link == Link.HELD && collector && trouble != 0) guard.handBack(driver.address);
            for (Phone phone : phones) phone.link = Link.AWAY;
            if (random.nextBoolean()) {
                ready = false;
                state = connected = null;
                for (int i = 0; i < 3; i++) tick();
                ready = true;
                reconnect();
            }
            savesFail = false;
            for (int i = 0; i < 30; i++) tick();
            for (Phone phone : phones) assertEquals(name + " " + phone.address, phone.before, phone.calls);
            assertTrue(name, saved.isEmpty());
            if (driver.before != 0) assertEquals(name, driver, connected);
            for (Phone phone : phones) phone.near = true;
            collector = true;
        }

        void tick() {
            now += 3_000L;
            for (Phone phone : phones) {
                if (!ready || !phone.near) phone.link = phone.link == Link.HELD ? Link.AWAY : phone.link;
                if (connected == phone && (!ready || !phone.near)) connected = null;
            }
            if (collector) for (Phone phone : phones) if (phone.trusted)
                guard.tick(phone.address, option, true, () -> power, ready && phone.near, phone.link);
            while (!scheduled.isEmpty() && scheduled.firstKey() <= now)
                scheduled.pollFirstEntry().getValue().forEach(Runnable::run);
        }

        boolean wanted(String address) {
            return collector && option && power == 0 && phone(address).trusted;
        }

        void stopCollector() {
            collector = false;
            guard.restoreAllAsync(this::wanted);
        }

        /** New settings: the collector stops and another starts, mostly before the first restore is through. */
        void restart() {
            boolean was = collector;
            stopCollector();
            if (random.nextInt(4) == 0) tick();
            collector = was;
        }

        void crash() {
            saved = AndroidParkedPhoneAudio.decode(AndroidParkedPhoneAudio.encode(saved));
            guard = process();
            collector = random.nextBoolean();
            guard.restoreAllAsync(this::wanted);
        }

        /** BYD's own reconnect: its last phones in turn, except those whose calls are off. */
        void reconnect() {
            if (!ready || connected != null || now < tryingUntil) return;
            for (Phone phone : phones) if (phone.calls != 0) {
                state = phone;
                if (!phone.near) continue;
                connected = phone;
                return;
            }
        }

        Phone phone(String address) {
            for (Phone phone : phones) if (phone.address.equals(address)) return phone;
            throw new AssertionError(address);
        }

        void bluetooth() {
            if (!ready && !readyAnswers) throw new IllegalStateException("Bluetooth is off");
        }

        @Override public int callsPriority(String address) {
            if (!ready) throw new IllegalStateException("Bluetooth is off");
            return phone(address).calls;
        }

        @Override public boolean setCallsPriority(String address, int priority) {
            bluetooth();
            if (!ready) return false;
            assertTrue(name + ": nothing changes without a record", saved.containsKey(address));
            phone(address).calls = priority;
            return true;
        }

        @Override public boolean callsConnected(String address) {
            bluetooth();
            return connected == phone(address) || state == phone(address) && now < tryingUntil;
        }

        @Override public void disconnectCalls(String address) {
            bluetooth();
            connected = null;
            tryingUntil = 0;
        }

        @Override public boolean connectCalls(String address) {
            bluetooth();
            Phone phone = phone(address);
            if (connected != null || now < tryingUntil || !ready || phone.calls == 0) return false;
            // Another phone used hands-free last: AndroidParkedPhoneAudio then starts BYD's own reconnect.
            if (state != null && state != phone) reconnect();
            else {
                state = phone;
                if (phone.near) connected = phone;
                else tryingUntil = now + 8_000L;
            }
            return true;
        }

        @Override public int power() { return power; }
        @Override public boolean mediaConnected(String address) { return false; }
        @Override public boolean disconnectMedia(String address) { return false; }
        @Override public boolean connectMedia(String address) { return false; }
        @Override public boolean callAudioAllowed(String address) { return false; }
        @Override public void setCallAudioAllowed(String address, boolean allowed) {}
        @Override public boolean unpaired(String address) { return false; }
        @Override public void release() {}

        @Override public Map<String, ParkedPhoneAudioGuard.Record> load() { return new HashMap<>(saved); }
        @Override public boolean save(Map<String, ParkedPhoneAudioGuard.Record> records) {
            if (!savesFail) saved = new HashMap<>(records);
            return !savesFail;
        }
    }
}
