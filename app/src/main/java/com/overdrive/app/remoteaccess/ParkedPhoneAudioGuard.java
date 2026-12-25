package com.overdrive.app.remoteaccess;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Keeps calls and music on the phone while the car is parked and the proximity collector holds
 * a link to it (#1084, #2661).
 *
 * <ul>
 *   <li>Held by {@link ParkedPlainLink}: the car's own switch for that phone's calls is turned off
 *       (HFP's profile priority, the one BYD's Bluetooth page sets) and HFP is disconnected. The
 *       car connects it by itself when its Bluetooth comes on, a door opens or the phone returns,
 *       and a phone moves its calls to any hands-free device that connects, so disconnecting
 *       alone doesn't last.</li>
 *   <li>Held by HFP, where there is no plain link: HFP is never disconnected. The car's HFP
 *       client refuses the audio channel for that phone.</li>
 *   <li>Media: the car's media-sink connection is disconnected, a few times per park at most.</li>
 *   <li>Restore: at power-on, when the setting or collector goes away, and after a restart. A
 *       record is written before anything is changed, so a crash can never leave calls refused
 *       or switched off on the next drive.</li>
 * </ul>
 *
 * <p>Every failure is contained here and recorded in the status; nothing flows back into
 * proximity evaluation, locking or unlocking. All calls are serialised on this object.
 */
final class ParkedPhoneAudioGuard {
    /** Native side effects. Implementations may block briefly; never called on the main thread. */
    interface Platform {
        boolean callAudioAllowed(String address) throws Exception;
        void setCallAudioAllowed(String address, boolean allowed) throws Exception;
        boolean mediaConnected(String address) throws Exception;
        boolean disconnectMedia(String address) throws Exception;
        boolean connectMedia(String address) throws Exception;
        /** The car's own switch for this phone's calls, -1 when it was never set. Fails while Bluetooth isn't on. */
        int callsPriority(String address) throws Exception;
        /** False when Bluetooth was not ready and nothing changed. */
        boolean setCallsPriority(String address, int priority) throws Exception;
        boolean callsConnected(String address) throws Exception;
        void disconnectCalls(String address) throws Exception;
        /** Asks for hands-free, unless another phone has it; false when it did not ask. */
        boolean connectCalls(String address) throws Exception;
        /** Vehicle power now, as {@link #tick} gets it: 0 parked, more when on, less when unknown. */
        int power();
        /** The pairing is gone for certain, and everything set for it. */
        boolean unpaired(String address);
        /** Drops any profile bindings; the next call binds again. */
        void release();
    }

    /** What was changed for a phone, written before the change and removed after the restore. */
    static final class Record {
        /** Call-audio setting before the first refusal; null when it could not be read. */
        final Boolean priorAllowed;
        final boolean mediaDisconnected;
        /** The car's calls switch before it was turned off; null when it was not. */
        final Integer callsPriority;

        Record(Boolean priorAllowed, boolean mediaDisconnected) { this(priorAllowed, mediaDisconnected, null); }

        Record(Boolean priorAllowed, boolean mediaDisconnected, Integer callsPriority) {
            this.priorAllowed = priorAllowed;
            this.mediaDisconnected = mediaDisconnected;
            this.callsPriority = callsPriority;
        }

        Record withMediaDisconnected(boolean value) { return new Record(priorAllowed, value, callsPriority); }
    }

    /**
     * This phone's {@link ParkedPlainLink}: holding it, able to because it has before while nothing holds the phone
     * now, not up but still tried, or none because the phone refused it or this car does without.
     */
    enum Link { HELD, KNOWN, AWAY, NONE }

    /** Android's profile priorities: neither side can connect a profile that is off. */
    static final int PRIORITY_OFF = 0, PRIORITY_ON = 100;

    interface Store {
        Map<String, Record> load();
        /** Synchronous: the record must be durable before the change it describes. */
        boolean save(Map<String, Record> records);
    }

    interface Clock { long elapsedRealtime(); }

    interface Logger { void log(String message); }

    private static final class PhoneState {
        boolean applied;
        boolean unsupported;
        boolean mediaUnsupported;
        boolean lastConnected;
        int applyFailures;
        int mediaDisconnects;
        Link link = Link.AWAY;
        boolean switchedOff;
        int switchFailures;
        /** Times hands-free connected although it was switched off. */
        int callsReturned;
        long lastSwitchMs = -1L;
        /** Requests for hands-free still to make after the car powered on. */
        int callRequests;
        long requestUntilMs, lastRequestMs = -1L;
        long lastAttemptMs = -1L;
        long lastRestoreAttemptMs = -1L;
        String state = "off";
        String detail = "";
    }

    private final Platform platform;
    private final Store store;
    private final Clock clock;
    private final Logger logger;
    private final Map<String, PhoneState> phones = new HashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, org.json.JSONObject> published =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ScheduledExecutorService worker;
    private final Map<String, Tick> queued = new LinkedHashMap<>();
    private boolean drainScheduled;
    private Map<String, Record> records;

    /** Latest collector inputs for one phone; older ones are superseded, never replayed. */
    private static final class Tick {
        final boolean settingOn, connected;
        final java.util.function.BooleanSupplier monitorActive;
        final java.util.function.IntSupplier power;
        final Link link;

        Tick(boolean settingOn, java.util.function.BooleanSupplier monitorActive,
                java.util.function.IntSupplier power, boolean connected, Link link) {
            this.settingOn = settingOn;
            this.monitorActive = monitorActive;
            this.power = power;
            this.connected = connected;
            this.link = link;
        }
    }

    /** Quick retries of a restore with no collector left to do it; calls that are still off then get one a minute. */
    static final int RESTORE_ATTEMPTS = 6;
    static final long SLOW_RESTORE_INTERVAL_MS = 60_000L;
    /** Requests for hands-free from a phone held until power-on: one can meet the old link just ending. */
    static final int CALL_REQUESTS = 3;
    /** How long after power-on they may wait for Bluetooth, or for another phone that is being tried. */
    static final long CALL_REQUEST_WINDOW_MS = 60_000L;

    ParkedPhoneAudioGuard(Platform platform, Store store, Clock clock, Logger logger,
            java.util.concurrent.ScheduledExecutorService worker) {
        this.platform = platform;
        this.store = store;
        this.clock = clock;
        this.logger = logger;
        this.worker = worker;
    }

    /**
     * Collector entry point. Returns at once: Bluetooth binding can take seconds, and proximity
     * sampling must never wait for it. Only the latest tick per phone is evaluated, and
     * {@code monitorActive} is asked at evaluation time so a tick queued just before the
     * collector stopped can never re-apply behind the stop's restore.
     */
    void submit(String address, boolean settingOn, java.util.function.BooleanSupplier monitorActive,
            java.util.function.IntSupplier power, boolean connected, Link link) {
        synchronized (queued) {
            queued.put(normalize(address), new Tick(settingOn, monitorActive, power, connected, link));
            if (drainScheduled) return;
            drainScheduled = true;
        }
        try {
            worker.execute(this::drain);
        } catch (RuntimeException rejected) {
            synchronized (queued) { drainScheduled = false; }
        }
    }

    /** Bluetooth work that must not run beside this guard's own. */
    void enqueue(Runnable work) {
        try {
            worker.execute(() -> {
                try { work.run(); }
                finally { synchronized (this) { if (records().isEmpty()) platform.release(); } }
            });
        } catch (RuntimeException rejected) {
            // Process shutdown; the car connects its phone itself.
        }
    }

    private void drain() {
        while (true) {
            Map<String, Tick> batch;
            synchronized (queued) {
                if (queued.isEmpty()) { drainScheduled = false; return; }
                batch = new LinkedHashMap<>(queued);
                queued.clear();
            }
            for (Map.Entry<String, Tick> entry : batch.entrySet()) {
                Tick tick = entry.getValue();
                try {
                    tick(entry.getKey(), tick.settingOn, tick.monitorActive.getAsBoolean(), tick.power,
                            tick.connected, tick.link);
                } catch (Throwable unexpected) {
                    logger.log("Parked phone audio: tick failed: " + unexpected.getClass().getSimpleName());
                }
            }
        }
    }

    /**
     * Restores every recorded phone off the caller's thread, and keeps trying when no collector
     * remains to do it. {@code stillWanted} keeps a freshly re-applied park intact.
     */
    void restoreAllAsync(java.util.function.Predicate<String> stillWanted) {
        scheduleRestore(stillWanted, RESTORE_ATTEMPTS, 0L);
    }

    private void scheduleRestore(java.util.function.Predicate<String> stillWanted, int attemptsLeft, long delayMs) {
        try {
            worker.schedule(() -> {
                boolean done;
                try { done = restoreAll(stillWanted); }
                catch (Throwable unexpected) { done = false; }
                boolean quick = attemptsLeft > 1;
                if (!done && (quick || callsOff(stillWanted)))
                    scheduleRestore(stillWanted, attemptsLeft - 1,
                            quick ? ParkedPhoneAudioPolicy.RETRY_INTERVAL_MS : SLOW_RESTORE_INTERVAL_MS);
            }, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (RuntimeException rejected) {
            // Process shutdown; the persisted record restores on the next start.
        }
    }

    /** A phone no collector looks after still has its calls switched off. */
    private synchronized boolean callsOff(java.util.function.Predicate<String> stillWanted) {
        for (Map.Entry<String, Record> entry : records().entrySet())
            if (entry.getValue().callsPriority != null && !stillWanted.test(entry.getKey())) return true;
        return false;
    }

    /**
     * One collector tick for one trusted phone. {@code power} is read lazily so a disabled
     * feature with nothing to restore costs nothing.
     */
    synchronized void tick(String address, boolean settingOn, boolean monitorActive,
            java.util.function.IntSupplier power, boolean connected, Link link) {
        String key = normalize(address);
        PhoneState phone = phone(key);
        try { evaluate(key, phone, settingOn, monitorActive, power, connected, link); }
        finally { publish(key, phone); }
    }

    /** At power-on: puts everything back and asks for hands-free. False while this phone's calls may still be off. */
    synchronized boolean handBack(String address) {
        String key = normalize(address);
        PhoneState phone = phone(key);
        try {
            if (records().containsKey(key) && !restore(key, phone, true)) return false;
            askForCalls(phone, CALL_REQUESTS);
            requestCalls(key, phone);
            return true;
        } finally { publish(key, phone); }
    }

    private void askForCalls(PhoneState phone, int requests) {
        phone.callRequests = requests;
        phone.lastRequestMs = -1L;
        phone.requestUntilMs = clock.elapsedRealtime() + CALL_REQUEST_WINDOW_MS;
    }

    /**
     * BYD asks for hands-free when a door opens or Bluetooth comes on, never at power-on, and by then its request had
     * been refused. So ask for it here, until it is there or was asked for often enough.
     */
    private void requestCalls(String key, PhoneState phone) {
        long now = clock.elapsedRealtime();
        if (phone.callRequests <= 0) return;
        if (now >= phone.requestUntilMs) phone.callRequests = 0;
        else if (!phone.lastConnected && anotherPhoneIsHere(phone)) return;
        else if (ParkedPhoneAudioPolicy.due(now, phone.lastRequestMs, ParkedPhoneAudioPolicy.RETRY_INTERVAL_MS)) {
            int power = platform.power();
            boolean asked = false;
            try {
                if (power == 0 || platform.callsConnected(key) || platform.callsPriority(key) == PRIORITY_OFF)
                    phone.callRequests = 0;
                else {
                    asked = true;
                    asked = power > 0 && platform.connectCalls(key);
                }
            } catch (Exception unavailable) {
                logger.log("Parked phone audio: " + stage("calls_request_failed", unavailable));
            }
            if (asked && phone.callRequests > 0) {
                phone.callRequests--;
                phone.lastRequestMs = now;
            }
        }
        if (phone.callRequests == 0 && records().isEmpty()) platform.release();
    }

    /** The car has one hands-free state, and trying a phone that isn't here keeps the driver's waiting. */
    private boolean anotherPhoneIsHere(PhoneState phone) {
        for (PhoneState other : phones.values())
            if (other != phone && (other.link == Link.HELD || other.lastConnected && other.callRequests > 0)) return true;
        return false;
    }

    private void evaluate(String key, PhoneState phone, boolean settingOn, boolean monitorActive,
            java.util.function.IntSupplier power, boolean connected, Link link) {
        boolean reconnected = connected && !phone.lastConnected;
        phone.lastConnected = connected;
        boolean pending = records().containsKey(key);
        if (!settingOn && !pending && !phone.applied) {
            phone.state = "off";
            phone.detail = "";
            return;
        }
        ParkedPhoneAudioPolicy.Input in = new ParkedPhoneAudioPolicy.Input();
        in.settingOn = settingOn;
        in.monitorActive = monitorActive;
        in.power = power.getAsInt();
        in.connected = connected;
        in.reconnected = reconnected;
        in.applied = phone.applied;
        in.restorePending = pending;
        in.unsupported = phone.unsupported;
        in.applyFailures = phone.applyFailures;
        in.nowMs = clock.elapsedRealtime();
        in.lastAttemptMs = phone.lastAttemptMs;
        in.lastRestoreAttemptMs = phone.lastRestoreAttemptMs;
        if (link != phone.link) {
            phone.link = link;
            phone.lastSwitchMs = -1L;
            if (link == Link.HELD) phone.mediaDisconnects = 0;
        }
        boolean parked = ParkedPhoneAudioPolicy.wanted(settingOn, monitorActive, in.power);
        if (parked) phone.callRequests = 0;
        Record record = records().get(key);
        // A phone that is known to come back through this link has its calls off before it does: the driver can be gone
        // before the car's Bluetooth is back on after switch-off.
        if (parked && (link == Link.HELD || link == Link.KNOWN && !phone.switchedOff)
                && phone.switchFailures < ParkedPhoneAudioPolicy.MAX_SWITCH_FAILURES) {
            switchOff(key, phone, record);
            return;
        }
        if (record != null && record.callsPriority != null) {
            // Away for now: calls stay off for its return.
            if (parked && (link == Link.AWAY || link == Link.KNOWN)) return;
            if (ParkedPhoneAudioPolicy.due(in.nowMs, phone.lastRestoreAttemptMs, ParkedPhoneAudioPolicy.HOLD_INTERVAL_MS)
                    && restore(key, phone, !parked) && parked) connectParked(key);
            requestCalls(key, phone);
            return;
        }
        requestCalls(key, phone);
        switch (ParkedPhoneAudioPolicy.decide(in)) {
            case APPLY: apply(key, phone); break;
            case MAINTAIN: maintain(key, phone); break;
            case RESTORE: restore(key, phone, true); break;
            default:
                if (!parked && !pending && !phone.applied) {
                    // Driving or switched off: the next park starts with a fresh budget.
                    phone.applyFailures = 0;
                    phone.mediaDisconnects = 0;
                    phone.unsupported = false;
                    phone.mediaUnsupported = false;
                    phone.switchFailures = 0;
                    phone.callsReturned = 0;
                    phone.state = settingOn ? "waiting_for_park" : "off";
                    phone.detail = "";
                } else if (parked && !connected && !phone.applied && !phone.unsupported
                        && phone.applyFailures < ParkedPhoneAudioPolicy.MAX_APPLY_FAILURES) {
                    phone.state = "waiting_for_phone";
                }
                break;
        }
    }

    /** Nothing but hands-free holds this phone now: ask at once, before the gap looks like the phone leaving. */
    private void connectParked(String key) {
        try { platform.connectCalls(key); }
        catch (Exception unavailable) {
            // The reconnect controller asks again.
            logger.log("Parked phone audio: " + stage("calls_request_failed", unavailable));
        }
    }

    /**
     * Restores every recorded phone that no collector still wants kept, asked before each phone so a
     * new park is never undone. Returns true when nothing of theirs is left to do.
     */
    synchronized boolean restoreAll(java.util.function.Predicate<String> stillWanted) {
        java.util.Set<String> keys = new java.util.LinkedHashSet<>(records().keySet());
        for (Map.Entry<String, PhoneState> entry : phones.entrySet())
            if (entry.getValue().callRequests > 0) keys.add(entry.getKey());
        boolean done = true;
        for (String key : keys) {
            if (stillWanted.test(key)) continue;
            PhoneState phone = phone(key);
            phone.link = Link.AWAY; // it ended with the collector
            try {
                if (records().containsKey(key)) restore(key, phone, true);
                requestCalls(key, phone);
            } finally { publish(key, phone); }
            done &= !records().containsKey(key) && phone.callRequests == 0;
        }
        if (records().isEmpty()) platform.release();
        return done;
    }

    /** Last published state; never waits for Bluetooth work in progress. */
    org.json.JSONObject snapshot(String address) {
        org.json.JSONObject value = published.get(normalize(address));
        if (value != null) return value;
        try { return new org.json.JSONObject().put("state", "off"); }
        catch (org.json.JSONException impossible) { return new org.json.JSONObject(); }
    }

    private void publish(String key, PhoneState phone) {
        org.json.JSONObject json = new org.json.JSONObject();
        try {
            json.put("state", phone.state).put("callAudioRefused", phone.applied)
                    .put("restorePending", records().containsKey(key))
                    .put("mediaDisconnects", phone.mediaDisconnects)
                    .put("callsReturned", phone.callsReturned);
            if (!phone.detail.isEmpty()) json.put("detail", phone.detail);
        } catch (org.json.JSONException impossible) {
            // Keys and values are all valid JSON.
        }
        published.put(key, json);
    }

    /**
     * The plain link holds this phone, or will when it returns, so its calls can go. A switch the driver had already
     * turned off is left alone, now and at the restore.
     */
    private void switchOff(String key, PhoneState phone, Record record) {
        long now = clock.elapsedRealtime();
        if (!ParkedPhoneAudioPolicy.due(now, phone.lastSwitchMs, phone.switchedOff || phone.switchFailures == 0
                ? ParkedPhoneAudioPolicy.HOLD_INTERVAL_MS : ParkedPhoneAudioPolicy.RETRY_INTERVAL_MS)) return;
        phone.lastSwitchMs = now;
        String stage = "switch_read_failed";
        try {
            int calls = platform.callsPriority(key);
            if (calls != PRIORITY_OFF) {
                stage = "record_unavailable";
                // Write-ahead: if this cannot be made durable, change nothing.
                if ((record == null || record.callsPriority == null) && !put(key, record == null
                        ? new Record(null, false, calls)
                        : new Record(record.priorAllowed == null ? Boolean.TRUE : record.priorAllowed,
                                record.mediaDisconnected, calls))) throw new IllegalStateException();
                stage = "switch_off_failed";
                if (!platform.setCallsPriority(key, PRIORITY_OFF) || platform.callsPriority(key) != PRIORITY_OFF)
                    throw new IllegalStateException();
            }
            stage = "calls_disconnect_failed";
            if (platform.callsConnected(key)) {
                if (phone.switchedOff) phone.callsReturned++;
                platform.disconnectCalls(key);
            }
        } catch (Exception refused) {
            phone.detail = stage(stage, refused);
            // Later on, one failed look changes nothing: calls are still off, and looked at again in a moment.
            if (phone.switchedOff) return;
            phone.switchFailures = permanent(refused) ? ParkedPhoneAudioPolicy.MAX_SWITCH_FAILURES
                    : phone.switchFailures + 1;
            restore(key, phone, false);
            phone.lastSwitchMs = now;
            phone.state = records().containsKey(key) ? "restore_pending" : "failed";
            phone.detail = stage(stage, refused);
            logger.log("Parked phone audio: " + phone.detail);
            return;
        }
        if (!phone.switchedOff) logger.log("Parked phone audio: calls switched off for a trusted phone");
        phone.switchedOff = true;
        phone.applied = false;
        phone.state = "switched_off";
        phone.detail = "";
        dropMedia(key, phone);
    }

    /** Puts the calls switch back. One that is on was never turned off here, or someone turned it on since. */
    private void switchOn(String key, int prior) throws Exception {
        if (platform.callsPriority(key) > PRIORITY_OFF) return;
        if (!platform.setCallsPriority(key, prior)) throw new IllegalStateException();
        // A value this car won't take back must not leave the phone refused.
        if (platform.callsPriority(key) == PRIORITY_OFF && !platform.setCallsPriority(key, PRIORITY_ON))
            throw new IllegalStateException();
    }

    private void apply(String key, PhoneState phone) {
        phone.lastAttemptMs = clock.elapsedRealtime();
        Record existing = records().get(key);
        if (existing == null) {
            Boolean prior;
            try { prior = platform.callAudioAllowed(key); }
            catch (Exception unreadable) { prior = null; }
            // Write-ahead: if this cannot be made durable, change nothing.
            if (!put(key, new Record(prior, false))) {
                fail(phone, "record_unavailable", null);
                return;
            }
        }
        try {
            platform.setCallAudioAllowed(key, false);
        } catch (Exception refused) {
            if (permanent(refused)) {
                // The call was rejected before it could change anything.
                phone.unsupported = true;
                if (existing == null) remove(key);
            }
            fail(phone, "call_audio_refuse_failed", refused);
            return;
        }
        boolean allowed;
        try { allowed = platform.callAudioAllowed(key); }
        catch (Exception unreadable) {
            // Assume it took effect; the record restores it either way.
            allowed = false;
        }
        if (allowed) {
            // The stack ignored the request; nothing was changed, so nothing needs restoring.
            phone.unsupported = true;
            Record record = records().get(key);
            if (record != null && !Boolean.FALSE.equals(record.priorAllowed) && !record.mediaDisconnected)
                remove(key);
            fail(phone, "call_audio_not_honoured", null);
            return;
        }
        phone.applied = true;
        phone.state = "blocked";
        phone.detail = "";
        logger.log("Parked phone audio: call audio refused for a trusted phone");
        dropMedia(key, phone);
    }

    private void maintain(String key, PhoneState phone) {
        phone.lastAttemptMs = clock.elapsedRealtime();
        try {
            if (platform.callAudioAllowed(key)) {
                // A reconnected phone gets a fresh HFP state machine with audio allowed again.
                platform.setCallAudioAllowed(key, false);
                logger.log("Parked phone audio: call audio refused again after a reconnect");
            }
        } catch (Exception unavailable) {
            phone.detail = stage("call_audio_check_failed", unavailable);
        }
        dropMedia(key, phone);
    }

    private void dropMedia(String key, PhoneState phone) {
        boolean connected;
        try { connected = platform.mediaConnected(key); }
        catch (Exception unreadable) { return; }
        if (!ParkedPhoneAudioPolicy.shouldDisconnectMedia(connected, phone.mediaDisconnects,
                phone.mediaUnsupported)) {
            if (connected && phone.mediaDisconnects >= ParkedPhoneAudioPolicy.MAX_MEDIA_DISCONNECTS)
                phone.detail = "media_keeps_reconnecting";
            return;
        }
        Record record = records().get(key);
        boolean marked = record != null && record.mediaDisconnected;
        if (!marked && (record == null || !put(key, record.withMediaDisconnected(true)))) return;
        phone.mediaDisconnects++;
        boolean dropped = false;
        try {
            dropped = platform.disconnectMedia(key);
            if (!dropped) phone.detail = "media_disconnect_rejected";
            else logger.log("Parked phone audio: media disconnected for a trusted phone");
        } catch (Exception refused) {
            phone.detail = stage("media_disconnect_failed", refused);
            if (permanent(refused)) phone.mediaUnsupported = true;
        }
        // The mark was written ahead for crash safety. If this first drop did not happen,
        // take it back so power-on does not connect media that was never dropped.
        if (!dropped && !marked) {
            Record current = records().get(key);
            if (current != null) put(key, current.withMediaDisconnected(false));
        }
    }

    /**
     * Undoes everything recorded for a phone. {@code reconnect} also asks for its calls and music, which a car that
     * stays parked must not; it remembers music for power-on. False while calls may still be switched off; anything
     * else that is left shows as pending.
     */
    private boolean restore(String key, PhoneState phone, boolean reconnect) {
        phone.lastRestoreAttemptMs = clock.elapsedRealtime();
        Record record = records().get(key), music = null;
        boolean switchedOff = record != null && record.callsPriority != null, ok = true;
        if (record != null && platform.unpaired(key)) {
            remove(key);
            record = null;
            phone.applied = false;
        } else if (switchedOff) {
            try { switchOn(key, record.callsPriority); }
            catch (Exception refused) {
                phone.state = "restore_pending";
                phone.detail = stage("calls_switch_on_failed", refused);
                return false;
            }
            if (reconnect) askForCalls(phone, 1);
        }
        // A phone whose calls were only switched off never had its call audio refused.
        if (ok && (phone.applied || record != null && (!switchedOff || record.priorAllowed != null))) {
            boolean target = record == null || record.priorAllowed == null || record.priorAllowed;
            try {
                platform.setCallAudioAllowed(key, target);
            } catch (Exception refused) {
                ok = false;
                phone.detail = stage("call_audio_restore_failed", refused);
            }
        }
        if (ok && !reconnect && record != null && record.mediaDisconnected) {
            music = new Record(record.priorAllowed, true);
        } else if (ok && record != null && record.mediaDisconnected) {
            try {
                if (!platform.mediaConnected(key)) platform.connectMedia(key);
            } catch (Exception unavailable) {
                // Media reconnect is best effort; the car and phone also reconnect it themselves.
                phone.detail = stage("media_reconnect_failed", unavailable);
            }
        }
        if (!ok) {
            phone.state = "restore_pending";
            return true;
        }
        if (music != null) put(key, music);
        else if (record != null) remove(key);
        if (phone.applied || switchedOff) logger.log("Parked phone audio: call and media audio restored");
        if (records().isEmpty()) platform.release();
        phone.applied = false;
        phone.switchedOff = false;
        phone.lastSwitchMs = -1L;
        phone.lastRestoreAttemptMs = -1L;
        phone.lastAttemptMs = -1L;
        phone.applyFailures = 0;
        phone.mediaDisconnects = 0;
        phone.unsupported = false;
        phone.mediaUnsupported = false;
        phone.state = "restored";
        phone.detail = "";
        return true;
    }

    private void fail(PhoneState phone, String stage, Exception cause) {
        phone.applyFailures++;
        phone.state = phone.unsupported ? "unsupported" : "failed";
        phone.detail = stage(stage, cause);
        logger.log("Parked phone audio: " + phone.detail);
    }

    private static String stage(String stage, Exception cause) {
        return cause == null ? stage : stage + ":" + cause.getClass().getSimpleName();
    }

    /** Failures that will not change by retrying this park. */
    static boolean permanent(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SecurityException || t instanceof NoSuchMethodException
                    || t instanceof UnsupportedOperationException || t instanceof ClassNotFoundException)
                return true;
            if (t.getCause() == t) break;
        }
        return false;
    }

    private PhoneState phone(String key) {
        PhoneState phone = phones.get(key);
        if (phone == null) {
            phone = new PhoneState();
            phones.put(key, phone);
        }
        return phone;
    }

    private Map<String, Record> records() {
        if (records == null) {
            Map<String, Record> loaded;
            try { loaded = store.load(); } catch (RuntimeException unreadable) { loaded = null; }
            records = loaded == null ? new LinkedHashMap<>() : new LinkedHashMap<>(loaded);
        }
        return records;
    }

    private boolean put(String key, Record record) {
        Map<String, Record> next = new LinkedHashMap<>(records());
        next.put(key, record);
        boolean saved;
        try { saved = store.save(next); } catch (RuntimeException unavailable) { saved = false; }
        if (saved) records = next;
        return saved;
    }

    private void remove(String key) {
        Map<String, Record> next = new LinkedHashMap<>(records());
        next.remove(key);
        boolean saved;
        try { saved = store.save(next); } catch (RuntimeException unavailable) { saved = false; }
        // Unsaved removal stays pending and is retried; restoring twice is harmless.
        if (saved) records = next;
    }

    private static String normalize(String address) {
        return address == null ? "" : address.trim().toUpperCase(Locale.US);
    }
}
