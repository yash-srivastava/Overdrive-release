package com.overdrive.app.server;

import com.overdrive.app.auth.WebAuthnVerifier;
import com.overdrive.app.communication.CabinAudioController;
import com.overdrive.app.communication.RemoteCommunicationAvailability;
import com.overdrive.app.communication.RemoteCommunicationSettings;
import com.overdrive.app.communication.VehicleCommunicationSafety;
import com.overdrive.app.config.ServiceModeFeatureGate;
import com.overdrive.app.config.ServiceVisit;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.server.WebSocketFrames.Frame;
import com.overdrive.app.server.WebSocketFrames.IdleReadTimeout;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Authenticated cabin-microphone listener at {@code /ws/cabin-audio}. */
public final class CabinAudioWebSocket {

    private static final DaemonLogger logger =
            DaemonLogger.getInstance("CabinAudio");
    private static final AtomicReference<Session> ACTIVE = new AtomicReference<>();
    private static final AtomicBoolean TALK_ACTIVE = new AtomicBoolean(false);
    private static final long TICKET_TTL_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final int MAX_TICKETS = 16;
    private static final SecureRandom RANDOM = new SecureRandom();
    // Guarded by itself; insertion order is age order.
    private static final Map<String, Ticket> TICKETS = new LinkedHashMap<>();

    private static final class Ticket {
        final String session;
        final long deadline;

        Ticket(String session, long deadline) {
            this.session = session;
            this.deadline = deadline;
        }
    }

    private CabinAudioWebSocket() {}

    /** One-time listen ticket for this session, minted after the step-up check. */
    static String issueTicket(String sessionToken) {
        byte[] raw = new byte[24];
        RANDOM.nextBytes(raw);
        String ticket = WebAuthnVerifier.encode(raw);
        long now = System.nanoTime();
        synchronized (TICKETS) {
            Iterator<Ticket> it = TICKETS.values().iterator();
            while (it.hasNext()) {
                long deadline = it.next().deadline;
                if (TICKETS.size() >= MAX_TICKETS || now - deadline >= 0) it.remove();
            }
            TICKETS.put(ticket, new Ticket(StepUpGate.sessionHash(sessionToken), now + TICKET_TTL_NANOS));
        }
        return ticket;
    }

    /** Single use: a ticket is gone the first time it is presented, valid or not. */
    static boolean takeTicket(String ticket, String sessionToken) {
        if (ticket == null || ticket.isEmpty()) return false;
        Ticket t;
        synchronized (TICKETS) {
            t = TICKETS.remove(ticket);
        }
        return t != null && System.nanoTime() - t.deadline < 0
                && t.session.equals(StepUpGate.sessionHash(sessionToken));
    }

    /** The upgrade asks for a ticket exactly when the listen-ticket POST would have asked for step-up. */
    static boolean admits(String ticket) {
        if (!VehicleControlApiHandler.isRemoteCaller() || !StepUpGate.anyGated()
                || StepUpGate.callerExempt()) return true;
        HttpServer.CallerFacts caller = HttpServer.callerFacts();
        return caller != null && takeTicket(ticket, caller.sessionToken);
    }

    public static boolean isBusy() {
        return ACTIVE.get() != null;
    }

    public static void stopActive(String reason) {
        Session session = ACTIVE.get();
        if (session != null) session.requestStop(reason);
    }

    public static void setTalkActive(boolean active) {
        if (TALK_ACTIVE.getAndSet(active) == active) return;
        Session session = ACTIVE.get();
        if (session != null) session.setTalkPaused(active);
    }

    public static void offerPcm(byte[] data, int offset, int length) {
        Session session = ACTIVE.get();
        if (session != null) session.offer(data, offset, length);
    }

    static void handle(Socket client, String websocketKey, InputStream upgradedInput) {
        Session session = new Session(client);
        try {
            session.handshake(websocketKey, upgradedInput);
            if (!ACTIVE.compareAndSet(null, session)) {
                session.failAndClose(
                        Messages.get("communicate.availability.listener_busy_reason"), 1013);
                return;
            }
            session.run();
        } catch (Throwable error) {
            logger.warn("Cabin listener WebSocket failed: " + error.getMessage());
            if (!session.stopRequested) session.requestStop("Connection lost");
        } finally {
            try {
                session.close();
            } finally {
                ACTIVE.compareAndSet(session, null);
            }
        }
    }

    private static final class Session {
        private static final int SAMPLE_RATE = 48_000;
        private static final int CHANNELS = 1;
        private static final int MAX_PCM_BYTES = 8 * 1024;
        private static final int QUEUE_CAPACITY = 12;
        private static final long FIRST_PCM_TIMEOUT_MS = 8_000L;
        private static final long PCM_INACTIVITY_MS = 4_000L;
        private static final long CLIENT_STALL_TIMEOUT_MS = 5_000L;

        private final Socket socket;
        private final String serviceToken = UUID.randomUUID().toString();
        private final Object outputLock = new Object();
        private final ArrayBlockingQueue<PcmFrame> queue =
                new ArrayBlockingQueue<>(QUEUE_CAPACITY);
        private final ArrayBlockingQueue<PcmFrame> pool =
                new ArrayBlockingQueue<>(QUEUE_CAPACITY);
        private volatile boolean stopRequested;
        private volatile boolean talkPaused = TALK_ACTIVE.get();
        private volatile boolean controlPending;
        private volatile boolean readySent;
        private volatile boolean serviceStarted;
        private volatile long awaitingPcmSince = System.currentTimeMillis();
        private volatile long lastPcmAt;
        private volatile long lastSendProgressAt = System.currentTimeMillis();
        private volatile String stopReason = "Connection closed";
        private InputStream input;
        private OutputStream output;
        private Thread sender;
        private long sentFrames;
        private long droppedFrames;

        Session(Socket socket) {
            this.socket = socket;
            for (int i = 0; i < QUEUE_CAPACITY; i++) {
                pool.offer(new PcmFrame(MAX_PCM_BYTES));
            }
        }

        void handshake(String key, InputStream upgradedInput) throws Exception {
            input = WebSocketFrames.sessionInput(socket, upgradedInput);
            output = WebSocketFrames.sessionOutput(socket);
            WebSocketFrames.handshake(socket, output, key);
        }

        void run() throws Exception {
            RemoteCommunicationSettings.Snapshot settings =
                    RemoteCommunicationSettings.load();
            RemoteCommunicationAvailability.Result availability =
                    RemoteCommunicationAvailability.listener(
                            VehicleCommunicationSafety.isCarKnownOff(),
                            settings,
                            false);
            if (!availability.ready) {
                failAndClose(
                        RemoteCommunicationApiHandler.availabilityReason(availability), 1008);
                return;
            }

            sendJson(new JSONObject()
                    .put("type", "starting")
                    .put("sampleRate", SAMPLE_RATE)
                    .put("channels", CHANNELS)
                    .put("format", "pcm_s16le"));
            startSender();
            CabinAudioController.start(serviceToken);
            serviceStarted = true;

            while (!stopRequested && !socket.isClosed()) {
                long now = System.currentTimeMillis();
                if (VehicleCommunicationSafety.isCarKnownOff()) {
                    stopReason = Messages.get("communicate.listener_car_off");
                    break;
                }
                // A hidden Service Mode visit that doesn't keep cabin audio ends a session already live.
                if (ServiceVisit.suppresses(ServiceVisit.KEEP_CABIN_AUDIO)) {
                    stopReason = Messages.get("service_mode.paused_hidden");
                    break;
                }
                if (!ServiceVisit.isHidden() && ServiceModeFeatureGate.isPaused("remote_communication")) {
                    stopReason = RemoteCommunicationAvailability.PAUSED_FEATURE_REASON;
                    break;
                }
                if (!talkPaused
                        && !readySent
                        && now - awaitingPcmSince >= FIRST_PCM_TIMEOUT_MS) {
                    failAndClose(Messages.get("communicate.listener_mic_not_started"), 1011);
                    break;
                }
                if (!talkPaused
                        && readySent
                        && now - lastPcmAt >= PCM_INACTIVITY_MS) {
                    failAndClose(
                            Messages.get("communicate.listener_mic_inactive"), 1011);
                    break;
                }
                if (!talkPaused
                        && readySent
                        && now - lastSendProgressAt >= CLIENT_STALL_TIMEOUT_MS) {
                    stopReason = Messages.get("communicate.listener_client_stalled");
                    logger.warn("The cabin audio client stopped receiving data");
                    requestStop(stopReason);
                    try { socket.close(); } catch (Throwable ignored) {}
                    break;
                }

                Frame frame;
                try {
                    frame = WebSocketFrames.readFrame(input, MAX_PCM_BYTES);
                } catch (IdleReadTimeout timeout) {
                    continue;
                }
                if (frame == null || frame.opcode == 0x8) break;
                if (frame.opcode == 0x9) {
                    sendFrame(0xA, frame.payload, frame.payload.length);
                }
            }
            if (!stopRequested && !socket.isClosed()) {
                try {
                    sendJson(new JSONObject()
                            .put("type", "stopped")
                            .put("reason", stopReason));
                    sendClose(1000, stopReason);
                } catch (Throwable ignored) {}
                requestStop(stopReason);
            }
        }

        void offer(byte[] data, int offset, int length) {
            if (stopRequested || talkPaused || length <= 0
                    || length > MAX_PCM_BYTES) {
                return;
            }
            PcmFrame frame = pool.poll();
            if (frame == null) {
                frame = queue.poll();
                if (frame == null) {
                    droppedFrames++;
                    return;
                }
                droppedFrames++;
            }
            System.arraycopy(data, offset, frame.data, 0, length);
            frame.length = length;
            lastPcmAt = System.currentTimeMillis();
            if (!queue.offer(frame)) {
                droppedFrames++;
                pool.offer(frame);
            }
        }

        void setTalkPaused(boolean paused) {
            talkPaused = paused;
            clearQueue();
            if (!paused) {
                long now = System.currentTimeMillis();
                awaitingPcmSince = now;
                lastSendProgressAt = now;
                if (readySent) lastPcmAt = now;
            }
            controlPending = true;
            Thread worker = sender;
            if (worker != null) worker.interrupt();
        }

        void requestStop(String reason) {
            stopRequested = true;
            if (reason != null && !reason.trim().isEmpty()) stopReason = reason;
            Thread worker = sender;
            if (worker != null) worker.interrupt();
            try { socket.shutdownInput(); } catch (Throwable ignored) {}
        }

        void failAndClose(String reason, int code) {
            try {
                sendJson(new JSONObject()
                        .put("type", "failed")
                        .put("reason", reason));
                sendClose(code, reason);
            } catch (Throwable ignored) {}
            requestStop(reason);
        }

        void close() {
            requestStop(stopReason);
            if (serviceStarted) CabinAudioController.stop(serviceToken);
            try { socket.close(); } catch (Throwable ignored) {}
            Thread worker = sender;
            if (worker != null && worker != Thread.currentThread()) {
                try { worker.join(1_000L); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            clearQueue();
            if (sentFrames > 0 || droppedFrames > 0) {
                logger.info("Cabin listener stats: sent=" + sentFrames
                        + ", dropped=" + droppedFrames);
            }
        }

        private void startSender() {
            lastSendProgressAt = System.currentTimeMillis();
            controlPending = talkPaused;
            sender = new Thread(this::sendLoop, "CabinAudioSender");
            sender.setDaemon(true);
            sender.start();
        }

        private void sendLoop() {
            while (!stopRequested) {
                PcmFrame frame = null;
                try {
                    if (controlPending) {
                        controlPending = false;
                        boolean paused = talkPaused;
                        sendJson(new JSONObject()
                                .put("type", paused ? "paused" : "resumed")
                                .put("reason",
                                        paused ? Messages.get("communicate.listener_ptt_active") : ""));
                        lastSendProgressAt = System.currentTimeMillis();
                        continue;
                    }
                    frame = queue.poll(500L, TimeUnit.MILLISECONDS);
                    if (frame == null) continue;
                    if (talkPaused) continue;
                    if (!readySent) {
                        sendJson(new JSONObject()
                                .put("type", "ready")
                                .put("sampleRate", SAMPLE_RATE)
                                .put("channels", CHANNELS)
                                .put("format", "pcm_s16le"));
                        readySent = true;
                        lastSendProgressAt = System.currentTimeMillis();
                    }
                    sendFrame(0x2, frame.data, frame.length);
                    sentFrames++;
                    lastSendProgressAt = System.currentTimeMillis();
                } catch (InterruptedException interrupted) {
                    if (stopRequested) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                } catch (Throwable error) {
                    requestStop(Messages.get("communicate.listener_connection_lost"));
                    break;
                } finally {
                    if (frame != null) pool.offer(frame);
                }
            }
        }

        private void clearQueue() {
            PcmFrame frame;
            while ((frame = queue.poll()) != null) pool.offer(frame);
        }

        private void sendJson(JSONObject object) throws IOException {
            byte[] bytes = object.toString().getBytes(StandardCharsets.UTF_8);
            sendFrame(0x1, bytes, bytes.length);
        }

        private void sendClose(int code, String reason) throws IOException {
            byte[] payload = WebSocketFrames.closePayload(code, reason);
            sendFrame(0x8, payload, payload.length);
        }

        private void sendFrame(int opcode, byte[] payload, int length)
                throws IOException {
            WebSocketFrames.writeFrame(output, outputLock, opcode, payload, length);
        }
    }

    private static final class PcmFrame {
        final byte[] data;
        int length;

        PcmFrame(int capacity) {
            data = new byte[capacity];
        }
    }
}
