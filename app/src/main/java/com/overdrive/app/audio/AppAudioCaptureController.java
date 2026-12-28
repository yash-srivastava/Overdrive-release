package com.overdrive.app.audio;

import com.overdrive.app.diagnostics.WorkTrace;
import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * App-process owner of cabin-mic capture. A single process-wide instance
 * serves recording and remote-listener demand so two AudioRecord clients can
 * never contend for the cabin microphone.
 *
 * <h3>Why app process</h3>
 * The daemon runs as UID 2000 (shell). BYD AOSP's AudioPolicy denies
 * AudioRecord for that UID — verified via {@code /api/audio/probe-mic}
 * and {@code /api/audio/probe-mic-spoof}. The app process runs under
 * its own app UID with RECORD_AUDIO granted, so capture lives here
 * and the encoded AAC bitstream is shipped to the daemon over a TCP
 * socket on 127.0.0.1:19878. Same physical mic, different speaker.
 *
 * <h3>Pipeline</h3>
 * <pre>
 *   AudioRecord (48kHz, or navigation-routing compatible 8kHz while listening)
 *      ├→ MediaCodec AAC-LC encoder (recording demand only)
 *      └→ PCM listener frames (listener demand only)
 *      → DataOutputStream length-prefixed frames to AacIngestServer
 * </pre>
 * Recording mode uses two threads:
 *   - capture thread: reads PCM, queues to encoder input
 *   - drain thread ("AudioDrain"): the async encoder's callback thread; ships
 *     each AAC frame over TCP
 * Listener-only mode uses just the capture thread and does not create an AAC
 * encoder.
 *
 * <h3>PTS</h3>
 * Each emitted AAC frame is stamped from a SAMPLE-COUNT clock: AAC-LC is a
 * fixed 1024 samples/frame, so frame N's PTS is
 * {@code base + N*1024*1e6/SAMPLE_RATE} µs — a perfectly even,
 * strictly-monotonic cadence. {@code base} is captured once from
 * {@code System.nanoTime()/1000} at the first frame, so audio shares the
 * video PTS clock domain (the GL pipeline feeds {@code System.nanoTime()} to
 * {@code eglPresentationTimeANDROID}); the daemon's
 * {@code HardwareEventRecorderGpu.writeRebasedAudio} rebases both against one
 * {@code ptsOriginUs}. Stamping from sample count rather than reading
 * wall-clock at drain time is what keeps playback smooth: drain-thread
 * scheduling jitter (GC, encoder/Adreno contention, TCP stalls) used to make
 * consecutive frames' timestamps bunch or spread, which played back choppy and
 * tripped the daemon's monotonic-drop guard. A forward-only resync re-anchors
 * the cadence clock if {@code captureLoop} drops PCM under backpressure, so
 * audio-vs-video drift stays bounded. {@code info.presentationTimeUs} is
 * ignored — some BYD AOSP AAC encoders rewrite it to start at 0.
 */
public class AppAudioCaptureController {

    private static final String TAG = "AudioCapture";
    private static final Object OWNER_LOCK = new Object();
    private static AppAudioCaptureController owner;
    private static boolean recordingDemand;
    private static boolean listenerDemand;
    private static boolean listenerNavRoutingCompatibility;
    private static com.overdrive.app.voice.audio.PcmSink wakeSink;
    // Microphone input wanted for the shared AudioRecord (voice assistant setting, experimental).
    // Changing it restarts a wake-only capture at once; while recording or the remote listener
    // own the capture it is applied on their next reopen instead, so neither is interrupted.
    private static volatile int requestedAudioSource = MediaRecorder.AudioSource.MIC;
    // Source of the capture currently open, or -1: read lock-free by the voice status report, so
    // a capture restart (socket connect, AudioRecord init) never stalls the engine thread.
    private static volatile int openAudioSource = -1;
    // A non-MIC input the head unit refused (its AudioRecord would not initialise, start or
    // deliver a first chunk while plain MIC opened fine), or -1. Captures open with MIC instead
    // until the setting changes: the shared capture also feeds dashcam audio, the remote listener
    // and the wake path, so a refused experimental input must never keep all of them down in a
    // retry loop, and a wake-only capture must not flap between the two sources every tick.
    private static volatile int failedAudioSource = -1;
    /** Not a MediaRecorder source: the car's four-channel input, served to the wake path by {@link CarArrayCapture}. */
    static final int CAR_ARRAY_SOURCE = -100;
    // Written under OWNER_LOCK, read lock-free by the status reports.
    private static volatile CarArrayCapture arrayCapture;
    // Effect probe of the open capture, for /api/voice/status: null until a session asked, and
    // null again once a capture without effects opens.
    private static volatile Boolean aecAvailable;
    private static volatile Boolean aecEnabled;

    // Capture parameters. Matched to the daemon's expected MediaFormat
    // in HardwareEventRecorderGpu.maybeAddAudioTrack — change here
    // means the daemon CSD-0 lookup needs the new value.
    private static final int SAMPLE_RATE = 48000;
    private static final int LISTENER_CAPTURE_RATE = 8000;
    private static final int WAKE_CAPTURE_RATE = 16000;
    private static final int CHANNEL_COUNT = 1;
    private static final int CHANNEL_CONFIG_IN = AudioFormat.CHANNEL_IN_MONO;
    private static final int PCM_FORMAT = AudioFormat.ENCODING_PCM_16BIT;
    private static final int AAC_BITRATE = 64000;
    private static final int BYTES_PER_SAMPLE = 2; // PCM_16BIT mono

    // PCM read chunk: 40 ms at 48 kHz mono PCM_16 = 1920 samples = 3840 B.
    // Matches a typical AAC frame's 1024-sample budget closely so the
    // encoder isn't starved or flooded.
    private static final int PCM_CHUNK_SAMPLES = 1920;
    private static final int PCM_CHUNK_BYTES = PCM_CHUNK_SAMPLES * BYTES_PER_SAMPLE;

    // Daemon ingest endpoint — keep in sync with AacIngestServer.PORT.
    private static final String INGEST_HOST = "127.0.0.1";
    private static final int INGEST_PORT = 19878;

    // Wire format constants — keep in sync with AacIngestServer.
    private static final int MSG_CONFIG = 1;
    private static final int MSG_DATA = 2;
    private static final int MSG_PCM = 3;
    private static final int MSG_LISTENER_ONLY = 4;
    static final int MSG_PROBE = 5;

    // Hold (AacIngestServer's class doc): while the daemon has no recorder (camera pipeline stopped), or with its
    // opt-in while parked in P with nothing to record, it answers HOLD, and the encoder gets no input, so no AAC
    // is made only to be dropped. A lease: a HOLD lasts HOLD_LEASE_NANOS and is renewed by the answer to a PROBE sent every HOLD_PROBE_NANOS; RESUME, a missed
    // answer or any error means encode. AudioRecord, the socket, the wake word and the listener stay up.
    static final int CONFIG_FLAG_CAN_HOLD = 1;
    static final int DAEMON_HOLD = 1;
    static final int DAEMON_RESUME = 2;
    static final long HOLD_LEASE_NANOS = 1_000_000_000L;
    // Every other 40 ms capture tick.
    private static final long HOLD_PROBE_NANOS = 80_000_000L;
    // The encoder still holds the last pre-hold samples; dropped after a resume so they are not stamped as now.
    private static final int STALE_OUTPUTS_AFTER_HOLD = 2;

    // After stop(), cleanup waits for the encoder to hand back the EOS marker,
    // like the old drain loop: give up after EOS_IDLE_MS without a new frame
    // (it may never emit one, e.g. in an error state), EOS_MAX_MS at most.
    private static final long EOS_IDLE_MS = 100L;
    private static final long EOS_MAX_MS = 300L;
    // Codec stop/release is posted to the callback thread; past this, cleanup
    // does it itself (that thread is stuck, e.g. in a blocked socket write).
    private static final long CODEC_TEARDOWN_WAIT_MS = 300L;
    // Free encoder input indices, handed over by onInputBufferAvailable; the
    // capture thread waits up to this long for one, then drops the chunk.
    private static final long INPUT_WAIT_MS = 20L;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean listenerEnabled = new AtomicBoolean(false);
    private final Object lifecycleLock = new Object();
    private final boolean recordForMuxing;
    private final int captureSampleRate;
    private final boolean hasIngest;
    private final int audioSource;
    private volatile com.overdrive.app.voice.audio.PcmSink pcmSink;
    private boolean loggedSinkFailure = false;
    private boolean loggedDeferredSource = false;
    // True when this capture's AudioRecord itself failed: it would not initialise or record, or it
    // died before delivering a first chunk. On a non-MIC source that is the "head unit refused
    // this input" signal behind failedAudioSource; a socket or encoder failure, a back-off skip or
    // a mic claimed mid-stream never counts.
    private volatile boolean recordFailed;
    // Capture thread only: set once the first chunk arrived, so a later read failure is a mic
    // claim (today's 5 s back-off) rather than a refused input.
    private boolean deliveredPcm;

    private ExecutorService executor;
    private AudioRecord audioRecord;
    private AcousticEchoCanceler echoCanceler;
    private NoiseSuppressor noiseSuppressor;
    private MediaCodec aacEncoder;
    // Async encoder: its callbacks run on this thread ("AudioDrain"), so the
    // drain no longer polls dequeueOutputBuffer and the capture thread no
    // longer polls dequeueInputBuffer. Measured on DiLink 3 (OMX.google.aac
    // encoder, 48 kHz mono, 40 ms chunks): about a fifth less CPU for the
    // app-side chain than the polling loops.
    private HandlerThread encoderThread;
    private final ArrayBlockingQueue<Integer> freeInputs = new ArrayBlockingQueue<>(64);
    private volatile CountDownLatch eosSeen;
    // Set when sending a frame failed: like the old drain loop's break, later
    // frames are only handed back to the encoder until cleanup() tears it down.
    private volatile boolean drainFailed;
    // Callback thread: when the last encoded frame was handled (stop-time progress).
    private volatile long lastFrameNanos;
    // Set once aacEncoder.start() returned: before that there is nothing to drain.
    private volatile boolean encoderStarted;
    private Socket socket;
    private DataOutputStream out;
    // Hold (capture thread only, see HOLD_LEASE_NANOS); daemonIn is null on a listener-only connection.
    private java.io.DataInputStream daemonIn;
    private long holdUntilNanos;
    private long lastProbeNanos;
    private boolean holding;
    private boolean holdBroken;
    private final java.util.concurrent.atomic.AtomicInteger staleOutputs =
            new java.util.concurrent.atomic.AtomicInteger();
    private byte[] normalizedPcmBuffer;
    // FIX H3: per-frame scratch buffer for AAC packet copies. AAC frames are
    // typically <1500 bytes (4-8 ms × 64 kbps mono ≈ 32-64 bytes for data,
    // plus ADTS header). Allocating a fresh byte[info.size] per packet at
    // ~50 Hz (20 ms AAC frames) churned ~3 KB/s through GC. Grows on the
    // rare oversized frame, never shrinks. Holds the whole wire frame (header +
    // AAC) so onEncodedFrame sends it in one write.
    private byte[] drainScratch;
    // Same for listener PCM frames (capture thread, under the same monitor).
    private byte[] listenerScratch;
    // Wire header sizes: [4 totalLength][4 msgType] then [8 ptsUs] for AAC data.
    private static final int DATA_HEADER_BYTES = 16;
    private static final int PCM_HEADER_BYTES = 8;

    // ---- Sample-accurate audio PTS (drain thread only) ----------------------
    // AAC-LC emits a FIXED 1024 samples per frame; at SAMPLE_RATE that is a
    // constant 21.333 ms. We stamp each frame at that exact cadence instead of
    // reading wall-clock at drain time. The old drain-time System.nanoTime()
    // stamp inherited the drain thread's scheduling jitter (GC pauses, encoder /
    // Adreno contention, TCP write stalls): consecutive frames that are really
    // 21.3 ms apart got timestamps bunched together or spread out, so the muxed
    // audio track played back choppy, and any frame whose jittered pts landed
    // <= the previous one was DROPPED by the daemon's per-track monotonic guard
    // (writeRebasedAudio) — an audible gap. A sample-count clock is perfectly
    // even and strictly monotonic, eliminating both.
    //
    // Anchored ONCE to System.nanoTime()/1000 at the first emitted frame so the
    // audio timeline shares the same clock domain as the video PTS
    // (eglPresentationTimeANDROID uses System.nanoTime()), letting the daemon
    // rebase A/V against one origin.
    private static final int AAC_SAMPLES_PER_FRAME = 1024;
    private long audioPtsBaseUs = -1L;   // nanoTime/1000 captured at first frame
    private long emittedSamples = 0L;    // running total of samples emitted
    // If the even-cadence clock falls behind real wall-clock by more than this
    // — which happens when captureLoop drops PCM chunks under encoder
    // backpressure, so fewer AAC frames are emitted than real time elapsed —
    // re-anchor the cadence clock FORWARD to real time. This inserts a gap that
    // matches the real dropped-audio gap, bounding audio-vs-video drift to this
    // window while keeping spacing perfectly even in the common no-drop case.
    // Forward-only, so PTS stays strictly monotonic.
    private static final long AUDIO_PTS_RESYNC_THRESHOLD_US = 120_000L; // 120 ms
    // Mic-claim contention back-off. BYD voice-asst can grab the mic
    // mid-trip; AudioRecord then throws ERROR_INVALID_OPERATION on read.
    // We close + retry every 5 s instead of busy-looping or giving up.
    //
    // STATIC because the process-wide demand owner creates a fresh controller
    // on every retry when capture isn't running —
    // an instance-scoped back-off timer would reset to 0 every retry,
    // collapsing the 5 s gate into a 1 s fast-poll loop (~30 attempts in
    // 30 s while the mic is claimed). Process-scoped is correct: there's
    // exactly one user / one process / one mic so a single back-off clock
    // shared across ephemeral controllers is the desired behaviour.
    private static volatile long lastFailureNanos = 0;
    private static final long RETRY_BACKOFF_NANOS = 5_000_000_000L;
    // Per-instance flag so the "in back-off, skipping" log fires at most
    // once per controller. The static lastFailureNanos is shared, but each
    // recreated controller deserves one log line so the user can see why
    // start() returned false without spamming logcat at 1 Hz.
    private boolean loggedBackoffSkip = false;

    private AppAudioCaptureController(
            boolean recordForMuxing,
            boolean listenerEnabled,
            int captureSampleRate,
            boolean hasIngest,
            int audioSource) {
        this.recordForMuxing = recordForMuxing;
        this.listenerEnabled.set(listenerEnabled);
        this.captureSampleRate = captureSampleRate;
        this.hasIngest = hasIngest;
        this.audioSource = audioSource;
    }

    /**
     * {@link MediaRecorder.AudioSource} for a {@code VoiceAssistantConfig.micSource} value;
     * anything unknown is plain MIC, today's behaviour.
     */
    public static int audioSourceFor(String micSource) {
        if ("voice_recognition".equals(micSource)) return MediaRecorder.AudioSource.VOICE_RECOGNITION;
        if ("voice_communication".equals(micSource)) return MediaRecorder.AudioSource.VOICE_COMMUNICATION;
        if ("car_array".equals(micSource)) return CAR_ARRAY_SOURCE;
        return MediaRecorder.AudioSource.MIC;
    }

    /** Inverse of {@link #audioSourceFor} for status reports. */
    public static String micSourceName(int audioSource) {
        if (audioSource == MediaRecorder.AudioSource.VOICE_RECOGNITION) return "voice_recognition";
        if (audioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION) return "voice_communication";
        if (audioSource == CAR_ARRAY_SOURCE) return "car_array";
        return "mic";
    }

    /** Only VOICE_COMMUNICATION gets the platform echo canceller and noise suppressor attached. */
    static boolean wantsVoiceEffects(int audioSource) {
        return audioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION;
    }

    /**
     * The input a capture opens with: the requested one, or plain MIC once the head unit refused
     * exactly that input. A different request is always tried.
     */
    static int effectiveAudioSource(int requested, int failed) {
        return requested == failed ? MediaRecorder.AudioSource.MIC : requested;
    }

    private static int effectiveAudioSource() {
        return effectiveAudioSource(requestedAudioSource, failedAudioSource);
    }

    /**
     * Whether a capture that did not come up means the head unit refused its input: only when the
     * AudioRecord itself failed on a non-MIC source. The owner then opens plain MIC for the same
     * demands instead of retrying the refused input after every back-off. A failing MIC is the
     * microphone itself being claimed or denied, which keeps today's back-off.
     */
    static boolean sourceRefused(int source, boolean recordFailed) {
        return recordFailed && source != MediaRecorder.AudioSource.MIC;
    }

    /**
     * Sets the microphone input every capture opens with and reconciles: a wake-only capture
     * on another source is reopened now; a capture that recording or the remote listener own
     * keeps running and takes the new source on its next reopen (logged once).
     */
    public static boolean setCaptureSource(String micSource) {
        synchronized (OWNER_LOCK) {
            try {
                int source = audioSourceFor(micSource);
                if (source == requestedAudioSource) return true;
                requestedAudioSource = source;
                // A new request gets a fresh try, even of an input that was refused earlier.
                failedAudioSource = -1;
                return reconcileOwnerLocked();
            } finally {
                tellMicUseLocked();
            }
        }
    }

    /**
     * The source the open capture uses (what the wake path hears), or the one the next capture
     * opens with when none is open: the requested source, or plain MIC after the head unit
     * refused it ({@link #micSourceFailed}). Lock-free: the voice engine reports it from its
     * audio thread.
     */
    public static String activeMicSource() {
        CarArrayCapture array = arrayCapture;
        if (array != null && array.isRunning()) return micSourceName(CAR_ARRAY_SOURCE);
        int open = openAudioSource;
        return micSourceName(open >= 0 ? open : effectiveAudioSource());
    }

    /**
     * True while the requested microphone input was refused by the head unit, so captures open
     * with plain MIC instead; false again as soon as the setting changes. Lock-free.
     */
    public static boolean micSourceFailed() {
        int failed = failedAudioSource;
        // -1 is "none"; the car array is a negative pseudo-source, so test for the sentinel itself.
        return failed != -1 && failed == requestedAudioSource;
    }

    /** The calling thread onto the fastest CPU cluster or back (the front-end library); the mask or -1. */
    public static int pinCallingThreadToFastCores(boolean on) {
        return VoiceFrontend.pinCallingThreadToFastCores(on);
    }

    /** Echo-canceller probe of the newest capture: null until a VOICE_COMMUNICATION capture asked. */
    public static Boolean echoCancelerAvailable() {
        return aecAvailable;
    }

    public static Boolean echoCancelerEnabled() {
        return aecEnabled;
    }

    /**
     * Recording and listener callers share this owner. Changing listener
     * demand never restarts a healthy recording capture; changing recording
     * demand preserves the existing start/stop boundary so stale AAC config
     * cannot leak into video-only recordings.
     */
    public static boolean setRecordingDemand(boolean wanted) {
        synchronized (OWNER_LOCK) {
            try {
                recordingDemand = wanted;
                return reconcileOwnerLocked();
            } finally {
                tellMicUseLocked();
            }
        }
    }

    public static boolean setListenerDemand(boolean wanted) {
        return setListenerDemand(wanted, false);
    }

    public static boolean setListenerDemand(
            boolean wanted, boolean diPlusCompatibility) {
        synchronized (OWNER_LOCK) {
            try {
                listenerDemand = wanted;
                listenerNavRoutingCompatibility =
                        wanted && diPlusCompatibility;
                return reconcileOwnerLocked();
            } finally {
                tellMicUseLocked();
            }
        }
    }

    public static boolean isRecordingCaptureRunning() {
        synchronized (OWNER_LOCK) {
            return recordingDemand
                    && owner != null
                    && owner.recordForMuxing
                    && owner.isRunning();
        }
    }

    /**
     * Voice wake demand: a non-null sink receives every captured chunk at the capture
     * rate. Wake-only capture runs at 16 kHz with no ingest socket; null removes the demand.
     */
    public static boolean setWakeSink(com.overdrive.app.voice.audio.PcmSink sink) {
        synchronized (OWNER_LOCK) {
            try {
                wakeSink = sink;
                return reconcileOwnerLocked();
            } finally {
                tellMicUseLocked();
            }
        }
    }

    public static boolean isWakeCaptureRunning() {
        synchronized (OWNER_LOCK) {
            if (wakeSink == null) return false;
            if (arrayCapture != null && arrayCapture.isRunning()) return true;
            return owner != null && owner.isRunning();
        }
    }

    /** {@link #micUse}: the capture runs for a recording's cabin audio. */
    public static final int MIC_RECORDING = 1;
    /** {@link #micUse}: the capture runs for the web console's cabin listener. */
    public static final int MIC_LISTENER = 2;
    /** {@link #micUse}: a capture (the shared one or the car's input) feeds the voice assistant. */
    public static final int MIC_VOICE = 4;

    private static volatile Runnable micListener;
    /** The last {@link #micUse} the listener was told of, or -1. OWNER_LOCK. */
    private static int micUseTold = -1;

    /**
     * What OverDrive's microphone is open for now, for the status pill and the home's MIC chip: {@link #MIC_RECORDING},
     * {@link #MIC_LISTENER} and {@link #MIC_VOICE}, each only while a capture serving it actually runs; 0 when closed.
     */
    public static int micUse() {
        synchronized (OWNER_LOCK) {
            return micUseLocked();
        }
    }

    private static int micUseLocked() {
        AppAudioCaptureController o = owner;
        boolean up = o != null && o.isRunning();
        int use = 0;
        if (recordingDemand && up && o.recordForMuxing) use |= MIC_RECORDING;
        if (listenerDemand && up && o.listenerEnabled.get()) use |= MIC_LISTENER;
        CarArrayCapture array = arrayCapture;
        if (wakeSink != null && (array != null && array.isRunning() || up && o.pcmSink == wakeSink)) use |= MIC_VOICE;
        return use;
    }

    /**
     * [listener] runs whenever {@link #micUse} changes as a demand comes or goes or the input changes; null for none.
     * It runs on the thread that made the change, holding this class's lock, so it must only post. A capture that
     * stops by itself is seen at the status overlay's next poll.
     */
    public static void setMicListener(Runnable listener) {
        micListener = listener;
    }

    /** Tells the listener when what the microphone is open for changed. OWNER_LOCK held. */
    private static void tellMicUseLocked() {
        int use = micUseLocked();
        if (use == micUseTold) return;
        micUseTold = use;
        Runnable l = micListener;
        if (l == null) return;
        try {
            l.run();
        } catch (Throwable t) {
            Log.w(TAG, "mic listener failed: " + t.getMessage());
        }
    }

    /** A debug field capture is recording the car's input (see CarArrayCapture). Lock-free. */
    public static boolean fieldCaptureRunning() {
        CarArrayCapture array = arrayCapture;
        return array != null && array.capturing();
    }

    /** Per-channel levels of the car's four-channel input (mics, then references), or null. */
    public static int[] carArrayChannelsDb() {
        CarArrayCapture array = arrayCapture;
        return array == null ? null : array.channelsDb();
    }

    /** Echo canceller health of the car's input; null unless the active source is the running car array. Lock-free. */
    public static EchoHealth echoHealth() {
        CarArrayCapture array = arrayCapture;
        return array == null || !array.isRunning() ? null : CarArrayCapture.echoHealth();
    }

    /**
     * Samples delivered to the wake sink by the car array since it started: the clock of
     * {@link CarArrayCapture#echoLikeness}. -1 unless the active source is the running car array.
     */
    public static long sampleClock() {
        CarArrayCapture array = arrayCapture;
        return array == null || !array.isRunning() ? -1 : array.sampleClock();
    }

    /**
     * {@link CarArrayCapture#echoLikeness} over wake-sink samples [startSample, endSample) of the
     * {@link #sampleClock} clock; NaN unless the active source is the running car array.
     */
    public static float echoLikeness(long startSample, long endSample) {
        CarArrayCapture array = arrayCapture;
        return array == null || !array.isRunning() ? Float.NaN : CarArrayCapture.echoLikeness(startSample, endSample);
    }

    /** Overruns plus short reads of the car's input since it started, or -1 when it isn't running. */
    public static int carArrayOverruns() {
        CarArrayCapture array = arrayCapture;
        return array == null || !array.isRunning() ? -1 : array.overruns();
    }

    /**
     * Serves the wake sink from the car's four-channel input while it is requested and not
     * refused; true while it does. A refusal or a capture that died falls back to the shared
     * capture on plain MIC until the setting changes, as for any refused input.
     */
    private static boolean reconcileArrayLocked() {
        boolean wanted = wakeSink != null && effectiveAudioSource() == CAR_ARRAY_SOURCE;
        CarArrayCapture current = arrayCapture;
        if (current != null && (!wanted || current.sink() != wakeSink || !current.isRunning())) {
            boolean died = current.failed();
            current.stop();
            arrayCapture = null;
            if (died && wanted) {
                failedAudioSource = CAR_ARRAY_SOURCE;
                Log.w(TAG, "Car microphones stopped delivering — capturing with mic until the setting changes");
                return false;
            }
            current = null;
        }
        if (!wanted) return false;
        if (current != null) return true;
        CarArrayCapture next = new CarArrayCapture(wakeSink);
        if (!next.start()) {
            failedAudioSource = CAR_ARRAY_SOURCE;
            Log.w(TAG, "Car microphones refused by the head unit — capturing with mic until the setting changes");
            return false;
        }
        arrayCapture = next;
        return true;
    }

    private static boolean reconcileOwnerLocked() {
        boolean array = reconcileArrayLocked();
        // With the car's four-channel input the shared capture serves only recording and the
        // remote listener, on plain MIC.
        com.overdrive.app.voice.audio.PcmSink ownerSink = array ? null : wakeSink;
        if (!recordingDemand && !listenerDemand) {
            if (ownerSink == null) {
                stopOwnerLocked();
                return true;
            }
        }

        AppAudioCaptureController current = owner;
        boolean needsIngest = recordingDemand || listenerDemand;
        // A recording keeps its 48 kHz capture; the compatibility listener rate applies only without one.
        int desiredCaptureRate =
                listenerDemand && listenerNavRoutingCompatibility && !recordingDemand
                        ? LISTENER_CAPTURE_RATE
                        : (needsIngest ? SAMPLE_RATE : WAKE_CAPTURE_RATE);
        // The requested input, or plain MIC once the head unit refused it (failedAudioSource):
        // a capture that already fell back to MIC is therefore not stale and is kept.
        int source = effectiveAudioSource();
        if (source == CAR_ARRAY_SOURCE) source = MediaRecorder.AudioSource.MIC;
        if (current != null
                && current.isRunning()
                && current.recordForMuxing == recordingDemand
                && current.captureSampleRate == desiredCaptureRate
                && current.hasIngest == needsIngest) {
            // A changed mic source reopens only a wake-only capture; recording and the remote
            // listener are never interrupted for it and pick it up on their next reopen.
            boolean sourceStale = current.audioSource != source;
            if (!sourceStale || needsIngest) {
                if (sourceStale && !current.loggedDeferredSource) {
                    current.loggedDeferredSource = true;
                    Log.i(TAG, "Mic source " + micSourceName(source)
                            + " deferred until the recording/listener capture reopens (now "
                            + micSourceName(current.audioSource) + ")");
                }
                current.listenerEnabled.set(listenerDemand);
                current.pcmSink = ownerSink;
                return true;
            }
        }

        // A capture on this input that died before its first chunk already showed the head unit
        // refuses it; otherwise the input gets its try here.
        boolean refused = current != null && !current.isRunning()
                && current.audioSource == source && sourceRefused(source, current.recordFailed);
        stopOwnerLocked();
        if (!refused) {
            AppAudioCaptureController replacement =
                    newCaptureLocked(needsIngest, desiredCaptureRate, source, ownerSink);
            if (replacement.start()) {
                owner = replacement;
                return true;
            }
            if (!sourceRefused(source, replacement.recordFailed)) return false;
        }
        // Fall back to plain MIC for the same demands right away: the back-off was armed by the
        // refused input, not by the microphone. If MIC fails too, the microphone itself is
        // unavailable (claimed or denied) — today's back-off stays armed and the next retry asks
        // for the requested input again rather than blaming it. Once MIC is up the refused input
        // is remembered (logged once per request) so the owner does not flap back to it.
        lastFailureNanos = 0L;
        AppAudioCaptureController fallback =
                newCaptureLocked(needsIngest, desiredCaptureRate, MediaRecorder.AudioSource.MIC, ownerSink);
        if (!fallback.start()) return false;
        failedAudioSource = source;
        Log.w(TAG, "Mic source " + micSourceName(source)
                + " refused by the head unit — capturing with mic until the setting changes");
        owner = fallback;
        return true;
    }

    private static AppAudioCaptureController newCaptureLocked(boolean needsIngest, int desiredCaptureRate,
            int source, com.overdrive.app.voice.audio.PcmSink sink) {
        AppAudioCaptureController capture =
                new AppAudioCaptureController(
                        recordingDemand, listenerDemand, desiredCaptureRate, needsIngest, source);
        capture.pcmSink = sink;
        return capture;
    }

    private static void stopOwnerLocked() {
        AppAudioCaptureController current = owner;
        owner = null;
        if (current != null) current.stop();
    }

    private boolean start() {
        // Fast-path: only one start() succeeds; concurrent starts noop.
        if (!started.compareAndSet(false, true)) {
            return running.get();
        }
        if (System.nanoTime() - lastFailureNanos < RETRY_BACKOFF_NANOS) {
            // In back-off after a recent failure — let the caller
            // retry on its next poll cycle. Log once per instance so
            // the user (or field log) sees the fast-fail path being
            // exercised; Log.d (not Log.w) keeps it quiet in normal
            // logcat filters while still being visible at -v debug.
            if (!loggedBackoffSkip) {
                Log.d(TAG, "Audio capture in back-off — skipping start");
                loggedBackoffSkip = true;
            }
            started.set(false);
            return false;
        }
        // Per-step diagnostics. Without these the start path is opaque —
        // a SecurityException/IllegalStateException with a null message
        // gives Log.e nothing to print, so the user sees "Audio capture
        // start failed:" with no cause and no way to triage which phase
        // (socket / AudioRecord / encoder) actually broke.
        String currentStep = "init";
        try {
            // Long blocking I/O (socket connect, AudioRecord init,
            // encoder configure) happens OUTSIDE the lifecycleLock so
            // a concurrent stop() isn't blocked by the 2 s connect.
            if (hasIngest) {
                currentStep = "ingest-socket";
                initIngestSocket();      // opens TCP, declares recording/listener mode
            }
            currentStep = "audio-record";
            initAudioRecord();       // opens AudioRecord (may throw on perm denial)
            if (recordForMuxing) {
                currentStep = "encoder";
                initEncoder();       // sets up MediaCodec AAC-LC encoder
            }

            synchronized (lifecycleLock) {
                running.set(true);
                WorkTrace.state(1, true);
                // Reset the sample-accurate PTS clock for this session. The
                // drain thread captures audioPtsBaseUs from the first frame; a
                // stale base from a prior session would back-date the new
                // session's timeline. emittedSamples is read/written only on
                // the single drain thread after this point.
                audioPtsBaseUs = -1L;
                emittedSamples = 0L;
                // Capture only: the encoder's output is drained by its own
                // callbacks on encoderThread ("AudioDrain"), see initEncoder.
                executor = Executors.newFixedThreadPool(1, r -> {
                    Thread t = new Thread(r);
                    t.setPriority(Thread.NORM_PRIORITY + 1);
                    return t;
                });
                executor.submit(() -> {
                    Thread.currentThread().setName("AudioCapture");
                    captureLoop();
                });
            }

            openAudioSource = audioSource;
            if (!wantsVoiceEffects(audioSource)) {
                // The probe describes the open capture; this one has no effects attached, so a
                // stale "aecEnabled" from an earlier VOICE_COMMUNICATION capture must not linger.
                aecAvailable = null;
                aecEnabled = null;
            }
            Log.i(TAG, "Audio capture started (recording=" + recordForMuxing
                    + ", listener=" + listenerEnabled.get()
                    + ", captureRate=" + captureSampleRate
                    + ", source=" + micSourceName(audioSource)
                    + (pcmSink != null ? ", wake=true" : "") + ")");
            return true;
        } catch (Throwable t) {
            // Log the FULL stack — getMessage() is null for many of the
            // exceptions we hit (SecurityException, IllegalStateException
            // from AudioFlinger denial, etc.). Pass the Throwable as the
            // 3rd arg so logcat prints the trace.
            Log.e(TAG, "Audio capture start failed at step=" + currentStep
                + " cls=" + t.getClass().getSimpleName()
                + " msg=" + t.getMessage(), t);
            // Only the AudioRecord step can mean the input itself was refused (see sourceRefused).
            recordFailed = "audio-record".equals(currentStep);
            lastFailureNanos = System.nanoTime();
            running.set(false);
            cleanup();
            started.set(false);
            return false;
        }
    }

    private void stop() {
        WorkTrace.state(1, false);
        if (!started.compareAndSet(true, false)) return;
        running.set(false);
        openAudioSource = -1;
        Log.i(TAG, "Audio capture stopping");
        cleanup();
        Log.i(TAG, "Audio capture stopped");
    }

    private boolean isRunning() {
        // `running` flips false the instant a worker self-exits OR stop()
        // is called. We deliberately surface "started but not running" as
        // !isRunning so the StatusOverlayService poll naturally calls
        // stop() to clean up and then retries start(). Without this, the
        // started CAS gate would silently reject every retry until a
        // gear/mode change forced an explicit stop() somewhere else.
        return running.get();
    }

    // ==================== INIT ====================

    private void initIngestSocket() throws IOException {
        socket = new Socket();
        // 2 s connect timeout. The daemon listens on the same host so
        // anything longer is a hung daemon — better to fail fast and
        // back off than block start() for the user.
        socket.connect(new InetSocketAddress(INGEST_HOST, INGEST_PORT), 2000);
        socket.setTcpNoDelay(true);
        out = new DataOutputStream(socket.getOutputStream());

        if (!recordForMuxing) {
            // Explicitly clear any cached AAC config left by a recording
            // client that this listener-only connection replaced.
            out.writeInt(4);
            out.writeInt(MSG_LISTENER_ONLY);
            out.flush();
            return;
        }

        // Send CONFIG immediately. The CSD-0 for 48 kHz mono AAC-LC is
        // {0x11, 0x88} per ISO/IEC 14496-3 §1.6.2.1:
        //   audioObjectType (5 bits) = 2 (AAC LC)
        //   samplingFrequencyIndex (4 bits) = 3 (48 kHz)
        //   channelConfiguration (4 bits) = 1 (mono)
        //   GASpecificConfig (3 bits) = 0
        // → 00010 0011 0001 000 = 0001 0001 1000 1000 = 0x11 0x88
        byte[] csd0 = new byte[] { 0x11, (byte) 0x88 };

        // CONFIG payload: [sampleRate][channels][bitrate][csd0Length][csd0][flags]
        // Total payload bytes = 16 + csd0.length + 4 = 22. A daemon that predates
        // the flags ignores the bytes after the CSD-0.
        int payloadLength = 16 + csd0.length + 4;
        out.writeInt(4 + payloadLength);   // totalLength
        out.writeInt(MSG_CONFIG);
        out.writeInt(SAMPLE_RATE);
        out.writeInt(CHANNEL_COUNT);
        out.writeInt(AAC_BITRATE);
        out.writeInt(csd0.length);
        out.write(csd0);
        out.writeInt(CONFIG_FLAG_CAN_HOLD);
        out.flush();
        daemonIn = new java.io.DataInputStream(socket.getInputStream());
    }

    @SuppressLint("MissingPermission")
    private void initAudioRecord() {
        // AudioRecord remains the authoritative permission/policy check because
        // BYD's audio policy can deny an otherwise granted app UID at runtime.
        int minBuf = AudioRecord.getMinBufferSize(
                captureSampleRate, CHANNEL_CONFIG_IN, PCM_FORMAT);
        if (minBuf == AudioRecord.ERROR_BAD_VALUE || minBuf == AudioRecord.ERROR) {
            throw new IllegalStateException("AudioRecord.getMinBufferSize=" + minBuf);
        }
        // 4× minBuf gives ~80 ms of headroom — enough to absorb a
        // capture-thread stall without dropping samples, but not so
        // much that a transient pause shows up as audible latency on
        // subsequent recordings.
        int bufSize = Math.max(minBuf * 4, captureSampleRate / 5);
        // audioSource is MediaRecorder.AudioSource.MIC unless the voice assistant asked for
        // VOICE_RECOGNITION or VOICE_COMMUNICATION (see audioSourceFor).
        audioRecord = new AudioRecord(audioSource,
            captureSampleRate, CHANNEL_CONFIG_IN, PCM_FORMAT, bufSize);
        if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
            int state = audioRecord.getState();
            audioRecord.release();
            audioRecord = null;
            throw new IllegalStateException(
                "AudioRecord state=" + state + " (mic claimed or denied)");
        }
        if (wantsVoiceEffects(audioSource)) attachVoiceEffects(audioRecord.getAudioSessionId());
        audioRecord.startRecording();
        // Poll for RECORDING state up to 200ms — some BYD AOSP builds return
        // from startRecording() before AudioFlinger has actually flipped the
        // session state, and a single immediate check trips a false negative.
        int rs = audioRecord.getRecordingState();
        long deadline = System.nanoTime() + 200_000_000L;
        while (rs != AudioRecord.RECORDSTATE_RECORDING && System.nanoTime() < deadline) {
            try { Thread.sleep(10); } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            rs = audioRecord.getRecordingState();
        }
        if (rs != AudioRecord.RECORDSTATE_RECORDING) {
            audioRecord.release();
            audioRecord = null;
            throw new IllegalStateException(
                "AudioRecord recordingState=" + rs + " — mic likely claimed by another client");
        }
    }

    /**
     * Attaches the platform echo canceller and noise suppressor to a VOICE_COMMUNICATION
     * session when the head unit offers them; the only path to hearing the wake word over music
     * without a playback reference. Availability and the enable result are logged once per
     * capture and kept for /api/voice/status. A failing effect never fails the capture.
     */
    private void attachVoiceEffects(int sessionId) {
        boolean available = false;
        boolean enabled = false;
        try {
            available = AcousticEchoCanceler.isAvailable();
            if (available) {
                echoCanceler = AcousticEchoCanceler.create(sessionId);
                if (echoCanceler != null) {
                    int result = echoCanceler.setEnabled(true);
                    enabled = result == AcousticEchoCanceler.SUCCESS && echoCanceler.getEnabled();
                    Log.i(TAG, "AcousticEchoCanceler available, setEnabled=" + result
                            + " enabled=" + enabled);
                } else {
                    Log.i(TAG, "AcousticEchoCanceler available but create() returned null");
                }
            } else {
                Log.i(TAG, "AcousticEchoCanceler not available on this head unit");
            }
        } catch (Throwable t) {
            Log.w(TAG, "AcousticEchoCanceler failed: " + t.getMessage());
        }
        aecAvailable = available;
        aecEnabled = enabled;
        try {
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId);
                int result = noiseSuppressor == null ? -1 : noiseSuppressor.setEnabled(true);
                Log.i(TAG, "NoiseSuppressor available, setEnabled=" + result);
            } else {
                Log.i(TAG, "NoiseSuppressor not available on this head unit");
            }
        } catch (Throwable t) {
            Log.w(TAG, "NoiseSuppressor failed: " + t.getMessage());
        }
    }

    private void releaseVoiceEffects() {
        if (echoCanceler != null) {
            try { echoCanceler.release(); } catch (Throwable ignored) {}
            echoCanceler = null;
        }
        if (noiseSuppressor != null) {
            try { noiseSuppressor.release(); } catch (Throwable ignored) {}
            noiseSuppressor = null;
        }
    }

    private void initEncoder() throws IOException {
        MediaFormat format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNEL_COUNT);
        format.setInteger(MediaFormat.KEY_AAC_PROFILE,
            MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        format.setInteger(MediaFormat.KEY_BIT_RATE, AAC_BITRATE);
        // KEY_MAX_INPUT_SIZE optional but stops the encoder allocating
        // a giant scratch buffer on devices that default to 1 MB.
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, PCM_CHUNK_BYTES);

        aacEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        // Same priority as the old drain thread (Java NORM_PRIORITY + 1).
        encoderThread = new HandlerThread("AudioDrain",
                android.os.Process.THREAD_PRIORITY_FOREGROUND);
        encoderThread.start();
        freeInputs.clear();
        drainFailed = false;
        encoderStarted = false;
        eosSeen = new CountDownLatch(1);
        // Async mode must be chosen before configure().
        aacEncoder.setCallback(new MediaCodec.Callback() {
            @Override
            public void onInputBufferAvailable(MediaCodec codec, int index) {
                freeInputs.offer(index);
            }

            @Override
            public void onOutputBufferAvailable(MediaCodec codec, int index,
                    MediaCodec.BufferInfo info) {
                onEncodedFrame(codec, index, info);
            }

            @Override
            public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) {
                // The encoder may emit its CSD as the first output event. We
                // hand-built our own CSD-0 in CONFIG so we explicitly DO NOT
                // forward this one to the daemon: doing so would corrupt the AAC
                // track. Logged so a ROM negotiating another rate is visible.
                Log.i(TAG, "AAC encoder output format: " + format);
            }

            @Override
            public void onError(MediaCodec codec, MediaCodec.CodecException e) {
                Log.w(TAG, "AAC encoder error: " + e.getMessage());
                running.set(false);
                CountDownLatch eos = eosSeen;
                if (eos != null) eos.countDown();
            }
        }, new Handler(encoderThread.getLooper()));
        aacEncoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        aacEncoder.start();
        encoderStarted = true;
    }

    // ==================== CAPTURE LOOP ====================

    private void captureLoop() {
        int captureChunkBytes =
                PCM_CHUNK_BYTES * captureSampleRate / SAMPLE_RATE;
        byte[] pcmBuf = new byte[captureChunkBytes];
        while (running.get()) {
            int n;
            try {
                n = audioRecord.read(pcmBuf, 0, captureChunkBytes);
            } catch (Throwable t) {
                Log.w(TAG, "AudioRecord.read threw: " + t.getMessage());
                lastFailureNanos = System.nanoTime();
                noteReadFailure();
                break;
            }
            if (n <= 0) {
                // Negative codes: ERROR_INVALID_OPERATION (-3) typically
                // means the mic was claimed by another client (BT call,
                // voice asst). Bail; the next poll cycle will retry
                // after the back-off elapses.
                if (n < 0) {
                    Log.w(TAG, "AudioRecord.read=" + n + " — releasing mic for retry");
                    lastFailureNanos = System.nanoTime();
                    noteReadFailure();
                    break;
                }
                continue;
            }
            deliveredPcm = true;

            com.overdrive.app.voice.audio.PcmSink sink = pcmSink;
            if (sink != null) {
                try {
                    sink.onPcm(pcmBuf, n, captureSampleRate);
                } catch (Throwable t) {
                    if (!loggedSinkFailure) {
                        loggedSinkFailure = true;
                        Log.w(TAG, "Wake sink failed: " + t.getMessage());
                    }
                }
            }
            if (!hasIngest) continue;

            byte[] consumerPcm = pcmBuf;
            int consumerLength = n;
            if (captureSampleRate != SAMPLE_RATE) {
                consumerLength = normalizePcmRate(pcmBuf, n);
                consumerPcm = normalizedPcmBuffer;
            }

            if (listenerEnabled.get()) {
                try {
                    sendListenerPcm(consumerPcm, consumerLength);
                } catch (java.net.SocketException se) {
                    Log.i(TAG, "Listener socket closed: " + se.getMessage());
                    running.set(false);
                    break;
                } catch (Throwable t) {
                    Log.w(TAG, "Listener PCM send failed: " + t.getMessage());
                    running.set(false);
                    break;
                }
            }

            if (!recordForMuxing) continue;
            if (heldByDaemon()) continue;

            // PTS handling: the input PTS is irrelevant here — the drain
            // assigns each output frame a PTS from a sample-count clock (see
            // the field doc on audioPtsBaseUs / the onEncodedFrame stamp). We pass 0
            // to queueInputBuffer because (a) some BYD AOSP AAC encoders rewrite
            // input PTSs anyway, and (b) the output PTS is derived from the
            // emitted-frame count, not from this value.

            try {
                Integer free = freeInputs.poll(INPUT_WAIT_MS, TimeUnit.MILLISECONDS);
                int inputIndex = free != null ? free : -1;
                if (inputIndex >= 0) {
                    ByteBuffer inBuf = aacEncoder.getInputBuffer(inputIndex);
                    if (inBuf != null) {
                        inBuf.clear();
                        inBuf.put(consumerPcm, 0, consumerLength);
                        aacEncoder.queueInputBuffer(
                                inputIndex, 0, consumerLength, 0L, 0);
                    }
                }
                // No free input within INPUT_WAIT_MS just means the encoder
                // is busy — drop this PCM chunk rather than block
                // indefinitely. The encoder catches up within milliseconds.
            } catch (InterruptedException ie) {
                // cleanup()'s shutdownNow: running is already false.
                Thread.currentThread().interrupt();
                break;
            } catch (IllegalStateException ise) {
                Log.w(TAG, "Encoder queue failed: " + ise.getMessage());
                running.set(false);
                break;
            }
        }
        // EOS is signalled from cleanup() (after AudioRecord.stop()),
        // not here — queueing EOS while the encoder may already be
        // in mid-shutdown races with stop()/release() and throws
        // IllegalStateException intermittently.
    }

    /**
     * A read that failed before the first chunk arrived means the input never delivered audio
     * (refused by the head unit on a non-MIC source, see {@link #sourceRefused}); a stop() in
     * progress has already cleared {@code running} and never counts. Flagged before
     * {@code running} flips so the owner sees both together.
     */
    private void noteReadFailure() {
        if (!deliveredPcm && running.get()) recordFailed = true;
        running.set(false);
    }

    private int normalizePcmRate(byte[] pcm, int length) {
        int inputLength = length & ~1;
        int repeat = SAMPLE_RATE / captureSampleRate;
        int required = inputLength * repeat;
        if (normalizedPcmBuffer == null
                || normalizedPcmBuffer.length < required) {
            normalizedPcmBuffer = new byte[required];
        }
        // ponytail: zero-order hold is enough for intelligible 8 kHz speech;
        // use a band-limited resampler only if cabin-listener fidelity matters.
        int output = 0;
        for (int input = 0; input < inputLength; input += 2) {
            byte low = pcm[input];
            byte high = pcm[input + 1];
            for (int copy = 0; copy < repeat; copy++) {
                normalizedPcmBuffer[output++] = low;
                normalizedPcmBuffer[output++] = high;
            }
        }
        return output;
    }

    /** Capture thread: whether the daemon holds the encoder now (see HOLD_LEASE_NANOS). Never throws. */
    private boolean heldByDaemon() {
        java.io.DataInputStream in = daemonIn;
        if (in == null) return false;
        long now = System.nanoTime();
        boolean held = false;
        try {
            if (holdBroken) {
                // Still drained, so the daemon's few writes never fill the socket and stall it.
                int n = in.available();
                if (n > 0) in.skipBytes(n);
                return false;
            }
            // Every downstream message is [4][type]: read only whole ones, never block.
            while (in.available() >= 8) {
                int length = in.readInt();
                int type = in.readInt();
                if (length != 4) throw new IOException("bad daemon frame length " + length);
                holdUntilNanos = nextHoldUntil(type, now);
            }
            held = holdUntilNanos != 0L && now - holdUntilNanos < 0;
            if (held && now - lastProbeNanos >= HOLD_PROBE_NANOS) {
                lastProbeNanos = now;
                synchronized (this) {
                    DataOutputStream o = out;
                    if (o == null) throw new IOException("ingest socket unavailable");
                    o.write(new byte[] {0, 0, 0, 4, 0, 0, 0, MSG_PROBE});
                }
            }
        } catch (Throwable t) {
            // Encode from now on, on this connection.
            if (!holdBroken) Log.w(TAG, "Daemon hold disabled: " + t.getMessage());
            holdBroken = true;
            holdUntilNanos = 0L;
            held = false;
        }
        if (held != holding) {
            holding = held;
            if (!held) staleOutputs.set(STALE_OUTPUTS_AFTER_HOLD);
            Log.i(TAG, held ? "Cabin audio encoder held by the daemon"
                    : "Cabin audio encoder resumed");
        }
        return held;
    }

    /** The hold deadline after a daemon message: HOLD extends the lease; RESUME or anything else ends it. */
    static long nextHoldUntil(int type, long now) {
        if (type != DAEMON_HOLD) return 0L;
        long until = now + HOLD_LEASE_NANOS;
        return until == 0L ? 1L : until;
    }

    private void sendListenerPcm(byte[] pcm, int length) throws IOException {
        // Frame format: [4 totalLength][4 msgType][N PCM bytes].
        // The daemon fan-out is bounded and lossy, so this loopback write
        // never waits on a slow browser.
        synchronized (this) {
            DataOutputStream o = out;
            if (o == null) throw new IOException("ingest socket unavailable");
            // One write per frame, like the AAC frames in onEncodedFrame.
            int frameBytes = PCM_HEADER_BYTES + length;
            if (listenerScratch == null || frameBytes > listenerScratch.length) {
                listenerScratch = new byte[frameBytes];
            }
            putIntBE(listenerScratch, 0, 4 + length);
            putIntBE(listenerScratch, 4, MSG_PCM);
            System.arraycopy(pcm, 0, listenerScratch, PCM_HEADER_BYTES, length);
            o.write(listenerScratch, 0, frameBytes);
        }
    }

    /** Big-endian int, the byte order DataOutputStream.writeInt puts on the wire. */
    static void putIntBE(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    /** Big-endian long, as DataOutputStream.writeLong. */
    static void putLongBE(byte[] b, int off, long v) {
        putIntBE(b, off, (int) (v >>> 32));
        putIntBE(b, off + 4, (int) v);
    }

    // ==================== ENCODED FRAMES ====================

    /** Encoder callback thread ("AudioDrain"): one encoded AAC frame to the daemon. */
    private void onEncodedFrame(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
        lastFrameNanos = System.nanoTime();
        boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
        try {
            ByteBuffer outBuf = drainFailed ? null : codec.getOutputBuffer(index);
            if (outBuf == null || info.size <= 0
                    || (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                // Empty or CODEC_CONFIG: we hand-built our own CSD-0 in CONFIG,
                // so the encoder's must not reach the daemon. EOS may ride on
                // either (handled below).
                codec.releaseOutputBuffer(index, false);
                return;
            }
            if (staleOutputs.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                // Pre-hold samples (STALE_OUTPUTS_AFTER_HOLD): not sent, and the cadence clock does not count them.
                codec.releaseOutputBuffer(index, false);
                return;
            }

            outBuf.position(info.offset);
            outBuf.limit(info.offset + info.size);

            // Sample-accurate PTS. AAC-LC = AAC_SAMPLES_PER_FRAME (1024)
            // samples/frame = a constant 21.333 ms at SAMPLE_RATE, so we
            // advance a sample counter rather than read wall-clock here.
            // This makes frame spacing perfectly even and strictly
            // monotonic, which is what fixes the choppy-audio + dropped-
            // frame symptoms (see the field doc on audioPtsBaseUs). The
            // base is captured once from System.nanoTime()/1000 so audio
            // shares the video clock domain; thereafter PTS is pure
            // arithmetic. We DELIBERATELY ignore info.presentationTimeUs —
            // some BYD AOSP AAC encoders rewrite it to start at 0.
            long nowUs = System.nanoTime() / 1000L;
            if (audioPtsBaseUs < 0) {
                audioPtsBaseUs = nowUs;
                emittedSamples = 0L;
            }
            long ptsUs = audioPtsBaseUs
                + (emittedSamples * 1_000_000L) / SAMPLE_RATE;
            // Drift guard: if captureLoop dropped PCM chunks under encoder
            // backpressure, fewer frames were emitted than real time
            // elapsed, so the cadence clock lags wall-clock. When the lag
            // exceeds the threshold, jump the base FORWARD to real time so
            // the audio gap matches the real dropped-audio gap (bounded
            // drift) — forward-only keeps PTS monotonic.
            long realElapsedUs = nowUs - audioPtsBaseUs;
            long cadenceElapsedUs = (emittedSamples * 1_000_000L) / SAMPLE_RATE;
            if (realElapsedUs - cadenceElapsedUs > AUDIO_PTS_RESYNC_THRESHOLD_US) {
                audioPtsBaseUs = nowUs - cadenceElapsedUs;
                ptsUs = audioPtsBaseUs + cadenceElapsedUs;
            }
            emittedSamples += AAC_SAMPLES_PER_FRAME;

            // Frame format: [4 totalLength][4 msgType][8 ptsUs][N AAC bytes]
            // totalLength counts msgType + ptsUs + AAC = 4 + 8 + N = 12 + N
            int totalLength = 4 + 8 + info.size;
            synchronized (this) {
                DataOutputStream o = out;
                if (o == null) {
                    codec.releaseOutputBuffer(index, false);
                    return;
                }
                // One write per frame. DataOutputStream does not buffer and the
                // socket has TCP_NODELAY, so every write() is its own loopback
                // segment and wakes the daemon: header and payload go together.
                // FIX H3: the scratch is reused; AAC frames are <1500 bytes.
                int frameBytes = DATA_HEADER_BYTES + info.size;
                if (drainScratch == null || frameBytes > drainScratch.length) {
                    drainScratch = new byte[Math.max(frameBytes, 2048)];
                }
                putIntBE(drainScratch, 0, totalLength);
                putIntBE(drainScratch, 4, MSG_DATA);
                putLongBE(drainScratch, 8, ptsUs);
                outBuf.get(drainScratch, DATA_HEADER_BYTES, info.size);
                o.write(drainScratch, 0, frameBytes);
            }

            codec.releaseOutputBuffer(index, false);
        } catch (java.net.SocketException se) {
            Log.i(TAG, "Drain socket closed: " + se.getMessage());
            drainFailed = true;
            running.set(false);
            releaseQuietly(codec, index);
        } catch (Throwable t) {
            // Includes IllegalStateException once cleanup() stopped the codec.
            if (running.get()) Log.w(TAG, "Drain error: " + t.getMessage());
            drainFailed = true;
            running.set(false);
            releaseQuietly(codec, index);
        } finally {
            // A long socket write is progress too, not idle time.
            lastFrameNanos = System.nanoTime();
            if (eos) {
                CountDownLatch latch = eosSeen;
                if (latch != null) latch.countDown();
            }
        }
    }

    private static void releaseQuietly(MediaCodec codec, int index) {
        try { codec.releaseOutputBuffer(index, false); } catch (Throwable ignored) {}
    }

    /** stop() + release(), at most once whichever thread gets there first. */
    private static void stopAndRelease(MediaCodec codec, AtomicBoolean released) {
        if (!released.compareAndSet(false, true)) return;
        try { codec.stop(); } catch (Throwable ignored) {}
        try { codec.release(); } catch (Throwable ignored) {}
    }

    /**
     * After stop(): waits for the EOS frame, or for the encoder to go quiet when
     * no EOS could be queued, like the old drain loop: up to EOS_IDLE_MS without
     * a new frame, and EOS_MAX_MS in total. True when the EOS frame came back.
     */
    private boolean awaitDrainTail(CountDownLatch eos) {
        long start = System.nanoTime();
        long deadline = start + EOS_MAX_MS * 1_000_000L;
        while (true) {
            long now = System.nanoTime();
            long idleEnd = Math.max(start, lastFrameNanos) + EOS_IDLE_MS * 1_000_000L;
            long until = Math.min(deadline, idleEnd);
            if (until <= now) return false;
            if (awaitFully(eos, Math.min(until - now, 20_000_000L))) return true;
        }
    }

    /**
     * latch.await that an interrupt cannot cut short: these waits guard the codec
     * teardown, and an interrupted stop() (a service shutdownNow) must not release
     * the codec under a running callback. The interrupt flag is restored after.
     */
    private static boolean awaitFully(CountDownLatch latch, long timeoutNanos) {
        boolean interrupted = false;
        long deadline = System.nanoTime() + timeoutNanos;
        try {
            while (true) {
                long left = deadline - System.nanoTime();
                if (left <= 0) return latch.getCount() == 0;
                try {
                    return latch.await(left, TimeUnit.NANOSECONDS);
                } catch (InterruptedException ie) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /**
     * Stalled daemon socket: makes a blocked write (AudioDrain's frame or the
     * capture thread's listener PCM) fail now instead of at step 7, so the joins
     * and the codec teardown below do not wait on it.
     */
    private void shutdownIngestOutput() {
        Socket s = socket;
        if (s == null) return;
        try { s.shutdownOutput(); } catch (Throwable ignored) {}
    }

    // ==================== CLEANUP ====================

    private void cleanup() {
        // An interrupted caller (a service's shutdownNow in the middle of
        // stop()) must not cut the EOS and the joins short: the old sync code
        // ignored interrupts there (dequeueInputBuffer). Restored at the end.
        boolean wasInterrupted = Thread.interrupted();
        // Order matters here. Adreno + BYD AOSP audio HAL deadlocks
        // if AudioRecord is released while the capture thread is
        // mid-read; encoder stop() under a running callback is
        // the codec race step 6 avoids by stopping it on the callback thread.
        //
        // PREVIOUS ORDERING was wrong: it sent EOS, then awaitTermination,
        // then AudioRecord.stop(). But AudioRecord.read() is NOT
        // interruptible — Thread.interrupt() does not unblock it. When
        // the BYD audio HAL stalls (mic claimed by voice-asst / BT call),
        // the capture thread sits inside read() for seconds; awaitTermination
        // returns false; we then called audioRecord.stop() while the
        // capture thread was still mid-read → undefined behaviour on
        // Adreno (HAL crash, ANR, sticky mic indicator).
        //
        //   1. running=false (already set by stop())
        //   2. AudioRecord.stop() — this causes any in-flight read() to
        //      return -3 (ERROR_INVALID_OPERATION) IMMEDIATELY. The
        //      capture thread's loop then sees running=false and exits
        //      cleanly; the executor await below now actually completes.
        //   2b. shutdownNow the capture executor (one 500 ms window for
        //       the drain tail and its join, as before)
        //   3. signal EOS; the callbacks ship the tail until EOS or idle
        //   4. join the capture thread within what is left of the window
        //   5. AudioRecord.release()
        //   6. encoder.stop() + release(), on the callback thread
        //   7. close socket

        // 2. AudioRecord.stop() FIRST so any blocked read() returns
        //    promptly. This is the fix for the cleanup deadlock — the
        //    inline comment in this file's earlier revision stated
        //    "stop AudioRecord first to make read() return promptly"
        //    while the code did it last. Now matches the intent.
        //
        //    Wrapped in try/catch(Throwable) because the AudioRecord
        //    may be in a state where stop() throws (already stopped,
        //    HAL session lost, etc.); we still want to proceed with
        //    encoder teardown regardless.
        if (audioRecord != null) {
            try { audioRecord.stop(); } catch (Throwable ignored) {}
        }

        // 2b. Tell the capture thread to exit now (it sees running=false, and
        //     read() already returned from step 2), so its join below shares
        //     one 500 ms window with the drain tail, as the old executor did
        //     for both threads.
        ExecutorService ex;
        synchronized (lifecycleLock) {
            ex = executor;
            executor = null;
        }
        if (ex != null) ex.shutdownNow();
        final long joinDeadline = System.nanoTime() + 500_000_000L;

        // 3. EOS to encoder. Must use queueInputBuffer with
        //    BUFFER_FLAG_END_OF_STREAM — signalEndOfInputStream() is
        //    surface-input only and throws IllegalStateException for
        //    byte-buffer encoders. Retry briefly because the input
        //    queue may be full from the last captureLoop iteration.
        //
        //    The capture thread (now unblocked by step 2) may still
        //    queue one final PCM chunk between the stop() above and
        //    the EOS below; that's fine — the encoder accepts both
        //    and the EOS arrives at the head of the queue eventually.
        MediaCodec enc = aacEncoder;
        if (enc != null && encoderStarted) {
            boolean eosQueued = false;
            for (int i = 0; i < 5; i++) {
                try {
                    Integer ix = freeInputs.poll(10, TimeUnit.MILLISECONDS);
                    if (ix != null) {
                        enc.queueInputBuffer(ix, 0, 0, 0,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        eosQueued = true;
                        break;
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Throwable t) {
                    // Encoder may already be stopped/released by a
                    // failure path in start() — give up silently.
                    break;
                }
            }
            // The callbacks drain what is left; wait for the EOS marker (or,
            // when none could be queued, for the frames still in flight) so
            // the last frames reach the daemon before teardown.
            CountDownLatch eos = eosSeen;
            if (eos == null || !awaitDrainTail(eos)) {
                if (eosQueued) Log.w(TAG, "Drain: no EOS after stop, tearing down");
                // Possibly a stalled daemon socket: unblock any write now.
                shutdownIngestOutput();
            }
        }

        // 4. Join the capture thread (stopped at step 2b) within what is
        //    left of the shared 500 ms window. The drain already saw EOS
        //    above, or gave up.
        if (ex != null) {
            try {
                ex.awaitTermination(Math.max(0L, joinDeadline - System.nanoTime()),
                        TimeUnit.NANOSECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }

        // 5. AudioRecord.release() AFTER capture thread has joined.
        //    Releasing while a thread is still inside read() is the
        //    Adreno-deadlock case the ordering above is built to avoid.
        //    The session effects go first: they belong to the record's session.
        releaseVoiceEffects();
        if (audioRecord != null) {
            try { audioRecord.release(); } catch (Throwable ignored) {}
            audioRecord = null;
        }

        // 6. Encoder teardown, on the callback thread so it can never overlap
        //    a callback still using the codec (the old code joined the drain
        //    thread before stop()). If that thread is stuck, for example in a
        //    blocked socket write, fall back to doing it here.
        MediaCodec codec = aacEncoder;
        aacEncoder = null;
        HandlerThread cb = encoderThread;
        encoderThread = null;
        boolean done = codec == null;
        if (codec != null) {
            final AtomicBoolean released = new AtomicBoolean(false);
            android.os.Looper looper = cb != null ? cb.getLooper() : null;
            if (looper != null) {
                final CountDownLatch teardown = new CountDownLatch(1);
                boolean posted = new Handler(looper).post(() -> {
                    stopAndRelease(codec, released);
                    teardown.countDown();
                });
                if (posted) {
                    done = awaitFully(teardown, CODEC_TEARDOWN_WAIT_MS * 1_000_000L);
                    if (!done) {
                        // Still behind a write: fail it, then give it a moment.
                        shutdownIngestOutput();
                        done = awaitFully(teardown, 100_000_000L);
                    }
                }
            }
            if (!done) stopAndRelease(codec, released);
        }
        if (cb != null) {
            cb.quitSafely();
            if (done) {
                try {
                    cb.join(200);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        freeInputs.clear();

        // 7. Socket teardown.
        OutputStream o = out;
        out = null;
        if (o != null) {
            try { o.close(); } catch (Throwable ignored) {}
        }
        normalizedPcmBuffer = null;
        Socket s = socket;
        socket = null;
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) {}
        }
        if (wasInterrupted) Thread.currentThread().interrupt();
    }
}
