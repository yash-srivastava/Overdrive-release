package com.overdrive.app.surveillance;

import com.overdrive.app.diagnostics.PipelineStats;
import com.overdrive.app.storage.removable.RemovableStorageFs;

import android.graphics.ImageFormat;
import android.media.ImageWriter;
import android.media.MediaCodec;
import com.overdrive.app.logging.DaemonLogger;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Bundle;
import android.view.Surface;

import com.overdrive.app.telegram.TelegramNotifier;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * HardwareEventRecorderGpu - MediaCodec encoder with Surface input for GPU pipeline.
 *
 * This encoder receives frames directly from GPU via Surface, enabling
 * zero-copy recording. Configured for 2560x1920 @ 15 FPS with adaptive bitrate.
 *
 * Key features:
 * - COLOR_FormatSurface input (GPU → Encoder)
 * - Sync frame request on event detection
 * - Adaptive bitrate (3-8 Mbps)
 * - File rotation and corruption protection
 * - Stream splitting (H.264 output → Disk + Network simultaneously)
 *
 * <h3>Lock ordering (read this before adding any new lock or call site)</h3>
 * Three locks are used by this class plus its sibling {@code GpuMosaicRecorder}.
 * Always acquire them in this order; releasing in reverse is fine but never
 * acquire a higher-numbered lock while already holding a lower-numbered one
 * in reverse:
 * <ol>
 *   <li><b>{@code GpuMosaicRecorder.recordingLock}</b> — outermost. Wraps the
 *       wrapper-level {@code recording} flag and the inner call to
 *       {@code triggerEventRecording}.</li>
 *   <li><b>{@code startStopLock}</b> — encoder-level start/stop. Wraps
 *       {@link #triggerEventRecording} and the public stop entry points
 *       (so a start cannot interleave with a stop on a different thread).
 *       The drainer/disk-writer threads do NOT take this lock.</li>
 *   <li><b>{@code muxerLock}</b> — innermost. Serializes muxer field access
 *       (writeSampleData, addTrack, start, stop, release, reassign).</li>
 * </ol>
 * Violating the order risks a deadlock if any path ever tries to acquire
 * {@code startStopLock} while already holding {@code muxerLock}, or
 * {@code recordingLock} while already holding {@code startStopLock}. Today
 * no path does, and the lock-ordering invariant exists to keep it that way.
 *
 * <p>Background threads (drainer at {@link #drainerThread}, disk writer at
 * {@link #diskWriterThread}) only touch {@code muxerLock}. They observe
 * state changes to the volatile {@code isWritingToFile} /
 * {@code muxerStarted} flags written by the start/stop paths, and never try
 * to acquire the higher-level locks. Segment rotation executes on the DISK
 * WRITER (writer-owned rotation: the drainer only arms it and packages the
 * splice frame as a ROTATE queue ticket; the drainer never takes
 * {@code muxerLock} on the rotation path).
 */
public class HardwareEventRecorderGpu {
    private static final String TAG = "HWEncoderGpu";
    private static final DaemonLogger logger = DaemonLogger.getInstance(TAG);
    
    /**
     * Callback interface for streaming H.264 packets.
     * Enables zero-overhead streaming by reusing encoder output.
     */
    public interface StreamCallback {
        /**
         * Called when SPS/PPS headers are available (codec config).
         * Must be sent to clients before any video frames.
         */
        void onSpsPps(ByteBuffer sps, ByteBuffer pps);
        
        /**
         * Called for each encoded H.264 frame.
         * 
         * @param h264Data Encoded frame data
         * @param info Buffer info (size, offset, timestamp, flags)
         */
        void onH264Packet(ByteBuffer h264Data, MediaCodec.BufferInfo info);

        /**
         * Called once when this encoder is being retired and the callback is
         * about to be cleared ({@link #clearStreamCallback()}): a quality
         * change restarting the stream encoder, an idle shutdown or a
         * pipeline stop. No further {@link #onH264Packet} calls follow from
         * this encoder. A live viewer should re-attach to the replacement
         * encoder (which sends fresh SPS/PPS) rather than wait for its idle
         * timeout.
         *
         * <p>Invoked under the encoder's callback lock from the thread that
         * disables streaming: implementations MUST NOT block (hand off to the
         * viewer's own thread, e.g. by offering a sentinel into its queue).
         */
        default void onStreamRetired() {}
    }

    /** Resolves replay storage only after the encoded range is strongly pinned. */
    public interface ManualClipOutputProvider {
        File createOutputFile();
    }
    
    // Configuration
    private final int width;
    private final int height;
    private volatile int fps;
    private volatile int bitrate;
    private volatile String activeOutputMimeType;
    private volatile String activeEncoderName;
    private volatile boolean hevcFallback;
    private String codecMimeType = MediaFormat.MIMETYPE_VIDEO_AVC;  // Default H.264

    // ── A/B TEST TOGGLE ──────────────────────────────────────────────────
    // KEY_OPERATING_RATE pin master switch. Currently FALSE to address the
    // "recorded video smooth but whole head unit laggy" symptom: when pinned,
    // the encoder holds the Venus / GPU clock at full frequency for the entire
    // recording (no DVFS-down between frames), which raises sustained SoC
    // temperature and can make the thermal governor throttle the cores the BYD
    // UI runs on — our pinned encode stays smooth while the un-pinned OEM UI
    // loses the clock lottery.
    //   false = (current) let Venus DVFS down between frames — cooler SoC, less
    //           thermal throttling of the OEM UI. Risk: may reintroduce the
    //           100-200ms eglSwap stalls in OUR recording the pin was added to
    //           prevent (v18.1). Watch recorded clips for freeze-and-skip; if
    //           it returns, flip back to true.
    //   true  = pin at fps (legacy behaviour, added v18.1) — smoother OUR video,
    //           hotter SoC.
    // Affects the PRIMARY recorder only; secondary encoders (OEM dashcam, live
    // stream) already force this off via setPinOperatingRate(false).
    private static final boolean PIN_OPERATING_RATE = false;

    // KEY_OPERATING_RATE pin policy. Initialised from the PIN_OPERATING_RATE
    // master switch above. When two encoders run concurrently on the single
    // SDM665 Venus H.264 block, both pinning at fps over-subscribes the
    // firmware's frequency budget and produces the exact stalls the pin was
    // meant to prevent. Secondary encoders (e.g. OEM dashcam alongside pano)
    // call setPinOperatingRate(false) before init() so only the primary
    // encoder claims the frequency lock.
    private boolean pinOperatingRate = PIN_OPERATING_RATE;
    
    // Encoder
    // Volatile because release() (lifecycle thread) nulls this while the
    // trigger thread reads it post-format-barrier and the drainer thread
    // calls dequeueOutputBuffer on it. Same cross-thread-visibility class
    // as savedFormat.
    private volatile MediaCodec encoder;
    private Surface inputSurface;

    // CPU recording engine: frames go into YUV input buffers, no input surface.
    // cpuInput is requested before init(); cpuInputOpen is true only while a
    // started codec accepts frames. cpuInputLock keeps a frame copy from
    // writing into codec buffers that stop()/release() is freeing.
    private volatile boolean cpuInput;
    private volatile boolean cpuInputOpen;
    private final java.util.concurrent.locks.ReentrantLock cpuInputLock =
        new java.util.concurrent.locks.ReentrantLock();

    // ImageWriter input (API 29+): the compose writes straight into the encoder's input
    // surface buffers, which saves media.codec a copy of each frame. That encoder tags its
    // SPS BT.709, so the drain retags it BT.601 limited, as buffer input. Any failure
    // falls back to buffer input for the rest of the process (writerInputBlock).
    private static final int WRITER_IMAGES = 4;
    private static final long WRITER_STALL_NS = 3_000_000_000L;
    // The only encoder measured with this input: another one (Codec2, another gralloc) could
    // range-convert graphic-buffer pixels, and the BT.601-limited retag would then be wrong.
    private static final String WRITER_ENCODER = "OMX.qcom.video.encoder.hevc";
    // Parameter sets precede the first slice within a few hundred bytes.
    private static final int RETAG_WINDOW = 4096;
    // Test hook, read every 5 s: `setprop debug.overdrive.writer_fail 1` makes the next
    // image write throw, so the fallback can be checked on a car mid-recording.
    private static final String WRITER_FAIL_PROPERTY = "debug.overdrive.writer_fail";
    private static volatile String writerInputBlock;
    private long writerFaultCheckNs;
    private ImageWriter imageWriter;
    private Surface writerSurface;
    private android.os.HandlerThread writerReleaseThread;
    private java.util.concurrent.atomic.AtomicInteger writerInFlight;
    private long writerFullSinceNs;
    private volatile boolean writerSession;
    private volatile boolean writerFailed;
    private boolean writerPlanesLogged;
    private HevcVuiRewriter vuiRewriter;
    private ByteBuffer retagBuffer;
    private byte[] retagScratch;

    // Muxer
    // SOTA: All muxer operations (writeSampleData, addTrack, start, stop, release,
    // and reassignment of the `muxer` reference) MUST be performed while holding
    // muxerLock. This makes muxer access fully serial across the drainer thread,
    // disk writer thread, rotator (drainer), and the close caller. Without this
    // lock, a concurrent writeSampleData against a stopping muxer corrupts the
    // moov atom and leaves a sized-but-unplayable .mp4 on disk — exactly the
    // failure mode that triggered this rewrite.
    private final Object muxerLock = new Object();
    private volatile MediaMuxer muxer;
    private volatile int trackIndex = -1;
    private volatile int audioTrackIndex = -1;
    private volatile boolean muxerStarted = false;
    // Recovery journal of the live segment (video, and audio when the segment has it); guarded by
    // muxerLock. Opened lazily by the disk writer's first write so no other thread does journal I/O.
    private SegmentJournal activeJournal;
    private File journalPendingTmp;
    private MediaFormat journalPendingFormat;
    private AudioConfig journalPendingAudio;  // the audio track the segment's muxer got, or null

    // Audio muxing: enabled at recording-start time when (a) the user has
    // turned audioEnabled on in UnifiedConfigManager, and (b) the app
    // process has connected to AacIngestServer and uploaded its CSD-0.
    // Once a recording is in flight the audio track is fixed for the
    // lifetime of the muxer (MediaMuxer cannot addTrack post-start) — flips
    // of the user toggle apply at the next segment rotation or next event.
    //
    // The four AAC parameters (csd0, sampleRate, channelCount, bitrate) are
    // bundled into a single immutable {@link AudioConfig} reference, swapped
    // atomically via the volatile {@link #audioConfig} field. This eliminates
    // the torn-read race where a concurrent setAudioConfig between reading
    // (e.g.) audioCsd0 and audioSampleRate could produce a malformed muxer
    // format. Readers snapshot the volatile once, then use only the locals.
    private static final class AudioConfig {
        final byte[] csd0;          // never null, never empty
        final int sampleRate;
        final int channelCount;
        final int bitrate;
        AudioConfig(byte[] csd, int sr, int ch, int br) {
            this.csd0 = csd;
            this.sampleRate = sr;
            this.channelCount = ch;
            this.bitrate = br;
        }
    }
    private volatile AudioConfig audioConfig;  // null = audio muxing disabled

    // Confidence counter: number of audio packets received via
    // pushAudioPacket since the current audioConfig was set. Used by
    // maybeAddAudioTrack to decide whether to add an audio track to a
    // new muxer. If we add a track but never write any samples to it,
    // some Android versions reject muxer.stop() (sees an empty track)
    // and the segment ends up quarantined as .broken — turning a benign
    // "audio not flowing yet" into a lost video clip.
    //
    // Reset to 0 on every setAudioConfig() call (including disable) so
    // the next "is audio actually live?" decision uses fresh evidence.
    // The first segment after audio is enabled may open video-only if
    // packets haven't arrived yet by the time the muxer starts; the
    // next segment rotation picks up the audio track. Subsequent
    // segments are guaranteed to have audio so long as the app keeps
    // pushing packets.
    private volatile long audioPacketCountSinceConfigSet = 0;
    // One rotation per audio session/recording once cabin audio is flowing into a video-only segment.
    private volatile boolean audioUpgradeRotationRequested = false;
    private static final long AUDIO_UPGRADE_MIN_PACKETS = 25;
    private static final long AUDIO_UPGRADE_MIN_SEGMENT_AGE_MS = 1_500;
    // A segment's open time is not its playable length: after ACC ON the
    // camera may take seconds to deliver the first frame. Avoid rotating a
    // near-empty MP4 simply because cabin AAC became available meanwhile.
    private static final long AUDIO_UPGRADE_MIN_VIDEO_SPAN_US = 5_000_000L;
    private static final long AUDIO_UPGRADE_MIN_SPACING_MS = 60_000;
    private volatile long lastAudioUpgradeElapsedMs = 0L;
    // Latest ring PTS at the Surveillance -> ACC ON edge: the next start's pre-roll begins after it (one-shot).
    private volatile long preRecordFencePtsUs = Long.MIN_VALUE;
    private volatile long preRecordFenceSetAtElapsedMs = 0L;
    private static final long PRE_RECORD_FENCE_TTL_MS = 120_000L;
    // Only the panoramic recorder supplies a capture-time floor across a lane gap.
    private volatile java.util.function.LongSupplier recorderLaneHistoryFloor;
    private volatile long initialLiveLaneFloorPtsUs = Long.MIN_VALUE;
    // Audio PTS rebasing. Audio packets share the muxer's monotonic timeline
    // with video — both are rebased against the SAME ptsOriginUs so A/V
    // remain time-aligned in the output mp4. Audio packets that arrive
    // before the first video packet seed the origin themselves; the
    // existing rebase guard (clamp negative → 0) keeps later video packets
    // from injecting negative-rebased PTSs.
    // Set true by the disk writer when it gives up after repeated I/O failures
    // (typically SD card unmount). The current segment's mdat is broken at that
    // point — the close/rotate paths consult this flag and refuse to rename
    // tempFile -> outputPath, so the user never sees a half-written .mp4 with the
    // final extension. Reset whenever a new disk writer instance starts.
    private volatile boolean writerAbortedCorrupt = false;
    /** The recording's SD card or USB drive was pulled out: its clip is left alone there, for recovery
     *  once the volume is back. Set and reset with {@link #writerAbortedCorrupt}. */
    private volatile boolean outputVolumeRemoved = false;
    /** Latest disk-write error message captured by the disk-writer abort path.
     *  Surfaces to UI status APIs so the user sees something more specific
     *  than a stuck "Recording" badge. Cleared on the next successful start. */
    private volatile String writerAbortedErrorMessage = null;

    /** Optional callback invoked once when the disk writer aborts due to
     *  consecutive write failures (typically SD-card unmount or a full
     *  volume). Owners (OEM pipeline, sentry engine) wire this so they can
     *  flip their {@code recording} flag and write a UCM {@code lastWriteError}
     *  WITHOUT polling — the previous design left the pipeline reporting
     *  "Recording" indefinitely while the muxer was already dead. */
    public interface WriterAbortListener {
        void onWriterAborted(String reason);
    }
    private volatile WriterAbortListener writerAbortListener = null;

    /**
     * Dispatches the writer-abort callback on a detached daemon thread —
     * NEVER synchronously. Both abort-discovery sites run on worker threads
     * that the listener's typical response must JOIN: the disk writer's
     * failure-threshold abort runs on the disk writer itself, and the
     * drainer's abort-stop branch runs on the drainer, while listeners (OEM
     * pipeline, sentry engine) respond by calling stopEventRecording — whose
     * close path joins those same threads. A synchronous callback therefore
     * SELF-JOINS: the join burns its full deadline against a thread that is
     * alive by definition (it is executing the join), the stop helper
     * declares a false wedge, the terminal latch trips, and a trip-safe
     * process restart is requested for a perfectly stoppable worker.
     *
     * <p>ONCE-ONLY + LIFECYCLE FENCE. Both discovery sites can fire for the
     * SAME abort (the writer latches writerAbortedCorrupt and notifies; the
     * drainer's abort-stop branch notifies again on its next tick), and an
     * asynchronous delivery can be delayed past RMM's wedge recovery — the
     * listeners read LIVE state (the OEM pipeline reads its current encoder
     * field, GpuMosaicRecorder its current recording flag), so a duplicate
     * or stale delivery would stop the healthy SUCCESSOR recording. The
     * abort is stamped with its recording generation, delivered at most
     * once per generation ({@link #lastAbortNotifiedGen}), and the
     * generation is re-checked immediately before the listener runs.
     */
    private void notifyWriterAbortedAsync(final String reason,
                                          final long abortGeneration) {
        final WriterAbortListener cb = writerAbortListener;
        if (cb == null) {
            return;
        }
        long prev = lastAbortNotifiedGen.getAndSet(abortGeneration);
        if (prev == abortGeneration) {
            logger.debug("Writer-abort notification suppressed — already "
                + "delivered for recording generation " + abortGeneration);
            return;
        }
        Thread t = new Thread(
                () -> deliverWriterAbort(cb, abortGeneration, reason),
                "WriterAbortNotify");
        t.setDaemon(true);
        t.start();
    }

    /** One abort notification per recording generation (see
     *  {@link #notifyWriterAbortedAsync}). */
    private final java.util.concurrent.atomic.AtomicLong lastAbortNotifiedGen =
        new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);
    /** The recording generation captured AT the writer's failure latch
     *  (writerAbortedCorrupt = true). Both notify sites for that abort use
     *  this ONE immutable stamp — reading the live generation at each
     *  notification let an interleaved close bump make the drainer's site
     *  look like a brand-new abort, defeating once-only delivery. */
    private volatile long abortGenerationAtLatch = Long.MIN_VALUE;

    /**
     * Fenced delivery half of {@link #notifyWriterAbortedAsync}: drops the
     * callback if the recording generation moved on between the abort and
     * this (arbitrarily delayed) dispatch — a trigger or close has taken
     * over, and the listener's stop response would hit the WRONG recording.
     * Package-private so the unit harness can exercise the fence
     * deterministically.
     */
    void deliverWriterAbort(WriterAbortListener cb, long abortGeneration,
                            String reason) {
        if (recordingGeneration != abortGeneration) {
            logger.warn("Writer-abort notification dropped — recording "
                + "generation moved on (" + abortGeneration + " -> "
                + recordingGeneration + "); a successor recording or close "
                + "owns the lifecycle now");
            return;
        }
        try {
            cb.onWriterAborted(reason);
        } catch (Throwable cbErr) {
            logger.warn("WriterAbortListener threw: " + cbErr.getMessage());
        }
    }
    public void setWriterAbortListener(WriterAbortListener listener) {
        this.writerAbortListener = listener;
    }
    public boolean isWriterAborted() { return writerAbortedCorrupt; }

    /**
     * The volume under {@code root} was pulled out. Writes to it can keep succeeding into the page cache, so the
     * disk writer may never notice: give up the open recording as after repeated write errors. The drainer then
     * ends it and tells the owner, who starts a new one.
     */
    public boolean abortIfRecordingOn(String root) {
        String path = outputPath;
        if (!isWritingToFile || writerAbortedCorrupt || path == null || !path.startsWith(root + "/")) return false;
        writerAbortedErrorMessage = "storage removed";
        abortGenerationAtLatch = recordingGeneration;
        outputVolumeRemoved = true;
        writerAbortedCorrupt = true;
        return true;
    }
    // Log throttle for the "encoder hasn't published format" spin path.
    // The drainer's 16 ms cadence would spam this same line ~70 Hz on a
    // wedged encoder; throttle to once per 30 s so the log captures the
    // condition without burying everything else.
    private volatile long lastNoFormatRotationLogMs = 0;
    // Volatile because the drainer thread (writer at INFO_OUTPUT_FORMAT_CHANGED)
    // and the trigger thread (reader in waitForFormat / triggerEventRecording's
    // savedFormat barrier, plus isFormatAvailable's external pollers) live on
    // different threads. Thread.sleep(50) is NOT a documented memory barrier;
    // on weak-memory ARM cores the trigger could spin the full 2 s on a stale
    // null even after the drainer published the format.
    private volatile MediaFormat savedFormat = null;  // Save format for reuse

    // FIX (audit R5): timestamp of last successful encoded-output dequeue.
    // RMM's wedge ticker reads this via getLastEncodedFrameMs() to detect
    // encoder hangs that don't surface through isRunning()/isRecording()
    // (e.g. MediaCodec drainer alive but no frames coming out). Updated
    // only on real coded frames (outputBufferIndex >= 0 with bufferInfo.size > 0
    // and not CODEC_CONFIG); INFO_TRY_AGAIN_LATER and INFO_OUTPUT_FORMAT_CHANGED
    // do not update it.
    private volatile long lastEncodedFrameMs = 0L;

    // Monotonic sibling of lastEncodedFrameMs (SystemClock.elapsedRealtime).
    // ManualClipService's encoder-freshness gate compares against this one so
    // a GPS/NTP wall-clock step mid post-roll can't make a healthy encoder
    // read as stale and cancel an accepted replay. The wall-clock field stays
    // untouched for the RMM wedge ticker's existing consumers.
    private volatile long lastEncodedFrameElapsedMs = 0L;
    // Legacy ACC ON camera reopen: the next start waits for a frame encoded after this
    // instant. Opened on the dark camera, a clip sat empty and was then cut to <1 s by
    // the audio-upgrade rotation the moment video resumed (#543). 0 = no barrier.
    private final java.util.concurrent.atomic.AtomicLong freshFrameBarrierElapsedMs =
        new java.util.concurrent.atomic.AtomicLong(0L);
    private static final long FRESH_FRAME_BARRIER_TTL_MS = 90_000L;
    // Coded-frame count barrier (0 frames = the time-based rule above).
    private volatile long codedFrameCount = 0L;
    // Encoded-fps log window (drain thread only): shows an encoder falling behind its rate.
    private long fpsWindowStartMs;
    private long fpsWindowStartCount;
    private volatile long freshFrameBarrierCodedCount = 0L;
    private volatile int freshFrameBarrierMinFrames = 0;
    private final java.util.concurrent.atomic.AtomicReference<FreshFrameListener>
        freshFrameListener = new java.util.concurrent.atomic.AtomicReference<>();

    private static final class FreshFrameListener {
        final long targetCodedCount;
        final Runnable action;

        FreshFrameListener(long targetCodedCount, Runnable action) {
            this.targetCodedCount = targetCodedCount;
            this.action = action;
        }
    }

    // FIX (false-GREEN: "REC/MIC green but no video file"): timestamp of the
    // last VIDEO sample actually written to the muxer (disk). Distinct from
    // lastEncodedFrameMs, which is stamped on every coded frame dequeued from
    // the encoder BEFORE the disk-write step — and the encoder always runs to
    // feed the pre-record ring, so lastEncodedFrameMs advances even when
    // NOTHING is being muxed to a file. The wedge ticker therefore could not
    // tell "muxer open and frames landing on disk" from "muxer open but every
    // write is failing / dropped / the segment will be discarded." This is the
    // true "bytes are reaching disk" signal: updated ONLY inside the disk
    // writer's successful writeRebased (video track) and seeded at segment
    // open / rotation so a fresh segment isn't mistaken for a stall. RMM reads
    // it via getLastDiskWrittenMs(). 0 = no signal yet (skip the check).
    private volatile long lastDiskWrittenMs = 0L;

    // Pre-record ring buffer.
    // SOTA: byte-ring (single contiguous direct ByteBuffer) shared across encoder
    // instances. Replaces the former per-packet slot pool, which
    // padded every slot to 1 MB regardless of frame size — 80% memory waste +
    // OOM at MAX/30fps. Byte ring packs bytes tightly; same 64 MB budget that
    // held 5s of MAX H.265 in the slot pool now holds ~50s.
    //
    // Static so it survives encoder reinit. The arena is never resized while an
    // encoder is producing into it; a LARGER requirement (longer saved replay
    // window, or a higher recording bitrate than the one the ring was first
    // sized for) is applied at the next encoder (re)init, when the ring is idle
    // and has just been cleared — see regrowSharedRingLocked. Without that
    // regrow, a ring sized by the FIRST encoder of the process (e.g. a 3 Mbps
    // boot-time tier) could never hold the configured replay window at the
    // 6 Mbps the recorder actually runs at, and every replay key press was
    // refused with RESTART_REQUIRED even though a cold start reproduced the
    // same undersized allocation.
    private static H264ByteRingBuffer sharedPreRecordBuffer;
    private static int sharedPreRecordBudgetBytes = 0;  // actual size of allocated ring, 0 if none
    private static final Object bufferLock = new Object();
    // Encoders attached to sharedPreRecordBuffer, and when the count last reached zero.
    // Once no encoder has held the ring for SHARED_RING_IDLE_RELEASE_MS it is dropped
    // (tens of MB of Java heap); the next init() allocates it again on the cold path.
    // Guarded by bufferLock.
    private static int sharedRingUsers = 0;
    private static long sharedRingIdleSinceMs = 0L;
    static final long SHARED_RING_IDLE_RELEASE_MS = 120_000L;
    private static java.util.concurrent.ScheduledThreadPoolExecutor sharedRingReleaser;
    // Java-heap headroom that must REMAIN after a shared-ring regrow. On Android
    // a direct ByteBuffer is heap-backed (byte[]), so the old and new arenas are
    // both heap-resident until the next GC reclaims the old one. The margin keeps
    // that transient peak from pushing the daemon (max heap ~256 MB) into OOM;
    // when it cannot be honoured the old ring is kept and the caller logs the
    // shortfall exactly as before.
    static final long SHARED_RING_REGROW_HEAP_MARGIN_BYTES = 32L * 1024 * 1024;

    // Audio pre-record ring — small in-memory deque of recent AAC frames
    // captured continuously while the user has audio enabled. At event-trigger
    // time the ring is drained alongside the video pre-record flush so the
    // first ~5 s of every event clip have audio instead of silence.
    //
    // Sized for 62 s × 64 kbps × 1.5 overhead ≈ 744 KB — negligible vs. the
    // video ring. Static so it survives encoder reinit (codec/bitrate
    // changes don't drop the audio capture window). The ring captures
    // continuously regardless of whether the daemon is currently writing a
    // file — that's the entire point of pre-record. Its content is gated by
    // the volatile audioConfig holder inside pushAudioPacket: when audio is
    // disabled (audioConfig == null) we skip the ring add to avoid wasted
    // byte copies. The ring is cleared by setAudioConfig(null) /
    // disableAudioMuxing() so a later re-enable doesn't inherit stale (and
    // almost certainly out-of-window) packets from the prior session.
    /** Keep enough audio for the longest manual replay window. Event-trigger
     *  drains are still filtered to their own configured pre-roll. */
    private static final int AUDIO_PRE_RECORD_SECONDS = 62;
    /** Bitrate the audio ring is sized for. AppAudioCaptureController encodes
     *  AAC-LC at 64 kbps; sizing the ring to match keeps the byte budget
     *  realistic regardless of the per-segment audioBitrate the muxer ends
     *  up announcing (those two values are not always equal — the muxer's
     *  KEY_BIT_RATE is informational, the actual encoder bitrate lives in
     *  the app process). */
    private static final int AUDIO_PRE_RECORD_BITRATE_BPS = 64_000;
    /** Event pre-roll audio never reaches further back than the video span plus this, from the youngest AAC. */
    private static final long AUDIO_PRE_ROLL_CLOCK_SLACK_US = 2_000_000L;
    private static final AacCircularBuffer aacRing =
        new AacCircularBuffer(AUDIO_PRE_RECORD_SECONDS, AUDIO_PRE_RECORD_BITRATE_BPS);
    // The dense byte ring replaces the old hundreds-of-slots pool that could
    // retain ~187 MB at MAX/30fps. A 128 MiB ceiling holds 62 seconds at the
    // measured MAX H.264 rate while remaining materially below that legacy
    // footprint. The long arena is allocated only on a cold/shared-ring init;
    // runtime config changes never double-allocate the old and new arenas.
    private static final int PRE_RECORD_BUDGET_CEILING_BYTES = 128 * 1024 * 1024;
    // Keep normal event and per-camera OEM encoders at the existing small
    // allocation. Only a configured long replay window requests a larger arena.
    private static final int PRE_RECORD_BUDGET_FLOOR_BYTES = 8 * 1024 * 1024;
    // If the full long-replay arena cannot be allocated, retain a useful history
    // without making 64 MiB the floor for every encoder instance.
    private static final int LONG_REPLAY_FALLBACK_BYTES = 64 * 1024 * 1024;
    // Long-run allowance for aggregate VBR/IDR overshoot. The prior 1.4 factor
    // described a one-second peak and over-provisioned the whole 60-second
    // window; measured MAX output is ~103% of target, so 10% is conservative.
    private static final double PRE_RECORD_BITRATE_OVERHEAD = 1.10;
    // Replay arenas must hold the whole window at the encoder's VBR peak, not its
    // target: H.265 at a 10 Mbps target ran 1.2-1.3x while driving.
    private static final double MANUAL_CLIP_VBR_HEADROOM = 1.5;
    // Headroom never grows an arena past this; the daemon heap (max ~256 MB) runs
    // ~110 MB besides the ring, so long windows keep their nominal size.
    private static final int MANUAL_CLIP_VBR_ARENA_CAP_BYTES = 64 * 1024 * 1024;
    // A requested window must begin on the preceding IDR. Retain one complete
    // two-second GOP beyond the user-visible duration so exact 30/60-second
    // requests do not intermittently start at the next keyframe and fail.
    private static final int MANUAL_CLIP_GOP_HEADROOM_SECONDS = 2;
    // A selected pre-roll this much shorter than requested is logged as a shortfall.
    private static final long PRE_RECORD_SHORTFALL_TOLERANCE_MS = 2_000L;

    // Floor for a start-truncated manual-clip export (see the
    // allowStartTruncation overload of exportManualClip): if adopting the
    // first decodable keyframe would leave less than this before the
    // requested end, refuse instead of emitting a useless sliver.
    private static final long MANUAL_CLIP_MIN_TRUNCATED_SPAN_US = 1_000_000L;
    private volatile H264ByteRingBuffer preRecordBuffer;  // Reference to shared buffer

    // Per-instance pre-record arena. When {@code useInstancePreRecordBuffer}
    // is true, init() allocates a private {@link H264ByteRingBuffer} owned
    // by THIS encoder rather than wiring up to {@link #sharedPreRecordBuffer}.
    //
    // The shared static ring is single-producer by design (see
    // {@link H264ByteRingBuffer}'s class javadoc — pano + OEM both writing
    // would interleave SPS/PPS from two bitstreams and corrupt the flush).
    // Pano keeps the static shared ring (cheaper memory peak across reinit
    // cycles); OEM opts into a per-instance ring so it can have its own
    // pre-roll without colliding with pano. The instance ring is freed on
    // {@link #release} — cost is one direct allocation per OEM start, paid
    // once per ACC cycle. */
    private boolean useInstancePreRecordBuffer = false;
    /** Tracks whether {@link #preRecordBuffer} on THIS instance is the
     * exclusive owner of the byte arena (true) or just a borrowed reference
     * to the static shared ring (false). Drives the release path: instance
     * arenas get nulled (the JVM Cleaner reclaims the direct memory on next
     * GC); shared references just get unhooked, leaving the static buffer
     * alive for the next encoder. */
    private boolean preRecordBufferIsInstance = false;
    /** This encoder is counted in sharedRingUsers. */
    private boolean holdsSharedRing = false;
    // Volatile + accessed only under startStopLock for read-modify-write safety.
    // Concurrent triggerEventRecording calls (e.g., RecordingModeManager + the
    // deferred-format listener thread firing in the same window) used to both
    // pass the `if (isWritingToFile)` check and build two muxers, leaving two
    // .mp4.tmp files on disk with timestamps milliseconds apart. The lock
    // closes that window.
    private volatile boolean isWritingToFile = false;
    private final Object startStopLock = new Object();
    
    // SOTA: Pre-record flush is a streaming Cursor over the byte ring,
    // carried inside a single FLUSH_HISTORY control entry on
    // {@code muxerWriteQueue}. The trigger thread pins the cursor and
    // enqueues the job (no copies); the DISK WRITER thread streams the
    // history from the ring straight into the muxer via a reusable buffer
    // (processFlushHistoryJob) and closes the cursor (releasing the pin)
    // when exhausted or aborted. The drainer thread never touches history
    // packets, so a slow SD card cannot park the codec-drain loop behind
    // the multi-second history write.
    // True from trigger (job enqueued) until the writer completes the job;
    // also the manual-replay mutual-exclusion signal.
    private volatile boolean flushInProgress = false;
    /** Manual replay reservation, held from the physical-key trigger through
     * post-roll collection and remux. It deliberately does not hold
     * startStopLock across that interval, so camera lifecycle and live event
     * recording remain available while event pre-roll yields the shared ring. */
    private volatile boolean manualClipExportInProgress = false;
    /** Live-only event starts wait for the requested IDR before their own muxer
     * accepts video or audio. The encoder, history ring, stream, and continuous
     * dashcam remain live while this gate is armed. */
    private volatile boolean awaitLiveMuxerKeyframe = false;
    private volatile long actualPreRecordDurationMs = 0;  // Actual duration of flushed pre-record buffer
    /** Reusable read buffer + BufferInfo for FLUSH_HISTORY processing. The
     * disk-writer thread is the sole consumer, so both can be reused without
     * locking. The buffer grows to the largest history packet seen and is
     * retained across jobs — one allocation per size step, not per packet. */
    private ByteBuffer historyReadBuffer = null;
    private final MediaCodec.BufferInfo historyReadInfo = new MediaCodec.BufferInfo();

    // SOTA: Muxer write queue — decouples encoder dequeue from SD card I/O.
    // The encoder dequeue loop copies frame data and releases the encoder buffer
    // immediately, then pushes to this queue. A dedicated disk writer thread
    // polls the queue and writes to the muxer. This prevents SD card I/O stalls
    // (which can be 50-100ms during garbage collection) from blocking the encoder,
    // which would cause the GPU to stall and drop camera frames.
    //
    // Capacity reasoning (post-RC7): doubled from 300 to 600 because the
    // original ceiling produced eglSwap backpressure when an SD-card delete
    // burst (e.g. cleanup of 19 files / 118 MB observed in field logs) ran
    // alongside the encoder writes. With RC5/RC8 we now defer cleanup during
    // recording, but a real-world segment rotation (~50-200 ms muxer-stop
    // pause) plus periodic GC pauses can still produce 5-15 frame backlogs
    // at 30 fps. 600 entries × ~256 KB worst-case ≈ 150 MB ceiling — paid
    // only under sustained backpressure that the drop-policy will reduce
    // anyway. Memory cost is bounded by the pool's actual usage, not the
    // capacity, so steady-state RAM is unchanged.
    private static final int MUXER_WRITE_QUEUE_CAPACITY = 600;

    /**
     * Pooled muxer packet. Direct ByteBuffer allocation is the JNI hop that
     * stalls the drainer on Adreno+lowmem hardware (5–50 ms native heap walk
     * during a 76-packet pre-record flush). The pool reuses fixed-capacity
     * direct buffers and only grows when a packet exceeds every existing
     * pool slot — which is rare in steady state.
     *
     * Pool ownership: the drainer thread acquires (or grows) a packet via
     * {@link #acquireMuxerPacket}, copies encoded bytes into it, and pushes
     * to {@link #muxerWriteQueue}. The disk writer thread pulls, calls
     * {@link MediaMuxer#writeSampleData}, then returns the packet via
     * {@link #releaseMuxerPacket}. The drop-policy in offerMuxerPacket
     * also returns evicted packets to the pool.
     */
    private static final class MuxerPacket {
        ByteBuffer data;             // direct buffer, capacity == pool slot size
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int payloadSize;             // valid byte count inside data
        // Track this packet belongs to. -1 = video track (default for back-compat
        // with the existing video-only callers). Audio packets pushed via
        // pushAudioPacket() set this to AUDIO_TRACK_MARKER, which the disk-writer
        // remaps to the live audioTrackIndex at write time. We can't resolve to
        // the real index at enqueue time because the audio track isn't added
        // until the muxer starts.
        int trackKind = TRACK_KIND_VIDEO;

        // FLUSH_HISTORY writer job (pre-record/slow-SD fix): a control
        // entry carrying the pinned pre-record ring cursor and the staged
        // historical AAC. Enqueued once per triggerEventRecording — at the
        // queue head, after muxer.start(), before the live-recording gates
        // open — and consumed by the DISK WRITER thread, which streams the
        // history from the ring into the muxer via a reusable buffer. This
        // moves the multi-MB history copy off the drainer thread so a slow
        // SD card can never park the codec-drain loop (the GL-watchdog
        // crash). A history job is never evicted by the drop policy and is
        // never pooled; queue drains must close its cursor (releasing the
        // ring pin) via discardQueuedPacket. `data` stays null.
        H264ByteRingBuffer.Cursor historyCursor;
        java.util.List<AacCircularBuffer.Packet> historyAudio;

        // Writer-owned rotation: recording generation stamped at splice
        // capture. The disk writer refuses a ticket whose generation is
        // stale (recording closed / retriggered while the ticket was in
        // flight). Only meaningful when trackKind == TRACK_KIND_ROTATE.
        long rotateGeneration;
        // ROTATE only: recordingSessionId at capture; -1 once the frame has
        // been written (as the new segment's first sample or into the old one).
        long sessionId = -1;
        // System.nanoTime()/1000 when the drainer copied the frame; -1 if unknown.
        long drainUs = -1;

        boolean isFlushHistory() {
            return historyCursor != null || historyAudio != null;
        }

        /** Control entries are queue-order barriers/commands (FLUSH_HISTORY,
         *  ROTATE) — never evicted by the drop policy and never written as
         *  ordinary samples. */
        boolean isControl() {
            return isFlushHistory() || trackKind == TRACK_KIND_ROTATE;
        }

        boolean isKeyFrame() {
            return (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        }

        /** Reset position/limit to expose the payload to MediaMuxer. */
        void rewindForWrite() {
            data.position(0);
            data.limit(payloadSize);
        }
    }

    // Track-kind markers stored in MuxerPacket.trackKind. The disk writer
    // resolves them to the live trackIndex/audioTrackIndex at write time.
    private static final int TRACK_KIND_VIDEO = 0;
    private static final int TRACK_KIND_AUDIO = 1;
    // Writer-owned rotation control ticket. Carries the splice frame's bytes;
    // the disk writer swaps muxers when the ticket reaches the queue head and
    // writes the carried frame as the new file's first sample (swap command +
    // keyframe as ONE atomic queue entry — a rotated segment can never lose
    // its splice frame to a drop policy or write it to the wrong muxer).
    private static final int TRACK_KIND_ROTATE = 2;

    /**
     * Rebase a packet's PTS to be relative to the muxer's origin (first
     * packet's PTS) and write it. On the first call after a muxer start
     * (ptsOriginUs == -1), capture the packet's PTS as origin and write
     * with PTS=0; subsequent calls subtract origin.
     *
     * <p>Why: encoder PTSs are absolute (from process start). Pre-record
     * packets have PTSs from seconds ago; live packets are current.
     * MediaMuxer mostly handles non-zero origins, but the first muxer
     * instance after `savedFormat` capture has been observed to write a
     * mp4 whose declared duration disagrees with the actual bitstream
     * span — playback freezes at the declared duration mark on the very
     * first recording. Rebasing to 0 eliminates the ambiguity for ALL
     * muxer instances.
     *
     * <p>Caller must hold {@code muxerLock}. Sets {@code firstFramePtsUs}
     * + {@code lastFramePtsUs} to the REBASED values so the duration
     * computation in the close path uses them directly without a second
     * subtraction.
     *
     * @return true if write succeeded; false if MediaMuxer threw (caller
     *         decides whether to abort the recording).
     */
    private boolean writeRebased(android.media.MediaMuxer mux, int trackIdx,
                                 java.nio.ByteBuffer data,
                                 android.media.MediaCodec.BufferInfo info) {
        return writeRebased(mux, trackIdx, data, info, -1L);
    }

    /** @param drainUs the packet's drain stamp ({@link MuxerPacket#drainUs}); -1 if unknown. */
    private boolean writeRebased(android.media.MediaMuxer mux, int trackIdx,
                                 java.nio.ByteBuffer data,
                                 android.media.MediaCodec.BufferInfo info,
                                 long drainUs) {
        if (ptsOriginUs < 0) {
            ptsOriginUs = info.presentationTimeUs;
        }
        // Clock-domain jump guard. The encoder surface is stamped (via
        // eglPresentationTimeANDROID) with a PTS sourced from either the BYD
        // HAL sensor clock (a stuck, ~uptime-epoch counter) or System.nanoTime
        // (CLOCK_MONOTONIC). When the camera pipeline transitions between those
        // domains — most often after a camera/encoder restart triggered by an
        // SD-card unmount, the GL watchdog, or an ACC bounce, where the stuck-
        // clock latch re-evaluates while a muxer's origin is already seeded —
        // two consecutive frames land in different domains and differ by
        // billions of µs. Subtracting the old origin then records that gap as
        // literal playback time: a 2-min clip's moov declares 55 min – 1 hr
        // (the exact field symptom). MediaMuxer also drops every "future"
        // sample after the jump, leaving the file both mis-timed AND near-empty.
        //
        // Detect a jump from the previous source PTS larger than any real
        // inter-frame gap can be, and RE-ANCHOR: shift ptsOriginUs so this
        // frame continues one nominal frame-interval after the last written
        // one. The resulting clip has a small (sub-frame-interval) seam at the
        // transition instead of a 55-min cliff, and stays fully playable.
        // A long gap that matches the drain clock is real and kept, so video
        // stays aligned with audio across a delivery pause.
        if (lastSourcePtsUs >= 0) {
            long sourceGap = info.presentationTimeUs - lastSourcePtsUs;
            if (isPtsDiscontinuity(sourceGap, drainUs, lastSourceDrainUs)) {
                long frameIntervalUs = fps > 0 ? (1_000_000L / fps) : 33_333L;
                // New origin places info.presentationTimeUs at
                // (lastRebased + frameInterval): rebasedPts below becomes that
                // value, preserving a monotonic, plausibly-spaced timeline.
                long targetRebased = (lastFramePtsUs >= 0 ? lastFramePtsUs : 0) + frameIntervalUs;
                ptsOriginUs = info.presentationTimeUs - targetRebased;
                long n = ptsReanchorCount.incrementAndGet();
                if (n % 50 == 1) {
                    logger.warn("PTS clock-domain jump #" + n + " (source gap "
                        + sourceGap + "us > " + MAX_PLAUSIBLE_INTERFRAME_GAP_US
                        + "us) — re-anchored origin to keep moov duration honest");
                }
            }
        }
        lastSourcePtsUs = info.presentationTimeUs;
        lastSourceDrainUs = drainUs;
        long rebasedPts = info.presentationTimeUs - ptsOriginUs;
        // Defensive: a packet with a PTS earlier than origin would produce
        // a negative rebased PTS, which MediaMuxer rejects with
        // IllegalArgumentException. Clamp to 0 — that packet's PTS gets
        // collapsed to the origin frame, which is what the user sees as
        // "the recording starts at frame 0". This can only happen if a
        // pre-record cursor packet whose PTS is older than the first
        // written packet arrives — the cursor flush enqueues in PTS order
        // so it shouldn't, but the defense costs nothing.
        if (rebasedPts < 0) rebasedPts = 0;
        // PER-TRACK MONOTONICITY GUARD (video). Mirrors the audio guard below
        // (writeAudioRebased). MediaMuxer requires each track's samples to be
        // strictly PTS-increasing; MediaCodec's HEVC bitstream likewise needs
        // monotonic DTS or the decoder's reference-picture-set breaks
        // ("Could not find ref with POC N / First slice in a frame missing" →
        // visible corruption from the offending frame onward). Two ways this
        // bites the VIDEO track specifically at the pre-record splice:
        //   1. The <0 clamp above collapses several early pre-record packets
        //      onto rebasedPts==0 — duplicates.
        //   2. The pre-record cursor flush interleaves with live capture in the
        //      disk-writer queue (enqueue order, NOT PTS order), so an out-of-
        //      order older pre-record frame can arrive after a newer one AND
        //      re-trigger the clock-domain re-anchor above (sourceGap<0), which
        //      shifts ptsOriginUs and produces colliding/backward rebased PTS.
        //      (Field-observed: event_20260701_172035 — ffprobe showed
        //      "non monotonically increasing dts 7>=7, 15>=15…" then HEVC RPS
        //      errors; corruption began right after the ~7s pre-record region.
        //      The very next clip, which did NOT re-anchor, was clean.)
        // NUDGE the offending packet (never drop it). This encoder emits a
        // no-B, reference-P (IPPP) stream — HEVCProfileMain with KEY_MAX_B_FRAMES
        // unset / KEY_LATENCY=0, or AVCProfileBaseline which forbids B-frames.
        // In such a stream every kept P references the most-recent coded picture
        // in decode order, so DROPPING a colliding P-frame does NOT fix the
        // corruption — it MOVES it from the muxer-DTS layer to the decoder-RPS
        // layer: the next kept P (the resumed live frame, still a P since
        // triggerEventRecording forces no IDR) references a reconstructed
        // picture now absent from the decoder DPB ("Could not find ref with
        // POC N / First slice in a frame missing"), corrupting every frame
        // until the next IDR (~2s). Container PTS is independent of the HEVC
        // slice POC, so a 1µs nudge keeps the frame AND its reference chain,
        // giving strictly-increasing DTS with NO RPS break — strictly safer
        // than DROP for this stream. The keyframe path always nudged for the
        // same monotonicity reason; the P-frame path now matches it.
        // Consecutive collisions stay strictly increasing because each nudge
        // advances lastFramePtsUs by 1 (a burst of N collisions rebases to
        // last+1, last+2, … last+N). firstFramePtsUs<0 (first frame of a
        // segment) skips the guard, so the leading frame is never mangled.
        if (firstFramePtsUs >= 0 && rebasedPts <= lastFramePtsUs) {
            boolean isKeyframe =
                (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
            // NUDGE PTS one microsecond past the last written frame so it stays
            // strictly monotonic and playable. A 1µs shift on a ~66ms frame
            // interval is imperceptible and keeps the moov duration honest.
            // Applies to keyframes (never drop an IDR) AND P-frames (dropping a
            // reference-P strands the next P's RPS to the next IDR).
            rebasedPts = lastFramePtsUs + 1;
            long n = videoNonMonotonicNudgeCount.incrementAndGet();
            if (n % 50 == 1) {
                logger.warn("Video PTS not monotonic (rebased " + rebasedPts
                    + "us <= last " + lastFramePtsUs + "us) — nudged +1µs, #" + n
                    + " (isKey=" + isKeyframe + "); pre-record splice / re-anchor collision");
            }
        }
        // Mutate the BufferInfo for the muxer call. After write, restore
        // the absolute PTS so any caller that read info.presentationTimeUs
        // for stats/PTS-tracking sees the original encoder timestamp.
        long absolutePts = info.presentationTimeUs;
        info.presentationTimeUs = rebasedPts;
        long writeStart = PipelineStats.startWrite();
        try {
            mux.writeSampleData(trackIdx, data, info);
        } catch (Exception e) {
            PipelineStats.count(PipelineStats.WRITE_FAILED);
            info.presentationTimeUs = absolutePts;
            throw e instanceof RuntimeException
                ? (RuntimeException) e : new RuntimeException(e);
        }
        info.presentationTimeUs = absolutePts;
        PipelineStats.count(PipelineStats.WRITE);
        if (firstFramePtsUs < 0) PipelineStats.count(PipelineStats.FIRST_WRITE);
        if (writeStart != 0L) {
            PipelineStats.timing(PipelineStats.WRITE_TIME, System.nanoTime() - writeStart);
            if (drainUs > 0) PipelineStats.timing(PipelineStats.PACKET_AGE, writeStart - drainUs * 1000L);
        }
        // Track REBASED PTS for duration computation. The close path uses
        // (lastFramePtsUs - firstFramePtsUs) which on a rebased timeline
        // is just lastFramePtsUs (since firstFramePtsUs == 0).
        if (firstFramePtsUs < 0) firstFramePtsUs = rebasedPts;
        lastFramePtsUs = rebasedPts;
        writtenVideoSpanUs = lastFramePtsUs - firstFramePtsUs;
        if (mux == muxer) {
            int lens = lensStateAt(absolutePts);
            if (lens != LENS_OTHER) segLensRawFrames++;
            else segLensOtherFrames++;
            if (lens == LENS_STRIP) segLensStripFrames++;
            SegmentJournal journal = activeJournal;
            if (journal == null && journalPendingTmp != null) {
                journal = SegmentJournal.open(journalPendingTmp, journalPendingFormat,
                        journalAudio(journalPendingAudio));
                activeJournal = journal;
                journalPendingTmp = null;
                journalPendingFormat = null;
                journalPendingAudio = null;
            }
            if (journal != null) journal.appendVideo(info.flags, info.size, rebasedPts);
        }
        return true;
    }

    /**
     * Caller holds muxerLock. The segment gets a recovery journal on its first write;
     * {@code audio} is the config its muxer's audio track was added with, or null.
     */
    private void openJournalLocked(File tmp, MediaFormat format, AudioConfig audio) {
        SegmentJournal previous = activeJournal;
        activeJournal = null;
        if (previous != null) previous.abandon();
        journalPendingTmp = tmp;
        journalPendingFormat = tmp != null ? format : null;
        journalPendingAudio = tmp != null ? audio : null;
    }

    private static SegmentJournal.Audio journalAudio(AudioConfig cfg) {
        return cfg == null ? null : new SegmentJournal.Audio(MediaFormat.MIMETYPE_AUDIO_AAC,
                cfg.sampleRate, cfg.channelCount, cfg.bitrate,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC, cfg.csd0);
    }

    /** Caller holds muxerLock. Hands the live journal to the caller; no I/O here. */
    private SegmentJournal takeJournalLocked() {
        SegmentJournal journal = activeJournal;
        activeJournal = null;
        journalPendingTmp = null;
        journalPendingFormat = null;
        journalPendingAudio = null;
        return journal;
    }

    /**
     * Audio counterpart of {@link #writeRebased}. Audio shares ptsOriginUs
     * with video so the muxer's two tracks land on a single monotonic
     * timeline. Audio packets do NOT contribute to firstFramePtsUs/lastFramePtsUs
     * — those track recorded video duration only (used by the close path
     * to compute clip duration). Audio is purely passenger on the segment.
     *
     * <p>Caller must hold {@code muxerLock}.
     *
     * <p>Audio NEVER seeds {@code ptsOriginUs}. If an audio packet arrives
     * while origin is still -1, it is dropped — the next video frame
     * (which writeRebased seeds origin from unconditionally) is what sets
     * the segment's PTS=0 anchor. Letting audio seed origin would back-
     * date the timeline by up to the pre-record window (~5 s) and produce
     * a clip whose tkhd declares audio-led duration with silent video at
     * the head; players freeze at the head for the offset duration.
     *
     * <p>Negative-rebased PTSs are NOT clamped to 0 here (unlike the video
     * path). Multiple audio packets clamped to PTS=0 would collide on the
     * muxer's audio track and produce out-of-order samples that some
     * players reject. Instead, an offending audio packet is dropped
     * silently and counted in {@link #audioWriteFailureCount} — a tiny
     * audio gap is preferable to a corrupt audio track. Video rebase
     * keeps its clamp because video's first-frame clamping is the
     * documented "recording starts at frame 0" behaviour.
     *
     * @return true if write succeeded; false if MediaMuxer threw, the
     *         packet had a negative rebased PTS, or the video origin
     *         hasn't been seeded yet (the audio gap is logged but the
     *         video recording continues).
     */
    private boolean writeRebasedAudio(android.media.MediaMuxer mux, int trackIdx,
                                      java.nio.ByteBuffer data,
                                      android.media.MediaCodec.BufferInfo info) {
        if (ptsOriginUs < 0) {
            // Wait for video to seed the origin. Pre-record audio drain
            // often enqueues audio packets BEFORE the first live video
            // frame; if we seeded ptsOriginUs from audio's (old) PTS
            // here, subsequent video frames would rebase to a multi-
            // second positive offset and the segment's tkhd would
            // declare audio-led duration with silent video at the head
            // — players freeze for ~5 s (the pre-record window) at the
            // start of the clip.
            //
            // Drop this audio packet instead. Bounded: writeRebased
            // (video) seeds ptsOriginUs unconditionally on its first
            // call, so the window where audio is dropped is at most
            // one pre-record cursor flush + the first video frame's
            // latency — typically <100 ms of audio. The next live
            // audio frame after the video seed will rebase positively
            // and write normally.
            long n = audioWriteFailureCount.incrementAndGet();
            if (n % 200 == 1) {
                logger.debug("Audio packet dropped (no video origin yet, #" + n + ")");
            }
            return false;
        }
        long rebasedPts = info.presentationTimeUs - ptsOriginUs;
        if (rebasedPts < 0) {
            // Drop instead of clamping. See javadoc.
            long n = audioWriteFailureCount.incrementAndGet();
            if (n % 100 == 1) {
                logger.warn("Audio packet dropped (negative rebased PTS, #" + n + ")");
            }
            return false;
        }
        // Per-track monotonicity guard. MediaMuxer rejects writeSampleData
        // when a packet's PTS is ≤ the previous packet's PTS on the SAME
        // track. This bites us because pre-record audio is drained AFTER
        // muxer start (so the first pre-record packet's PTS is small)
        // while live capture packets arrive with current PTSs and may
        // interleave with the pre-record drain in muxerWriteQueue. The
        // disk writer serializes by enqueue order, not PTS order — so a
        // live packet (T) can land before a pre-record packet (T-5s),
        // causing every subsequent pre-record packet to fail.
        //
        // Drop any audio packet whose rebased PTS is not strictly greater
        // than the last successfully-written audio PTS. The dropped
        // packets show up as a silent gap, NOT as a corrupt audio track.
        // Both video and audio are rebased against the same ptsOriginUs
        // so the timeline stays aligned.
        if (rebasedPts <= lastAudioPtsUs) {
            long n = audioWriteFailureCount.incrementAndGet();
            if (n % 200 == 1) {
                logger.debug("Audio packet dropped (PTS not monotonic: " + rebasedPts
                    + "us <= last " + lastAudioPtsUs + "us, #" + n + ")");
            }
            return false;
        }
        AudioConfig gapCfg = audioConfig;
        if (gapCfg != null && AacGapFill.hasGap(lastAudioPtsUs, rebasedPts, gapCfg.sampleRate)) {
            fillAudioGapLocked(mux, trackIdx, gapCfg, rebasedPts);
        }
        long absolutePts = info.presentationTimeUs;
        info.presentationTimeUs = rebasedPts;
        try {
            mux.writeSampleData(trackIdx, data, info);
            lastAudioPtsUs = rebasedPts;
            SegmentJournal journal = mux == muxer ? activeJournal : null;
            if (journal != null) journal.appendAudio(info.flags, data, info.offset, info.size, rebasedPts);
        } catch (Exception e) {
            info.presentationTimeUs = absolutePts;
            // Don't propagate — an audio write failure should never abort
            // a recording. Log once per 100 to keep field debugging
            // tractable without flooding.
            long n = audioWriteFailureCount.incrementAndGet();
            if (n % 100 == 1) {
                logger.warn("Audio writeSampleData failed (#" + n + "): " + e.getMessage());
            }
            return false;
        }
        info.presentationTimeUs = absolutePts;
        return true;
    }

    /** Longest audio hole refilled at once: every MediaMuxer write (~0.2 ms) runs under muxerLock. */
    private static final long AUDIO_GAP_FILL_MAX_US = 10_000_000L;
    private final java.util.concurrent.atomic.AtomicLong audioGapFillCount =
        new java.util.concurrent.atomic.AtomicLong(0);

    /**
     * Caller holds muxerLock. Closes the live track's hole before {@code rebasedPts} with AAC the
     * ring still holds (refused at a gate or by a full queue), then silence. Never throws.
     */
    private void fillAudioGapLocked(MediaMuxer mux, int trackIdx, AudioConfig cfg, long rebasedPts) {
        long last = lastAudioPtsUs;
        long gapUs = rebasedPts - Math.max(0L, last);
        long n = audioGapFillCount.incrementAndGet();
        if (gapUs > AUDIO_GAP_FILL_MAX_US
                || rebasedPts > Math.max(0L, lastFramePtsUs) + AUDIO_GAP_FILL_MAX_US) {
            if (n <= 20 || n % 50 == 0) {
                logger.warn("Audio gap of " + gapUs / 1000 + " ms before " + rebasedPts / 1000
                    + " ms left open (fill bound " + AUDIO_GAP_FILL_MAX_US / 1000 + " ms, #" + n + ")");
            }
            return;
        }
        AacGapFill fill = new AacGapFill(mux, trackIdx,
            AacGapFill.silentFrame(cfg.csd0, cfg.channelCount), cfg.sampleRate, last);
        SegmentJournal journal = mux == muxer ? activeJournal : null;
        if (journal != null) fill.sink = (frame, size, pts) -> journal.appendAudio(0, frame, 0, size, pts);
        try {
            long fromUs = ptsOriginUs + Math.max(0L, last + 1);
            for (AacCircularBuffer.Packet p : aacRing.snapshotRange(fromUs, ptsOriginUs + rebasedPts - 1)) {
                fill.writeRecovered(p.data, p.ptsUs - ptsOriginUs);
            }
            fill.fillSilenceBefore(rebasedPts);
        } catch (Exception e) {
            logger.warn("Audio gap fill stopped: " + e.getMessage());
        }
        lastAudioPtsUs = fill.lastPtsUs;
        if (n <= 20 || n % 50 == 0) {
            logger.info("Audio gap of " + gapUs / 1000 + " ms before " + rebasedPts / 1000 + " ms: "
                + fill.recoveredFrames + " frames recovered, " + fill.silentFrames + " silent (#" + n + ")");
        }
    }

    private final java.util.concurrent.atomic.AtomicLong audioWriteFailureCount =
        new java.util.concurrent.atomic.AtomicLong(0);
    // Count of video packets NUDGED (+1µs) by the per-track monotonicity guard
    // in writeRebased (pre-record splice / clock-domain re-anchor collisions).
    // These frames are kept, not dropped — dropping a reference-P in this no-B
    // IPPP stream would strand the next P's RPS until the next IDR. A handful
    // per event at the splice is expected and harmless; a flood would indicate
    // a deeper PTS problem worth investigating.
    private final java.util.concurrent.atomic.AtomicLong videoNonMonotonicNudgeCount =
        new java.util.concurrent.atomic.AtomicLong(0);
    // Last successfully-written audio PTS (rebased, microseconds). Used
    // to enforce per-track monotonicity in writeRebasedAudio. Reset on
    // every recording start and segment rotation so the new segment's
    // first audio packet has nothing to compare against.
    private long lastAudioPtsUs = -1L;

    /**
     * Build the AAC audio MediaFormat from the user-supplied CSD-0 and
     * sample/channel parameters, and add it to the given muxer. Called
     * from inside muxerLock at every muxer-start (initial event start,
     * format-changed deferred start, and segment rotation).
     *
     * @return the new audio track index, or -1 if audio is not provisioned
     *         for this segment (toggle off, or app process hasn't sent
     *         a CSD-0 yet). A -1 return is silent — the muxer continues
     *         video-only.
     */
    private int maybeAddAudioTrack(MediaMuxer mux) {
        return maybeAddAudioTrack(mux, audioConfig);
    }

    /**
     * As {@link #maybeAddAudioTrack(MediaMuxer)} with a config the caller snapshotted, so the
     * segment's recovery journal records the exact format the track was added with.
     */
    private int maybeAddAudioTrack(MediaMuxer mux, AudioConfig cfg) {
        // The caller snapshots the volatile holder once. Any concurrent setAudioConfig /
        // disableAudioMuxing only swaps the reference — cfg stays
        // consistent for the duration of the addTrack call.
        if (cfg == null) return -1;
        // Empty-track quarantine guard. If we add an audio track to the
        // muxer but no packet ever reaches writeRebasedAudio in this
        // segment (cold-start race: app's AAC encoder is up and CSD has
        // landed, but the first frame hasn't been pushed by the time the
        // muxer.start() call here lands), some Android versions throw
        // from muxer.stop() because the audio track has zero samples.
        // The whole segment then gets quarantined as .broken — a
        // disproportionately bad outcome for "audio was a few ms late".
        //
        // Gate on packet count: only add the audio track if at least
        // one packet has already flowed under the current audioConfig.
        // The first segment after enabling audio may open video-only;
        // every subsequent segment rotation re-evaluates and picks up
        // audio once packets are confirmed live.
        if (audioPacketCountSinceConfigSet < 1) {
            logger.info("Audio config set but no packets yet — segment opens video-only "
                + "(next rotation will pick up audio)");
            return -1;
        }
        try {
            MediaFormat audioFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                cfg.sampleRate,
                cfg.channelCount);
            audioFormat.setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            audioFormat.setInteger(MediaFormat.KEY_BIT_RATE, cfg.bitrate);
            // Hand-crafted CSD-0 (AudioSpecificConfig). MediaMuxer requires
            // this for AAC tracks; we sidestep waiting for the encoder's
            // INFO_OUTPUT_FORMAT_CHANGED by supplying it from the app's
            // upload. For 48kHz mono AAC-LC the canonical bytes are
            // {0x11, 0x88}; we trust whatever the app sends so other
            // sample rates / channels keep working without a daemon
            // change.
            audioFormat.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(cfg.csd0));
            int idx = mux.addTrack(audioFormat);
            logger.info(String.format(
                "Audio track added (track=%d, %dHz %dch %dkbps, csd0=%d bytes)",
                idx, cfg.sampleRate, cfg.channelCount,
                cfg.bitrate / 1000, cfg.csd0.length));
            return idx;
        } catch (Exception e) {
            logger.warn("Failed to add audio track: " + e.getMessage()
                + " — recording continues video-only");
            return -1;
        }
    }

    // Pooled packets for the muxer write path. The 1 MB sizing ceiling
    // covers worst-case 10 Mbps H.265 IDRs at 2560×1920.
    //
    // Pool size is bounded. The previous version had no upper bound, so a
    // single sustained SD-card backpressure burst could push 600 packets
    // through the queue, each producing a 1 MB direct ByteBuffer that then
    // sat in the pool forever (DirectByteBuffer's Cleaner doesn't fire
    // until GC sees the wrapper unreachable, which never happens for a
    // pool reference). On a 4 GB DiLink head unit this was a slow OOM-kill
    // time bomb for a long-uptime daemon.
    //
    // Cap = MUXER_WRITE_QUEUE_CAPACITY + small headroom for "in flight
    // between dequeue and recycle" packets. Steady-state need is tiny
    // (~10 packets); the cap exists as a defensive ceiling, not a working
    // set target. On overflow we drop the released packet and let GC
    // reclaim the direct buffer.
    private static final int MUXER_PACKET_CEILING = 1024 * 1024;
    // Three-tier pool. The original single-pool design had a single retain
    // ceiling at 256 KB, which forced a fresh allocateDirect(~1 MB) on every
    // IDR at MAX H.264 / MAX-PREMIUM H.265 (IDRs ~700KB-1MB, GOP=fps → once
    // every ~2 s); the resulting 5-50 ms native-heap stall on the drainer
    // thread is exactly what the pool was meant to prevent. Size segregation:
    //   - micro (≤4 KB): AAC frames (~256 B at 64 kbps × 20 ms). Without
    //     this tier audio reuses small-pool 5-30 KB P-frame slots and
    //     chronically wastes ~1.2 MB. Audio runs at ~50 pps so the
    //     working set is bigger than P-frames'; hence the 64-slot cap.
    //   - small (≤256 KB): P-frames.
    //   - large (≤1 MB): IDRs. Tighter cap because in-flight IDRs are rare.
    // Acquire walks the matching tier first, then falls through to a
    // larger tier only if the smaller request can borrow a bigger slot.
    // A request never borrows from a tier whose slot is too small.
    // Release routes by capacity.
    private static final int MUXER_PACKET_MICRO_CEILING = 4 * 1024;
    private static final int MUXER_PACKET_SMALL_CEILING = 256 * 1024;
    // Audio at ~50 pps × 20 ms × queue capacity 600 ⇒ working set of
    // ~30-60 packets in worst-case SD backpressure. 64 is a comfortable
    // ceiling (256 KB total native footprint at 4 KB cap each).
    private static final int MUXER_PACKET_MICRO_POOL_CAP = 64;
    // Drainer's working set is ~10 packets steady-state. Retaining all 600
    // backpressure packets could pin ~154 MiB after the queue recovered;
    // 64 still covers more than two seconds at 30 fps and lets GC reclaim the
    // one-off burst before a large replay arena is allocated at a later boot.
    private static final int MUXER_PACKET_SMALL_POOL_CAP = 64;
    // IDRs land roughly once per GOP (~2 s at 30 fps). The drainer keeps
    // them moving; even under SD backpressure the in-flight count rarely
    // exceeds 4-5. 16 is generous headroom — at 1 MB each that's a 16 MB
    // ceiling on this pool's footprint, well within the daemon's envelope.
    private static final int MUXER_PACKET_LARGE_POOL_CAP = 16;
    private final java.util.concurrent.ConcurrentLinkedDeque<MuxerPacket> muxerPacketPoolMicro =
        new java.util.concurrent.ConcurrentLinkedDeque<>();
    private final java.util.concurrent.ConcurrentLinkedDeque<MuxerPacket> muxerPacketPoolSmall =
        new java.util.concurrent.ConcurrentLinkedDeque<>();
    private final java.util.concurrent.ConcurrentLinkedDeque<MuxerPacket> muxerPacketPoolLarge =
        new java.util.concurrent.ConcurrentLinkedDeque<>();
    // ConcurrentLinkedDeque.size() is O(n); cheap atomic counters sized
    // separately for each pool. Approximate accuracy under contention is
    // fine — the cap check is defensive, not load-bearing.
    private final java.util.concurrent.atomic.AtomicInteger muxerPacketPoolMicroSize =
        new java.util.concurrent.atomic.AtomicInteger(0);
    private final java.util.concurrent.atomic.AtomicInteger muxerPacketPoolSmallSize =
        new java.util.concurrent.atomic.AtomicInteger(0);
    private final java.util.concurrent.atomic.AtomicInteger muxerPacketPoolLargeSize =
        new java.util.concurrent.atomic.AtomicInteger(0);

    private MuxerPacket acquireMuxerPacket(int requiredSize) {
        MuxerPacket p;
        // Walk from the smallest tier that natively fits the request,
        // falling through to larger tiers if the natural tier is empty.
        // A request never borrows from a tier whose slot is too small.
        if (requiredSize <= MUXER_PACKET_MICRO_CEILING) {
            p = takeFromPool(muxerPacketPoolMicro, muxerPacketPoolMicroSize, requiredSize);
            if (p != null) { p.trackKind = TRACK_KIND_VIDEO; return p; }
            p = takeFromPool(muxerPacketPoolSmall, muxerPacketPoolSmallSize, requiredSize);
            if (p != null) { p.trackKind = TRACK_KIND_VIDEO; return p; }
            p = takeFromPool(muxerPacketPoolLarge, muxerPacketPoolLargeSize, requiredSize);
            if (p != null) { p.trackKind = TRACK_KIND_VIDEO; return p; }
        } else if (requiredSize <= MUXER_PACKET_SMALL_CEILING) {
            p = takeFromPool(muxerPacketPoolSmall, muxerPacketPoolSmallSize, requiredSize);
            if (p != null) { p.trackKind = TRACK_KIND_VIDEO; return p; }
            p = takeFromPool(muxerPacketPoolLarge, muxerPacketPoolLargeSize, requiredSize);
            if (p != null) { p.trackKind = TRACK_KIND_VIDEO; return p; }
        } else {
            p = takeFromPool(muxerPacketPoolLarge, muxerPacketPoolLargeSize, requiredSize);
            if (p != null) { p.trackKind = TRACK_KIND_VIDEO; return p; }
        }
        // None fit — allocate a fresh packet. Size to a power-of-two-ish
        // headroom but cap at MUXER_PACKET_CEILING (1 MB) so a corrupt
        // bufferInfo can't push a multi-MB buffer into the pool.
        // trackKind is reset on the pooled path above and on the fresh
        // path here — defense in depth: a future caller that forgets to
        // set trackKind before offer cannot accidentally route a video
        // frame to audio.
        MuxerPacket fresh = new MuxerPacket();
        // A backed-up queue holds every packet on the Java heap: no 2x headroom then.
        int cap = muxerWriteQueue.size() >= HEAP_GUARD_MIN_QUEUED
                ? (requiredSize + 4095) & ~4095
                : Math.max(requiredSize, Math.min(MUXER_PACKET_CEILING, requiredSize * 2));
        fresh.data = ByteBuffer.allocateDirect(cap);
        fresh.trackKind = TRACK_KIND_VIDEO;
        return fresh;
    }

    private MuxerPacket takeFromPool(java.util.concurrent.ConcurrentLinkedDeque<MuxerPacket> pool,
                                     java.util.concurrent.atomic.AtomicInteger size,
                                     int requiredSize) {
        java.util.Iterator<MuxerPacket> it = pool.iterator();
        while (it.hasNext()) {
            MuxerPacket p = it.next();
            if (p.data != null && p.data.capacity() >= requiredSize) {
                if (pool.remove(p)) {
                    size.decrementAndGet();
                    return p;
                }
            }
        }
        return null;
    }

    private void releaseMuxerPacket(MuxerPacket p) {
        if (p == null) return;
        p.sessionId = -1;
        p.drainUs = -1;
        if (p.data == null) return;
        p.data.clear();
        p.payloadSize = 0;
        p.info.set(0, 0, 0, 0);
        // Reset trackKind so a recycled audio packet doesn't accidentally
        // route to the audio track when reused for a video frame.
        p.trackKind = TRACK_KIND_VIDEO;
        int capBytes = p.data.capacity();
        // Drop pathologically oversized buffers (>1 MB) — they're either
        // a bug or a corrupt encoder packet. Let the Cleaner reclaim them.
        if (capBytes > MUXER_PACKET_CEILING) {
            return;
        }
        // Route by capacity. Tiered: micro (≤4KB, audio AAC frames),
        // small (≤256KB, P-frames), large (≤1MB, IDRs). Each tier has
        // its own cap so audio working-set churn cannot evict the
        // P-frame pool, and IDR slots stay tightly bounded.
        if (capBytes > MUXER_PACKET_SMALL_CEILING) {
            if (muxerPacketPoolLargeSize.get() >= MUXER_PACKET_LARGE_POOL_CAP) {
                return;
            }
            muxerPacketPoolLarge.offer(p);
            muxerPacketPoolLargeSize.incrementAndGet();
        } else if (capBytes > MUXER_PACKET_MICRO_CEILING) {
            if (muxerPacketPoolSmallSize.get() >= MUXER_PACKET_SMALL_POOL_CAP) {
                return;
            }
            muxerPacketPoolSmall.offer(p);
            muxerPacketPoolSmallSize.incrementAndGet();
        } else {
            if (muxerPacketPoolMicroSize.get() >= MUXER_PACKET_MICRO_POOL_CAP) {
                return;
            }
            muxerPacketPoolMicro.offer(p);
            muxerPacketPoolMicroSize.incrementAndGet();
        }
    }

    private void fillMuxerPacket(MuxerPacket dst, ByteBuffer src, MediaCodec.BufferInfo srcInfo) {
        dst.data.clear();
        src.position(srcInfo.offset);
        src.limit(srcInfo.offset + srcInfo.size);
        dst.data.put(src);
        dst.data.flip();
        dst.payloadSize = srcInfo.size;
        dst.info.set(0, srcInfo.size, srcInfo.presentationTimeUs, srcInfo.flags);
        dst.drainUs = System.nanoTime() / 1000L;
    }

    // Bounded capacity prevents unbounded growth under SD-card backpressure
    // (drop policy: offerMuxerPacket). take() in the disk writer wakes
    // immediately on push — no 4 ms poll-loop latency.
    private final java.util.concurrent.LinkedBlockingDeque<MuxerPacket> muxerWriteQueue =
        new java.util.concurrent.LinkedBlockingDeque<>(MUXER_WRITE_QUEUE_CAPACITY);
    // Separate drop counters per track-kind. Video drops are visible
    // playback hiccups (lost P-frames or skipped IDRs); audio drops are
    // tiny gaps in a continuous stream. Logging them apart helps field
    // diagnostics distinguish "SD card stalled" from "audio producer
    // outpaced consumer".
    private final java.util.concurrent.atomic.AtomicLong muxerDropCount =
        new java.util.concurrent.atomic.AtomicLong(0);
    private final java.util.concurrent.atomic.AtomicLong audioDropCount =
        new java.util.concurrent.atomic.AtomicLong(0);

    /**
     * In-flight finalizer count. Bumped at the head of finalizeOldSegmentAsync,
     * decremented in its finally block. closeEventRecording / release() drain
     * this to zero (with timeout) so the caller can be sure no background
     * thread is still holding a stale muxer or about to fire onFileSaved on
     * a torn-down pipeline.
     *
     * Without this guard, a stop+restart cycle within ~150 ms of a rotation
     * tick can race the finalizer's rename → onFileSaved into the new
     * encoder's lifecycle (RC-audit Finding R1).
     */
    private final java.util.concurrent.atomic.AtomicInteger inFlightFinalizers =
        new java.util.concurrent.atomic.AtomicInteger(0);
    private final Object finalizerJoinLock = new Object();

    /**
     * Add a packet to the muxer write queue. On a full queue only audio is
     * ever removed: queued video is never evicted, because every P-frame
     * behind an evicted picture would reference a frame the file never got.
     * Incoming video/control may displace the oldest queued audio packet;
     * otherwise the incoming packet is refused (released back to the pool)
     * and the drainer skips video until the next keyframe.
     *
     * @return true if the packet entered the queue; false if it was dropped.
     *         The drainer's keyframe gates must not clear on a refusal.
     */
    private boolean offerMuxerPacket(MuxerPacket packet) {
        if (packet.trackKind == TRACK_KIND_VIDEO && heapGuardRefuses()) {
            releaseMuxerPacket(packet);
            return false;
        }
        if (muxerWriteQueue.offer(packet)) {
            return true;
        }
        if (packet.trackKind != TRACK_KIND_AUDIO && offerByDisplacingAudio(packet)) {
            return true;
        }
        noteQueueDrop(packet.trackKind);
        releaseMuxerPacket(packet);
        return false;
    }

    /** Evict-then-offer, retried a few times in case the audio thread takes the freed slot. */
    private boolean offerByDisplacingAudio(MuxerPacket packet) {
        for (int attempt = 0; attempt < 4 && evictOldestQueuedAudio(); attempt++) {
            if (muxerWriteQueue.offer(packet)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Admission for control tickets (ROTATE). A full queue admits the ticket
     * only by displacing the oldest queued audio packet; on refusal the caller
     * keeps the arm and the splice is retried on a later keyframe.
     *
     * @return true if the ticket entered the queue (ticket ownership
     *         transferred to the queue); false if admission failed (caller
     *         keeps the ticket and the arm).
     */
    private boolean offerControlToQueue(MuxerPacket ctrl) {
        if (muxerWriteQueue.offer(ctrl)) {
            return true;
        }
        return offerByDisplacingAudio(ctrl);
    }

    /**
     * Removes the oldest queued audio packet. Returns true when a slot was
     * freed (also when the disk writer dequeued the candidate first).
     */
    private boolean evictOldestQueuedAudio() {
        for (MuxerPacket queued : muxerWriteQueue) {
            if (queued.trackKind != TRACK_KIND_AUDIO || queued.isControl()) {
                continue;
            }
            if (muxerWriteQueue.remove(queued)) {
                noteQueueDrop(TRACK_KIND_AUDIO);
                releaseMuxerPacket(queued);
            }
            return true;
        }
        return false;
    }

    private void noteQueueDrop(int trackKind) {
        if (trackKind == TRACK_KIND_AUDIO) {
            long n = audioDropCount.incrementAndGet();
            if (n % 30 == 1) {
                logger.warn("Audio drop count " + n
                    + " — muxer write queue full; audio dropped ahead of video.");
            }
        } else {
            long n = muxerDropCount.incrementAndGet();
            if (n % 30 == 1) {
                logger.warn("Video drop count " + n
                    + " — muxer write queue saturated, SD card likely stalled.");
            }
        }
    }

    // Queued packets are direct buffers on the Java heap; a writer that falls behind must not run it out.
    private static final int HEAP_GUARD_MIN_QUEUED = 60;
    private static final long HEAP_GUARD_RESERVE_BYTES = 32L * 1024 * 1024;
    private final java.util.concurrent.atomic.AtomicLong heapGuardDropCount =
        new java.util.concurrent.atomic.AtomicLong(0);

    /** True when the queue is backed up and the Java heap is within the reserve of its limit. */
    private boolean heapGuardRefuses() {
        int queued = muxerWriteQueue.size();
        if (queued < HEAP_GUARD_MIN_QUEUED) return false;
        Runtime rt = Runtime.getRuntime();
        long headroom = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory());
        if (headroom >= HEAP_GUARD_RESERVE_BYTES) return false;
        long n = heapGuardDropCount.incrementAndGet();
        if (n % 30 == 1) {
            logger.warn("Video drop count " + n + " (heap guard) — " + queued
                + " packets queued, " + headroom / (1024 * 1024) + " MB heap left of "
                + rt.maxMemory() / (1024 * 1024) + " MB; storage is not keeping up");
        }
        return true;
    }
    private volatile boolean diskWriterRunning = false;
    private Thread diskWriterThread;
    
    // SOTA: Background drainer thread (moves SD card I/O off GL thread)
    private volatile boolean drainerRunning = false;
    private Thread drainerThread;
    // Drainer thread: block in the codec for up to 50 ms (under one frame at 15 fps),
    // so an idle wait is one codec round trip instead of 10 ms polls plus sleeps.
    // It also bounds how long a stop waits for an idle drainer: the native dequeue
    // is not interruptible, and camera close stops both drainers in turn.
    static final long DRAINER_DEQUEUE_TIMEOUT_US = 50_000L;
    // Synchronous final drain in closeEventRecording keeps its short wait.
    static final long SYNC_DRAIN_DEQUEUE_TIMEOUT_US = 10_000L;
    // Idle disk writer backstop only; stops interrupt the poll. Keep under WRITER_JOIN_MS.
    static final long DISK_WRITER_IDLE_POLL_MS = 1_000L;
    // Set by each drainEncoderInternal pass, read by its caller (same thread).
    private boolean lastDrainPassWaitedInCodec;
    // Set by release() before its final stopDrainerThread() so any nested
    // close path (closeEventRecording → startDrainerThread) skips the
    // restart. Without this, release() and closeEventRecording fight: close
    // restarts the drainer to keep the GL thread responsive during rename,
    // then release() stops it again — but in the window between, the drainer
    // races encoder.release(), throwing transient IllegalStateExceptions.
    private volatile boolean drainerRestartSuppressed = false;

    // Guards ALL drainer lifecycle transitions (start/stop/restart). The
    // bounded pre-yield pattern (PanoramicCameraGpu yieldCameraInternal /
    // restartCameraAfterError) lets onPreYield() keep running on a
    // "PreYield-*" worker after its 8s timeout while the GL thread proceeds
    // to stopDrainerForCameraClose() + closeCameraForPath(). The worker is
    // concurrently inside closeEventRecording()'s stopDrainerThread()/
    // startDrainerThread(). Without this lock, the plain check-then-act on
    // `drainerThread` (`if (drainerThread != null) drainerThread.interrupt()`)
    // races: one thread nulls the field between the other's null-check and
    // interrupt() → NPE that either kills the GL handler thread (escapes
    // yieldCameraInternal) or aborts closeEventRecording before muxer.stop()
    // (leaked muxer + stranded .tmp clip). Lock hold times are bounded (the
    // longest is stopDrainerThread's drainer + writer joins, 2 s + up to 5 s); the drainer thread itself
    // never takes this lock, so joining while holding it cannot deadlock.
    private final Object drainerLock = new Object();

    // Set by stopDrainerForCameraClose(), cleared by
    // restartDrainerAfterCameraClose(). Blocks a late startDrainerThread()
    // from a timed-out pre-yield worker (closeEventRecording's post-rename
    // restart) landing while the GL thread is inside closeCameraForPath() —
    // restarting the MediaCodec drainer against a camera being destroyed is
    // the exact FORTIFY "pthread_mutex_lock called on a destroyed mutex"
    // abort the stop-before-close ordering exists to prevent. Same shape as
    // drainerRestartSuppressed (release()'s permanent-stop latch).
    private volatile boolean drainerSuppressedForCameraClose = false;

    // Set before init() by the pipeline's own encoder. The daemon builds it at
    // boot whatever the mode, and nothing can feed it before the pipeline starts,
    // so init() leaves the drainer (and the disk writer it starts) to
    // startDeferredDrainer() instead of polling an idle codec until then.
    private volatile boolean deferDrainerStart = false;

    // TERMINAL latch (audit follow-up): set when EITHER worker (codec drainer,
    // disk writer) fails its verified stop. A wedged worker cannot be recovered
    // in-process, so this instance must never accept another recording trigger:
    // a new muxer built over the un-stopped old one would "record" with no
    // healthy workers and report success while frames pile into a dead pipeline.
    // Never cleared — the instance rides out the pending trip-safe restart.
    private volatile boolean teardownWedged = false;
    
    // SOTA: Flag to disable pre-record buffer for stream-only encoders
    private boolean usePreRecordBuffer = true;
    // Native pixel count to scale the bitrate against (RecordingOutput); 0 = no scaling. Set only
    // while the car-on recording size is active and the bitrate is a tier, never a custom one.
    private volatile long bitrateScaleNativePixels;

    /** Set before init(); 0 (the default) keeps every bitrate as requested. */
    public void setBitrateScaleNativePixels(long nativePixels) {
        bitrateScaleNativePixels = Math.max(0L, nativePixels);
    }

    /** Recording bitrate for this encoder's size (RecordingOutput); unscaled unless set above. */
    private int sizedBitrate(int requested) {
        long nativePixels = bitrateScaleNativePixels;
        return usePreRecordBuffer && nativePixels > 0
            ? RecordingOutput.scaleBitrate(requested, width, height, nativePixels) : requested;
    }
    // Set true when init()'s byte-ring allocation throws OOM. Distinct from
    // setUsePreRecordBuffer(false) which is the deliberate stream-only mode.
    // /api/status surfaces this so the UI can warn about a degraded session.
    private volatile boolean preRecordAllocFailed = false;

    // Initial pre-record buffer duration. Settable BEFORE init() so the
    // first allocation honours the user's saved value instead of the hardcoded 5s.
    // Runtime edits update the time window without replacing the direct arena.
    //
    // volatile: written by the control-plane (setPreRecordDuration called
    // from HTTP/IPC threads) under bufferLock, read by init() also under
    // bufferLock — but ALSO read at line 738 outside the lock for logging,
    // and by setPreRecordDuration's caller pattern. Lock-paired access
    // would be safe but volatile makes the field uniformly visible across
    // all reader paths without lock-protocol fragility.
    private volatile int preRecordDurationSeconds = 5;
    // Total retention required by enabled manual-clip key bindings. This is separate
    // from preRecordDurationSeconds: surveillance events must still flush only
    // their configured window while the ring keeps enough history for replay.
    private volatile int manualClipRetentionSeconds = 0;
    // Highest bitrate the pipeline may switch this encoder to inline (the parked
    // surveillance tier). init() sizes the history arena for it: a live arena is
    // never regrown, and one sized for a lower drive tier holds only part of the
    // configured pre-roll once the surveillance profile is applied.
    private volatile int preRecordBudgetBitrate = 0;
    
    // Pre-allocated BufferInfo — reused every drain cycle to avoid per-frame allocation
    private final MediaCodec.BufferInfo reusableBufferInfo = new MediaCodec.BufferInfo();
    
    // Callback for when file is closed
    private Runnable fileClosedCallback;
    
    // Streaming
    // One encoder feeds the legacy port-8887 server and every /ws client.
    // A single replaceable callback lets one reconnect erase another
    // connection's sink, so subscribers are independently owned instead.
    private final Object streamCallbackLock = new Object();
    private final CopyOnWriteArraySet<StreamCallback> streamCallbacks =
        new CopyOnWriteArraySet<>();
    // Coalesces viewer-driven forced IDRs (see requestSyncFrameRateLimited).
    // Per encoder instance: a restarted stream encoder starts a fresh window.
    private final SyncFrameRateLimiter viewerSyncFrameLimiter = new SyncFrameRateLimiter();
    
    // Recording state
    // volatile: read by isRecording() from RecordingModeManager,
    // GpuSurveillancePipeline, and QualitySettingsApiHandler on threads
    // distinct from the writer (start/stop and drainer paths). Without
    // volatile, weak-memory-model devices may publish stale values to
    // these readers across thread boundaries.
    private volatile boolean recording = false;
    private volatile String outputPath;
    private File tempFile;
    /** Controls who may initiate Telegram upload when this clip finalizes. */
    public enum VideoUploadPolicy {
        AUTOMATIC,
        SURVEILLANCE_GATED;

        /** Pure policy check kept Android-runtime independent for local tests. */
        boolean shouldAutoUpload(String fileName) {
            if (this != AUTOMATIC) return false;
            if (fileName == null) return true;
            String name = fileName;
            int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
            if (slash >= 0 && slash + 1 < name.length()) {
                name = name.substring(slash + 1);
            }
            return !name.startsWith("event_");
        }
    }
    private VideoUploadPolicy videoUploadPolicy = VideoUploadPolicy.AUTOMATIC;
    private int recordedFrames = 0;
    private long firstFramePtsUs = -1;   // PTS of first frame written to muxer
    private long lastFramePtsUs = -1;    // PTS of last frame written to muxer
    // Published only after a successful VIDEO write; read by the AAC ingest
    // thread without taking muxerLock (which can block on a slow SD card).
    // -1 means no video has been written in the current segment.
    private volatile long writtenVideoSpanUs = -1L;
    // Last ABSOLUTE (un-rebased, source-domain) video PTS handed to
    // writeRebased. Used by the clock-domain jump guard to detect a
    // discontinuity (HW→nanoTime transition or an origin re-seeded in one
    // clock domain that then receives a frame in the other) and re-anchor the
    // origin instead of recording a multi-billion-µs gap as literal playback
    // time. Reset to -1 wherever ptsOriginUs is reset; (re)seeded on the
    // first write of each segment. See writeRebased + MAX_PLAUSIBLE_INTERFRAME_GAP_US.
    private long lastSourcePtsUs = -1;
    // drainUs of the packet that set lastSourcePtsUs; -1 when unknown (history).
    private long lastSourceDrainUs = -1;
    // Count of clock-domain re-anchors performed by writeRebased. Surfaced
    // for field diagnostics; logged every 50 to keep the log tractable.
    private final java.util.concurrent.atomic.AtomicLong ptsReanchorCount =
        new java.util.concurrent.atomic.AtomicLong(0);
    // Largest plausible inter-frame gap for a real recording. Clips rotate
    // every segmentDurationMs (2/5/10 min) and the GL watchdog force-restarts
    // the pipeline after a 3 s frame stall, so no legitimate gap between two
    // consecutive written video frames approaches this value even at the low
    // fps floor. A larger gap is a clock-domain jump (the BYD DiLink HAL
    // timestamp is a stuck, different-epoch uptime counter; transitioning to
    // System.nanoTime mid-clip yields a gap of billions of µs). Written
    // verbatim, that gap is what makes a 2-min clip's moov declare a
    // 55-min-to-1-hr duration. 10 s is comfortably above any real gap and far
    // below the spurious one, so the guard never trips in normal operation.
    private static final long MAX_PLAUSIBLE_INTERFRAME_GAP_US = 10_000_000L;
    // A longer gap is still real when the drain clock advanced by the same amount.
    private static final long REAL_GAP_TOLERANCE_US = 2_000_000L;

    /** True when consecutive video PTS must be re-anchored (backward step or clock-domain jump). */
    private static boolean isPtsDiscontinuity(long sourceGapUs, long drainUs, long lastDrainUs) {
        if (sourceGapUs < 0) return true;
        if (sourceGapUs <= MAX_PLAUSIBLE_INTERFRAME_GAP_US) return false;
        if (drainUs < 0 || lastDrainUs < 0) return true;
        return Math.abs((drainUs - lastDrainUs) - sourceGapUs) > REAL_GAP_TOLERANCE_US;
    }
    // Duration (seconds) of the most recently finalized clip, captured at
    // rename time before the PTS bookkeeping is reset for the next segment.
    // Read by SurveillanceEngineGpu to caption its gated Telegram video send.
    private volatile int lastFinalizedDurationSec = 0;
    // PTS rebase origin: subtracted from every packet's PTS before
    // muxer.writeSampleData. Captured from the FIRST packet written to a
    // given muxer instance — so the muxer always sees a timeline starting
    // at 0, regardless of where the encoder's clock happened to be.
    //
    // Why this matters: the encoder's presentationTimeUs counts up from
    // process start (or first input frame), so a recording triggered 60s
    // into the daemon's life sees PTSs ~60_000_000us. The pre-record buffer
    // packets carry absolute encoder PTSs ~53s; the first live packet is
    // ~60s. MediaMuxer mostly handles non-zero origins, but the FIRST
    // muxer instance after savedFormat is captured has a quirk where the
    // duration field in the moov atom can be miscalculated, producing an
    // mp4 whose declared duration is shorter than the bitstream span (e.g.
    // declared 10s, actual 16s) — playback freezes at the declared
    // duration mark, exactly the "video breaks at 6s" symptom on the very
    // first recording. Subsequent recordings work because savedFormat is
    // already stable by then. Rebase to 0 eliminates the ambiguity.
    //
    // Rotation: each new muxer instance re-captures origin from its own
    // first packet (firstFramePtsUs reset on rotation), so segment N+1
    // also starts at 0 in its own muxer.
    private long ptsOriginUs = -1;
    
    // Segment rotation. volatile: the disk writer resets it at the swap
    // (writer-owned rotation) while the drainer reads it on every tick.
    private volatile long segmentStartTime = 0;
    // Live, per-instance clip segment length. Seeded from the shared default
    // (2 min) and overridden via setSegmentDurationMs() — both recording axes
    // read recording.segmentDurationMinutes and push it here at encoder init,
    // and the API handler pushes live changes. volatile so the API thread's
    // write is visible to the drainer thread's rotation check without a lock.
    private volatile long segmentDurationMs = com.overdrive.app.util.Constants.SEGMENT_DURATION_MS;
    // Debounce window for forceSegmentRotation: if the current segment was
    // started less than this many ms ago, a force-rotation is treated as a
    // no-op. Prevents the natural-rotation path (drainer thread, no
    // startStopLock) from interleaving with a force-rotation (API thread,
    // holds startStopLock) and producing a near-empty middle segment with
    // bad PTS bookkeeping (firstFramePtsUs == -1 fallback).
    private static final long ROTATE_DEBOUNCE_MS = 1000L;
    // ==================== Writer-owned rotation ====================
    // Rotation no longer executes on the DRAINER thread. rotateSegment()
    // (drainer 2-min tick or forceSegmentRotation HTTP path) is a pure,
    // non-blocking ARM: it CASes rotationInFlight, stamps the arm clock and
    // requests a sync frame — no I/O, no muxerLock. The drainer then packages
    // the next keyframe (never a P-frame) as a TRACK_KIND_ROTATE control
    // packet carrying the splice frame's bytes, and the DISK WRITER executes
    // the swap when that ticket
    // reaches the queue head. FIFO guarantees every old-segment packet has
    // already been written to the old muxer, so nothing is drained and
    // nothing is dropped at the seam. The old ROTATE_DRAIN_BUDGET_MS backlog
    // drain (bounded writeSampleData on the drainer under muxerLock — the
    // residual GL-watchdog trigger under storage stall: the budget only
    // bounded BETWEEN-write checks, never lock acquisition behind the
    // writer's in-flight writeSampleData, nor the MediaMuxer fd-open on a
    // wedged card) is gone entirely. A storage stall now degrades to delayed
    // rotation / dropped frames while the drainer keeps consuming codec
    // output and eglSwapBuffers keeps flowing.
    //
    // Ownership protocol for rotationInFlight: whoever CASes false→true owns
    // the arm. Ownership transfers to the queued ROTATE ticket at splice
    // capture (rotationAwaitingSplice→false), and the DISK WRITER clears the
    // flag after the swap (success, rollback, or stale-ticket discard).
    // Teardown paths (closeEventRecording, writer abort, trigger boundary
    // reset) clear it for arms whose ticket never reached the writer. There
    // is deliberately NO finally-reset in rotateSegment(): an armed rotation
    // must survive the method's return.

    // Re-request the sync frame if the splice keyframe hasn't arrived within
    // this window (encoder hiccup / dropped setParameters). Paced by
    // rotationLastSyncReqMs, which resets on every re-request.
    private static final long ROTATION_SYNC_REREQUEST_MS = 5_000L;
    // After a failed writer-side rotation (muxer construct/start/first
    // write), push segmentStartTime forward so the drainer tick re-arms in
    // ~5 s instead of on every ~16 ms loop pass (field logs showed
    // back-to-back "Rotating segment 0" retries during an SD stall).
    private static final long ROTATION_RETRY_BACKOFF_MS = 5_000L;
    // Arm state. rotationAwaitingSplice is the drainer's cue to capture a
    // splice frame; rotationArmedAtMs is when the arm was raised;
    // rotationLastSyncReqMs paces sync-frame re-requests. Both timestamps
    // are SystemClock.elapsedRealtime() (monotonic).
    private volatile boolean rotationAwaitingSplice = false;
    private volatile long rotationArmedAtMs = 0;
    private volatile long rotationLastSyncReqMs = 0;
    // Drainer: queue refused a video frame; skip video until a keyframe is admitted.
    private volatile boolean videoResyncPending = false;
    private volatile long lastResyncSyncReqMs = 0;
    private static final long RESYNC_SYNC_REQUEST_INTERVAL_MS = 1_000L;
    // Set by forceSegmentRotation, consumed by the disk writer after a
    // successful swap: the "did the new segment actually get the audio
    // track" verification must read POST-swap state (the old synchronous
    // check right after rotateSegment() returned read the OLD segment's
    // audioTrackIndex once rotation became asynchronous).
    private volatile boolean pendingForceAudioVerify = false;
    // TWO-EPOCH SPLIT. Rotation-ticket invalidation and listener-callback
    // ownership have DIFFERENT lifetimes and need separate counters:
    //
    // recordingGeneration — ROTATE ticket validity. Bumped at trigger commit
    // and at close ENTRY: a pending swap must die the moment close begins
    // (a blocked writer holding an already-dequeued ticket must not commit
    // a rotation into a closing/successor recording).
    private volatile long recordingGeneration = 0;
    // Bumped only when a new recording commits (not at close): tells whether a
    // ROTATE ticket's frame still belongs to the live recording.
    private volatile long recordingSessionId = 0;
    // Single-owner guard for listenerGeneration during a close: true from
    // close entry until close performs its own post-wait bump (or aborts on
    // a wedged worker, bumping inline). The drainer's writer-abort branch
    // defers its bump while this is set — an independent abort bump landing
    // during close's waits would drop the very callbacks those waits exist
    // to deliver.
    private volatile boolean closeInProgress = false;
    // LEAF monitor making listener-epoch lifecycle transitions atomic. The
    // abort branch's {read closeInProgress, bump} and close's {set flag} /
    // {bump, clear flag} are check-then-act pairs — as bare volatile ops the
    // drainer could read the flag as false, close could set it, and the
    // abort bump would still land inside close's wait window (the exact
    // dropped-valid-callback race the flag exists to prevent). Every
    // listenerGeneration transition and every closeInProgress write happens
    // under this lock; NOTHING blocking ever runs inside it, and no other
    // lock is ever taken while holding it.
    private final Object listenerEpochLock = new Object();
    // listenerGeneration — segment-closed callback ownership. Bumped at
    // trigger commit and in close only AFTER the finalizer waits: a
    // finalizer that completes DURING those waits belongs to the closing
    // recording and its callback MUST be delivered (that is what the waits
    // are for — the engine registers the last rotated segment's metadata
    // through it). Only a finalizer that OVERRUNS both bounded waits, or
    // survives into a successor recording, gets its callback dropped.
    // Bumping this at close entry (the single-counter design) silently
    // discarded the final segment's surveillance metadata on every
    // rotation-adjacent close.
    private volatile long listenerGeneration = 0;
    // CAS gate shared by every rotateSegment() caller (natural drainer tick +
    // forceSegmentRotation HTTP path). See ownership protocol above.
    private final java.util.concurrent.atomic.AtomicBoolean rotationInFlight =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    private int segmentNumber = 0;
    private volatile String segmentBasePath = null;  // Base path for segment rotation (without .mp4)
    // moveSegments request for the next rotation; only a ticket of the same recording takes it.
    private final java.util.concurrent.atomic.AtomicReference<SegmentMove> pendingSegmentMove =
        new java.util.concurrent.atomic.AtomicReference<>(null);
    // The request the swap in progress took; finished by handleWriterRotatePacket. Writer thread only.
    private SegmentMove takenSegmentMove;

    /** One request to open the next segment of the current recording in another folder. */
    public final class SegmentMove {
        public static final int NOT_TAKEN = 0;  // withdrawn, or the recording ended first
        public static final int MOVED = 1;
        public static final int FAILED = 2;     // the segment could not be opened there

        final String dir;
        final long generation;
        private final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        private volatile int outcome = FAILED;  // what a rotation that took it reports unless set below

        SegmentMove(String dir, long generation) {
            this.dir = dir;
            this.generation = generation;
        }

        /** Waits for a rotation to try this request, or for it to be dropped; false on timeout. */
        public boolean await(long timeoutMs) throws InterruptedException {
            return done.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        }

        /** NOT_TAKEN, MOVED or FAILED, once {@link #await} returned true. */
        public int outcome() {
            return outcome;
        }

        /** Withdraws the request if no rotation has taken it; true if withdrawn. */
        public boolean cancel() {
            if (!pendingSegmentMove.compareAndSet(this, null)) return false;
            finish(NOT_TAKEN);
            return true;
        }

        void finish(int result) {
            outcome = result;
            done.countDown();
        }
    }

    // ---- GPS snapshot (for MP4 metadata and optional v3 sidecar geo) ------
    // Captured at triggerEventRecording start, before MediaMuxer.start().
    // Re-read on every rotation so each segment carries its own startLocation
    // matching the time it actually began. Sentinel values (Double.NaN) mean
    // "no GPS fix at trigger time" — the JSON writer skips emission rather
    // than writing 0.0, 0.0 which would point at the Atlantic Ocean off
    // West Africa and break "show on map" UX.
    //
    // `volatile` is correct here on Android: ART's memory model has always
    // guaranteed atomic 64-bit reads/writes for `volatile long` and
    // `volatile double`, even on 32-bit ARM. (JLS §17.7 only relaxes
    // atomicity for non-volatile longs/doubles.)
    // Max age for a GPS fix to be tag-worthy at capture time. Mirrors the 5-minute
    // fallback window already enforced in EventTimelineCollector / LocationSidecarWriter,
    // applied here at the SOURCE so the primary recorder-captured snapshot is gated too
    // (not just the cold-start fallback). A fix older than this — or one still loaded
    // from the persisted cache — is rejected, leaving startGeo* at NaN (no tag).
    private static final long GEO_FIX_MAX_AGE_MS = 5L * 60L * 1000L;

    private volatile double startGeoLat = Double.NaN;
    private volatile double startGeoLng = Double.NaN;
    private volatile float  startGeoAccuracy = 0f;
    private volatile long   startGeoAgeMs = -1L;
    private volatile long   startGeoCapturedAtMs = 0L;

    // Snapshot of the JUST-CLOSED segment's start-geo, captured inside the
    // writer-side rotation handler before the active fields are overwritten
    // for the new segment. The engine's segment listener reads these via
    // getClosedStartGeo*() so the closed segment's sidecar carries the GPS
    // fix from the time IT began, not the time the next segment begins.
    // Without this split, every rotated segment's geo.start would
    // misattribute to the rotation moment instead of the segment-start
    // moment — visible on a 30-min trip as segment 1 having segment 2's
    // location.
    private volatile double closedStartGeoLat = Double.NaN;
    private volatile double closedStartGeoLng = Double.NaN;
    private volatile float  closedStartGeoAccuracy = 0f;
    private volatile long   closedStartGeoAgeMs = -1L;
    private volatile long   closedStartGeoCapturedAtMs = 0L;
    
    // Timing
    private long startTimeNs = 0;
    
    /**
     * Creates a GPU-compatible hardware encoder.
     * 
     * @param width Video width (typically 2560)
     * @param height Video height (typically 1920)
     * @param fps Frame rate (typically 15)
     * @param bitrate Bitrate in bps (typically 6-8 Mbps)
     */
    public HardwareEventRecorderGpu(int width, int height, int fps, int bitrate) {
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.bitrate = bitrate;
    }
    
    /**
     * Creates a GPU-compatible hardware encoder with codec selection.
     * 
     * @param width Video width (typically 2560)
     * @param height Video height (typically 1920)
     * @param fps Frame rate (typically 15)
     * @param bitrate Bitrate in bps (typically 2-6 Mbps)
     * @param codecMimeType MIME type (MIMETYPE_VIDEO_AVC for H.264, MIMETYPE_VIDEO_HEVC for H.265)
     */
    public HardwareEventRecorderGpu(int width, int height, int fps, int bitrate, String codecMimeType) {
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.bitrate = bitrate;
        this.codecMimeType = codecMimeType;
    }
    
    /**
     * Returns the configured frame rate (KEY_FRAME_RATE on the encoder format).
     * Used by the pipeline to detect FPS config drift.
     */
    public int getFps() {
        return fps;
    }

    /**
     * Duration (seconds, rounded) of the most recently finalized clip. Captured
     * at rename time before per-segment PTS state resets. Used by
     * SurveillanceEngineGpu to caption its tier-gated Telegram video send.
     * Returns 0 if nothing has finalized yet.
     */
    public int getLastFinalizedDurationSec() {
        return lastFinalizedDurationSec;
    }

    /**
     * Skip KEY_OPERATING_RATE on this encoder. Call before {@link #init()}.
     * Secondary encoders running concurrently with a primary one (e.g. OEM
     * dashcam alongside pano) should disable this so the SDM665 Venus
     * firmware doesn't over-subscribe the encoder block.
     */
    public void setPinOperatingRate(boolean pin) {
        if (encoder != null) {
            logger.warn("setPinOperatingRate after init — has no effect");
            return;
        }
        this.pinOperatingRate = pin;
    }

    /**
     * Gets the current codec MIME type.
     */
    public String getCodecMimeType() {
        return codecMimeType;
    }
    
    /** Last output MIME from the active drainer, not the persisted codec preference. */
    public String getActiveOutputMimeType() {
        return drainerRunning && encoder != null ? activeOutputMimeType : null;
    }

    /** Name captured at codec creation, without a new native call. */
    public String getActiveEncoderName() {
        return activeEncoderName;
    }

    /** True only after the session-local HEVC retry successfully initialized AVC. */
    public boolean hasHevcFallback() {
        return hevcFallback;
    }

    /**
     * Checks if using H.265/HEVC codec.
     */
    public boolean isHevcCodec() {
        return MediaFormat.MIMETYPE_VIDEO_HEVC.equals(codecMimeType);
    }
    
    /**
     * Initializes the encoder with Surface input.
     * 
     * @throws Exception if initialization fails
     */
    public void init() throws Exception {
        // TERMINAL latch (audit follow-up): a worker on this instance failed its
        // verified stop. Re-initialising would build a fresh codec whose new
        // workers hide the wedged original from every close guard — the instance
        // must ride out the pending trip-safe restart instead.
        if (teardownWedged) {
            throw new IllegalStateException("encoder instance is terminal (worker "
                + "wedged during teardown) — refusing re-init; trip-safe restart pending");
        }
        try {
            initOnceAfterBackgroundExport();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (WriterInputRejectedException rejected) {
            writerInputBlock = rejected.getMessage();
            logger.warn("ImageWriter input unavailable (" + rejected.getMessage()
                + ") — CPU engine keeps buffer input");
            init();
        } catch (CpuInputRejectedException rejected) {
            // configure() refused YUV buffer input: this encoder records via the GPU.
            logger.warn("Encoder refused CPU frames (" + rejected.getMessage()
                + ") — using the GPU recording engine");
            cpuInput = false;
            initOnce();
        } catch (Exception hevcFailure) {
            if (!shouldRetryInitWithAvc()) throw hevcFailure;
            logger.warn("DI5 HEVC encoder init failed synchronously ("
                + hevcFailure.getMessage() + ") — retrying THIS SESSION with "
                + "H.264/AVC at the already-resolved bitrate; the persisted "
                + "codec preference is not modified");
            // Release any partially-built codec state from the failed HEVC
            // attempt so the AVC retry starts as clean as a fresh instance
            // (a non-timeout configure/surface/start failure throws WITHOUT
            // releasing the codec; only the timeout paths clean up).
            try { if (inputSurface != null) inputSurface.release(); } catch (Throwable ignored) {}
            inputSurface = null;
            try { if (encoder != null) encoder.release(); } catch (Throwable ignored) {}
            encoder = null;
            releaseWriterInput();
            codecMimeType = MediaFormat.MIMETYPE_VIDEO_AVC;
            initOnce();
            hevcFallback = true;
            logger.info("DI5 session-local H.264 fallback active after HEVC failure");
        }
    }

    /**
     * DI5-only, SESSION-LOCAL fallback authorization for a synchronous HEVC
     * init failure. Field evidence (DiLink 5 head unit, Android 11): the
     * platform H.265 encoder repeatedly fails while H.264 succeeds with the
     * identical geometry and surface input. The retry is session-local by
     * design: the persisted codec preference is never rewritten, so a
     * firmware fix is picked up by the next session's first HEVC attempt.
     * Returns false on every non-Di5 platform before any state is touched,
     * keeping their single-attempt behavior unchanged. A terminal (wedged)
     * instance never retries — that failure class is not a codec rejection.
     */
    private boolean shouldRetryInitWithAvc() {
        if (teardownWedged) return false;
        if (!MediaFormat.MIMETYPE_VIDEO_HEVC.equals(codecMimeType)) return false;
        try {
            return com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * {@link #initOnce} with one retry (create + configure + surface + start) after 200 ms, only when
     * it failed while a background export held hardware codecs within the last second.
     */
    /** A codec init stage that did not return within its timeout (message unchanged for logs). */
    private static final class EncoderInitTimeoutException extends RuntimeException {
        EncoderInitTimeoutException(String message) {
            super(message);
        }
    }

    private void initOnceAfterBackgroundExport() throws Exception {
        try {
            initOnce();
        } catch (InterruptedException | CpuInputRejectedException | WriterInputRejectedException
                | EncoderInitTimeoutException e) {
            // Timeouts are a wedged codec stage, not a busy codec: never retried here.
            throw e;
        } catch (Exception first) {
            if (teardownWedged || !CameraLoadProbe.backgroundCodecsRecentlyHeld()) throw first;
            logger.warn("Encoder init failed right after a background export ("
                + first.getMessage() + ") — retrying once");
            try { if (inputSurface != null) inputSurface.release(); } catch (Throwable ignored) {}
            inputSurface = null;
            try { if (encoder != null) encoder.release(); } catch (Throwable ignored) {}
            encoder = null;
            releaseWriterInput();
            Thread.sleep(200L);
            initOnce();
        }
    }

    private void initOnce() throws Exception {
        activeOutputMimeType = null;
        activeEncoderName = null;
        // A pending interrupt would make the first join look like a codec timeout.
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Encoder initialization interrupted before worker start");
        }
        // Reinit latch reset. release() leaves drainerRestartSuppressed
        // latched (its job: make release's FINAL drainer stop stick across
        // closeEventRecording's restart). This instance is now being
        // LEGITIMATELY re-initialized — PanoramicCameraGpu's surface-loss
        // recovery deliberately runs release() + init() on the SAME object —
        // and a sticky latch would make startDrainerThread refuse forever:
        // encoder output never drains, the input surface fills, and the GL
        // thread re-enters the exact eglSwapBuffers stall this whole effort
        // exists to prevent. Camera-close suppression is equally stale after
        // a full release; the terminal latch above is the ONLY suppression
        // meant to survive re-init.
        drainerRestartSuppressed = false;
        drainerSuppressedForCameraClose = false;
        int encoderBitrate = sizedBitrate(bitrate);
        logger.info( String.format("Initializing: %dx%d @ %dfps, %d Mbps, codec=%s",
                width, height, fps, encoderBitrate / 1_000_000,
                codecMimeType.equals(MediaFormat.MIMETYPE_VIDEO_HEVC) ? "H.265" : "H.264"));
        
        // Create format with Surface input - use configured codec
        MediaFormat format = MediaFormat.createVideoFormat(codecMimeType, width, height);
        
        // CRITICAL: Use COLOR_FormatSurface for GPU input (YUV buffers for the CPU engine)
        boolean cpuFrames = cpuInput;
        // HEVC only: the retag below rewrites HEVC SPS.
        boolean writer = cpuFrames && android.os.Build.VERSION.SDK_INT >= 29
                && writerInputBlock == null
                && MediaFormat.MIMETYPE_VIDEO_HEVC.equals(codecMimeType);
        cpuInputOpen = false;
        writerFailed = false;
        resetLensFlips();
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, cpuFrames && !writer
                ? MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
                : MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        
        format.setInteger(MediaFormat.KEY_BIT_RATE, encoderBitrate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        // I-frame cadence. Recording keeps its historical 2s. LIVE-VIEW STREAMING
        // uses 1s, matching the OEM app (sl/g.java:238 sets "i-frame-interval" to 1
        // for its AVM encoder).
        //
        // Why it matters here specifically: the byd_apa HAL emits at its own fixed
        // low rate (~4.5 fps observed) and cannot be retimed — setCameraFps returns
        // false for every value, and both the OEM app and other players discard that
        // return. At 4.5 fps a 2-second interval is ~9 frames between keyframes, so
        // a viewer that joins late, drops a packet, or sees a run of near-empty
        // P-frames has no recovery point for two seconds and the picture appears
        // stuck. A 1-second cadence bounds that. Cost is a modest bitrate increase
        // on a 2 Mbps stream — cheap next to an unusable preview.
        //
        // Scoped to stream-only encoders (usePreRecordBuffer == false, set before
        // init() by GpuSurveillancePipeline:4037 and OemDashcamPipeline), so
        // recordings on EVERY vehicle — dilink4 or legacy — keep byte-identical
        // encoder settings.
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, usePreRecordBuffer ? 2 : 1);

        // Bitrate mode left to encoder default (typically VBR). CBR was tried
        // but caused recordings to freeze 5-6s in on the BYD DiLink 5.0 H.265
        // encoder — the platform encoder doesn't honor the explicit
        // BITRATE_MODE_CBR cleanly and produces malformed bitstream that
        // stalls subsequent frames. Reverted.

        // Set max input size to prevent Qualcomm crashes
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, width * height * 3 / 2);
        
        // Low latency hints (optional)
        try {
            format.setInteger(MediaFormat.KEY_LATENCY, 0);
            format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        } catch (Exception e) {
            // Ignore if not supported
        }

        // KEY_OPERATING_RATE pins the platform encoder's processing rate to
        // the configured fps. Without this, the SoC governor can briefly
        // downclock the encoder/GPU between frames, causing periodic 100-200ms
        // output gaps that propagate as eglSwap stalls (the encoder's input
        // pool fills behind a transiently-slowed encode pipeline).
        //
        // Setting this to fps ≥ KEY_FRAME_RATE tells the encoder "commit to
        // sustaining at least this throughput" — Qualcomm/Snapdragon platforms
        // honor this by holding the encoder hardware at full frequency for
        // the duration of the recording. Cost: marginally higher power; that
        // tradeoff is correct here because we already have the encoder
        // running continuously for the pre-record buffer.
        //
        // Available since API 23 (we're targeting min 28). Wrapped in try
        // so non-Qualcomm or older platforms gracefully ignore it.
        if (pinOperatingRate) {
            try {
                format.setInteger(MediaFormat.KEY_OPERATING_RATE, fps);
                logger.info("Encoder OPERATING_RATE pinned at " + fps);
            } catch (Throwable t) {
                logger.warn("Could not set OPERATING_RATE: " + t.getMessage());
            }
        } else {
            logger.info("Encoder OPERATING_RATE pin skipped (secondary encoder)");
        }
        
        // H.265 specific optimizations for Snapdragon 665
        if (codecMimeType.equals(MediaFormat.MIMETYPE_VIDEO_HEVC)) {
            try {
                // Use Main profile for better compatibility
                format.setInteger(MediaFormat.KEY_PROFILE, 
                        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain);
                format.setInteger(MediaFormat.KEY_LEVEL,
                        MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4);
                logger.info("H.265 profile set to Main/Level 4");
            } catch (Exception e) {
                logger.warn("Could not set H.265 profile: " + e.getMessage());
            }
        } else {
            // H.264: Use Baseline Profile for iOS Safari compatibility
            try {
                format.setInteger(MediaFormat.KEY_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
                format.setInteger(MediaFormat.KEY_LEVEL,
                        MediaCodecInfo.CodecProfileLevel.AVCLevel31);
                logger.info("H.264 profile set to Baseline/Level 3.1 (iOS compatible)");
            } catch (Exception e) {
                logger.warn("Could not set H.264 profile: " + e.getMessage());
            }
        }
        
        // CRITICAL: All MediaCodec operations can block if hardware encoder is stuck
        // Wrap each operation with a timeout to prevent daemon freeze
        final MediaFormat finalFormat = format;
        final String finalCodecMimeType = codecMimeType;
        
        // Create encoder with timeout. The native call can outlive the join even when interrupted:
        // the handoff makes exactly one side (caller or late worker) release such an encoder.
        logger.info("Creating MediaCodec encoder...");
        final LateResourceHandoff<MediaCodec> createHandoff =
                new LateResourceHandoff<>();
        final Exception[] createError = {null};
        Thread createThread = new Thread(() -> {
            try {
                MediaCodec created = MediaCodec.createEncoderByType(finalCodecMimeType);
                if (!createHandoff.publish(created) && created != null) {
                    try {
                        created.release();
                    } catch (Throwable releaseError) {
                        logger.warn("Late encoder creation cleanup failed: "
                                + releaseError.getMessage());
                    }
                }
            } catch (Exception e) {
                createError[0] = e;
            }
        }, "EncoderCreate");
        createThread.start();
        try {
            createThread.join(10000);
        } catch (InterruptedException e) {
            // Cancellation, not a codec failure (no DiLink 5 AVC retry): clean up as on a timeout.
            MediaCodec lateEncoder = createHandoff.abandon();
            if (lateEncoder != null) {
                try { lateEncoder.release(); } catch (Throwable ignored) {}
            }
            createThread.interrupt();
            Thread.currentThread().interrupt();
            throw e;
        }
        if (createThread.isAlive()) {
            logger.error("MediaCodec.createEncoderByType TIMEOUT - hardware encoder stuck");
            MediaCodec lateEncoder = createHandoff.abandon();
            if (lateEncoder != null) {
                try {
                    lateEncoder.release();
                } catch (Throwable releaseError) {
                    logger.warn("Timed-out encoder cleanup failed: "
                            + releaseError.getMessage());
                }
            }
            createThread.interrupt();
            throw new EncoderInitTimeoutException("Encoder create timeout - try restarting mediaserver");
        }
        if (createError[0] != null) {
            throw createError[0];
        }
        encoder = createHandoff.take();
        if (encoder == null) {
            throw new IllegalStateException(
                    "MediaCodec.createEncoderByType returned no encoder");
        }
        // Confirm the negotiated codec name on this device, not just our intent.
        // If the device-side codec selection silently downgraded HEVC→AVC (rare,
        // but possible if the platform encoder list rejects HEVC for our params),
        // this log line surfaces it instead of leaving the user to guess from
        // file sizes.
        try {
            String negotiatedName = encoder.getName();
            activeEncoderName = negotiatedName;
            logger.info("MediaCodec encoder created (codec=" + finalCodecMimeType
                    + ", impl=" + negotiatedName + ")");
        } catch (Exception ignored) {
            logger.info("MediaCodec encoder created");
        }
        if (writer && !WRITER_ENCODER.equals(activeEncoderName)) {
            logger.info("ImageWriter input is only used with " + WRITER_ENCODER
                    + "; buffer input for " + activeEncoderName);
            writer = false;
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        }
        if (cpuFrames && !writer && !acceptsFlexibleYuv(encoder, finalCodecMimeType)) {
            logger.warn("Encoder lists no flexible YUV input — using the GPU recording engine");
            cpuFrames = false;
            cpuInput = false;
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        }
        if (cpuFrames) {
            // YUV input is untagged otherwise; match the GPU path's stream
            // (BT.601 matrix, limited range) so players show the same colours.
            format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_PAL);
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
        }

        // Configure encoder with timeout
        logger.info("Configuring encoder...");
        final boolean[] configDone = {false};
        final Exception[] configError = {null};
        Thread configThread = new Thread(() -> {
            try {
                encoder.configure(finalFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                configDone[0] = true;
            } catch (Exception e) {
                configError[0] = e;
            }
        }, "EncoderConfig");
        configThread.start();
        try {
            configThread.join(10000);
        } catch (InterruptedException e) {
            configThread.interrupt();
            try { encoder.release(); } catch (Exception ignored) {}
            encoder = null;
            Thread.currentThread().interrupt();
            throw e;
        }
        if (!configDone[0]) {
            if (configThread.isAlive()) {
                logger.error("encoder.configure TIMEOUT - hardware encoder stuck");
                configThread.interrupt();
                try { encoder.release(); } catch (Exception e) {}
                encoder = null;
                throw new EncoderInitTimeoutException("Encoder configure timeout");
            }
            if (configError[0] != null) {
                if (writer) throw rejectWriterInput(configError[0]);
                if (cpuFrames) {
                    try { encoder.release(); } catch (Exception e) {}
                    encoder = null;
                    throw new CpuInputRejectedException(configError[0]);
                }
                throw configError[0];
            }
        }
        logger.info("Encoder configured");
        
        // Create input surface with timeout (the CPU engine queues YUV buffers instead,
        // or writes into this surface through an ImageWriter)
        if (cpuFrames && !writer) {
            inputSurface = null;
            logger.info("CPU recording engine: YUV buffer input, no input surface");
        } else {
            logger.info("Creating input surface...");
            final MediaCodec surfaceEncoder = encoder;
            final LateResourceHandoff<Surface> surfaceHandoff =
                    new LateResourceHandoff<>();
            final Exception[] surfaceError = {null};
            Thread surfaceThread = new Thread(() -> {
                try {
                    Surface created = surfaceEncoder.createInputSurface();
                    if (!surfaceHandoff.publish(created) && created != null) {
                        try {
                            created.release();
                        } catch (Throwable releaseError) {
                            logger.warn("Late input-surface cleanup failed: "
                                    + releaseError.getMessage());
                        }
                    }
                } catch (Exception e) {
                    surfaceError[0] = e;
                }
            }, "EncoderSurface");
            surfaceThread.start();
            try {
                surfaceThread.join(10000);
            } catch (InterruptedException e) {
                Surface lateSurface = surfaceHandoff.abandon();
                if (lateSurface != null) {
                    try { lateSurface.release(); } catch (Throwable ignored) {}
                }
                surfaceThread.interrupt();
                try { encoder.release(); } catch (Exception ignored) {}
                encoder = null;
                Thread.currentThread().interrupt();
                throw e;
            }
            if (surfaceThread.isAlive()) {
                logger.error("createInputSurface TIMEOUT - hardware encoder stuck");
                Surface lateSurface = surfaceHandoff.abandon();
                if (lateSurface != null) {
                    try {
                        lateSurface.release();
                    } catch (Throwable releaseError) {
                        logger.warn("Timed-out input-surface cleanup failed: "
                                + releaseError.getMessage());
                    }
                }
                surfaceThread.interrupt();
                try { encoder.release(); } catch (Exception e) {}
                encoder = null;
                throw new EncoderInitTimeoutException("Surface create timeout");
            }
            if (surfaceError[0] != null) {
                if (writer) throw rejectWriterInput(surfaceError[0]);
                throw surfaceError[0];
            }
            inputSurface = surfaceHandoff.take();
            if (inputSurface == null) {
                throw new IllegalStateException("createInputSurface returned no surface");
            }
            logger.info("Input surface created");
        }
        
        // Start encoder with timeout
        logger.info("Starting encoder...");
        final Exception[] startError = {null};
        final boolean[] startDone = {false};
        
        Thread startThread = new Thread(() -> {
            try {
                encoder.start();
                startDone[0] = true;
            } catch (Exception e) {
                startError[0] = e;
            }
        }, "EncoderStart");
        
        startThread.start();
        try {
            startThread.join(10000); // 10 second timeout
        } catch (InterruptedException e) {
            startThread.interrupt();
            try { encoder.release(); } catch (Exception ignored) {}
            encoder = null;
            if (inputSurface != null) {
                try { inputSurface.release(); } catch (Throwable ignored) {}
                inputSurface = null;
            }
            Thread.currentThread().interrupt();
            throw e;
        }
        
        if (!startDone[0]) {
            if (startThread.isAlive()) {
                logger.error("Encoder start TIMEOUT after 10s - hardware encoder may be stuck");
                startThread.interrupt();
                // Try to release the encoder
                try {
                    encoder.release();
                } catch (Exception e) {
                    // Ignore
                }
                encoder = null;
                if (inputSurface != null) {
                    try {
                        inputSurface.release();
                    } catch (Throwable releaseError) {
                        logger.warn("Input surface cleanup after encoder start timeout failed: "
                            + releaseError.getMessage());
                    }
                    inputSurface = null;
                }
                throw new EncoderInitTimeoutException("Encoder start timeout - hardware encoder busy or stuck");
            }
            if (startError[0] != null) {
                if (writer) throw rejectWriterInput(startError[0]);
                throw startError[0];
            }
        }
        logger.info("Encoder started");
        if (writer) {
            // The surface stays private: getInputSurface() is for EGL producers only.
            writerSurface = inputSurface;
            inputSurface = null;
            try {
                openImageWriter();
            } catch (RuntimeException e) {
                throw rejectWriterInput(e);
            }
        }
        
        // SOTA: byte-ring is allocated once (lazy) and shared across encoder
        // instances. The ring's byte arena is bitrate- and fps-agnostic, so
        // codec/bitrate/fps changes never recreate it — only the user's
        // duration setting can require a window adjustment, which is a
        // cheap field write. This eliminates the four-axis triplet reuse
        // logic the slot pool needed.
        if (usePreRecordBuffer) {
            int desiredSec = effectivePreRecordRetentionSeconds();
            int desiredBudget = computePreRecordBudgetBytes(desiredSec, preRecordBudgetBitrate());
            int arenaBudget = computeReplayArenaBytes(
                    desiredBudget, manualClipRetentionSeconds, bitrate);
            if (useInstancePreRecordBuffer) {
                // Per-instance arena. Skip the static shared ring entirely so
                // OEM and pano never share a producer — see field doc on
                // useInstancePreRecordBuffer for the corruption-by-interleave
                // motivation. Allocation happens once per encoder start and
                // is reclaimed on release(); steady-state memory cost is
                // bounded by the configured budget (8–128 MB).
                preRecordBuffer = allocatePreRecordBufferWithFallback(
                        arenaBudget, desiredBudget, desiredSec, "per-instance");
                if (preRecordBuffer != null) {
                    preRecordBufferIsInstance = true;
                    logger.info("Allocated per-instance pre-record byte ring: budget="
                        + (preRecordBuffer.getBudgetBytes() / 1024 / 1024) + "MB, duration="
                        + (preRecordBuffer.getMaxDurationUs() / 1_000_000L)
                        + "s, bitrate=" + (preRecordBudgetBitrate() / 1_000_000) + "Mbps");
                } else {
                    logger.error("Pre-record fallback allocation failed — running "
                            + "without pre-record. Live recording unaffected.");
                    preRecordBufferIsInstance = false;
                    usePreRecordBuffer = false;
                    preRecordAllocFailed = true;
                }
            } else synchronized (bufferLock) {
                if (sharedPreRecordBuffer == null) {
                    // Allocate the configured arena only when no shared direct
                    // buffer exists. Replacing a live smaller ring with 128 MiB
                    // would retain both until the Cleaner runs and recreate the
                    // native-memory spike that the byte-ring design removed.
                    logger.info("Allocating pre-record byte ring: budget="
                        + (arenaBudget / 1024 / 1024) + "MB, duration="
                        + desiredSec + "s, bitrate=" + (preRecordBudgetBitrate() / 1_000_000) + "Mbps");
                    sharedPreRecordBuffer = allocatePreRecordBufferWithFallback(
                            arenaBudget, desiredBudget, desiredSec, "shared");
                    sharedPreRecordBudgetBytes = sharedPreRecordBuffer != null
                            ? sharedPreRecordBuffer.getBudgetBytes() : 0;
                    if (sharedPreRecordBuffer == null) {
                        logger.error("Pre-record fallback allocation failed — running "
                                + "without pre-record. Live recording unaffected.");
                        usePreRecordBuffer = false;
                        preRecordAllocFailed = true;
                    }
                } else {
                    // Same-process encoder reinit: the previous producer has been
                    // released (the pipeline releases the old encoder before
                    // constructing this one) and the arena is cleared below, so
                    // this is the ONE point where the ring is idle and can be
                    // safely replaced. If the current bitrate × retention needs
                    // more than the arena holds — the ring was sized by an
                    // earlier encoder at a lower bitrate, or the saved replay
                    // window grew — regrow it now (heap-headroom gated). Only if
                    // the regrow is refused do we fall back to reusing the small
                    // arena, and then the replay stays capacity-limited until the
                    // next encoder start rather than "until a cold start" (a cold
                    // start reproduces the same first-encoder sizing).
                    sharedPreRecordBuffer.clear();
                    long desiredUs = desiredSec * 1_000_000L;
                    // Replay headroom first; a heap refusal falls back to the nominal regrow.
                    boolean regrown = arenaBudget > desiredBudget
                            && arenaBudget > sharedPreRecordBudgetBytes
                            && regrowSharedRingLocked(arenaBudget, desiredSec,
                                    availableHeapBytes());
                    if (!regrown && desiredBudget > sharedPreRecordBudgetBytes) {
                        regrown = regrowSharedRingLocked(desiredBudget, desiredSec,
                                availableHeapBytes());
                    }
                    if (regrown) {
                        logger.info("Pre-record byte ring regrown to "
                                + (sharedPreRecordBudgetBytes / 1024 / 1024) + "MB for "
                                + desiredSec + "s at " + (preRecordBudgetBitrate() / 1_000_000)
                                + "Mbps (encoder re-init, arena was idle)");
                    } else {
                        sharedPreRecordBuffer.setMaxDurationUs(desiredUs);
                        if (desiredBudget > sharedPreRecordBudgetBytes) {
                            logger.warn("Saved replay window needs "
                                    + (desiredBudget / 1024 / 1024) + "MB; reusing "
                                    + (sharedPreRecordBudgetBytes / 1024 / 1024)
                                    + "MB until the next encoder start with enough heap headroom");
                        } else {
                            logger.info("Reusing pre-record byte ring ("
                                + (sharedPreRecordBudgetBytes / 1024 / 1024) + "MB): " + desiredSec + "s");
                        }
                    }
                }
                preRecordBuffer = sharedPreRecordBuffer;
                if (preRecordBuffer != null && !holdsSharedRing) {
                    holdsSharedRing = true;
                    noteSharedRingAttached();
                }
            }
        } else {
            logger.info("Pre-record buffer disabled (stream-only mode)");
            preRecordBuffer = null;
        }

        // SOTA: Start background drainer thread (moves SD card I/O off GL thread)
        if (deferDrainerStart) {
            logger.info("Encoder drainer deferred until the pipeline starts");
        } else {
            startDrainerThread();
        }
        cpuInputOpen = cpuFrames;

        logger.info("Encoder initialized successfully"
                + (usePreRecordBuffer ? " (event pre-record="
                    + Math.max(1, preRecordDurationSeconds) + "s, retained="
                    + effectivePreRecordRetentionSeconds() + "s)" : " (stream-only)"));
    }
    
    /**
     * Updates the pre-record buffer size.
     * 
     * @param durationSeconds New buffer duration in seconds
     */
    public void setPreRecordDuration(int durationSeconds) {
        int clamped = Math.max(1, Math.min(30, durationSeconds));
        // Always remember the desired duration so a later init() (e.g. after
        // pipeline reinit) starts at the correct window even if the byte ring
        // has been freed.
        this.preRecordDurationSeconds = clamped;
        applyPreRecordRetentionWindow(effectivePreRecordRetentionSeconds());
    }

    /**
     * Keep enough encoded history for enabled manual replay bindings without
     * changing the shorter window used by surveillance/proximity event flushes.
     * A live edit changes the retention clock immediately, but a larger arena
     * is intentionally deferred to the next encoder (re)init, when the shared
     * ring is idle and {@link #regrowSharedRingLocked} can replace it safely.
     */
    public void setManualClipRetentionDuration(int durationSeconds) {
        manualClipRetentionSeconds = Math.max(0, Math.min(60, durationSeconds));
        applyPreRecordRetentionWindow(effectivePreRecordRetentionSeconds());
    }

    /**
     * True when the active arena cannot guarantee the requested manual window.
     * This diagnoses only replay capacity; an unrelated event pre-roll setting
     * must not make the Key Mapping page claim that its binding needs restart.
     */
    public boolean requiresCameraDaemonRestartForManualClip(int durationSeconds) {
        int manualSeconds = Math.max(0, Math.min(60, durationSeconds));
        if (manualSeconds == 0) return false;
        int retainedSeconds = Math.min(62,
                manualSeconds + MANUAL_CLIP_GOP_HEADROOM_SECONDS);
        H264ByteRingBuffer ring = preRecordBuffer;
        return ring != null
                && (computePreRecordBudgetBytes(retainedSeconds, bitrate) > ring.getBudgetBytes()
                    || ring.getMaxDurationUs() < retainedSeconds * 1_000_000L);
    }

    /** Whether the current arena and duration policy can retain a full request. */
    public boolean canRetainManualClip(int durationSeconds) {
        int manualSeconds = Math.max(0, Math.min(60, durationSeconds));
        if (manualSeconds == 0) return false;
        int retainedSeconds = Math.min(62,
                manualSeconds + MANUAL_CLIP_GOP_HEADROOM_SECONDS);
        H264ByteRingBuffer ring = preRecordBuffer;
        return ring != null
                && computePreRecordBudgetBytes(retainedSeconds, bitrate) <= ring.getBudgetBytes()
                && ring.getMaxDurationUs() >= retainedSeconds * 1_000_000L;
    }

    private int effectivePreRecordRetentionSeconds() {
        int manualRetention = manualClipRetentionSeconds > 0
                ? manualClipRetentionSeconds + MANUAL_CLIP_GOP_HEADROOM_SECONDS
                : 0;
        return Math.max(1, Math.min(62,
                Math.max(eventRetentionSeconds(), manualRetention)));
    }

    // An event flush starts on the IDR before its window, so the ring keeps that GOP too.
    private int eventRetentionSeconds() {
        return Math.min(62, Math.max(1, preRecordDurationSeconds) + MANUAL_CLIP_GOP_HEADROOM_SECONDS);
    }

    /**
     * Size the history arena for the highest bitrate this encoder will be switched to
     * inline, not just its start bitrate. Applies at the next init(); a live arena is
     * never resized.
     */
    public void setPreRecordBudgetBitrate(int bitrateBps) {
        preRecordBudgetBitrate = Math.max(0, bitrateBps);
    }

    private int preRecordBudgetBitrate() {
        return Math.max(bitrate, preRecordBudgetBitrate);
    }

    private void applyPreRecordRetentionWindow(int retentionSeconds) {
        final int clamped = Math.max(1, Math.min(62, retentionSeconds));
        final long desiredUs = clamped * 1_000_000L;
        final int desiredBudget = computePreRecordBudgetBytes(clamped, preRecordBudgetBitrate());

        // Never replace a LIVE arena under its producer. The drainer thread is
        // appending to it and an event flush may hold a cursor on it, and a
        // 64→128 MiB swap would also keep both heap-backed buffers resident
        // until the next GC. The larger size is applied at the next encoder
        // (re)init, when the ring is idle (see init() / regrowSharedRingLocked).
        if (preRecordBufferIsInstance && preRecordBuffer != null) {
            H264ByteRingBuffer current = preRecordBuffer;
            current.setMaxDurationUs(desiredUs);
            if (desiredBudget > current.getBudgetBytes()) {
                logger.warn("Pre-record ring needs " + (desiredBudget / 1024 / 1024)
                        + "MB for " + clamped + "s; keeping "
                        + (current.getBudgetBytes() / 1024 / 1024)
                        + "MB until this encoder's next start");
            }
            return;
        }

        // A per-instance encoder can receive its duration settings before
        // init() allocates the private ring. Its desired fields are already
        // updated above; it must not resize another encoder's shared ring in
        // this pre-init state. Once initialized, the branch above owns updates.
        if (useInstancePreRecordBuffer && preRecordBuffer == null) {
            return;
        }

        synchronized (bufferLock) {
            if (sharedPreRecordBuffer != null) {
                sharedPreRecordBuffer.setMaxDurationUs(desiredUs);
                if (desiredBudget > sharedPreRecordBudgetBytes) {
                    if (preRecordBuffer == null) {
                        // Pre-init edit on a fresh instance (the pipeline pushes the
                        // saved replay window before init()). init() is about to
                        // take the shared branch and regrow the idle arena itself,
                        // so this is a heads-up, not a shortfall.
                        logger.info("Pre-record ring needs " + (desiredBudget / 1024 / 1024)
                                + "MB for " + clamped + "s; shared arena is "
                                + (sharedPreRecordBudgetBytes / 1024 / 1024)
                                + "MB — init() will regrow it");
                    } else {
                        logger.warn("Pre-record ring needs " + (desiredBudget / 1024 / 1024)
                                + "MB for " + clamped + "s; keeping "
                                + (sharedPreRecordBudgetBytes / 1024 / 1024)
                                + "MB until the next encoder start (a live arena is "
                                + "never resized under its producer)");
                    }
                } else {
                    logger.info("Pre-record retention window updated to " + clamped + "s");
                }
            }
        }
    }

    /**
     * Sets the live clip segment length in milliseconds. Both recording axes
     * push the shared recording.segmentDurationMinutes value here at encoder
     * init, and the quality API pushes live edits. Safe to call at any time:
     * volatile field, read by the drainer thread's rotation check. A change
     * takes effect on the NEXT rotation — the in-progress segment keeps its
     * original length (no mid-segment retiming, no muxer disturbance).
     *
     * Ignores non-positive values defensively so a corrupt config can never
     * disable rotation (which would let a single .mp4.tmp grow unbounded and
     * stay unfinalized/unplayable).
     */
    public void setSegmentDurationMs(long durationMs) {
        if (durationMs <= 0) {
            logger.warn("Ignoring non-positive segmentDurationMs=" + durationMs
                + " (keeping " + segmentDurationMs + "ms)");
            return;
        }
        if (durationMs != segmentDurationMs) {
            segmentDurationMs = durationMs;
            logger.info("Clip segment duration set to " + (durationMs / 1000) + "s "
                + "(applies on next rotation)");
        }
    }

    /** Current live clip segment length in milliseconds. */
    public long getSegmentDurationMs() {
        return segmentDurationMs;
    }

    /** Wall-clock start of the clip being written, or 0 while no clip is open. */
    public long getSegmentStartWallMs() {
        return isWritingToFile ? segmentStartTime : 0;
    }

    /** True from the rotation arm until the next clip has taken over. */
    public boolean isSegmentRotationPending() {
        return rotationInFlight.get();
    }

    /**
     * Replace the idle shared pre-record arena with a larger one.
     *
     * <p>Caller MUST hold {@link #bufferLock} and MUST be at an encoder (re)init
     * point where no producer is attached to the shared ring (the previous
     * encoder has been released and the ring has just been cleared). The static
     * reference is swapped atomically under the lock; any in-flight
     * {@link H264ByteRingBuffer.Cursor} on the old ring keeps its own reference
     * and simply finishes against the old arena.
     *
     * <p>The regrow is refused — and the old ring kept untouched — when
     * {@code heapAvailableBytes} cannot absorb the new arena plus
     * {@link #SHARED_RING_REGROW_HEAP_MARGIN_BYTES}, or when the allocation
     * itself throws. The budget ceiling is already enforced upstream by
     * {@link #computePreRecordBudgetBytes}. Package-visible so the decision can
     * be exercised without a MediaCodec.
     *
     * @return true when {@link #sharedPreRecordBuffer} now has at least
     *         {@code desiredBudget} bytes.
     */
    static boolean regrowSharedRingLocked(int desiredBudget, int desiredSeconds,
                                          long heapAvailableBytes) {
        H264ByteRingBuffer current = sharedPreRecordBuffer;
        if (current == null) return false;
        if (desiredBudget <= sharedPreRecordBudgetBytes) return true;
        if (desiredBudget > PRE_RECORD_BUDGET_CEILING_BYTES) return false;
        if (heapAvailableBytes < (long) desiredBudget + SHARED_RING_REGROW_HEAP_MARGIN_BYTES) {
            logger.warn("Shared pre-record ring regrow "
                    + (sharedPreRecordBudgetBytes / 1024 / 1024) + "MB → "
                    + (desiredBudget / 1024 / 1024) + "MB refused: only "
                    + (heapAvailableBytes / 1024 / 1024) + "MB heap headroom");
            return false;
        }
        try {
            H264ByteRingBuffer replacement = new H264ByteRingBuffer(desiredBudget, desiredSeconds);
            sharedPreRecordBuffer = replacement;
            sharedPreRecordBudgetBytes = replacement.getBudgetBytes();
            return true;
        } catch (OutOfMemoryError | RuntimeException allocationError) {
            logger.warn("Shared pre-record ring regrow to "
                    + (desiredBudget / 1024 / 1024) + "MB failed, keeping "
                    + (sharedPreRecordBudgetBytes / 1024 / 1024) + "MB: "
                    + allocationError.getMessage());
            return false;
        }
    }

    /** An encoder attached to the shared ring. Package-visible for tests. */
    static void noteSharedRingAttached() {
        synchronized (bufferLock) {
            sharedRingUsers++;
        }
    }

    /**
     * Bookkeeping for an encoder letting go of the shared ring. Package-visible for tests.
     *
     * @return true when no encoder holds the ring any more and the idle release is due.
     */
    static boolean noteSharedRingDetached(long nowMs) {
        synchronized (bufferLock) {
            if (sharedRingUsers > 0) sharedRingUsers--;
            if (sharedRingUsers > 0 || sharedPreRecordBuffer == null) return false;
            sharedRingIdleSinceMs = nowMs;
            return true;
        }
    }

    /** An encoder let go of the shared ring; schedule the idle check when none holds it. */
    private static void onSharedRingDetached(long nowMs) {
        if (!noteSharedRingDetached(nowMs)) return;
        synchronized (bufferLock) {
            try {
                if (sharedRingReleaser == null) {
                    sharedRingReleaser = new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
                        Thread t = new Thread(r, "PreRecordRingIdle");
                        t.setDaemon(true);
                        return t;
                    });
                    sharedRingReleaser.setKeepAliveTime(10, java.util.concurrent.TimeUnit.SECONDS);
                    sharedRingReleaser.allowCoreThreadTimeOut(true);
                }
                sharedRingReleaser.schedule(() -> {
                    // Return the arena now: the cameras have been off for 2 minutes, and an
                    // uncollected ring would still count against the next init's heap check.
                    if (releaseIdleSharedRing(android.os.SystemClock.elapsedRealtime())) {
                        Runtime.getRuntime().gc();
                    }
                }, SHARED_RING_IDLE_RELEASE_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (RuntimeException e) {
                logger.warn("Pre-record ring idle release not scheduled: " + e.getMessage());
            }
        }
    }

    /**
     * Drops the shared ring when no encoder has held it for SHARED_RING_IDLE_RELEASE_MS.
     * Its content is never carried into the next session (init() clears it), and a
     * running export cursor keeps its own reference. Package-visible for tests.
     *
     * @return true when the ring was released.
     */
    static boolean releaseIdleSharedRing(long nowMs) {
        synchronized (bufferLock) {
            if (sharedRingUsers > 0 || sharedPreRecordBuffer == null
                    || nowMs - sharedRingIdleSinceMs < SHARED_RING_IDLE_RELEASE_MS) {
                return false;
            }
            logger.info("Releasing idle pre-record byte ring ("
                    + (sharedPreRecordBudgetBytes / 1024 / 1024) + "MB): no encoder for "
                    + (SHARED_RING_IDLE_RELEASE_MS / 1000) + "s");
            sharedPreRecordBuffer = null;
            sharedPreRecordBudgetBytes = 0;
            return true;
        }
    }

    /** Bytes the Java heap can still grow by before hitting its hard limit. */
    private static long availableHeapBytes() {
        Runtime rt = Runtime.getRuntime();
        long used = rt.totalMemory() - rt.freeMemory();
        return Math.max(0L, rt.maxMemory() - used);
    }

    /**
     * Allocate the desired history arena, then degrade through unique smaller
     * budgets. A replay allocation failure must not remove the safety event's
     * existing pre-roll; the final 8 MiB attempt preserves at least a partial
     * event window on memory-constrained units. The replay {@code arenaBudget}
     * is tried first only when the heap can absorb it plus the regrow margin.
     */
    private H264ByteRingBuffer allocatePreRecordBufferWithFallback(
            int arenaBudget, int desiredBudget, int desiredSeconds, String owner) {
        int eventSeconds = eventRetentionSeconds();
        int eventBudget = computePreRecordBudgetBytes(eventSeconds, preRecordBudgetBitrate());
        if (arenaBudget > desiredBudget) {
            long heapAvailable = availableHeapBytes();
            if (heapAvailable < (long) arenaBudget + SHARED_RING_REGROW_HEAP_MARGIN_BYTES) {
                logger.warn(owner + " replay headroom arena "
                        + (arenaBudget / 1024 / 1024) + "MB skipped: only "
                        + (heapAvailable / 1024 / 1024) + "MB heap headroom");
                arenaBudget = desiredBudget;
            }
        }
        int[] budgets = new int[] {
                arenaBudget,
                desiredBudget,
                desiredBudget > LONG_REPLAY_FALLBACK_BYTES
                        ? LONG_REPLAY_FALLBACK_BYTES : 0,
                eventBudget,
                PRE_RECORD_BUDGET_FLOOR_BYTES
        };
        int[] durations = new int[] {
                desiredSeconds,
                desiredSeconds,
                desiredSeconds,
                eventSeconds,
                eventSeconds
        };

        for (int i = 0; i < budgets.length; i++) {
            int candidateBudget = budgets[i];
            if (candidateBudget <= 0) continue;
            boolean duplicate = false;
            for (int prior = 0; prior < i; prior++) {
                if (budgets[prior] == candidateBudget) {
                    duplicate = true;
                    break;
                }
            }
            if (duplicate) continue;

            try {
                H264ByteRingBuffer ring = new H264ByteRingBuffer(
                        candidateBudget, durations[i]);
                if (candidateBudget < desiredBudget) {
                    logger.warn("Using " + (candidateBudget / 1024 / 1024)
                            + "MB " + owner + " pre-record fallback; manual replay "
                            + "history may require a camera-daemon cold restart");
                }
                return ring;
            } catch (OutOfMemoryError | RuntimeException allocationError) {
                logger.warn(owner + " " + (candidateBudget / 1024 / 1024)
                        + "MB pre-record allocation failed: "
                        + allocationError.getMessage());
            }
        }
        return null;
    }

    /**
     * Sizes the pre-record byte arena from the configured retention window and
     * current encoder bitrate. The 8 MiB floor preserves normal event-recorder
     * behavior; the 128 MiB ceiling covers a 60-second MAX H.264 replay plus
     * the preceding GOP.
     */
    private static int computePreRecordBudgetBytes(int durationSeconds, int bitrateBps) {
        // bytes = (bps × s ÷ 8) × overhead
        long ideal = (long) ((bitrateBps / 8.0) * durationSeconds
                * PRE_RECORD_BITRATE_OVERHEAD);
        long bytes = ideal;
        if (bytes < PRE_RECORD_BUDGET_FLOOR_BYTES) bytes = PRE_RECORD_BUDGET_FLOOR_BYTES;
        if (bytes > PRE_RECORD_BUDGET_CEILING_BYTES) bytes = PRE_RECORD_BUDGET_CEILING_BYTES;
        if (ideal > PRE_RECORD_BUDGET_CEILING_BYTES) {
            // User configured more pre-roll than the 128 MiB ceiling can hold at
            // this bitrate. The ring will evict older packets to stay within
            // the byte arena, so the effective window will be < durationSeconds.
            // Log so the user can correlate observed pre-roll with their
            // settings; this matches the legacy slot-pool's behavior at the
            // same ceiling.
            long achievableSeconds = (long)
                ((PRE_RECORD_BUDGET_CEILING_BYTES * 8.0)
                    / (bitrateBps * PRE_RECORD_BITRATE_OVERHEAD));
            logger.warn("Pre-record budget capped at "
                + (PRE_RECORD_BUDGET_CEILING_BYTES / 1024 / 1024)
                + "MB; requested " + durationSeconds + "s × "
                + (bitrateBps / 1_000_000) + "Mbps needs "
                + (ideal / 1024 / 1024) + "MB. Effective window ≈ "
                + achievableSeconds + "s.");
        }
        return (int) bytes;
    }

    /**
     * Arena for a saved replay window sized at {@link #MANUAL_CLIP_VBR_HEADROOM};
     * never below {@code nominalBudget}, and the headroom alone never exceeds
     * {@link #MANUAL_CLIP_VBR_ARENA_CAP_BYTES}.
     */
    private static int computeReplayArenaBytes(int nominalBudget, int manualSeconds,
                                               int bitrateBps) {
        if (manualSeconds <= 0 || bitrateBps <= 0) return nominalBudget;
        int retainedSeconds = Math.min(62, manualSeconds + MANUAL_CLIP_GOP_HEADROOM_SECONDS);
        long replay = (long) ((bitrateBps / 8.0) * retainedSeconds * MANUAL_CLIP_VBR_HEADROOM);
        return (int) Math.max(nominalBudget, Math.min(replay, MANUAL_CLIP_VBR_ARENA_CAP_BYTES));
    }

    /**
     * Sets whether this encoder uses the pre-record buffer.
     * Should be set to false for stream-only encoders.
     * 
     * @param useBuffer true to use pre-record buffer, false for stream-only mode
     */
    public void setUsePreRecordBuffer(boolean useBuffer) {
        this.usePreRecordBuffer = useBuffer;
        if (!useBuffer) {
            logger.info("Pre-record buffer disabled (stream-only mode)");
        }
    }

    /**
     * Opt this encoder into a per-instance pre-record byte ring instead of
     * the static shared one. Required when more than one encoder instance
     * is alive simultaneously (e.g. pano + OEM dashcam) — the static ring
     * is single-producer by contract, so two writers would interleave
     * SPS/PPS bytes and corrupt every flush. Pano keeps the shared ring;
     * OEM calls this with {@code true} before {@link #init()}.
     *
     * <p>Cost: one direct allocation (8–128 MB depending on bitrate × pre-roll)
     * per encoder lifetime, freed on {@link #release()}. Setting this AFTER
     * init() is a no-op for the current session — the next reinit will
     * pick it up.
     */
    public void setUseInstancePreRecordBuffer(boolean instanceOwned) {
        this.useInstancePreRecordBuffer = instanceOwned;
        if (instanceOwned) {
            logger.info("Pre-record buffer marked per-instance (no static-shared sharing)");
        }
    }


    /**
     * Sets the streaming callback for H.264 packet distribution.
     * 
     * If the encoder has already output its format (SPS/PPS), the callback
     * will receive them immediately. This handles the case where a new
     * client connects after the encoder has already started.
     * 
     * @param callback Callback to receive H.264 packets
     */
    public void setStreamCallback(StreamCallback callback) {
        synchronized (streamCallbackLock) {
            streamCallbacks.clear();
            addStreamCallbackLocked(callback);
        }
        logger.info("Stream callback registered");
    }

    /** Add one independently removable stream sink without replacing others. */
    public void addStreamCallback(StreamCallback callback) {
        synchronized (streamCallbackLock) {
            addStreamCallbackLocked(callback);
        }
    }

    private void addStreamCallbackLocked(StreamCallback callback) {
        if (callback == null || !streamCallbacks.add(callback) || savedFormat == null) return;
        sendSpsPps(callback, savedFormat);
    }

    /** Remove only this client's sink; other clients continue receiving frames. */
    public void removeStreamCallback(StreamCallback callback) {
        if (callback == null) return;
        synchronized (streamCallbackLock) {
            streamCallbacks.remove(callback);
        }
    }

    private void sendSpsPps(StreamCallback callback, MediaFormat format) {
        try {
            ByteBuffer sps = format.getByteBuffer("csd-0");
            ByteBuffer pps = format.getByteBuffer("csd-1");
            if (sps != null && pps != null) {
                callback.onSpsPps(sps.duplicate(), pps.duplicate());
                logger.info("SPS/PPS sent to stream callback");
            }
        } catch (Exception e) {
            logger.error("Failed to send SPS/PPS", e);
        }
    }
    
    /**
     * Checks if the encoder format (SPS/PPS) is available.
     *
     * @return true if format is available, false otherwise
     */
    public boolean isFormatAvailable() {
        return savedFormat != null;
    }

    // ==================== AUDIO MUXING API ====================
    //
    // Called by AacIngestServer (daemon side) when the app process connects
    // and announces its AAC encoder parameters. The handshake is:
    //   1. App connects, sends one CONFIG packet with CSD-0 + sampleRate
    //      + channelCount + bitrate.
    //   2. Daemon calls setAudioConfig(...). This DOES NOT cause anything
    //      to happen to a running muxer — it just primes the next event /
    //      segment rotation so its addTrack(audioFormat) call has data.
    //   3. App sends DATA packets (AAC frames + PTS in microseconds since
    //      capture started).
    //   4. Daemon calls pushAudioPacket(...) per frame. The packet rides
    //      the existing muxerWriteQueue and the disk writer routes it to
    //      audioTrackIndex.
    //
    // Lifecycle: the app side stops capture on ACC OFF, mode change, or
    // toggle off; the daemon clears audioMuxingEnabled when it sees the
    // ingest socket close. Stale audioCsd0 is fine — the next connect just
    // overwrites it.

    /**
     * Set the AAC encoder configuration that the muxer will use for its
     * audio track. Safe to call from any thread; takes effect at the next
     * recording start or segment rotation. Setting csd0=null disables
     * audio muxing for subsequent segments.
     */
    public void setAudioConfig(byte[] csd0, int sampleRate, int channelCount, int bitrate) {
        if (csd0 == null || csd0.length == 0) {
            this.audioConfig = null;
            // Reset the confidence counter: a later re-enable starts
            // from "no packets yet" so the first post-enable muxer
            // opens video-only until packets actually flow, avoiding
            // the empty-audio-track quarantine.
            this.audioPacketCountSinceConfigSet = 0;
            // Clear the pre-record ring: its packets reference an audio
            // session that's no longer active, and a later re-enable would
            // start a fresh capture stream whose PTSs no longer align with
            // the stale packets in the ring.
            aacRing.clear();
            logger.info("Audio muxing disabled (csd0=null)");
            return;
        }
        // Single volatile write — no torn-read possible. Defensive clone of
        // the byte[] so a caller mutating their original array later cannot
        // corrupt our snapshot.
        this.audioConfig = new AudioConfig(csd0.clone(), sampleRate, channelCount, bitrate);
        // Reset confidence counter on every config swap so a stale
        // "audio was flowing under the previous config" doesn't bleed
        // into the new config's track-add decision.
        this.audioPacketCountSinceConfigSet = 0;
        this.audioUpgradeRotationRequested = false;
        logger.info(String.format(
            "Audio config set: %d Hz %d ch, %d kbps, csd0=%d bytes",
            sampleRate, channelCount, bitrate / 1000, csd0.length));
    }

    /**
     * Disable audio muxing. Used when the app's audio capture stops
     * (toggle off, ACC off, app process died). Already-queued audio
     * packets in muxerWriteQueue are dropped by the writer when it sees
     * audioTrackIndex == -1; the active recording closes out as
     * video-only, which is exactly what should happen.
     */
    public void disableAudioMuxing() {
        if (audioConfig != null) {
            logger.info("Audio muxing disabled by caller");
        }
        this.audioConfig = null;
        // Mirror setAudioConfig(null): reset confidence so a subsequent
        // enable doesn't inherit "packets flowing" state from the prior
        // session.
        this.audioPacketCountSinceConfigSet = 0;
        // Drop any pre-record packets we'd captured during the previous
        // audio-enabled session. Same rationale as setAudioConfig(null):
        // the next enable starts a fresh capture stream and the stale
        // packets would no longer line up with the new PTS origin.
        aacRing.clear();
    }

    /**
     * Returns true if audio muxing is enabled and the muxer has an audio
     * track wired up. Used by AacIngestServer to drop incoming packets
     * cheaply when no recording is in flight.
     */
    public boolean isAudioMuxingActive() {
        return audioConfig != null && audioTrackIndex >= 0 && isWritingToFile;
    }

    /**
     * Returns true iff this encoder instance has received and stored the
     * AAC AudioSpecificConfig. Used by AacIngestServer to detect "encoder
     * was recreated under us" (e.g. recording mode switch tears down the
     * pipeline + encoder; a fresh instance starts with audioConfig=null
     * even though the long-lived AAC TCP client is still streaming
     * packets). On false, the ingest server replays its cached CONFIG
     * payload so the new encoder picks up the muxer track on its next
     * recording start.
     */
    public boolean hasAudioConfig() {
        return audioConfig != null;
    }

    /**
     * Push one AAC frame into the muxer write queue. Frame data must be a
     * raw AAC access unit (NO ADTS header — MediaMuxer wants raw AU).
     *
     * @param data    AAC AU bytes
     * @param length  Valid byte count in data
     * @param ptsUs   Presentation timestamp in microseconds, monotonic
     *                with the video PTSs (same wall clock origin)
     * @return true if accepted, false if dropped (no recording, no audio
     *         track, or queue under SD-card backpressure)
     */
    public boolean pushAudioPacket(byte[] data, int length, long ptsUs) {
        return pushAudioPacket(data, 0, length, ptsUs);
    }

    /**
     * Offset variant of {@link #pushAudioPacket(byte[], int, long)} — copies
     * directly from {@code data} at {@code offset}, eliminating a
     * per-frame heap copy in callers that already have a buffered AAC
     * stream. The intended caller (AacIngestServer) reads frames from a
     * SocketChannel into a recycled scratch buffer and forwards
     * {@code (scratch, frameOffset, frameLength, pts)} without a
     * temporary {@code byte[]} per frame.
     *
     * @param data    AAC AU bytes
     * @param offset  Starting byte index into data
     * @param length  Valid byte count starting at offset
     * @param ptsUs   Presentation timestamp in microseconds
     */
    public boolean pushAudioPacket(byte[] data, int offset, int length, long ptsUs) {
        // Cheap pre-checks outside any lock — fast-fail path for the common
        // "no recording in flight" case.
        if (data == null || length <= 0 || offset < 0
                || offset > data.length - length) {
            return false;
        }
        // Pre-record capture is independent of isWritingToFile: the whole
        // point of the audio ring is to hold the seconds BEFORE a recording
        // starts so the resulting clip has audio at frame 0 instead of 5 s
        // of silent video. Gate only on audioConfig — when the user has
        // audio disabled there's no point copying bytes into a ring whose
        // drain on event-trigger is also gated on the same field. The ring
        // serializes its bounded byte copies independently of muxer locks.
        if (audioConfig != null) {
            aacRing.add(data, offset, length, ptsUs);
            // Bump the confidence counter every time we receive a valid
            // audio packet against the current config. This is what
            // maybeAddAudioTrack consults at muxer-start / rotation time
            // to decide whether audio is actually flowing — if no packets
            // have arrived yet we open video-only to avoid the empty-track
            // quarantine, and pick up audio at the next rotation.
            // Volatile write; no lock — the read side (maybeAddAudioTrack)
            // tolerates a transient stale read since the next rotation
            // recovers.
            audioPacketCountSinceConfigSet++;
            if (!audioUpgradeRotationRequested
                    && audioPacketCountSinceConfigSet >= AUDIO_UPGRADE_MIN_PACKETS
                    && isWritingToFile && audioTrackIndex < 0 && !awaitLiveMuxerKeyframe
                    && !rotationInFlight.get() && segmentStartTime > 0
                    && System.currentTimeMillis() - segmentStartTime >= AUDIO_UPGRADE_MIN_SEGMENT_AGE_MS
                    // Wall time alone is insufficient after a camera handover:
                    // the muxer may have been open for 7s but contain <1s of video.
                    && writtenVideoSpanUs >= AUDIO_UPGRADE_MIN_VIDEO_SPAN_US
                    && (lastAudioUpgradeElapsedMs == 0L || android.os.SystemClock.elapsedRealtime()
                            - lastAudioUpgradeElapsedMs >= AUDIO_UPGRADE_MIN_SPACING_MS)) {
                audioUpgradeRotationRequested = true;
                lastAudioUpgradeElapsedMs = android.os.SystemClock.elapsedRealtime();
                requestAudioUpgradeRotation(recordingGeneration);
            }
        }
        if (!isWritingToFile || audioConfig == null || audioTrackIndex < 0
                || awaitLiveMuxerKeyframe) {
            return false;
        }
        // AAC frames are tiny (~256 B at 64 kbps × 20 ms). acquireMuxerPacket
        // walks the micro pool first so we never waste a P-frame or IDR slot
        // on audio. (See MUXER_PACKET_MICRO_CEILING.)
        MuxerPacket pkt = acquireMuxerPacket(length);
        if (pkt == null) return false;
        pkt.data.clear();
        pkt.data.put(data, offset, length);
        pkt.data.flip();
        pkt.payloadSize = length;
        // No flags — AAC frames have no BUFFER_FLAG_KEY_FRAME concept the
        // muxer cares about. Under SD backpressure audio is the first to be
        // dropped (audio gap is tolerable; a video gap breaks decoding).
        pkt.info.set(0, length, ptsUs, 0);
        pkt.trackKind = TRACK_KIND_AUDIO;
        // Re-check the gate under muxerLock and only offer if still valid.
        // Otherwise: between the gate read above and offerMuxerPacket, a
        // concurrent closeEventRecording() could flip isWritingToFile /
        // tear down the muxer. The dropped audio is fine, but if a NEW
        // recording starts before the queue drains, this stale packet
        // (with OLD-recording PTS) would land in the NEW muxer and
        // produce out-of-order PTS errors. Tight critical section: a
        // single state check + one bounded queue offer.
        synchronized (muxerLock) {
            if (!isWritingToFile || audioConfig == null || audioTrackIndex < 0
                    || awaitLiveMuxerKeyframe) {
                releaseMuxerPacket(pkt);
                return false;
            }
            offerMuxerPacket(pkt);
        }
        return true;
    }

    /** The camera was just reopened: hold the next recording start until it encodes a new frame. */
    public void requireFreshFrameForNextStart() {
        freshFrameListener.set(null);
        armFreshFrameBarrier(0, codedFrameCount);
    }

    /**
     * Same, but the start waits for {@code minFrames} frames encoded after this call: an
     * image queued before the reopen is consumed once, so two frames prove a live camera.
     * {@code onFresh} runs once on the drainer when they are encoded; keep it short.
     */
    public void requireFreshFrameForNextStart(int minFrames, Runnable onFresh) {
        int frames = Math.max(1, minFrames);
        long base = codedFrameCount;
        freshFrameListener.set(onFresh != null
            ? new FreshFrameListener(base + frames, onFresh) : null);
        armFreshFrameBarrier(frames, base);
    }

    private void armFreshFrameBarrier(int minFrames, long baseCodedCount) {
        freshFrameBarrierCodedCount = baseCodedCount;
        freshFrameBarrierMinFrames = minFrames;
        freshFrameBarrierElapsedMs.set(android.os.SystemClock.elapsedRealtime());
        // The first new frame becomes an IDR, so the deferred clip can open on it.
        requestSyncFrame();
        logger.info("Next recording start waits for the reopened camera's first frame");
    }

    /** True while a start must wait for the reopened camera's first encoded frame. */
    public boolean isAwaitingFreshFrame() {
        while (true) {
            long barrier = freshFrameBarrierElapsedMs.get();
            if (barrier == 0L) return false;
            int minFrames = freshFrameBarrierMinFrames;
            boolean fresh = minFrames > 0
                ? codedFrameCount - freshFrameBarrierCodedCount >= minFrames
                : lastEncodedFrameElapsedMs > barrier;
            if (!fresh && android.os.SystemClock.elapsedRealtime() - barrier
                    <= FRESH_FRAME_BARRIER_TTL_MS) {
                return true;
            }
            // A barrier re-armed meanwhile is judged on its own terms.
            if (freshFrameBarrierElapsedMs.compareAndSet(barrier, 0L)) return false;
        }
    }

    /** Drain thread: logs the encoded frame rate every 30 s. */
    private void logEncodedFps(long nowMs) {
        if (fpsWindowStartMs == 0L || nowMs < fpsWindowStartMs) {
            fpsWindowStartMs = nowMs;
            fpsWindowStartCount = codedFrameCount;
            return;
        }
        long elapsed = nowMs - fpsWindowStartMs;
        if (elapsed < 30_000L) return;
        logger.info(String.format(Locale.US, "Encoded %.1f fps over %d s (%dx%d, %s)",
                (codedFrameCount - fpsWindowStartCount) * 1000.0 / elapsed, elapsed / 1000,
                width, height, activeEncoderName != null ? activeEncoderName : codecMimeType));
        fpsWindowStartMs = nowMs;
        fpsWindowStartCount = codedFrameCount;
    }

    /** Drainer, after each coded frame: run a met fresh-frame listener once. */
    private void dispatchFreshFrameListener() {
        FreshFrameListener listener = freshFrameListener.get();
        if (listener == null || codedFrameCount < listener.targetCodedCount
                || !freshFrameListener.compareAndSet(listener, null)) {
            return;
        }
        try {
            listener.action.run();
        } catch (Throwable t) {
            logger.warn("FreshFrameListener error: " + t.getMessage());
        }
    }

    /** Surveillance -> ACC ON: the next recording start must not replay frames encoded before this edge. */
    public void fencePreRecordAtAccOn() {
        H264ByteRingBuffer ring = preRecordBuffer;
        long latest = ring != null ? ring.getLatestPtsUs() : Long.MIN_VALUE;
        if (latest == Long.MIN_VALUE) return;
        preRecordFenceSetAtElapsedMs = android.os.SystemClock.elapsedRealtime();
        preRecordFencePtsUs = latest;
        logger.info("Pre-record fenced at ACC ON (pts=" + latest + ")");
    }

    /** Surveillance re-armed: its events keep their full pre-roll. */
    public void clearPreRecordFence() {
        preRecordFencePtsUs = Long.MIN_VALUE;
    }

    private long takePreRecordFence() {
        long fence = preRecordFencePtsUs;
        if (fence == Long.MIN_VALUE) return Long.MIN_VALUE;
        preRecordFencePtsUs = Long.MIN_VALUE;
        long age = android.os.SystemClock.elapsedRealtime() - preRecordFenceSetAtElapsedMs;
        return age >= 0 && age <= PRE_RECORD_FENCE_TTL_MS ? fence : Long.MIN_VALUE;
    }

    /** Binds the panoramic lane's capture-time floor for subsequent recording starts. */
    public void setRecorderLaneHistoryFloor(java.util.function.LongSupplier floor) {
        recorderLaneHistoryFloor = floor;
    }

    // forceSegmentRotation takes startStopLock, which a stop or trigger can hold; never block the ingest thread on it.
    private void requestAudioUpgradeRotation(long generation) {
        Thread rotate = new Thread(() -> {
            try {
                synchronized (startStopLock) {
                    if (recordingGeneration != generation || !isWritingToFile || audioTrackIndex >= 0) return;
                    logger.info("Cabin audio is live but this segment has no audio track — rotating once");
                    forceSegmentRotation();
                }
            } catch (Throwable t) {
                logger.warn("Audio upgrade rotation failed: " + t.getMessage());
            }
        }, "AudioUpgradeRotate");
        rotate.setDaemon(true);
        rotate.start();
    }

    /**
     * Force-rotate the active segment NOW, wrapping the current .mp4 and
     * starting a new one. Used by the API endpoint when audioEnabled flips
     * on so the user's next clip actually has audio (rather than waiting
     * up to the natural 2-minute rotation tick for the new segment to pick
     * up the audio track).
     *
     * <p>No-op if no recording is in flight. Holds {@link #startStopLock}
     * to serialize against start/stop entry points. The inner
     * {@link #rotateSegment()} is a non-blocking ARM (writer-owned
     * rotation): the actual swap executes on the disk writer when the
     * splice frame's ROTATE ticket reaches the queue head, so this method
     * returns before the new segment exists.
     */
    public void forceSegmentRotation() {
        synchronized (startStopLock) {
            if (!isWritingToFile) {
                return;
            }
            // segmentBasePath is set by triggerEventRecording. If null,
            // rotateSegment would NPE; defensive check matches the
            // structure of stopEventRecording's outer-volatile / inner-lock
            // pattern.
            if (segmentBasePath == null) {
                logger.warn("forceSegmentRotation skipped — no segmentBasePath (recording mid-init)");
                return;
            }
            // Debounce against the natural-rotation path (a force landing
            // right after a natural rotation would produce an empty/near-
            // empty middle segment).
            //
            // Plain volatile read — deliberately NO muxerLock here. This
            // thread holds startStopLock; the disk writer can hold muxerLock
            // across a blocking writeSampleData on wedged storage, so taking
            // muxerLock just to read a volatile would park the HTTP thread
            // (and everything queued behind startStopLock — including stop
            // paths) for the duration of the stall.
            final long sinceLastRotate = (segmentStartTime > 0)
                    ? (System.currentTimeMillis() - segmentStartTime)
                    : Long.MAX_VALUE;
            if (sinceLastRotate < ROTATE_DEBOUNCE_MS) {
                logger.info("forceSegmentRotation debounced — last rotation "
                        + sinceLastRotate + "ms ago (< " + ROTATE_DEBOUNCE_MS
                        + "ms window); skipping to avoid empty middle segment");
                return;
            }
            logger.info("forceSegmentRotation: wrapping current segment so the next one carries audio");
            // Rotation is asynchronous (writer-owned): raise the verification
            // flag BEFORE arming, so the DISK WRITER runs the "did the new
            // segment actually get its audio track" check against POST-swap
            // state and schedules the 1.5s follow-up rotation if not (see
            // scheduleForceAudioFollowUp). If the CAS inside rotateSegment
            // loses to an in-flight natural arm, that rotation's swap runs
            // the verification instead — same outcome. The old synchronous
            // check here read the OUTGOING segment's audioTrackIndex and
            // missed a failed addTrack on the new muxer entirely.
            pendingForceAudioVerify = true;
            rotateSegment();
        }
    }

    /**
     * Rotates now so the next segment opens in {@code toDir}, but only while this recording's
     * segments are in {@code fromDir} and no rotation is in flight. If that segment can't be
     * opened, the current segment keeps going in the old folder. Null when nothing was armed.
     */
    public SegmentMove moveSegments(File fromDir, File toDir) {
        if (fromDir == null || toDir == null) return null;
        synchronized (startStopLock) {
            String base = segmentBasePath;
            if (!isWritingToFile || base == null || rotationInFlight.get()
                    || !fromDir.getAbsolutePath().equals(new File(base).getParent())) {
                return null;
            }
            final long sinceLastRotate = (segmentStartTime > 0)
                    ? (System.currentTimeMillis() - segmentStartTime)
                    : Long.MAX_VALUE;
            if (sinceLastRotate < ROTATE_DEBOUNCE_MS) return null;
            SegmentMove move = new SegmentMove(toDir.getAbsolutePath(), recordingGeneration);
            SegmentMove previous = pendingSegmentMove.getAndSet(move);
            if (previous != null) previous.finish(SegmentMove.NOT_TAKEN);
            // The writer-abort branch clears isWritingToFile before it drops: one side sees the other.
            if (!isWritingToFile) {
                move.cancel();
                return null;
            }
            logger.info("Moving the next segment from " + fromDir.getAbsolutePath()
                    + " to " + toDir.getAbsolutePath());
            rotateSegment();
            return move;
        }
    }

    /** The pending move if it belongs to this ticket's recording; a stale ticket never takes it. */
    private SegmentMove takeSegmentMove(MuxerPacket ticket) {
        SegmentMove move = pendingSegmentMove.get();
        if (move == null || segmentBasePath == null || move.generation != ticket.rotateGeneration
                || !pendingSegmentMove.compareAndSet(move, null)) {
            return null;
        }
        takenSegmentMove = move;
        return move;
    }

    /** Ends any untaken move request (the recording is starting or closing). */
    private void dropPendingSegmentMove() {
        SegmentMove move = pendingSegmentMove.getAndSet(null);
        if (move != null) move.finish(SegmentMove.NOT_TAKEN);
    }

    /**
     * One-shot listener invoked the first time the encoder publishes its
     * output format (SPS/PPS available). Set by GpuSurveillancePipeline so
     * deferred recordings can start as soon as the format is ready, without
     * waiting for the camera-probe callback that doesn't fire when probe
     * is disabled (validated camera config path on cold start).
     */
    public interface FormatAvailableListener {
        void onFormatAvailable();
    }

    private volatile FormatAvailableListener formatAvailableListener = null;

    /**
     * Listener fired when {@link #rotateSegment()} finalises an old segment
     * before opening a new one. Lets the surveillance engine flush hero
     * thumbnails + JSON sidecar against the segment's actual filename
     * (otherwise long events split across multiple .mp4 files would attach
     * all metadata to the FIRST segment, leaving subsequent segments as
     * unbadged plain MP4s in the recordings list).
     *
     * Fired AFTER the old segment is renamed from .tmp to its final .mp4
     * name. Safe to read the file from inside {@code onSegmentClosed}.
     * Fires on the encoder drainer thread; consumers should not block.
     */
    public interface SegmentListener {
        /**
         * @param closedSegment   the .mp4 file just renamed from .tmp,
         *                        or {@code null} if the rotation produced
         *                        no playable file (broken segment quarantined).
         * @param newSegment      the new .mp4 path (still pre-finalize, pending
         *                        bytes), so the engine knows what filename the
         *                        next stop / next rotation will land on.
         */
        void onSegmentClosed(java.io.File closedSegment, java.io.File newSegment);
    }

    private volatile SegmentListener segmentListener = null;

    public void setSegmentListener(SegmentListener listener) {
        this.segmentListener = listener;
    }

    public void setFormatAvailableListener(FormatAvailableListener listener) {
        this.formatAvailableListener = listener;
        // If format is already available when the listener is registered,
        // fire immediately so callers don't miss the edge.
        if (listener != null && savedFormat != null) {
            try { listener.onFormatAvailable(); }
            catch (Exception e) { logger.warn("FormatAvailableListener error: " + e.getMessage()); }
            this.formatAvailableListener = null;
        }
    }
    
    /**
     * Waits for the encoder format to become available.
     * 
     * @param timeoutMs Maximum time to wait in milliseconds
     * @return true if format became available, false if timeout
     */
    public boolean waitForFormat(long timeoutMs) {
        long startTime = android.os.SystemClock.elapsedRealtime();
        while (savedFormat == null) {
            if (android.os.SystemClock.elapsedRealtime() - startTime > timeoutMs) {
                return false;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                // Preserve interrupt status so outer callers (lifecycle
                // executor, stop coordinators) observe the cancellation
                // signal instead of seeing only a `false` return.
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }
    
    /**
     * Removes the streaming callback.
     *
     * <p>Every registered sink is told it is being retired
     * ({@link StreamCallback#onStreamRetired()}) BEFORE the set is cleared,
     * so a /ws viewer can re-attach to the replacement encoder instead of
     * freezing until its 60 s idle exit. The notice runs under
     * {@code streamCallbackLock} on the disabling thread; sinks must not
     * block in it.
     */
    public void clearStreamCallback() {
        int retired;
        synchronized (streamCallbackLock) {
            retired = StreamCallbackRetirement.notifyRetired(streamCallbacks);
            streamCallbacks.clear();
        }
        logger.info("Stream callback cleared (" + retired + " sink(s) notified of retirement)");
    }
    
    /**
     * Gets the input surface for GPU rendering.
     * 
     * @return Surface that GPU should render to
     */
    public Surface getInputSurface() {
        return inputSurface;
    }

    /** Selects YUV buffer input (CPU recording engine); applies at the next init(). */
    public void setCpuInput(boolean enabled) {
        cpuInput = enabled;
    }

    // Recorder-side geometry for the playback lens tag; null = never tag.
    private volatile java.util.function.Supplier<org.json.JSONObject> lensTagSupplier;

    public void setLensTagSupplier(java.util.function.Supplier<org.json.JSONObject> supplier) {
        lensTagSupplier = supplier;
    }

    // Recorder-side grid geometry: arg = segment start wall ms (MIN_VALUE: frames proven grid); null = no tag.
    private volatile java.util.function.LongFunction<org.json.JSONObject> gridTagSupplier;

    public void setGridTagSupplier(java.util.function.LongFunction<org.json.JSONObject> supplier) {
        gridTagSupplier = supplier;
    }

    // Whether the recorder is drawing the dashcam composition; null = unknown (writers use the setting).
    private volatile java.util.function.BooleanSupplier dashcamTagSupplier;

    public void setDashcamTagSupplier(java.util.function.BooleanSupplier supplier) {
        dashcamTagSupplier = supplier;
    }

    // Lens state of a queued CPU frame. STRIP: raw, with the overlay band burned opaque.
    static final int LENS_OTHER = 0;
    static final int LENS_RAW = 1;
    static final int LENS_STRIP = 2;
    // Lens state of queued CPU frames by source PTS, transitions only (lensFlipLock).
    // Frames older than every entry use lensBaseState; surface (GPU) frames are never raw.
    private static final int LENS_FLIPS_MAX = 16;
    private final Object lensFlipLock = new Object();
    private final long[] lensFlipPtsUs = new long[LENS_FLIPS_MAX];
    private final int[] lensFlipState = new int[LENS_FLIPS_MAX];
    private int lensFlipCount;
    private int lensBaseState;
    // Live segment's video frames by lens state (muxerLock); strip frames are also raw frames.
    private int segLensRawFrames;
    private int segLensOtherFrames;
    private int segLensStripFrames;
    // PTS of a lens state change still waiting for its segment cut; MIN_VALUE = none.
    private final java.util.concurrent.atomic.AtomicLong lensCutPendingPts =
        new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);

    private void resetLensFlips() {
        synchronized (lensFlipLock) {
            lensFlipCount = 0;
            lensBaseState = LENS_OTHER;
        }
    }

    private boolean lensFlipped(int state) {
        synchronized (lensFlipLock) {
            return lensFlipCount > 0 && lensFlipState[lensFlipCount - 1] != state;
        }
    }

    private void noteLensFrame(long ptsUs, int state) {
        synchronized (lensFlipLock) {
            int n = lensFlipCount;
            if (n > 0 && lensFlipState[n - 1] == state) return;
            if (n == LENS_FLIPS_MAX) {
                lensBaseState = lensFlipState[0];
                System.arraycopy(lensFlipPtsUs, 1, lensFlipPtsUs, 0, n - 1);
                System.arraycopy(lensFlipState, 1, lensFlipState, 0, n - 1);
                n--;
            }
            lensFlipPtsUs[n] = ptsUs;
            lensFlipState[n] = state;
            lensFlipCount = n + 1;
        }
    }

    private int lensStateAt(long ptsUs) {
        synchronized (lensFlipLock) {
            for (int i = lensFlipCount - 1; i >= 0; i--) {
                if (lensFlipPtsUs[i] <= ptsUs) return lensFlipState[i];
            }
            return lensBaseState;
        }
    }

    /** CPU input thread, every frame while a cut is pending; non-blocking arm like the drainer's. */
    private void rotateForLensChange(int state) {
        long pending = lensCutPendingPts.get();
        if (pending == Long.MIN_VALUE) return;
        if (!isWritingToFile || segmentBasePath == null) {
            lensCutPendingPts.compareAndSet(pending, Long.MIN_VALUE);
            return;
        }
        if (rotationInFlight.get()) return;
        long since = segmentStartTime > 0 ? System.currentTimeMillis() - segmentStartTime : Long.MAX_VALUE;
        if (since < ROTATE_DEBOUNCE_MS) return;
        logger.info("Lens correction " + (state == LENS_OTHER ? "off"
                : state == LENS_STRIP ? "on with telemetry strip" : "on") + " — starting a new segment");
        rotateSegment();
    }

    /**
     * Majority of the segment's frames decides; minority frames only occur at a state edge.
     * The recorder's tag carries the strip height, kept only for strip clips.
     */
    private void rememberLensTag(String finalPath, boolean raw, boolean strip, long segStartWallMs) {
        if (finalPath == null) return;
        org.json.JSONObject tag = null;
        java.util.function.Supplier<org.json.JSONObject> s = lensTagSupplier;
        if (raw && s != null) {
            try { tag = s.get(); } catch (Throwable ignored) {}
        }
        if (tag != null && !strip) tag.remove(LensTag.STRIP);
        LensTag.remember(new File(finalPath), tag);
        // Raw frames are grid frames; otherwise the grid must predate the clip (pre-roll margin).
        org.json.JSONObject grid = null;
        java.util.function.LongFunction<org.json.JSONObject> g = gridTagSupplier;
        if (g != null && (!raw || tag != null)) {
            long since = raw ? Long.MIN_VALUE
                    : segStartWallMs > 0 ? segStartWallMs - LensTag.GRID_PRE_ROLL_MS : 0L;
            try { grid = g.apply(since); } catch (Throwable ignored) {}
            if (grid != null) LensTag.finishGrid(grid, tag);
        }
        LensTag.rememberGrid(new File(finalPath), grid);
        Boolean dashcam = null;
        java.util.function.BooleanSupplier d = dashcamTagSupplier;
        if (d != null) {
            try { dashcam = d.getAsBoolean(); } catch (Throwable ignored) {}
        }
        LensTag.rememberDashcam(new File(finalPath), dashcam);
    }

    /** True when this encoder takes YUV buffers instead of an input surface. */
    public boolean isCpuInput() {
        return cpuInput;
    }

    /** Fills one codec input image; returns false to drop the frame. */
    public interface CpuFrameWriter {
        boolean write(android.media.Image input);

        /** After a successful write: whether the frame carries the opaque overlay strip. */
        default boolean stripDrawn() {
            return false;
        }
    }

    public static final int CPU_FRAME_QUEUED = 0;
    public static final int CPU_FRAME_NO_BUFFER = 1;
    public static final int CPU_FRAME_BUSY = 2;
    public static final int CPU_FRAME_WRITE_FAILED = 3;
    public static final int CPU_FRAME_CODEC_ERROR = 4;
    /** ImageWriter input failed: re-init this encoder, which then takes buffer input. */
    public static final int CPU_FRAME_INPUT_FALLBACK = 5;

    /**
     * Queues one CPU-built frame. Never waits: no free input buffer, a
     * concurrent stop/release, or a closed codec drops the frame.
     * {@code rawLens}: raw grid tiles for a player to dewarp (overlay only as the opaque strip).
     */
    public int queueCpuFrame(CpuFrameWriter writer, long ptsUs, boolean rawLens) {
        return queueCpuFrame(writer, ptsUs, rawLens, null);
    }

    int queueCpuFrame(CpuFrameWriter writer, long ptsUs, boolean rawLens,
                      java.util.function.BooleanSupplier currentLane) {
        if (!cpuInputOpen || !cpuInputLock.tryLock()) return CPU_FRAME_BUSY;
        try {
            // Recovery may reuse this encoder. Bind both handles before validating the lane.
            MediaCodec codec = encoder;
            ImageWriter iw = imageWriter;
            if (currentLane != null && !currentLane.getAsBoolean()) return CPU_FRAME_BUSY;
            if (!cpuInputOpen || codec == null) return CPU_FRAME_BUSY;
            if (iw != null) return queueWriterFrame(iw, writer, ptsUs, rawLens);
            int index = codec.dequeueInputBuffer(0);
            if (index < 0) return CPU_FRAME_NO_BUFFER;
            ByteBuffer buffer = codec.getInputBuffer(index);
            int size = buffer != null ? buffer.capacity() : 0;
            android.media.Image image = size > 0 ? codec.getInputImage(index) : null;
            boolean written;
            try {
                written = image != null && writer.write(image);
            } catch (RuntimeException e) {
                logger.warn("CPU frame write failed: " + e);
                written = false;
            }
            // A slot left unqueued is handed back by stop()/release().
            if (!written) return CPU_FRAME_WRITE_FAILED;
            noteQueuedLens(writer, ptsUs, rawLens);
            codec.queueInputBuffer(index, 0, size, ptsUs, 0);
            return CPU_FRAME_QUEUED;
        } catch (IllegalStateException | IllegalArgumentException e) {
            return CPU_FRAME_CODEC_ERROR;
        } finally {
            cpuInputLock.unlock();
        }
    }

    private void noteQueuedLens(CpuFrameWriter writer, long ptsUs, boolean rawLens) {
        int lens = !rawLens ? LENS_OTHER : writer.stripDrawn() ? LENS_STRIP : LENS_RAW;
        // Arm before queueing so the splice IDR lands on this frame; retried until a cut lands.
        if (lensFlipped(lens)) lensCutPendingPts.set(ptsUs);
        rotateForLensChange(lens);
        noteLensFrame(ptsUs, lens);
    }

    /**
     * ImageWriter input. Dequeues only while fewer than WRITER_IMAGES images are with the
     * encoder (dequeueInputImage would block otherwise), so the frame is dropped instead.
     */
    private int queueWriterFrame(ImageWriter iw, CpuFrameWriter writer, long ptsUs, boolean rawLens) {
        if (writerFailed) return CPU_FRAME_INPUT_FALLBACK;
        if (writerInFlight.get() >= WRITER_IMAGES) {
            // Without a drainer the encoder legitimately keeps every image (camera reopen).
            long now = System.nanoTime();
            if (!drainerRunning || writerFullSinceNs == 0) {
                writerFullSinceNs = now;
            } else if (now - writerFullSinceNs > WRITER_STALL_NS) {
                failWriterInput("no input image returned for 3 s");
            }
            return CPU_FRAME_NO_BUFFER;
        }
        writerFullSinceNs = 0;
        android.media.Image image = null;
        try {
            image = iw.dequeueInputImage();
            writerInFlight.incrementAndGet();
            if (writerFaultRequested()) throw new IllegalStateException("forced by " + WRITER_FAIL_PROPERTY);
            if (!writerPlanesLogged) {
                writerPlanesLogged = true;
                android.media.Image.Plane[] p = image.getPlanes();
                logger.info("ImageWriter image " + image.getWidth() + "x" + image.getHeight()
                        + " format=0x" + Integer.toHexString(image.getFormat())
                        + " Y row=" + p[0].getRowStride() + " cap=" + p[0].getBuffer().capacity()
                        + " UV row=" + p[1].getRowStride() + " pix=" + p[1].getPixelStride());
            }
            boolean written;
            try {
                written = writer.write(image);
            } catch (RuntimeException e) {
                logger.warn("CPU frame write failed: " + e);
                written = false;
            }
            if (!written) {
                android.media.Image unqueued = image;
                image = null;
                unqueued.close();  // back to the writer without being queued
                writerInFlight.decrementAndGet();
                return CPU_FRAME_WRITE_FAILED;
            }
            noteQueuedLens(writer, ptsUs, rawLens);
            image.setTimestamp(ptsUs * 1000L);
            iw.queueInputImage(image);
            image = null;  // the encoder holds it until the release callback
            return CPU_FRAME_QUEUED;
        } catch (RuntimeException e) {
            // ImageWriter's native side throws plain RuntimeException for most errors.
            if (image != null) {
                try { image.close(); } catch (RuntimeException ignored) {}
                writerInFlight.decrementAndGet();
            }
            failWriterInput("ImageWriter: " + e);
            return CPU_FRAME_INPUT_FALLBACK;
        }
    }

    /** Whether {@link #WRITER_FAIL_PROPERTY} is "1"; read at most every 5 s. */
    private boolean writerFaultRequested() {
        long now = System.nanoTime();
        if (writerFaultCheckNs != 0 && now - writerFaultCheckNs < 5_000_000_000L) return false;
        writerFaultCheckNs = now;
        try {
            return "1".equals(Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class, String.class)
                    .invoke(null, WRITER_FAIL_PROPERTY, ""));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Stops using ImageWriter input for this process; the next init() takes buffer input.
     * Returns false when this encoder is not on ImageWriter input.
     */
    public boolean failWriterInput(String why) {
        boolean failed = writerFailed;
        if (!markWriterInputFailed(why)) return false;
        if (!failed) logger.warn("ImageWriter input failed (" + why + ") — falling back to buffer input");
        return true;
    }

    // The recorder commits a write rejection with its lane check and logs after unlocking.
    boolean markWriterInputFailed(String why) {
        if (!writerSession) return false;
        if (!writerFailed) {
            writerFailed = true;
            writerInputBlock = why;
        }
        return true;
    }

    @android.annotation.TargetApi(29)
    private void openImageWriter() {
        writerInFlight = new java.util.concurrent.atomic.AtomicInteger();
        writerFullSinceNs = 0;
        writerPlanesLogged = false;
        writerReleaseThread = new android.os.HandlerThread("CpuWriterRelease");
        writerReleaseThread.start();
        imageWriter = ImageWriter.newInstance(writerSurface, WRITER_IMAGES, ImageFormat.YUV_420_888);
        final java.util.concurrent.atomic.AtomicInteger inFlight = writerInFlight;
        imageWriter.setOnImageReleasedListener(w -> inFlight.decrementAndGet(),
                new android.os.Handler(writerReleaseThread.getLooper()));
        vuiRewriter = HevcVuiRewriter.bt601Limited();
        writerSession = true;
        logger.info("CPU recording engine: ImageWriter input (" + WRITER_IMAGES + " images)");
    }

    private void releaseWriterInput() {
        writerSession = false;
        ImageWriter iw = imageWriter;
        imageWriter = null;
        if (iw != null) {
            try { iw.close(); } catch (Throwable ignored) {}
        }
        android.os.HandlerThread t = writerReleaseThread;
        writerReleaseThread = null;
        if (t != null) t.quitSafely();
        Surface s = writerSurface;
        writerSurface = null;
        if (s != null) {
            try { s.release(); } catch (Throwable ignored) {}
        }
    }

    /** Frees a half-built ImageWriter session so init() can retry with buffer input. */
    private WriterInputRejectedException rejectWriterInput(Exception cause) {
        releaseWriterInput();
        if (inputSurface != null) {
            try { inputSurface.release(); } catch (Throwable ignored) {}
            inputSurface = null;
        }
        if (encoder != null) {
            try { encoder.release(); } catch (Throwable ignored) {}
            encoder = null;
        }
        return new WriterInputRejectedException(cause);
    }

    /**
     * Gives an ImageWriter session's output format the tags of buffer input: csd-0's SPS
     * and the track colour keys (the MP4 colr box). False, with the fallback started, when
     * the SPS cannot be retagged; the format must then not be used.
     */
    private boolean retagWriterFormat(MediaFormat format) {
        ByteBuffer csd = format.getByteBuffer("csd-0");
        byte[] fixed = null;
        if (csd != null) {
            byte[] data = new byte[csd.remaining()];
            csd.duplicate().get(data);
            fixed = vuiRewriter.rewriteAnnexB(data, data.length);
            if (!vuiRewriter.sawSps()) fixed = null;  // no HEVC SPS to retag: never pass it as done
            if (fixed != null && fixed != data) {
                ByteBuffer copy = ByteBuffer.allocateDirect(fixed.length);
                copy.put(fixed).flip();
                format.setByteBuffer("csd-0", copy);
            }
        }
        if (fixed == null) {
            failWriterInput(csd == null ? "no csd-0" : "unexpected SPS in csd-0");
            return false;
        }
        format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_PAL);
        format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
        format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
        return true;
    }

    /**
     * Keyframe of an ImageWriter session with its in-band SPS retagged: the codec buffer
     * itself, or a copy in retagBuffer with {@code info} pointed at it. Null drops the frame.
     */
    private ByteBuffer retagWriterKeyFrame(ByteBuffer src, MediaCodec.BufferInfo info) {
        int len = info.size;
        // Only the bytes before the first slice are copied and rewritten; the slices follow as is.
        int window = Math.min(len, RETAG_WINDOW);
        if (retagScratch == null || retagScratch.length < window) retagScratch = new byte[window];
        ByteBuffer view = src.duplicate();
        view.limit(info.offset + len).position(info.offset);
        view.get(retagScratch, 0, window);
        int prefix = HevcVuiRewriter.firstSliceOffset(retagScratch, window);
        if (prefix < 0) {  // no slice header within the window: rewrite the whole access unit
            if (retagScratch.length < len) retagScratch = java.util.Arrays.copyOf(retagScratch, len);
            view.get(retagScratch, window, len - window);
            prefix = len;
        }
        byte[] out = vuiRewriter.rewriteAnnexB(retagScratch, prefix);
        if (out == null) {
            failWriterInput("unexpected in-band SPS");
            return null;
        }
        if (out == retagScratch) return src;
        int size = out.length + len - prefix;
        if (retagBuffer == null || retagBuffer.capacity() < size) {
            retagBuffer = ByteBuffer.allocateDirect(size + 4096);
        }
        retagBuffer.clear();
        retagBuffer.put(out);
        view.limit(info.offset + len).position(info.offset + prefix);
        retagBuffer.put(view).flip();
        info.set(0, size, info.presentationTimeUs, info.flags);
        return retagBuffer;
    }

    /** The ImageWriter session could not be set up; init() retries with buffer input. */
    private static final class WriterInputRejectedException extends Exception {
        WriterInputRejectedException(Exception cause) {
            super(String.valueOf(cause.getMessage()), cause);
        }
    }

    private void closeCpuInput() {
        cpuInputOpen = false;
        long deadline = System.nanoTime() + 3_500_000_000L;
        boolean interrupted = false;
        try {
            // A join can restore an interrupt. Still allow the active copy its full deadline.
            while (!cpuInputLock.tryLock()) {
                try {
                    long left = deadline - System.nanoTime();
                    if (left > 0 && cpuInputLock.tryLock(left, java.util.concurrent.TimeUnit.NANOSECONDS)) break;
                    if (cpuInput) logger.warn("CPU input fence timed out; releasing anyway");
                    return;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            cpuInputLock.unlock();
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static boolean acceptsFlexibleYuv(MediaCodec codec, String mime) {
        try {
            int[] formats = codec.getCodecInfo().getCapabilitiesForType(mime).colorFormats;
            for (int f : formats) {
                if (f == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** configure() rejected flexible YUV input; init() retries with an input surface. */
    private static final class CpuInputRejectedException extends Exception {
        CpuInputRejectedException(Exception cause) {
            super(String.valueOf(cause.getMessage()), cause);
        }
    }
    
    /**
     * Triggers event recording with pre-record buffer flush.
     * 
     * SOTA: Non-blocking implementation. Pre-record packets are queued
     * and written by drainEncoder() on the GL thread, eliminating the
     * blocking I/O that caused video stutter on motion detection.
     * 
     * @param outputPath Path for the output MP4 file
     * @param postRecordDurationMs Post-record duration in milliseconds
     * @return true if started successfully, false otherwise
     */
    public boolean triggerEventRecording(String outputPath, long postRecordDurationMs) {
        return triggerEventRecording(outputPath, postRecordDurationMs,
                VideoUploadPolicy.AUTOMATIC);
    }

    /**
     * Trigger event recording with an explicit Telegram upload owner.
     * SURVEILLANCE_GATED clips are emitted later by SurveillanceEngineGpu.
     */
    public boolean triggerEventRecording(String outputPath, long postRecordDurationMs,
            VideoUploadPolicy uploadPolicy) {
        CameraLoadProbe.recordingStarting("recording");
        // Format barrier (LOCK-FREE): refuse to build a muxer until the encoder
        // has published its OUTPUT_FORMAT_CHANGED. Run BEFORE startStopLock
        // entry so a 2-s busy poll doesn't block concurrent stopEventRecording
        // / forceSegmentRotation / OemDashcamApiHandler lifecycle work. Worst
        // case: two concurrent callers both pass this check, then serialize on
        // startStopLock and the second observes isWritingToFile == true and
        // no-ops — same outcome as the pre-fix lock-only design.
        //
        // Without this barrier, a release build can race ahead (R8-inlined
        // isFormatAvailable + stripped logger.info on the success path) and
        // construct a MediaMuxer with no addTrack call. The deferred fallback
        // in drainEncoderInternal occasionally rescues it, but if a stop
        // arrives first (segment rotation, ACC bounce, lifecycle teardown)
        // the muxer closes with trackIndex=-1 and zero samples — a ~168 KB
        // file with no mvhd duration that players extrapolate as multi-minute
        // garbage.
        // TERMINAL latch (audit follow-up): a worker (codec drainer / disk
        // writer) failed its verified stop and this instance is unrecoverable —
        // a trip-safe restart is in flight. Building a new muxer here would
        // overwrite the un-stopped old one and report "recording" with no
        // healthy workers behind it (frames pile up, GL backpressures, and the
        // caller believes the event was captured).
        if (teardownWedged) {
            logger.error("triggerEventRecording REFUSED — encoder teardown wedged "
                + "(terminal); awaiting trip-safe process restart");
            return false;
        }
        if (isAwaitingFreshFrame()) {
            logger.info("Recording start deferred — camera reopened, no new frame yet");
            return false;
        }
        if (savedFormat == null) {
            if (!waitForFormat(2000) || savedFormat == null) {
                logger.error("triggerEventRecording: encoder hasn't published format "
                    + "after 2s wait — refusing to build empty muxer (would produce "
                    + "0-track .mp4 with corrupted duration)");
                return false;
            }
        }

        // Hold startStopLock across the entire start path so two concurrent
        // callers can't both observe isWritingToFile == false and race ahead
        // to build two muxers. The work inside is dominated by a few mkdirs
        // and a MediaMuxer ctor (sub-100ms typically), so blocking another
        // start request for that long is acceptable — the alternative is the
        // duplicate-files-on-disk bug.
        synchronized (startStopLock) {
            // RE-CHECK the terminal latch under the lock (audit follow-up): the
            // unlocked check above is a fast-path only. A camera-close teardown
            // can wedge and set the latch between that check and this lock
            // acquisition — and stopDrainerForCameraClose now serializes on this
            // same lock, so once we hold it the latch is stable for the whole
            // muxer build.
            if (teardownWedged) {
                logger.error("triggerEventRecording REFUSED (locked re-check) — "
                    + "encoder teardown wedged (terminal)");
                return false;
            }
            // WRITER-ABORT RECLAIM + RECOVERY (pre-existing gap). A disk-
            // writer abort leaves the failed recording's muxer/fd DANGLING:
            // the drainer's abort branch only flips flags, the owner's stop
            // then short-circuits on those cleared flags, and the async
            // abort listener's quarantine no-ops the same way when the
            // drainer got there first. Nothing else creates a disk writer
            // outside startDrainerThread, so without this block every later
            // trigger would either record with NO disk consumer (zero bytes
            // reach the muxer, and Proximity Guard has no wedge watchdog to
            // notice) or silently overwrite the dangling muxer reference —
            // leaking the native handle and leaving the half-written
            // .mp4.tmp until the orphan sweep.
            //
            // ORDER MATTERS — reclaim BEFORE the already-recording check
            // below: if the abort latched while isWritingToFile is still
            // true (the drainer hasn't ticked), that recording is doomed —
            // close it properly NOW (closeEventRecording quarantines via
            // writerAbortedCorrupt and its tail restarts the workers).
            // Restarting the writer first and then bouncing off "already in
            // progress" would resume a fresh writer against the dead fd,
            // with the reset abort latch disarming the drainer branch that
            // would have stopped it.
            if (writerAbortedCorrupt) {
                if (isWritingToFile) {
                    logger.warn("Trigger found a writer-aborted recording still "
                        + "open — closing/quarantining it before starting the "
                        + "new one");
                    closeEventRecording();
                    if (teardownWedged) {
                        logger.error("triggerEventRecording REFUSED — reclaim "
                            + "close wedged (terminal)");
                        return false;
                    }
                } else {
                    // Flags already cleared by the drainer branch; only the
                    // dangling muxer/tmp remain. JOIN the dying writer FIRST:
                    // after latching the abort it still drains/recycles the
                    // queue before its loop exits, so it can be alive here
                    // for a beat — the restart below would race that
                    // isAlive() window and spuriously refuse (sticky guard),
                    // failing the trigger for a writer that is milliseconds
                    // from a clean exit. stopDiskWriterThread's verified
                    // join is instant on a dead thread and also guarantees
                    // writer quiescence before the quarantine touches the
                    // muxer. A genuine join failure latches teardownWedged —
                    // caught right after, refusing the trigger correctly.
                    synchronized (drainerLock) {
                        stopDiskWriterThread(WRITER_JOIN_MS);
                    }
                    if (teardownWedged) {
                        logger.error("triggerEventRecording REFUSED — dying "
                            + "disk writer failed its join (terminal)");
                        return false;
                    }
                    quarantineAbortedMuxer();
                }
            }
            // Verified running disk writer, restarting if the abort killed
            // it (the reclaim-close above usually already restarted the
            // workers via its tail). startDiskWriterThread resets the abort
            // latch for the fresh writer — which matters because this
            // trigger may target a NEW volume (the SD-watchdog's internal-
            // storage failover). If the PREVIOUS writer is wedged-alive, the
            // sticky guard refuses the replacement — refuse the trigger
            // rather than record into a void. drainerLock matches
            // startDiskWriterThread's existing callers (startStopLock →
            // drainerLock is the established order via closeEventRecording).
            if (!diskWriterRunning) {
                synchronized (drainerLock) {
                    if (!diskWriterRunning) {
                        logger.warn("Trigger found disk writer not running "
                            + "(prior abort) — restarting it");
                        startDiskWriterThread();
                    }
                }
                if (!diskWriterRunning) {
                    logger.error("triggerEventRecording REFUSED — disk writer "
                        + "could not be restarted (previous writer wedged); "
                        + "recording would have no disk consumer");
                    return false;
                }
            }
            if (isWritingToFile) {
                // Already recording — caller (proximity controller / sentry
                // engine) owns the actual stop schedule. We just no-op here;
                // the previous "extend the post-record timer" path wrote a
                // field nothing read.
                logger.info("Event already in progress — second trigger ignored (extend handled by caller)");
                return true;
            }

            // A manual replay may already own the ring's single range cursor.
            // Do not cancel it: the event muxer still starts immediately and
            // records live frames, while beginFlushRange below simply skips
            // event pre-roll if the replay has not released its pin yet.
            if (manualClipExportInProgress) {
                logger.warn("Manual replay owns pre-record cursor; event recording "
                        + "will start live and may omit its pre-trigger window");
            }

        // FLUSH_HISTORY locals (pre-record/slow-SD fix). Declared OUTSIDE the
        // try so the catch can close a cursor that was pinned but never handed
        // to the disk writer's queue. Both are nulled at handoff — after that,
        // the queued job owns the cursor and every queue drain closes it.
        H264ByteRingBuffer.Cursor historyCursor = null;
        java.util.List<AacCircularBuffer.Packet> stagedHistoryAudio = null;

        try {
            this.outputPath = outputPath;
            this.videoUploadPolicy = uploadPolicy != null
                    ? uploadPolicy : VideoUploadPolicy.AUTOMATIC;
            
            // Write to temp file during recording
            tempFile = new File(outputPath + ".tmp");
            
            // Ensure parent directory exists
            File parentDir = tempFile.getParentFile();
            if (parentDir != null && !RemovableStorageFs.exists(parentDir)) {
                boolean created = RemovableStorageFs.mkdirs(parentDir);
                if (!created && !RemovableStorageFs.exists(parentDir)) {
                    // Retry once after short delay (SD card may need time to be accessible)
                    try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                    created = RemovableStorageFs.mkdirs(parentDir);
                }
                if (created) {
                    logger.info("Created parent directory: " + parentDir.getAbsolutePath());
                    RemovableStorageFs.setReadable(parentDir, true, false);
                    RemovableStorageFs.setWritable(parentDir, true, false);
                    RemovableStorageFs.setExecutable(parentDir, true, false);
                } else if (!RemovableStorageFs.exists(parentDir)) {
                    logger.error("Failed to create parent directory: " + parentDir.getAbsolutePath());
                    return false;
                }
                // Directory exists (either created or already existed) - continue
            }
            
            // SOTA: clear any stale per-segment state from the previous
            // recording before the new muxer goes live. Without this, leftover
            // PTS/frame counters from a prior run would mislead the duration
            // computation in closeEventRecording.
            recordedFrames = 0;
            segLensRawFrames = 0;
            segLensOtherFrames = 0;
            segLensStripFrames = 0;
            lensCutPendingPts.set(Long.MIN_VALUE);
            firstFramePtsUs = -1;
            lastFramePtsUs = -1;
            writtenVideoSpanUs = -1L;
            actualPreRecordDurationMs = 0L;
            ptsOriginUs = -1;
            lastSourcePtsUs = -1;
            lastSourceDrainUs = -1;
            lastAudioPtsUs = -1L;
            awaitLiveMuxerKeyframe = false;
            // Seed the disk-write clock at segment open so the wedge ticker's
            // grace window is measured from "muxer just opened," not a stale
            // prior-session value — a fresh segment must never be judged a
            // disk-stall before its first sample lands.
            lastDiskWrittenMs = System.currentTimeMillis();
            writerAbortedCorrupt = false;
            outputVolumeRemoved = false;
            writerAbortedErrorMessage = null;
            // Reset per-recording audio failure counter. Without this, the
            // every-100 log threshold would be a lifetime-of-object counter
            // and field logs would confuse a chronic-bad-recording symptom
            // with a one-time burst inside a single event.
            audioWriteFailureCount.set(0);

            // Snapshot current GPS into volatile fields so the segment's
            // sidecar writer can include startLocation. Captured BEFORE the
            // muxer ctor so MediaMuxer.setLocation() can also use it.
            captureStartLocationSnapshot();

            // savedFormat is guaranteed non-null here by the lock-free
            // pre-barrier above. A concurrent stop between the barrier and
            // here can't null savedFormat (it's only ever assigned, never
            // cleared) — encoder release leaves the field pointing at the
            // last-published format, harmless to addTrack against. encoder
            // torn down during the wait is the real concern; check it.
            if (encoder == null) {
                logger.warn("triggerEventRecording: encoder torn down during format wait");
                if (tempFile != null && RemovableStorageFs.exists(tempFile)) RemovableStorageFs.delete(tempFile);
                tempFile = null;
                return false;
            }

            // Create muxer. Hold muxerLock so the disk writer never observes a
            // half-constructed muxer (e.g., started but trackIndex still -1).
            boolean muxerOk = false;
            boolean openEnospc = false;
            synchronized (muxerLock) {
                try {
                    muxer = RemovableStorageFs.newMuxer(new java.io.File(tempFile.getAbsolutePath()), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

                    // ISO 6709 location box in the moov atom. This is
                    // independent of the JSON place-name sidecar setting.
                    // Wrapped: a malformed (NaN/0) coordinate must not
                    // break the recording.
                    try {
                        String geoFlow = inferGeocodingFlow(outputPath);
                        if (com.overdrive.app.config.UnifiedConfigManager
                                    .isClipLocationMetadataEnabledForFlow(geoFlow)
                                && !Double.isNaN(startGeoLat) && !Double.isNaN(startGeoLng)) {
                            // MediaMuxer requires |lat| <= 90 and |lng| <= 180.
                            float lat = (float) Math.max(-90.0, Math.min(90.0, startGeoLat));
                            float lng = (float) Math.max(-180.0, Math.min(180.0, startGeoLng));
                            muxer.setLocation(lat, lng);
                        }
                    } catch (Throwable geoErr) {
                        logger.warn("MediaMuxer.setLocation failed: " + geoErr.getMessage());
                    }

                    // savedFormat is guaranteed non-null by the barrier above —
                    // unconditional addTrack + start(). Add audio track BEFORE
                    // muxer.start(); MediaMuxer rejects addTrack post-start.
                    // If audio is enabled but the app's CSD-0 hasn't arrived
                    // yet, fall through video-only; the muxer is fixed for
                    // the life of this segment. The next rotation picks up
                    // the audio track if the CSD has landed by then.
                    trackIndex = muxer.addTrack(savedFormat);
                    AudioConfig audioCfg = audioConfig;
                    audioTrackIndex = maybeAddAudioTrack(muxer, audioCfg);
                    muxer.start();
                    muxerStarted = true;
                    openJournalLocked(tempFile, savedFormat, audioTrackIndex >= 0 ? audioCfg : null);
                    logger.info("Muxer started with saved format (videoTrack="
                        + trackIndex + ", audioTrack=" + audioTrackIndex + ")");
                    muxerOk = true;
                } catch (Exception e) {
                    logger.error("MediaMuxer setup failed", e);
                    openEnospc = isEnospc(e);
                    if (muxer != null) {
                        try { muxer.release(); } catch (Exception ignored) {}
                        muxer = null;
                    }
                    muxerStarted = false;
                    trackIndex = -1;
                    audioTrackIndex = -1;
                }
            }
            if (!muxerOk) {
                if (openEnospc) noteFolderEnospc(tempFile);
                if (tempFile != null && RemovableStorageFs.exists(tempFile)) RemovableStorageFs.delete(tempFile);
                tempFile = null;
                return false;
            }

            java.util.function.LongSupplier laneFloor = recorderLaneHistoryFloor;
            long laneFloorPtsUs = laneFloor == null ? Long.MIN_VALUE : laneFloor.getAsLong();
            boolean videoPreRecordCursorAcquired = false;
            if (!manualClipExportInProgress
                    && savedFormat != null && preRecordBuffer != null) {
                // SOTA: streaming flush. beginFlush() takes a seqlock-validated
                // snapshot and pins the byte-arena read frontier. The drainer
                // thread iterates the cursor and writes packets directly into
                // muxerWriteQueue — no deep-copy, no per-packet allocateDirect
                // burst on the trigger thread.
                //
                // Pre-record duration is computed approximately from the first
                // and last packet's PTS (can't be exact because we'd have to
                // walk the cursor twice; close enough for log + timeline).
                int flushBytes = preRecordBuffer.peekFlushBytes();
                long latestPtsUs = preRecordBuffer.getLatestPtsUs();
                long requestedStartPtsUs = latestPtsUs == Long.MIN_VALUE
                        ? Long.MIN_VALUE
                        : latestPtsUs - Math.max(1, preRecordDurationSeconds) * 1_000_000L;
                long accFloorPtsUs = takePreRecordFence();
                long fencePtsUs = Math.max(accFloorPtsUs, laneFloorPtsUs);
                boolean fenced = fencePtsUs != Long.MIN_VALUE;
                boolean laneFence = fenced && fencePtsUs == laneFloorPtsUs;
                H264ByteRingBuffer.Cursor cursor = RecordingStartHistory.open(
                        preRecordBuffer, requestedStartPtsUs, latestPtsUs, fencePtsUs);
                if (cursor != null) {
                    videoPreRecordCursorAcquired = true;
                    double preRecordDuration = Math.max(0L,
                            cursor.getEndPtsUs() - cursor.getStartPtsUs()) / 1_000_000.0;
                    actualPreRecordDurationMs = (long) (preRecordDuration * 1000);
                    historyCursor = cursor;
                    logger.info(String.format(
                        "Pre-record flush armed: %d packets (%.1f sec, %.1f MB) — streaming via cursor",
                        cursor.remaining(), preRecordDuration, flushBytes / 1024.0 / 1024.0));
                    if (actualPreRecordDurationMs + PRE_RECORD_SHORTFALL_TOLERANCE_MS
                            < Math.max(1, preRecordDurationSeconds) * 1000L) {
                        long oldestPtsUs = preRecordBuffer.getOldestPtsUs();
                        double heldSec = oldestPtsUs == Long.MIN_VALUE ? 0.0
                                : Math.max(0L, latestPtsUs - oldestPtsUs) / 1_000_000.0;
                        String trimNote = laneFence && oldestPtsUs <= fencePtsUs
                                ? ", trimmed at recorder lane resume"
                                : fenced && !laneFence ? ", trimmed at ACC on" : "";
                        logger.warn(String.format(
                            "Pre-record shortfall: %.1f s of %d s requested — history held %.1f s "
                                + "(%d MB arena, encoding at %.1f Mbps%s)",
                            preRecordDuration, Math.max(1, preRecordDurationSeconds), heldSec,
                            preRecordBuffer.getBudgetBytes() / 1024 / 1024,
                            bitrate / 1_000_000.0, trimNote));
                    }
                } else if (laneFence) {
                    logger.info("Pre-record flush skipped — no keyframe after recorder lane suspension");
                } else if (fenced) {
                    logger.info("Pre-record flush skipped — no keyframe since ACC ON");
                } else {
                    logger.warn("Pre-record flush skipped — no keyframe in buffer");
                }
            }

            // Stage historical AAC, but do not queue it here. The disk writer
            // writes every selected video packet first so writeRebased seeds
            // the shared PTS origin before writeRebasedAudio sees old AAC. The
            // youngest AAC PTS anchors filtering without assuming clock parity
            // between the app and daemon processes.
            if (audioConfig != null && manualClipExportInProgress
                    && !videoPreRecordCursorAcquired) {
                // The accepted replay still needs the historical AAC packets.
                // Leave them in the non-destructive ring; this event starts
                // with live video and live audio instead.
                logger.info("Audio pre-record retained for active manual replay; "
                        + "event audio starts live");
            } else if (audioConfig != null) {
                java.util.List<AacCircularBuffer.Packet> audioPackets =
                    aacRing.drainAll();
                if (!videoPreRecordCursorAcquired && !audioPackets.isEmpty()) {
                    // Another consumer (notably a manual replay) may own the
                    // video ring. In that case the event starts from live
                    // video, so carrying old AAC into it would create an
                    // audio-only pre-roll and could delay the first picture.
                    logger.info("Audio pre-record flush skipped: no matching video cursor "
                        + "(" + audioPackets.size() + " ring packets discarded)");
                } else if (audioTrackIndex >= 0 && !audioPackets.isEmpty()) {
                    // Audio spans the video pre-roll, which starts at the keyframe before the
                    // requested window; the youngest packet (ring is FIFO) bounds it if clocks disagree.
                    long anchorPtsUs = audioPackets.get(audioPackets.size() - 1).ptsUs;
                    long minPtsUs = anchorPtsUs
                        - Math.max(1, preRecordDurationSeconds) * 1_000_000L;
                    if (historyCursor != null) {
                        long videoStartPtsUs = historyCursor.getStartPtsUs();
                        long videoSpanUs = Math.max(0L, historyCursor.getEndPtsUs() - videoStartPtsUs);
                        minPtsUs = Math.max(videoStartPtsUs,
                            anchorPtsUs - videoSpanUs - AUDIO_PRE_ROLL_CLOCK_SLACK_US);
                    }
                    java.util.List<AacCircularBuffer.Packet> filteredPackets =
                            new java.util.ArrayList<>(audioPackets.size());
                    int filtered = 0;
                    for (AacCircularBuffer.Packet ap : audioPackets) {
                        if (ap.ptsUs < minPtsUs) {
                            filtered++;
                            continue;
                        }
                        filteredPackets.add(ap);
                    }
                    stagedHistoryAudio = filteredPackets;
                    logger.info("Audio pre-record staged: " + filteredPackets.size()
                        + " packets, " + filtered + " filtered as out-of-window"
                        + " (window=" + preRecordDurationSeconds + "s, from="
                        + (anchorPtsUs - minPtsUs) / 1000 + "ms before anchor="
                        + anchorPtsUs + "us)");
                } else if (!audioPackets.isEmpty()) {
                    // Audio enabled but no muxer track — packets discarded.
                    // Next recording will pick up fresh audio from a clean
                    // ring (drainAll already emptied it).
                    logger.info("Audio pre-record flush skipped: no audio track on muxer "
                        + "(" + audioPackets.size() + " ring packets discarded)");
                }
            }

            // FLUSH_HISTORY (pre-record/slow-SD fix): hand the pinned video
            // cursor + staged AAC to the disk writer as ONE non-evictable
            // control job, enqueued at the queue HEAD while the recording
            // gates are still closed — so it is ordered ahead of every live
            // packet of this event. The WRITER thread streams the history
            // from the ring straight into the muxer via a reusable buffer;
            // the drainer never copies history packets, so a slow SD card
            // can no longer park the codec-drain loop behind the multi-
            // second history write (the GL-watchdog crash this fixes).
            // flushInProgress stays true until the writer completes the job;
            // it remains the manual-replay mutual-exclusion signal.
            boolean tlHistoryQueued = false;
            if (historyCursor != null) {
                MuxerPacket historyJob = new MuxerPacket();
                historyJob.historyCursor = historyCursor;
                historyJob.historyAudio = stagedHistoryAudio;
                flushInProgress = true;
                if (muxerWriteQueue.offerFirst(historyJob)) {
                    tlHistoryQueued = true;
                    // Queue owns the cursor from here (drains close it).
                    historyCursor = null;
                    stagedHistoryAudio = null;
                } else {
                    // Queue full at trigger time (cannot happen in practice:
                    // the previous close drained it). Degrade to live-only.
                    logger.warn("History job enqueue failed — queue full; "
                        + "recording starts live-only");
                    historyCursor.close();
                    historyCursor = null;
                    stagedHistoryAudio = null;
                    flushInProgress = false;
                }
            } else {
                flushInProgress = false;
            }
            startTimeNs = System.nanoTime();
            segmentStartTime = System.currentTimeMillis();
            try { com.overdrive.app.server.timeline.RecordingSpanHints.open(outputPath, null, segmentStartTime - (tlHistoryQueued ? actualPreRecordDurationMs : 0L)); } catch (Throwable ignored) { }
            segmentNumber = 0;
            segmentBasePath = outputPath.replaceAll("\\.mp4$", "");
            dropPendingSegmentMove();
            // Writer-owned rotation boundary reset: reclaim any leftover arm
            // from a previous recording and step BOTH epochs — a stale
            // ROTATE ticket (e.g. one a blocked writer dequeued during the
            // previous close) can never rotate this fresh recording, and a
            // straggler finalizer callback from the previous recording can
            // never mutate this one's engine state.
            rotationAwaitingSplice = false;
            pendingForceAudioVerify = false;
            audioUpgradeRotationRequested = false;
            rotationInFlight.set(false);
            recordingGeneration++;
            recordingSessionId++;
            synchronized (listenerEpochLock) {
                listenerGeneration++;
            }
            initialLiveLaneFloorPtsUs = laneFloorPtsUs;
            awaitLiveMuxerKeyframe = true;
            videoResyncPending = false;
            isWritingToFile = true;
            recording = true;

            // Post-record duration is enforced by the caller (sentry engine /
            // proximity controller / RecordingModeManager) — this encoder
            // does not own the stop schedule.

            // SPLICE IDR: force the encoder to emit a keyframe on the next LIVE
            // frame, so the first packet after the pre-record flush is a
            // self-contained IDR. The pre-record ring holds already-encoded
            // H.265 packets whose bitstream POC references pictures from the
            // PRE-TRIGGER clock domain; when live capture resumes at the splice,
            // those references are gone and the decoder throws "Could not find
            // ref with POC N / Error constructing frame RPS / First slice
            // missing", FREEZING the last pre-record frame until the encoder's
            // natural ~2s I-frame interval (observed: a ~0.68s stall at the
            // pre-record→live boundary). writeRebased's PTS re-anchor + nudge
            // fix the CONTAINER timeline but cannot repair the bitstream RPS —
            // only a fresh IDR at the resume point restarts the reference chain
            // cleanly. Same rationale as the segment-rotation requestSyncFrame()
            // (which the "triggerEventRecording forces no IDR" comment in
            // writeRebased flagged as the gap). Cost: one extra keyframe
            // (~tens of KB) per event — negligible vs. a visible freeze.
            requestSyncFrame();

            logger.info(String.format("Event recording started: %s (codec=%s, bitrate=%d Mbps, post-record=%dms)",
                tempFile.getName(),
                codecMimeType.equals(MediaFormat.MIMETYPE_VIDEO_HEVC) ? "H.265" : "H.264",
                bitrate / 1_000_000,
                postRecordDurationMs));
            return true;

        } catch (Exception e) {
            logger.error("Failed to trigger event recording", e);
            awaitLiveMuxerKeyframe = false;
            // Close a cursor that was pinned but never handed to the queue.
            // If the job WAS enqueued (historyCursor already null), the
            // writer processes it against the now-released muxer: every
            // write no-ops and the job's finally closes the cursor.
            if (historyCursor != null) {
                historyCursor.close();
                flushInProgress = false;
            }
            // Best-effort cleanup so a partial init doesn't leave a muxer alive
            // referencing a now-orphaned tmp file.
            synchronized (muxerLock) {
                if (muxer != null) {
                    try { muxer.release(); } catch (Exception ignored) {}
                    muxer = null;
                }
                SegmentJournal stale = takeJournalLocked();
                if (stale != null) stale.abandon();
                muxerStarted = false;
                trackIndex = -1;
                audioTrackIndex = -1;
            }
            if (tempFile != null && RemovableStorageFs.exists(tempFile)) RemovableStorageFs.delete(tempFile);
            tempFile = null;
            try { com.overdrive.app.server.timeline.RecordingSpanHints.close(outputPath); } catch (Throwable ignored) { }
            isWritingToFile = false;
            recording = false;
            return false;
        }
        } // end synchronized (startStopLock)
    }

    /**
     * Legacy method for compatibility - redirects to triggerEventRecording.
     */
    public boolean startRecording(String outputPath) {
        return triggerEventRecording(outputPath, 5000);  // Default 5 sec post-record
    }

    /**
     * Snapshot the current GPS fix into the {@code startGeo*} fields. Called
     * once per recording (and once per rotated segment via the rotation
     * path). Wrapped in a wide catch — GPS lookup must never break recording.
     *
     * <p>Skipped entirely when both place-name tagging and embedded clip
     * location metadata are disabled for the relevant flow (recording vs
     * surveillance — derived from the output filename prefix).
     * The unified config check is cheap (cached map lookup) so we read it
     * on every start, which means a mid-recording toggle takes effect at
     * the next rotation boundary without any explicit invalidation.
     */
    private void captureStartLocationSnapshot() {
        startGeoLat = Double.NaN;
        startGeoLng = Double.NaN;
        startGeoAccuracy = 0f;
        startGeoAgeMs = -1L;
        startGeoCapturedAtMs = 0L;
        try {
            String flow = inferGeocodingFlow(outputPath);
            if (!com.overdrive.app.config.UnifiedConfigManager
                        .isGeocodingEnabledForFlow(flow)
                    && !com.overdrive.app.config.UnifiedConfigManager
                        .isClipLocationMetadataEnabledForFlow(flow)) {
                return;
            }
            com.overdrive.app.monitor.GpsMonitor gps =
                com.overdrive.app.monitor.GpsMonitor.getInstance();
            if (!gps.hasLocation()) return;
            // FRESHNESS GATE — the single source of truth for "is this fix tag-worthy".
            // GpsMonitor.hasLocation() is true for ANY non-(0,0) fix, INCLUDING a
            // cache-loaded one from a previous drive/boot (loadedFromCache) and one
            // whose live updates have simply gone stale. Surveillance (event_*) fires
            // ACC-OFF / parked, exactly when the GPS sidecar is least likely to be
            // feeding fresh fixes — so without this gate a parked sentry clip would be
            // tagged with the last drive's destination (e.g. yesterday's home address).
            // Reject both vectors here at the SOURCE so hasStartGeo() is honest and every
            // downstream consumer (surveillance segments, continuous/rotated segments,
            // recording sidecars) inherits the guarantee — leaving the fields NaN means
            // the sidecar writer omits the geo block entirely (no wrong pin), and
            // EventTimelineCollector's own fallback re-poll then governs the cold-start case.
            // AGE against the MONOTONIC since-boot fix timestamp vs the daemon's own
            // elapsedRealtime() — NOT getLastUpdate() (= send-time, refreshed by the
            // sidecar's 4s keep-alive even when the fix is unchanged, so a parked
            // car's stale fix read age≈0 and tagged the last drive's destination).
            // Same device-wide monotonic clock on both sides → skew-immune, so the
            // device RTC being wrong at cold boot can't drop a fresh fix's tag.
            // Fallback when no monotonic basis (older sidecar / cache-loaded): age
            // send-time vs currentTimeMillis() = prior behavior, never worse.
            long nowMs = System.currentTimeMillis();
            long fixElapsed = gps.getFixElapsedMs();
            long nowElapsed = android.os.SystemClock.elapsedRealtime();
            long ageMs;
            // Future-dated fixElapsed = cross-boot/incomparable basis (prior-boot
            // last-known seed) → fall back to send-time aging, NOT clamp-to-fresh
            // (which would tag a stale fix). Same fix as GeoSnapshot.capture.
            if (fixElapsed > 0L && fixElapsed <= nowElapsed) {
                ageMs = nowElapsed - fixElapsed;
            } else {
                long lu = gps.getLastUpdate();
                ageMs = lu > 0 ? Math.max(0L, nowMs - lu) : -1L;
            }
            boolean fresh = !gps.isLoadedFromCache()
                    && ageMs >= 0L
                    && ageMs <= GEO_FIX_MAX_AGE_MS;
            if (!fresh) {
                // Leave startGeo* at the NaN sentinel set above → no tag.
                return;
            }
            startGeoLat = gps.getLatitude();
            startGeoLng = gps.getLongitude();
            startGeoAccuracy = gps.getAccuracy();
            startGeoAgeMs = ageMs;
            startGeoCapturedAtMs = nowMs;
        } catch (Throwable t) {
            // Reset defensively so a partial snapshot never lands in a sidecar.
            startGeoLat = Double.NaN;
            startGeoLng = Double.NaN;
            logger.warn("captureStartLocationSnapshot failed: " + t.getMessage());
        }
    }

    /**
     * Map a recording's output path to the geocoding config flow that
     * gates it.
     * <ul>
     *   <li>{@code event_*.mp4} (sentry / surveillance pipeline) →
     *       {@code "surveillance"}</li>
     *   <li>{@code cam_*.mp4}, {@code proximity_*.mp4} or anything else
     *       (dashcam, proximity guard, manual) → {@code "recording"}</li>
     * </ul>
     *
     * <p>Filename-based dispatch is deliberate: this class is mode-agnostic
     * and its callers (RecordingModeManager, GpuSurveillancePipeline,
     * SurveillanceEngineGpu) all encode the flow into the path they pass
     * us. Threading a separate enum would force every call site to be
     * touched; the prefix is already an authoritative classifier.
     */
    private static String inferGeocodingFlow(String outPath) {
        if (outPath == null) return "recording";
        String name = outPath;
        int slash = name.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < name.length()) name = name.substring(slash + 1);
        return name.startsWith("event_") ? "surveillance" : "recording";
    }

    // ---- Public geo accessors (used by SurveillanceEngineGpu when it
    //      writes the segment metadata sidecar). All return sentinel values
    //      / -1 / 0 when no fix was captured; the writer omits the geo block
    //      in that case rather than emitting (0,0). -----------------------

    public double getStartGeoLat() { return startGeoLat; }
    public double getStartGeoLng() { return startGeoLng; }
    public float  getStartGeoAccuracy() { return startGeoAccuracy; }
    public long   getStartGeoAgeMs() { return startGeoAgeMs; }
    public long   getStartGeoCapturedAtMs() { return startGeoCapturedAtMs; }
    public boolean hasStartGeo() {
        return !Double.isNaN(startGeoLat) && !Double.isNaN(startGeoLng);
    }

    // Closed-segment geo (set by the writer-side rotation handler just
    // before the active fields are refreshed). The engine's segment listener
    // reads these to populate the OUTGOING segment's sidecar.
    public double getClosedStartGeoLat() { return closedStartGeoLat; }
    public double getClosedStartGeoLng() { return closedStartGeoLng; }
    public float  getClosedStartGeoAccuracy() { return closedStartGeoAccuracy; }
    public long   getClosedStartGeoAgeMs() { return closedStartGeoAgeMs; }
    public long   getClosedStartGeoCapturedAtMs() { return closedStartGeoCapturedAtMs; }
    public boolean hasClosedStartGeo() {
        return !Double.isNaN(closedStartGeoLat) && !Double.isNaN(closedStartGeoLng);
    }
    
    /**
     * Stops recording immediately or schedules post-record stop.
     *
     * <p>Held under {@code startStopLock} for symmetry with
     * {@link #triggerEventRecording}: a start cannot race a stop. The check
     * outside the lock is a cheap volatile read so callers don't pay the lock
     * cost when there's nothing to stop. The check inside the lock is the
     * authoritative one.
     *
     * @param immediate If true, stops immediately. If false, does nothing (timeout handled by caller)
     * @param postRecordDurationMs Post-record duration (ignored, kept for API compatibility)
     */
    public void stopEventRecording(boolean immediate, long postRecordDurationMs) {
        if (!isWritingToFile) {
            return;
        }
        synchronized (startStopLock) {
            if (!isWritingToFile) {
                // Another thread already finalised between the volatile read
                // above and our acquisition of the lock — nothing to do.
                return;
            }
            if (immediate) {
                closeEventRecording();
            }
            // Note: Post-record timeout is now handled by SurveillanceEngineGpu
            // The encoder just writes frames until explicitly told to stop
        }
    }
    
    /**
     * Closes the current event recording and finalizes the file.
     */
    private void closeEventRecording() {
        // CRITICAL FIX: Do NOT set isWritingToFile=false yet!
        // The drainer thread checks isWritingToFile to decide whether to write
        // frames to the muxer. Setting it false first causes the drainer to
        // dequeue frames from the encoder but SKIP writing them — losing the
        // last segment's frames on shutdown.
        //
        // Correct order:
        //   0. Invalidate rotation (arm + generation) so no NEW writer-side
        //      swap can commit while this close is in progress.
        //   1. Wait for any in-flight rotation finalizers (audit Finding R1).
        //   2. Stop drainer + disk writer (waits for current cycles to finish)
        //   2b. Wait AGAIN for finalizers — a rotation that committed between
        //       step 1 and the writer's stop spawned a NEW finalizer that the
        //       first wait never saw. Once the writer is stopped no further
        //       rotation can commit, so this second wait is exhaustive.
        //   3. Do one final synchronous drain WITH isWritingToFile still true
        //   4. THEN set isWritingToFile=false, DETACH the muxer + queued
        //      leftovers under muxerLock, restart the drainer, and hand the
        //      detached segment to a finalizer thread (bounded join) — see
        //      the Step 3+4 comment below for why nothing blocking may run
        //      on this thread under the lock.
        //
        // Step 1 prevents a finalizer from racing this close path: a rapid
        // stop within ~150 ms of a rotation tick used to fire onFileSaved
        // for the previous segment AFTER the close path had already torn
        // down the active recording, leaving cleanup in the wrong state.
        // 2-second budget is generous; finalizer should complete in <500 ms.

        // Step 0: rotation-TICKET invalidation at ENTRY (not just inside the
        // muxer lock section far below). Bumping recordingGeneration here
        // makes every ticket armed before this point stale — a blocked
        // writer holding an already-dequeued ticket fails its generation
        // re-check instead of committing a swap mid-close. The lock-section
        // disarm further below stays (it reclaims flags from any arm that
        // lands in the entry→lock window; such an arm's ticket can only
        // execute before the writer stops, and the second finalizer wait
        // below covers that commit).
        //
        // Deliberately NOT bumped here: listenerGeneration. In-flight
        // finalizer CALLBACKS remain valid through the waits below — the
        // step-1/2b waits exist precisely so the closing recording's last
        // rotation callback can land (it registers the final segment's
        // surveillance metadata). listenerGeneration bumps after step 2b.
        //
        // closeInProgress makes CLOSE the single owner of that epoch for the
        // duration of this window: the drainer's writer-abort branch defers
        // to it (a concurrent abort bump during our waits would re-create
        // exactly the dropped-valid-callback bug the two-epoch split fixed).
        // Set under the epoch lock so the flag flip is atomic against the
        // abort branch's check+bump.
        synchronized (listenerEpochLock) {
            closeInProgress = true;
        }
        rotationAwaitingSplice = false;
        pendingForceAudioVerify = false;
        rotationInFlight.set(false);
        recordingGeneration++;

        if (!waitForFinalizers(2_000)) {
            logger.warn("closeEventRecording proceeding with finalizers still in flight");
        }

        recording = false;
        
        // Step 1: Stop drainer thread BEFORE touching the muxer.
        // The drainer may be in the middle of muxer.writeSampleData() — 
        // calling muxer.stop() concurrently corrupts the MP4 (broken moov atom).
        if (!stopDrainerThread(releaseClosing ? WRITER_JOIN_MS : CLOSE_FINALIZE_WAIT_MS)) {
            // WEDGED worker (audit follow-up): the codec drainer or the disk
            // writer is still alive — possibly inside dequeueOutputBuffer or
            // writeSampleData — which makes every next step of this close unsafe:
            //   - the final synchronous drain would be a SECOND concurrent
            //     dequeuer on the same codec;
            //   - muxer.stop() under a mid-write worker corrupts the moov atom;
            //   - startDrainerThread() would re-raise the shared drainerRunning
            //     flag and reactivate the wedged loop when its native call
            //     returns (two drainers on one codec) — and the later
            //     camera-close guard would see only the healthy replacement.
            // ESCALATE FIRST, touching no locks: a writer wedged inside
            // writeSampleData HOLDS muxerLock, so the flag-gating this branch
            // used to do under that lock could block this thread forever
            // BEFORE the restart request ever fired. The teardownWedged latch
            // (set by the stop helpers, checked by triggerEventRecording) is
            // what prevents re-arming — no muxerLock needed. The segment stays
            // .tmp; the startup orphan sweep recovers it (same contract as the
            // FUSE-wedge yield path).
            logger.error("closeEventRecording ABORTED — worker wedged; segment left "
                + "as .tmp for startup recovery, trip-safe process restart requested");
            try {
                com.overdrive.app.daemon.CameraDaemon.requestProcessRestartPreservingTrip(
                    "encoder worker wedged during recording close");
            } catch (Throwable t) {
                logger.error("closeEventRecording: process-restart request failed: "
                    + t.getMessage());
            }
            // Aborted close: no more waits are coming, the instance is
            // terminal — fence callbacks now and release epoch ownership.
            synchronized (listenerEpochLock) {
                listenerGeneration++;
                closeInProgress = false;
            }
            dropPendingSegmentMove();
            return;
        }

        // Step 2b: second finalizer wait, now that BOTH workers are stopped.
        // A writer-side rotation that committed after the step-1 wait (but
        // before the writer observed its stop) spawned a finalizer the first
        // wait never saw; with the writer verifiably exited, no further
        // rotation can commit, so draining to zero here is exhaustive. 3 s
        // budget matches release() (worst-case stop+release+rename on slow
        // storage).
        if (!waitForFinalizers(3_000)) {
            logger.warn("closeEventRecording proceeding — post-worker-stop finalizer "
                + "still in flight");
        }

        // Callback-ownership epoch: bumped only NOW, after both waits. Every
        // finalizer that completed during the waits delivered its callback
        // (the closing recording still owned it); anything still in flight
        // past this point dispatches into teardown or a successor and is
        // dropped by the fence. Residual: a callback that passed the fence
        // check but is still EXECUTING when a wait times out can overlap
        // teardown — the bounded waits are a deliberate trade against an
        // unbounded close, and the window is the wait-overrun case only.
        synchronized (listenerEpochLock) {
            listenerGeneration++;
            // Epoch ownership returns to the abort path (close's own bump is
            // done; from here an abort bump can only affect successors,
            // which is its legitimate job).
            closeInProgress = false;
        }

        // Step 2: Final synchronous drain — flush any frames still queued in
        // the encoder's output buffer. isWritingToFile is still true so these
        // frames WILL be written to the muxer.
        // FIX: Drain in a loop until the encoder is truly empty. A single call
        // to drainEncoderInternal() may not get all frames if the encoder is still
        // processing the last few input buffers. Loop with a short sleep to give
        // the hardware encoder time to finish encoding in-flight frames.
        try {
            for (int drainPass = 0; drainPass < 5; drainPass++) {
                // Count what this pass DEQUEUED, not what reached disk: recordedFrames is advanced
                // only by the disk-writer thread, which stopDrainerThread() above already stopped,
                // so measuring it here made every pass read 0 and the loop broke at pass 1.
                int drained = drainEncoderInternal();
                if (drained == 0 && drainPass > 0) {
                    break;  // Encoder is empty
                }
                if (drained > 0 && drainPass < 4) {
                    // More frames were available — give encoder a moment to finish any in-flight
                    try { Thread.sleep(20); } catch (InterruptedException ignored) {}
                }
            }
        } catch (Exception e) {
            logger.warn("Final drain before close failed: " + e.getMessage());
        }
        
        // Step 3 + 4: DETACH the closing segment under muxerLock, restart the
        // drainer, and finalize the detached segment on its own thread.
        //
        // FIELD INCIDENT (log_DG87KWQX, gear→P at 20:13:40): this section used
        // to write every packet still queued in muxerWriteQueue and then call
        // muxer.stop() INLINE, under muxerLock, on the caller thread — both are
        // unbounded synchronous writes to the FUSE-bridged SD card. The card
        // stalled, the writes never returned, and the drainer restart that
        // keeps the GL thread's eglSwapBuffers flowing sat AFTER this section,
        // so the codec's output pool filled, then its input BufferQueue, then
        // the GL thread blocked in swapBuffers. The 3 s GL watchdog fired, the
        // process was SIGKILLed 5 s later, and the active trip was closed by
        // next-boot recovery without its scores or end-side battery data.
        //
        // New shape: under the lock we only SNAPSHOT the segment (muxer ref,
        // track indices, paths, PTS bookkeeping, queued leftovers) and null
        // the live fields; every blocking storage operation moves to
        // finalizeClosedSegmentAsync (same registration as the rotation
        // finalizers, so waitForFinalizers()/release() still join it). The
        // drainer restarts BEFORE any of that I/O, so a stalled card can no
        // longer reach the GL thread. The caller then waits a BOUNDED time so
        // a healthy stop still returns with the file final (callers such as
        // OemDashcamPipeline read the finalized clip right after this
        // returns); on a stall the caller returns after the bound and the
        // finalizer completes (or quarantines) in the background.
        final ClosingSegment seg = new ClosingSegment();
        synchronized (muxerLock) {
            MuxerPacket packet;
            while ((packet = muxerWriteQueue.poll()) != null) {
                // An unexecuted ROTATE ticket's frame is the reference for the
                // leftovers behind it: keep it, in order, as a plain sample.
                if (packet.trackKind == TRACK_KIND_ROTATE && packet.sessionId >= 0
                        && packet.sessionId == recordingSessionId) {
                    packet.trackKind = TRACK_KIND_VIDEO;
                    packet.sessionId = -1;
                    seg.leftovers.add(packet);
                    continue;
                }
                // Control entries: a still-queued FLUSH_HISTORY job (instant
                // stop right after trigger) has its cursor closed safely —
                // writing multi-seconds of history on this close path is
                // exactly the stall the job design avoids. The arm flags are
                // cleared below alongside isWritingToFile.
                if (packet.isControl()) {
                    discardQueuedPacket(packet);
                    continue;
                }
                seg.leftovers.add(packet);
            }
            // Drained BEFORE startDrainerThread(): the fresh disk writer it
            // spawns would otherwise pop these leftovers and drop them
            // (muxer == null by then).
            seg.muxer = muxer;
            seg.muxerStarted = muxerStarted;
            seg.trackIndex = trackIndex;
            seg.audioTrackIndex = audioTrackIndex;
            seg.tempFile = tempFile;
            seg.outputPath = outputPath;
            rememberLensTag(outputPath, segLensRawFrames > segLensOtherFrames,
                    segLensStripFrames * 2 > segLensRawFrames, segmentStartTime);
            seg.segmentNumber = segmentNumber;
            seg.ptsOriginUs = ptsOriginUs;
            seg.lastSourcePtsUs = lastSourcePtsUs;
            seg.lastSourceDrainUs = lastSourceDrainUs;
            seg.firstFramePtsUs = firstFramePtsUs;
            seg.lastFramePtsUs = lastFramePtsUs;
            seg.lastAudioPtsUs = lastAudioPtsUs;
            AudioConfig segAudio = audioConfig;
            if (segAudio != null) {
                seg.audioSilence = AacGapFill.silentFrame(segAudio.csd0, segAudio.channelCount);
                seg.audioSampleRate = segAudio.sampleRate;
            }
            seg.recordedFrames = recordedFrames;
            // SNAPSHOT the abort verdict BEFORE the drainer restart below:
            // startDrainerThread starts a FRESH disk writer, and
            // startDiskWriterThread resets writerAbortedCorrupt for that new
            // writer's clean slate. The recordingBroken decision must describe
            // THIS recording's fate — reading the live flag after the restart
            // promoted an aborted recording's half-written tmp to a final .mp4.
            seg.aborted = writerAbortedCorrupt;
            seg.volumeRemoved = outputVolumeRemoved;
            seg.startGeo = hasStartGeo()
                    ? new com.overdrive.app.geo.GeoSnapshot(
                            startGeoLat, startGeoLng, startGeoAccuracy,
                            startGeoAgeMs, startGeoCapturedAtMs, 0L)
                    : null;
            seg.codecMime = codecMimeType;
            seg.bitrate = bitrate;
            seg.fps = fps;
            seg.uploadPolicy = videoUploadPolicy;

            // No more writers can race us now — flag the writer state OFF.
            // isWritingToFile is cleared under the lock so the format-change
            // handler can't reopen the muxer.
            awaitLiveMuxerKeyframe = false;
            videoResyncPending = false;
            isWritingToFile = false;
            try { com.overdrive.app.server.timeline.RecordingSpanHints.close(outputPath); } catch (Throwable ignored) { }

            // Writer-owned rotation teardown: kill any outstanding arm and
            // invalidate ROTATE tickets. A ticket still queued became a
            // leftover in the drain above; a ticket the writer already
            // dequeued fails its generation re-check and abandons.
            // pendingForceAudioVerify dies with the recording.
            rotationAwaitingSplice = false;
            pendingForceAudioVerify = false;
            rotationInFlight.set(false);
            recordingGeneration++;

            // The muxer now belongs to the finalizer. Nulling the live
            // reference under the lock is what makes it safe to stop() it
            // off-lock later (same contract as the rotation swap).
            seg.journal = takeJournalLocked();
            muxerStarted = false;
            muxer = null;
            trackIndex = -1;
            audioTrackIndex = -1;

            // Reset PTS/segment bookkeeping for the successor recording. This
            // used to happen after the rename; it must happen HERE now because
            // the finalizer works on its own copies and a successor trigger
            // may re-seed these fields before it finishes.
            recordedFrames = 0;
            segLensRawFrames = 0;
            segLensOtherFrames = 0;
            segLensStripFrames = 0;
            lensCutPendingPts.set(Long.MIN_VALUE);
            firstFramePtsUs = -1;
            lastFramePtsUs = -1;
            writtenVideoSpanUs = -1L;
            ptsOriginUs = -1;
            lastSourcePtsUs = -1;
            lastSourceDrainUs = -1;
            lastAudioPtsUs = -1L;
            segmentStartTime = 0;
            segmentNumber = 0;
            segmentBasePath = null;
            dropPendingSegmentMove();
        }

        // Restart the drainer NOW — before ANY storage I/O for the closing
        // segment. The encoder is still alive and the GL thread is still
        // calling eglSwapBuffers every frame; without a live drainer the
        // encoder output queue fills, then the input queue fills, then
        // eglSwapBuffers blocks — for as long as the storage takes, which on a
        // stalled SD card is forever. Safe ordering: isWritingToFile is false
        // and muxer is null under muxerLock, and every writeSampleData path
        // gates on those, so the fresh drainer can only feed the pre-record
        // ring + streaming until the next trigger opens a new muxer.
        startDrainerThread();

        finalizeClosedSegmentAsync(seg);

        // Bounded join. On healthy storage the flush + stop + rename land in
        // well under a second, so callers that read the finalized clip right
        // after stop (OemDashcamPipeline.stopRecordingAndGetFinalizedClip,
        // SurveillanceEngineGpu.sendFinalTelegramNotification) keep working
        // unchanged. On a stalled card we return after the bound instead of
        // holding startStopLock (and every lock the caller holds above it)
        // indefinitely; the finalizer finishes or quarantines on its own.
        if (!waitForFinalizers(CLOSE_FINALIZE_WAIT_MS)) {
            logger.warn("closeEventRecording: final-segment finalize still in flight after "
                + CLOSE_FINALIZE_WAIT_MS + "ms (storage stall?) — returning; the "
                + "finalizer completes in the background");
        }

        if (fileClosedCallback != null) {
            fileClosedCallback.run();
        }
    }

    /**
     * Upper bound on how long {@link #closeEventRecording()} waits for the
     * detached final segment to finalize before returning to its caller.
     * Generous for a healthy card (stop()+rename ≈ 50–500 ms) and short enough
     * that a wedged FUSE mount can no longer hold the gear/ACC/shutdown paths
     * hostage for the life of the process.
     */
    private static final long CLOSE_FINALIZE_WAIT_MS = 5_000L;
    // Teardown join; an event close waits CLOSE_FINALIZE_WAIT_MS, since an SD write can stall past 2 s and still return.
    private static final long WRITER_JOIN_MS = 2_000L;
    private boolean releaseClosing; // startStopLock

    /**
     * Snapshot of the segment being CLOSED, detached from the live instance
     * fields under {@code muxerLock} by {@link #closeEventRecording()}. The
     * finalizer owns everything in here — including the PTS bookkeeping, so
     * leftover writes rebase onto THIS segment's timeline even after the live
     * fields have been reset/re-seeded by a successor recording.
     */
    private static final class ClosingSegment {
        MediaMuxer muxer;
        boolean muxerStarted;
        int trackIndex = -1;
        int audioTrackIndex = -1;
        File tempFile;
        String outputPath;
        int segmentNumber;
        final java.util.ArrayList<MuxerPacket> leftovers = new java.util.ArrayList<>();
        long ptsOriginUs = -1;
        long lastSourcePtsUs = -1;
        long lastSourceDrainUs = -1;
        long firstFramePtsUs = -1;
        long lastFramePtsUs = -1;
        long lastAudioPtsUs = -1L;
        byte[] audioSilence;   // null = no gap fill
        int audioSampleRate;
        int recordedFrames;
        boolean aborted;
        boolean volumeRemoved;
        SegmentJournal journal;
        // elapsedRealtime (waitForFinalizers' clock) at which closeEventRecording() stops waiting.
        long joinDeadlineMs;
        com.overdrive.app.geo.GeoSnapshot startGeo;   // null = no start fix
        String codecMime;
        int bitrate;
        int fps;
        VideoUploadPolicy uploadPolicy = VideoUploadPolicy.AUTOMATIC;
    }

    /**
     * Video write onto a DETACHED segment's timeline. Mirrors
     * {@link #writeRebased} (origin seed, clock-domain re-anchor, negative
     * clamp, per-track monotonic nudge) but operates on the snapshot's own
     * bookkeeping instead of the live instance fields, which by now belong
     * to the successor recording. Throws on a muxer write failure (the
     * caller latches the segment as aborted, exactly like the live path).
     */
    private static void writeDetachedVideo(ClosingSegment seg, MuxerPacket packet) {
        final MediaCodec.BufferInfo info = packet.info;
        if (seg.ptsOriginUs < 0) {
            seg.ptsOriginUs = info.presentationTimeUs;
        }
        if (seg.lastSourcePtsUs >= 0) {
            long sourceGap = info.presentationTimeUs - seg.lastSourcePtsUs;
            if (isPtsDiscontinuity(sourceGap, packet.drainUs, seg.lastSourceDrainUs)) {
                long frameIntervalUs = seg.fps > 0 ? (1_000_000L / seg.fps) : 33_333L;
                long targetRebased = (seg.lastFramePtsUs >= 0 ? seg.lastFramePtsUs : 0)
                        + frameIntervalUs;
                seg.ptsOriginUs = info.presentationTimeUs - targetRebased;
            }
        }
        seg.lastSourcePtsUs = info.presentationTimeUs;
        seg.lastSourceDrainUs = packet.drainUs;
        long rebasedPts = info.presentationTimeUs - seg.ptsOriginUs;
        if (rebasedPts < 0) rebasedPts = 0;
        if (seg.firstFramePtsUs >= 0 && rebasedPts <= seg.lastFramePtsUs) {
            rebasedPts = seg.lastFramePtsUs + 1;
        }
        long absolutePts = info.presentationTimeUs;
        info.presentationTimeUs = rebasedPts;
        try {
            seg.muxer.writeSampleData(seg.trackIndex, packet.data, info);
        } finally {
            info.presentationTimeUs = absolutePts;
        }
        if (seg.journal != null) seg.journal.appendVideo(info.flags, info.size, rebasedPts);
        if (seg.firstFramePtsUs < 0) seg.firstFramePtsUs = rebasedPts;
        seg.lastFramePtsUs = rebasedPts;
        seg.recordedFrames++;
    }

    /**
     * Audio counterpart of {@link #writeDetachedVideo}; mirrors
     * {@link #writeRebasedAudio}'s drop rules (no video origin yet, negative
     * rebased PTS, non-monotonic). Never throws — an audio failure must not
     * abort the segment.
     */
    private static boolean writeDetachedAudio(ClosingSegment seg, MuxerPacket packet) {
        if (seg.audioTrackIndex < 0 || seg.ptsOriginUs < 0) return false;
        final MediaCodec.BufferInfo info = packet.info;
        long rebasedPts = info.presentationTimeUs - seg.ptsOriginUs;
        if (rebasedPts < 0 || rebasedPts <= seg.lastAudioPtsUs) return false;
        if (seg.audioSilence != null
                && AacGapFill.hasGap(seg.lastAudioPtsUs, rebasedPts, seg.audioSampleRate)
                && rebasedPts - Math.max(0L, seg.lastAudioPtsUs) <= AUDIO_GAP_FILL_MAX_US
                && rebasedPts <= Math.max(0L, seg.lastFramePtsUs) + AUDIO_GAP_FILL_MAX_US) {
            AacGapFill fill = new AacGapFill(seg.muxer, seg.audioTrackIndex, seg.audioSilence,
                seg.audioSampleRate, seg.lastAudioPtsUs);
            SegmentJournal journal = seg.journal;
            if (journal != null) fill.sink = (frame, size, pts) -> journal.appendAudio(0, frame, 0, size, pts);
            try {
                fill.fillSilenceBefore(rebasedPts);
            } catch (Exception ignored) {
                // The packet itself is still written below.
            }
            seg.lastAudioPtsUs = fill.lastPtsUs;
        }
        long absolutePts = info.presentationTimeUs;
        info.presentationTimeUs = rebasedPts;
        try {
            seg.muxer.writeSampleData(seg.audioTrackIndex, packet.data, info);
            seg.lastAudioPtsUs = rebasedPts;
            if (seg.journal != null) {
                seg.journal.appendAudio(info.flags, packet.data, info.offset, info.size, rebasedPts);
            }
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            info.presentationTimeUs = absolutePts;
        }
    }

    /**
     * Finalize a detached closing segment OFF the caller thread: write the
     * queued leftovers into its muxer, stop()+release() it, then rename /
     * quarantine / delete the temp file and run the post-save housekeeping
     * (index seed, Telegram, geo sidecar). Registered in
     * {@link #inFlightFinalizers} exactly like the rotation finalizers so
     * {@link #waitForFinalizers} (close's bounded wait, release()) joins it.
     *
     * <p>No instance lock is held for any of the storage I/O: the muxer
     * reference was detached from {@code this.muxer} under muxerLock, so a
     * successor recording can open its own muxer concurrently, and a stall
     * here can wedge nothing but this thread.
     */
    private void finalizeClosedSegmentAsync(final ClosingSegment seg) {
        try {
            seg.joinDeadlineMs = android.os.SystemClock.elapsedRealtime() + CLOSE_FINALIZE_WAIT_MS;
        } catch (Throwable ignored) {
            // JVM test stubs: deadline 0 means no relief wait and no retry.
        }
        inFlightFinalizers.incrementAndGet();
        final Runnable work = () -> {
            try {
                finalizeClosedSegment(seg);
            } catch (Throwable t) {
                logger.error("Close finalizer failed unexpectedly: " + t.getMessage(), t);
            } finally {
                // Release any leftover the flush loop didn't reach (exception
                // path) so pooled buffers never leak.
                for (MuxerPacket p : seg.leftovers) {
                    try { releaseMuxerPacket(p); } catch (Throwable ignored) {}
                }
                seg.leftovers.clear();
                int remaining = inFlightFinalizers.decrementAndGet();
                if (remaining == 0) {
                    synchronized (finalizerJoinLock) {
                        finalizerJoinLock.notifyAll();
                    }
                }
            }
        };
        // The recording's own file work: muxer stop, rename, index.
        Thread t = com.overdrive.app.daemon.DaemonThreads.thread("GpuSegmentFinalizer-close-" + seg.segmentNumber,
                com.overdrive.app.daemon.DaemonThreads.Work.RECORDING_IO, work);
        try {
            t.start();
        } catch (Throwable startFailure) {
            // Thread creation can fail under ulimit/OOM pressure. Fall back to
            // the legacy inline finalize rather than leaking the muxer + tmp.
            logger.warn("Close finalizer thread could not start ("
                + startFailure.getMessage() + ") — finalizing inline");
            work.run();
        }
    }

    // Within closeEventRecording()'s joins: 5 s for the final segment, 2 s + 3 s before it fences rotations.
    private static final long FOLDER_RELIEF_CLOSE_WAIT_MS = 3_500L;
    private static final long FOLDER_RELIEF_ROTATION_WAIT_MS = 1_500L;
    // The retried rename must land before close() stops waiting, or the engine never sees the clip.
    private static final long FOLDER_RELIEF_RENAME_MARGIN_MS = 500L;

    /**
     * rename(2): 0 or the errno. On ENOSPC, StorageManager checks for a FAT32 folder out of
     * entries and retries while {@code retryWanted} holds. Both suppliers are read only on the
     * failure path.
     */
    private static int renameWithFolderRelief(File from, File to,
                                              java.util.function.LongSupplier waitMs,
                                              java.util.function.BooleanSupplier retryWanted) {
        int errno = renameErrno(from, to);
        if (errno != 0) {
            try {
                errno = com.overdrive.app.storage.StorageManager.getInstance()
                        .renameInFullFolder(from, to, errno, waitMs.getAsLong(), retryWanted);
            } catch (Throwable ignored) {
                // StorageManager may not be initialised in every process.
            }
        }
        return errno;
    }

    /** Final segment: wait only on its finalizer thread, and only until close()'s join gives up. */
    private static long closeReliefWaitMs(ClosingSegment seg) {
        if (!Thread.currentThread().getName().startsWith("GpuSegmentFinalizer-close-")) return 0L;
        long left = seg.joinDeadlineMs - android.os.SystemClock.elapsedRealtime()
                - FOLDER_RELIEF_RENAME_MARGIN_MS;
        return Math.max(0L, Math.min(FOLDER_RELIEF_CLOSE_WAIT_MS, left));
    }

    private static void noteFolderEnospc(File target) {
        if (target == null) return;
        try {
            com.overdrive.app.storage.StorageManager.getInstance()
                    .noteFolderEnospc(target.getParentFile());
        } catch (Throwable ignored) {
            // StorageManager may not be initialised in every process.
        }
    }

    private static int renameErrno(File from, File to) {
        boolean routedFrom = RemovableStorageFs.isRouted(from);
        if (routedFrom || RemovableStorageFs.isRouted(to)) {
            if (routedFrom != RemovableStorageFs.isRouted(to)) return android.system.OsConstants.EXDEV;
            if (RemovableStorageFs.renameTo(from, to)) return 0;
            return RemovableStorageFs.exists(from)
                    ? android.system.OsConstants.EIO : android.system.OsConstants.ENOENT;
        }
        try {
            android.system.Os.rename(from.getAbsolutePath(), to.getAbsolutePath());
            return 0;
        } catch (android.system.ErrnoException e) {
            return e.errno;
        } catch (RuntimeException e) {
            return RemovableStorageFs.renameTo(from, to) ? 0 : -1;  // Os unavailable (JVM test stubs)
        }
    }

    private static String errnoLabel(int errno) {
        try {
            String name = android.system.OsConstants.errnoName(errno);
            return name != null ? name : String.valueOf(errno);
        } catch (Throwable t) {
            return String.valueOf(errno);
        }
    }

    private static boolean isEnospc(Throwable t) {
        for (int depth = 0; t != null && depth < 8; t = t.getCause(), depth++) {
            if (t instanceof android.system.ErrnoException) {
                return ((android.system.ErrnoException) t).errno == android.system.OsConstants.ENOSPC;
            }
        }
        return false;
    }

    private void finalizeClosedSegment(final ClosingSegment seg) {
        // 1. Leftover flush — the packets the disk writer had not yet written
        //    when it was stopped, plus the close path's bounded final drain.
        int flushed = 0;
        java.util.Iterator<MuxerPacket> it = seg.leftovers.iterator();
        while (it.hasNext()) {
            MuxerPacket packet = it.next();
            it.remove();
            if (!seg.aborted && seg.muxerStarted && seg.muxer != null) {
                try {
                    packet.rewindForWrite();
                    if (packet.trackKind == TRACK_KIND_AUDIO) {
                        if (writeDetachedAudio(seg, packet)) flushed++;
                    } else {
                        writeDetachedVideo(seg, packet);
                        flushed++;
                    }
                } catch (Exception e) {
                    logger.warn("Final flush write error: " + e.getMessage());
                    seg.aborted = true;
                }
            }
            releaseMuxerPacket(packet);
        }
        // Closed only now: the leftovers above are journaled too (this thread owns it).
        if (seg.journal != null) seg.journal.close();
        if (flushed > 0) {
            logger.info("Final muxer queue flush: " + flushed + " frames written");
        }

        // 2. Stop muxer (may throw if no frames were written, or if the
        //    underlying file descriptor was severed by an SD-card unmount).
        //    Tracking stopOk lets us refuse to rename a file whose moov was
        //    never written — that file would be sized, named .mp4, and
        //    unplayable.
        boolean stopOk = false;
        try {
            if (seg.muxerStarted && seg.muxer != null) {
                seg.muxer.stop();
                stopOk = true;
            }
        } catch (Exception e) {
            logger.warn("Muxer stop error (may have had no frames): " + e.getMessage());
        }
        try {
            if (seg.muxer != null) {
                seg.muxer.release();
            }
        } catch (Exception e) {
            logger.warn("Muxer release error: " + e.getMessage());
        } finally {
            seg.muxer = null;
        }

        // 3. Rename temp to final, quarantine if broken, or delete if empty.
        //    SOTA: never promote a tempFile to a final .mp4 unless the muxer
        //    actually finalized — that's the single rule that prevents the
        //    "60 MB file that won't play" symptom.
        final File tempFile = seg.tempFile;
        final String outputPath = seg.outputPath;
        try { com.overdrive.app.server.timeline.RecordingSpanHints.close(outputPath); } catch (Throwable ignored) { }
        if (seg.volumeRemoved) {
            if (seg.journal != null) seg.journal.leaveForRecovery();
            return;
        }
        final boolean recordingBroken = !stopOk || seg.aborted;
        if (tempFile != null && outputPath != null && RemovableStorageFs.exists(tempFile)) {
            if (!recordingBroken && seg.recordedFrames > 0 && RemovableStorageFs.length(tempFile) > 1024) {
                File finalFile = new File(outputPath);
                int renameErrno = renameWithFolderRelief(tempFile, finalFile,
                        () -> closeReliefWaitMs(seg),
                        () -> android.os.SystemClock.elapsedRealtime()
                                < seg.joinDeadlineMs - FOLDER_RELIEF_RENAME_MARGIN_MS);
                if (renameErrno == 0) {
                    // Use actual PTS range for accurate duration (not recordedFrames/fps
                    // which is misleading when pre-record frames are included)
                    float durationSec = (seg.firstFramePtsUs >= 0 && seg.lastFramePtsUs > seg.firstFramePtsUs)
                            ? (seg.lastFramePtsUs - seg.firstFramePtsUs) / 1_000_000.0f
                            : seg.recordedFrames / (float) Math.max(1, seg.fps);
                    lastFinalizedDurationSec = Math.max(0, Math.round(durationSec));
                    logger.info(String.format("Event saved: %s (segment %d, %d frames, %.1f sec, %d KB, codec=%s, bitrate=%d Mbps)",
                            finalFile.getName(), seg.segmentNumber, seg.recordedFrames, durationSec, RemovableStorageFs.length(finalFile) / 1024,
                            MediaFormat.MIMETYPE_VIDEO_HEVC.equals(seg.codecMime) ? "H.265" : "H.264",
                            seg.bitrate / 1_000_000));

                    // Make file visible to events page and UI app
                    try {
                        com.overdrive.app.storage.StorageManager.getInstance().onFileSaved(finalFile);
                    } catch (Exception e) {
                        logger.warn("onFileSaved error: " + e.getMessage());
                    }

                    // Eagerly seed the H2 index so a /api/recordings call
                    // immediately after stop sees the new row instead of
                    // waiting on FileObserver (which can drop on FUSE-mounted
                    // SD cards). upsert is idempotent — sidecar write below
                    // races with this and the later sidecar-write hook will
                    // re-upsert with full metadata.
                    try {
                        com.overdrive.app.server.RecordingsIndex.getInstance().upsert(finalFile);
                    } catch (Throwable e) {
                        logger.warn("Index upsert failed for " + finalFile.getName() + ": " + e.getMessage());
                    }

                    // Telegram auto video-upload. Surveillance (event_*.mp4)
                    // and explicitly SURVEILLANCE_GATED OEM mirrors are
                    // deliberately excluded here: those clips are sent from
                    // SurveillanceEngineGpu.sendFinalTelegramNotification, which
                    // is the only place that knows the event's peak severity and
                    // therefore the only place that can honour the per-tier
                    // Telegram toggles (NOTICE/ALERT/CRITICAL). Sending from here
                    // too would bypass that gate — the "NOTICE muted but video
                    // still arrives" bug — and double-send. Ordinary dashcam
                    // and proximity clips retain automatic delivery.
                    if (seg.uploadPolicy.shouldAutoUpload(finalFile.getName())) {
                        try {
                            TelegramNotifier.notifyVideoRecorded(
                                    finalFile.getAbsolutePath(), null, (int) durationSec);
                        } catch (Exception e) {
                            logger.warn("Failed to emit video notification: " + e.getMessage());
                        }
                    }

                    // Geo sidecar for non-sentry flows (cam_*, proximity_*).
                    // Sentry events (event_*.mp4) use the richer path
                    // through SurveillanceEngineGpu.scheduleSegmentMetadataFlushWithSnapshot
                    // which produces the v3 sidecar with actors/hero +
                    // geo. Dashcam + proximity recordings have no actor
                    // tracking, so they get a lighter sidecar covering
                    // only the geo block + SRT location prefix. Same
                    // submission discipline (off-thread executor inside
                    // LocationSidecarWriter), so this never blocks the
                    // recorder hot path.
                    try {
                        String flow = inferGeocodingFlow(finalFile.getName());
                        if (!"surveillance".equals(flow)) {
                            com.overdrive.app.geo.GeoSnapshot startGeo =
                                    (seg.startGeo != null)
                                            ? seg.startGeo
                                            : com.overdrive.app.geo.GeoSnapshot.empty();
                            com.overdrive.app.geo.LocationSidecarWriter
                                    .getInstance()
                                    .submit(finalFile, flow, startGeo);
                        }
                    } catch (Throwable e) {
                        logger.warn("Geo sidecar submit failed: " + e.getMessage());
                    }
                } else {
                    logger.error("Failed to rename temp file (" + errnoLabel(renameErrno)
                            + ") — deleting orphan");
                    RemovableStorageFs.delete(tempFile);
                }
            } else if (recordingBroken) {
                // Quarantine: keep evidence under a sidecar extension so the
                // recordings UI's *.mp4 listing doesn't pick it up. An
                // operator can still find it on disk for diagnostics.
                File broken = new File(outputPath + ".broken");
                if (!RemovableStorageFs.renameTo(tempFile, broken)) {
                    logger.warn("Quarantine rename failed; deleting broken tmp: " + tempFile.getName());
                    RemovableStorageFs.delete(tempFile);
                } else {
                    logger.warn("Quarantined broken recording (stopOk=" + stopOk
                            + ", writerAborted=" + seg.aborted
                            + ", " + (RemovableStorageFs.length(broken) / 1024) + " KB): " + broken.getName());
                }
            } else {
                // Empty / sub-1KB recording — drop it silently.
                logger.warn("Deleting empty/corrupt temp file: " + tempFile.getName() +
                        " (frames=" + seg.recordedFrames + ", size=" + RemovableStorageFs.length(tempFile) + ")");
                RemovableStorageFs.delete(tempFile);
            }

            // Every FAILURE branch above unlinks (or renames to .broken) a
            // *.mp4.tmp that StorageManager counts toward the category's reported
            // size (partialExtensionsForCategory). Only the SUCCESS branch reaches
            // onFileSaved, which is what normally invalidates the reporting cache —
            // so without this an aborted segment's bytes (tens to hundreds of MB)
            // stayed in the storage card's figure until some unrelated mutation.
            // Cheap and idempotent, so it runs for the success path too.
            try {
                com.overdrive.app.storage.StorageManager.getInstance()
                        .invalidateSizeCacheFor(tempFile);
            } catch (Throwable ignored) {
                // StorageManager may not be initialised in every process.
            }
        }
        SegmentJournal.deleteFor(tempFile);
    }

    /**
     * True while a codec drainer thread is consuming encoder output. Read by
     * the GL-side recorder ({@code GpuMosaicRecorder.drawFrame}) to skip
     * rendering into the encoder input surface while nobody dequeues its
     * output — otherwise the codec's output pool fills, its input BufferQueue
     * fills, and eglSwapBuffers blocks the GL thread until the drainer is
     * back (or the GL watchdog kills the process). Volatile read, no lock.
     */
    public boolean isDrainerRunning() {
        return drainerRunning;
    }
    
    /**
     * Legacy method for compatibility.
     */
    public void stopRecording() {
        stopEventRecording(true, 0);
    }
    
    /**
     * Sets callback for when file is closed.
     * 
     * @param callback Callback to run when file closes
     */
    public void setFileClosedCallback(Runnable callback) {
        this.fileClosedCallback = callback;
    }
    
    /**
     * Requests a sync frame (I-frame) immediately.
     * 
     * Used when an event is detected to ensure clean playback start.
     */
    public void requestSyncFrame() {
        if (encoder != null) {
            try {
                Bundle params = new Bundle();
                params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                encoder.setParameters(params);
                logger.debug( "Sync frame requested");
            } catch (Exception e) {
                logger.error( "Failed to request sync frame", e);
            }
        }
    }

    /**
     * Viewer-driven variant of {@link #requestSyncFrame()}: at most one forced
     * IDR per {@link SyncFrameRateLimiter#MIN_INTERVAL_MS} on this encoder.
     *
     * <p>The stream encoder is shared by every live viewer, so each viewer's
     * request (a /ws attach, the camera's client rising edge, a congestion
     * skip in the sender, a re-attach after an encoder restart) forces an IDR
     * on all of them. The first request in a window passes immediately;
     * later ones are coalesced into the IDR already on its way.
     *
     * <p>Only the stream lane uses this. The recorder's own calls (event
     * start, segment-rotation splice) keep the unlimited
     * {@link #requestSyncFrame()}: a coalesced keyframe there would leave a
     * segment without a decodable start.
     *
     * @return true if the request reached the encoder; false if coalesced
     */
    public boolean requestSyncFrameRateLimited() {
        if (!viewerSyncFrameLimiter.tryAcquire()) {
            logger.debug("Sync frame request coalesced (one already forced <1s ago)");
            return false;
        }
        requestSyncFrame();
        return true;
    }
    
    /**
     * Change the encoder bitrate at runtime via MediaCodec.setParameters.
     *
     * <p>The byte-ring format is bitrate-agnostic, but its fixed arena still
     * needs enough bytes for the configured time window. An inline bitrate
     * increase therefore reapplies the retention budget and may replace an
     * undersized arena.
     *
     * @param newBitrate New bitrate in bps
     */
    public void setBitrate(int newBitrate) {
        if (encoder != null && newBitrate != bitrate) {
            try {
                Bundle params = new Bundle();
                params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, sizedBitrate(newBitrate));
                encoder.setParameters(params);
                this.bitrate = newBitrate;
                applyPreRecordRetentionWindow(effectivePreRecordRetentionSeconds());
                logger.info("Bitrate changed to: " + (newBitrate / 1_000_000) + " Mbps");
            } catch (Exception e) {
                logger.error("Failed to change bitrate", e);
            }
        }
    }

    /**
     * Update the encoder's tracked FPS.
     *
     * <p>Android {@code MediaCodec} does NOT support changing
     * {@code KEY_FRAME_RATE} at runtime — it's a configure-time hint for
     * rate control. This method just updates the cached value so internal
     * code reading {@link #getFps} sees the new target. Rate control
     * recalibrates to the actual surface delivery rate over a few seconds.
     *
     * <p>The byte-ring pre-record buffer is fps-agnostic, so no buffer
     * change is needed.
     */
    public void setTargetFps(int newFps) {
        if (newFps == this.fps) return;
        int oldFps = this.fps;
        this.fps = newFps;
        logger.info("Encoder FPS tracking updated to: " + newFps
            + " (was " + oldFps + "; KEY_FRAME_RATE remains unchanged — Android MediaCodec limitation)");
    }
    
    /**
     * Checks if currently recording.
     * 
     * @return true if recording, false otherwise
     */
    public boolean isRecording() {
        return recording;
    }
    
    /**
     * Checks if currently writing to file.
     * 
     * @return true if actively writing to file, false otherwise
     */
    public boolean isWritingToFile() {
        return isWritingToFile;
    }

    /**
     * FIX (audit R5): RMM's wedge ticker calls this through
     * GpuSurveillancePipeline.getLastEncodedFrameMs() to spot encoder hangs
     * that don't surface in isRunning()/isRecording(). Returns 0 if no
     * coded frame has been dequeued yet (e.g. before format-available);
     * callers must treat 0 as "no signal yet" and skip the wedge check.
     */
    public long getLastEncodedFrameMs() {
        return lastEncodedFrameMs;
    }

    /**
     * Monotonic (elapsedRealtime) variant of {@link #getLastEncodedFrameMs()}
     * for freshness checks that must survive wall-clock steps. 0 = no coded
     * frame dequeued yet.
     */
    public long getLastEncodedFrameElapsedMs() {
        return lastEncodedFrameElapsedMs;
    }

    /**
     * @return wall-clock ms (System.currentTimeMillis) of the last VIDEO
     *         sample actually written to the muxer (disk). Seeded at segment
     *         open/rotation. 0 = never written yet (no muxer has opened).
     *         RMM's wedge ticker reads this via
     *         GpuSurveillancePipeline.getLastDiskWrittenMs() to detect the
     *         "muxer open / encoder alive but nothing landing on disk" state
     *         that getLastEncodedFrameMs() structurally cannot see (the
     *         encoder always runs to feed the pre-record ring, so its
     *         timestamp advances even when no file is being written).
     */
    public long getLastDiskWrittenMs() {
        return lastDiskWrittenMs;
    }

    /** Muxer write-queue depth (0..600); read-only backpressure signal for background uploads. */
    public int getMuxerQueueDepth() {
        return muxerWriteQueue.size();
    }

    /** Cumulative video packets dropped under disk backpressure since this encoder was created. */
    public long getMuxerDropCount() {
        return muxerDropCount.get();
    }

    /** Pre-roll flush, close or detached finalization must not compete with upload reads. */
    public boolean isUploadSensitiveTransition() {
        return flushInProgress || closeInProgress || (isWritingToFile && !recording)
                || inFlightFinalizers.get() > 0;
    }

    /** Cumulative queue drops and heap-guard refusals for SafeKeep backpressure. */
    public long getUploadBackpressureDropCount() {
        return muxerDropCount.get() + audioDropCount.get() + heapGuardDropCount.get();
    }

    /**
     * @return true if the pre-record byte ring is allocated and active for
     *         this encoder. False if the encoder is stream-only or if the
     *         byte-ring allocation failed (OOM at boot — see init()'s
     *         try/catch around {@code new H264ByteRingBuffer}). Surfaced
     *         via /api/status so the UI can warn about a degraded session.
     */
    public boolean isPreRecordEnabled() {
        return usePreRecordBuffer && preRecordBuffer != null;
    }

    /**
     * @return true if init()'s byte-ring allocation threw OOM and pre-record
     *         is disabled for this session. Distinct from a stream-only
     *         encoder which deliberately skips pre-record.
     */
    public boolean isPreRecordAllocFailed() {
        return preRecordAllocFailed;
    }

    /**
     * Diagnostic accessor for the pre-record buffer. Returns null when
     * pre-record is disabled or the buffer wasn't allocated. Consumers
     * MUST treat this as read-only stats — the buffer's lifecycle is
     * owned by the encoder.
     */
    public H264ByteRingBuffer getPreRecordBuffer() {
        return preRecordBuffer;
    }

    /** Latest encoded PTS retained for instant replay, or Long.MIN_VALUE. */
    public long getLatestPreRecordPtsUs() {
        H264ByteRingBuffer ring = preRecordBuffer;
        return ring != null ? ring.getLatestPtsUs() : Long.MIN_VALUE;
    }

    /** Oldest encoded PTS retained for instant replay, or Long.MIN_VALUE. */
    public long getOldestPreRecordPtsUs() {
        H264ByteRingBuffer ring = preRecordBuffer;
        return ring != null ? ring.getOldestPtsUs() : Long.MIN_VALUE;
    }

    /** True while either event recording or manual replay owns the ring cursor. */
    public boolean isPreRecordFlushInProgress() {
        return flushInProgress || manualClipExportInProgress;
    }

    /**
     * Reserve the single encoded-history consumer as soon as a manual replay
     * key fires. Holding this lightweight flag during post-roll prevents a
     * later safety event from taking the range cursor; that event still starts
     * immediately from live frames.
     */
    public boolean tryReserveManualClip() {
        CameraLoadProbe.recordingStarting("recording");
        synchronized (startStopLock) {
            if (flushInProgress || manualClipExportInProgress) return false;
            manualClipExportInProgress = true;
            return true;
        }
    }

    /** Release a pending manual replay that never reached (or finished) export. */
    public void releaseManualClipReservation() {
        synchronized (startStopLock) {
            manualClipExportInProgress = false;
        }
    }

    /**
     * Remux a bounded interval from the encoded history into an independent MP4.
     * The active recording muxer is untouched. startStopLock is held only while
     * claiming the ring cursor; slow removable-storage I/O runs outside it so
     * lifecycle operations cannot be stalled for the duration of a 60s remux.
     */
    public boolean exportManualClip(File outputFile, long startPtsUs, long endPtsUs) {
        if (outputFile == null) return false;
        return exportManualClip(() -> outputFile, startPtsUs, endPtsUs);
    }

    public boolean exportManualClip(ManualClipOutputProvider outputProvider,
                                    long startPtsUs, long endPtsUs) {
        return exportManualClip(outputProvider, startPtsUs, endPtsUs, false);
    }

    /**
     * @param allowStartTruncation save whatever is buffered: when the ring no
     *        longer holds a keyframe at or before {@code startPtsUs} (history
     *        truncated at trigger time, a P-frame head after a PTS-discontinuity
     *        wipe, or head eviction during post-roll), adopt the cursor's first
     *        decodable keyframe instead of refusing on the start-side coverage
     *        check. The end-side check still applies, and a clip whose decodable
     *        region would shrink below {@link #MANUAL_CLIP_MIN_TRUNCATED_SPAN_US}
     *        is still refused rather than emitted as a sliver.
     */
    public boolean exportManualClip(ManualClipOutputProvider outputProvider,
                                    long startPtsUs, long endPtsUs,
                                    boolean allowStartTruncation) {
        if (outputProvider == null || startPtsUs > endPtsUs) return false;
        final long tlExportWallMs = System.currentTimeMillis();
        // Ring's newest PTS and the wall time read with it: anchors the replay's last frame.
        final long[] tlRingNow = {Long.MIN_VALUE, 0L};

        final H264ByteRingBuffer.Cursor cursor;
        final MediaFormat videoFormat;
        boolean reservationAcquiredHere = false;
        synchronized (startStopLock) {
            if (flushInProgress) {
                logger.warn("Manual clip refused: event pre-record consumer is active");
                return false;
            }

            // requestClip normally reserves at key-down time so an event cannot
            // steal the cursor during post-roll. Keep direct callers safe by
            // acquiring the same reservation here when none exists.
            if (!manualClipExportInProgress) {
                manualClipExportInProgress = true;
                reservationAcquiredHere = true;
            }

            H264ByteRingBuffer ring = preRecordBuffer;
            videoFormat = savedFormat;
            if (ring == null || videoFormat == null || encoder == null) {
                if (reservationAcquiredHere) manualClipExportInProgress = false;
                return false;
            }
            try {
                tlRingNow[0] = ring.getLatestPtsUs();
                tlRingNow[1] = System.currentTimeMillis();
            } catch (Throwable ignored) { }

            cursor = ring.beginStrongFlushRange(startPtsUs, endPtsUs);
            if (cursor == null) {
                logger.warn("Manual clip refused: requested range has no decodable keyframe");
                if (reservationAcquiredHere) manualClipExportInProgress = false;
                return false;
            }

            // The start may be earlier than requested because decoding must
            // begin at the preceding IDR; it is later only when the caller
            // allows truncation. The end allows a few frame intervals because
            // the requested timestamp need not land exactly on an encoded sample.
            final long coverageToleranceUs = Math.max(250_000L,
                    fps > 0 ? (3_000_000L / fps) : 250_000L);
            boolean startCovered =
                    cursor.getStartPtsUs() <= startPtsUs + coverageToleranceUs;
            if (!startCovered && allowStartTruncation) {
                // The requested start is gone or undecodable. Accept the cursor's
                // decodable start as long as a meaningful window remains.
                startCovered = cursor.getStartPtsUs()
                        <= endPtsUs - MANUAL_CLIP_MIN_TRUNCATED_SPAN_US;
                if (startCovered) {
                    logger.info("Manual clip start truncated to first decodable"
                            + " keyframe: " + cursor.getStartPtsUs()
                            + " (requested " + startPtsUs + ")");
                }
            }
            if (!startCovered || cursor.getEndPtsUs() < endPtsUs - coverageToleranceUs) {
                logger.warn("Manual clip refused: retained range does not cover request"
                        + " (have=" + cursor.getStartPtsUs() + ".." + cursor.getEndPtsUs()
                        + ", need=" + startPtsUs + ".." + endPtsUs + ")");
                cursor.close();
                if (reservationAcquiredHere) manualClipExportInProgress = false;
                return false;
            }

            manualClipExportInProgress = true;
        }

        try {
            // Snapshot independent AAC packets immediately after the video pin.
            // Slow storage resolution must not evict the first audio
            // seconds of a full 60-second replay from its independent ring.
            java.util.List<AacCircularBuffer.Packet> audioPackets =
                    aacRing.snapshotRange(cursor.getStartPtsUs(), cursor.getEndPtsUs());

            // Potentially slow StatFs/reaper/removable-storage work happens only
            // after the selected bytes are protected by the strong cursor.
            File outputFile;
            try {
                outputFile = outputProvider.createOutputFile();
            } catch (Throwable t) {
                logger.warn("Manual clip output resolution failed: " + t.getMessage());
                return false;
            }
            if (outputFile == null) return false;

            File temp = new File(outputFile.getAbsolutePath() + ".tmp");
            MediaMuxer clipMuxer = null;
            boolean muxerStartedLocal = false;
            boolean tempOwned = false;
            boolean stopOk = false;
            int videoFrames = 0;
            int replayLensRaw = 0;
            int replayLensOther = 0;
            int replayLensStrip = 0;
            long firstVideoPtsUs = -1L;
            long lastVideoPtsUs = -1L;
            long lastSourceVideoPtsUs = -1L;
            long lastMuxedVideoPtsUs = -1L;

            try {
                File parent = temp.getParentFile();
                if (parent != null && !RemovableStorageFs.exists(parent)
                        && !RemovableStorageFs.mkdirs(parent) && !RemovableStorageFs.exists(parent)) {
                    return false;
                }
                // Never delete an unknown .tmp. Another writer may have won a
                // path race; replay_* normally makes that impossible, but the
                // refusal keeps this method non-destructive by construction.
                if (RemovableStorageFs.exists(temp) || RemovableStorageFs.exists(outputFile)) return false;

                clipMuxer = RemovableStorageFs.newMuxer(new java.io.File(temp.getAbsolutePath()), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                tempOwned = true;
                int videoTrack = clipMuxer.addTrack(videoFormat);
                int clipAudioTrack = -1;
                boolean audioOverlapsVideoRange = false;
                for (AacCircularBuffer.Packet packet : audioPackets) {
                    if (packet.ptsUs >= cursor.getStartPtsUs()
                            && packet.ptsUs <= cursor.getEndPtsUs()) {
                        audioOverlapsVideoRange = true;
                        break;
                    }
                }
                if (audioOverlapsVideoRange) {
                    clipAudioTrack = maybeAddAudioTrack(clipMuxer);
                }
                clipMuxer.start();
                muxerStartedLocal = true;

                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                ByteBuffer packetBuffer = null;
                while (cursor.remaining() > 0) {
                    int nextSize = cursor.peekSize();
                    if (nextSize <= 0) break;
                    if (packetBuffer == null || packetBuffer.capacity() < nextSize) {
                        packetBuffer = ByteBuffer.allocateDirect(nextSize);
                    }
                    packetBuffer.clear();
                    if (!cursor.next(packetBuffer, info)) break;
                    packetBuffer.flip();

                    long sourcePtsUs = info.presentationTimeUs;
                    if (firstVideoPtsUs < 0L) firstVideoPtsUs = sourcePtsUs;
                    lastVideoPtsUs = sourcePtsUs;
                    int lens = lensStateAt(sourcePtsUs);
                    if (lens != LENS_OTHER) replayLensRaw++;
                    else replayLensOther++;
                    if (lens == LENS_STRIP) replayLensStrip++;
                    long muxedPtsUs;
                    if (lastSourceVideoPtsUs < 0L) {
                        muxedPtsUs = 0L;
                    } else {
                        long sourceGapUs = sourcePtsUs - lastSourceVideoPtsUs;
                        if (sourceGapUs <= 0L
                                || sourceGapUs > MAX_PLAUSIBLE_INTERFRAME_GAP_US) {
                            long nominalFrameUs = fps > 0 ? 1_000_000L / fps : 33_333L;
                            muxedPtsUs = lastMuxedVideoPtsUs + nominalFrameUs;
                        } else {
                            muxedPtsUs = lastMuxedVideoPtsUs + sourceGapUs;
                        }
                    }
                    info.offset = 0;
                    info.presentationTimeUs = muxedPtsUs;
                    clipMuxer.writeSampleData(videoTrack, packetBuffer, info);
                    lastSourceVideoPtsUs = sourcePtsUs;
                    lastMuxedVideoPtsUs = muxedPtsUs;
                    videoFrames++;
                }

                boolean complete = !cursor.aborted() && cursor.remaining() == 0;
                if (complete && clipAudioTrack >= 0 && firstVideoPtsUs >= 0L) {
                    MediaCodec.BufferInfo audioInfo = new MediaCodec.BufferInfo();
                    long lastWrittenAudioPtsUs = -1L;
                    AudioConfig clipAudio = audioConfig;
                    AacGapFill clipFill = clipAudio == null ? null : new AacGapFill(clipMuxer,
                        clipAudioTrack, AacGapFill.silentFrame(clipAudio.csd0, clipAudio.channelCount),
                        clipAudio.sampleRate, -1L);
                    for (AacCircularBuffer.Packet packet : audioPackets) {
                        if (packet.ptsUs < firstVideoPtsUs || packet.ptsUs > lastVideoPtsUs) continue;
                        long rebasedPtsUs = packet.ptsUs - firstVideoPtsUs;
                        if (rebasedPtsUs <= lastWrittenAudioPtsUs) {
                            rebasedPtsUs = lastWrittenAudioPtsUs + 1L;
                        }
                        if (clipFill != null
                                && AacGapFill.hasGap(lastWrittenAudioPtsUs, rebasedPtsUs, clipAudio.sampleRate)
                                && rebasedPtsUs - Math.max(0L, lastWrittenAudioPtsUs) <= AUDIO_GAP_FILL_MAX_US) {
                            clipFill.lastPtsUs = lastWrittenAudioPtsUs;
                            clipFill.fillSilenceBefore(rebasedPtsUs);
                            lastWrittenAudioPtsUs = clipFill.lastPtsUs;
                        }
                        ByteBuffer audioData = ByteBuffer.wrap(packet.data);
                        audioInfo.set(0, packet.data.length, rebasedPtsUs, 0);
                        clipMuxer.writeSampleData(clipAudioTrack, audioData, audioInfo);
                        lastWrittenAudioPtsUs = rebasedPtsUs;
                    }
                }

                if (complete && videoFrames > 0) {
                    clipMuxer.stop();
                    muxerStartedLocal = false;
                    stopOk = true;
                } else if (cursor.aborted()) {
                    logger.warn("Manual clip discarded: ring cursor was preempted");
                }
            } catch (Throwable t) {
                logger.warn("Manual clip mux failed: " + t.getMessage());
            } finally {
                if (clipMuxer != null) {
                    if (muxerStartedLocal) {
                        try { clipMuxer.stop(); } catch (Throwable ignored) {}
                    }
                    try { clipMuxer.release(); } catch (Throwable ignored) {}
                }
            }

            if (!stopOk || videoFrames <= 0 || !RemovableStorageFs.exists(temp) || RemovableStorageFs.length(temp) <= 1024L) {
                if (tempOwned && RemovableStorageFs.exists(temp) && !RemovableStorageFs.delete(temp)) {
                    logger.warn("Could not delete failed manual clip temp: " + temp.getName());
                }
                return false;
            }
            if (RemovableStorageFs.exists(outputFile)) {
                logger.warn("Could not finalize manual clip: destination appeared during export");
                if (tempOwned) RemovableStorageFs.delete(temp);
                return false;
            }
            // Before the rename, so the index's first look at the file already has its start.
            try {
                long tlLastWall = tlRingNow[0] != Long.MIN_VALUE && tlRingNow[0] >= lastVideoPtsUs
                        ? tlRingNow[1] - (tlRingNow[0] - lastVideoPtsUs) / 1000L : tlExportWallMs;
                com.overdrive.app.server.timeline.RecordingSpanHints.record(outputFile.getName(), "replay", tlLastWall - (lastVideoPtsUs - firstVideoPtsUs) / 1000L);
            } catch (Throwable ignored) { }
            if (!RemovableStorageFs.renameTo(temp, outputFile)) {
                logger.warn("Could not finalize manual clip: " + outputFile.getAbsolutePath());
                if (tempOwned) RemovableStorageFs.delete(temp);
                return false;
            }

            // No sidecar writer runs for replays: the tag goes on disk here.
            boolean replayRaw = replayLensRaw > replayLensOther;
            rememberLensTag(outputFile.getAbsolutePath(), replayRaw, replayLensStrip * 2 > replayLensRaw,
                    tlExportWallMs - Math.max(0L, lastVideoPtsUs - firstVideoPtsUs) / 1000L);
            if (replayRaw) LensTag.writeSidecarIfAbsent(outputFile);
            double durationSec = lastMuxedVideoPtsUs > 0L
                    ? lastMuxedVideoPtsUs / 1_000_000.0 : 0.0;
            logger.info(String.format(Locale.US,
                    "Manual clip exported: %s (%d frames, %.1fs, %.1fMB)",
                    outputFile.getName(), videoFrames, durationSec,
                    RemovableStorageFs.length(outputFile) / 1024.0 / 1024.0));
            return true;
        } finally {
            cursor.close();
            releaseManualClipReservation();
            // The three abort paths above each unlink a size-counted
            // <clip>.mp4.tmp; only the success path reaches onFileSaved (via
            // ManualClipService). Invalidating in the finally covers every exit
            // without duplicating the call at each return.
            try {
                com.overdrive.app.storage.StorageManager.getInstance()
                        .invalidateCategorySizeCache(null);
            } catch (Throwable ignored) {
                // StorageManager may not be initialised in every process.
            }
        }
    }

    /**
     * Get the actual duration of the pre-record buffer that was flushed.
     * This may be longer than the configured preRecordMs because the H.264
     * circular buffer starts from the nearest keyframe.
     */
    public long getActualPreRecordDurationMs() {
        return actualPreRecordDurationMs;
    }
    
    /**
     * Gets the current bitrate.
     * 
     * @return Bitrate in bps
     */
    public int getBitrate() {
        return bitrate;
    }
    
    /**
     * Releases all resources.
     *
     * @return true when teardown completed cleanly; false when a worker is (or
     *         was previously) wedged — a trip-safe restart has been requested and
     *         the instance is TERMINAL. Recovery callers MUST NOT construct a
     *         replacement codec on false: release() can be the FIRST place a
     *         wedge is discovered (nothing was recording, so the recording-close
     *         escalation never ran), and a replacement's fresh workers would hide
     *         the wedged original from every close guard.
     */
    public boolean release() {
        // Serialized with EVERY start/stop entry point. release() used to
        // rely on its inner stopRecording() call for ordering against an
        // active close — but close sets `recording = false` early in its
        // body, so a CONCURRENT release's fast-path skipped that blocking
        // call entirely and proceeded to encoder.stop()/release() while the
        // close thread was still draining that same codec and stopping the
        // muxer. The listener-epoch guard added earlier protects CALLBACKS
        // from that interleaving; only this lock protects the codec
        // teardown itself. Also serializes trigger-vs-release and
        // double-release. Lock-order safe: everything inside runs at or
        // below startStopLock in the documented order (muxerLock below;
        // drainerLock / epoch / dispatch locks are leaves), and
        // closeEventRecording already runs its bounded finalizer waits
        // under this same lock, so the finalizer-callback convoy shape is
        // unchanged.
        synchronized (startStopLock) {
            return releaseInternal();
        }
    }

    private boolean releaseInternal() {
        // CRITICAL ORDERING: do NOT stop the drainer up-front. The previous
        // ordering (stopDrainer → stopRecording → encoder.release) was buggy:
        // closeEventRecording calls stopDrainerThread() AGAIN at line ~1157,
        // then RESTARTS the drainer at line ~1255 (so the encoder GL thread
        // doesn't backpressure on output-queue saturation during rename).
        // Coming back from that restart, release() then proceeds to call
        // encoder.stop() + encoder.release() — racing the freshly-started
        // drainer's dequeueOutputBuffer on a now-released codec, which logs
        // a transient ISE every shutdown.
        //
        // Correct ordering:
        //   1. Stop the active recording (drains the muxer cleanly,
        //      restarts drainer to keep GL thread responsive).
        //   2. Wait for finalizers.
        //   3. Stop the drainer permanently — set a "do not restart" flag
        //      first so any in-flight close path observes it.
        //   4. encoder.stop() + release().
        if (recording) {
            releaseClosing = true;
            try {
                stopRecording();
            } finally {
                releaseClosing = false;
            }
        }
        // Suppress further drainer restarts — closeEventRecording already
        // restarted it; we want the FINAL stop to stick.
        drainerRestartSuppressed = true;
        boolean drainerExited = stopDrainerThread(WRITER_JOIN_MS);
        // No CPU frame may write into codec buffers past this point.
        closeCpuInput();
        // Combined verdict: this stop's result AND the terminal latch. release()
        // can be the FIRST discovery of a wedge (nothing was recording, so the
        // recording-close escalation never ran) — escalate HERE rather than
        // relying on a later close guard that a recovery caller might bypass by
        // building a replacement codec. requestProcessRestartPreservingTrip is
        // CAS-latched, so a duplicate request from an earlier discovery is a
        // no-op.
        boolean releaseClean = drainerExited && !teardownWedged;
        if (!releaseClean) {
            // Wedged worker (sticky — see stopDrainerThread): stop()/release()
            // on a codec whose dequeue is stuck is its own native hazard. Leak
            // the codec deliberately — the process exit reclaims it; a second
            // concurrent teardown attempt cannot.
            logger.error("release(): worker wedged — skipping encoder stop/release "
                + "(process restart reclaims the codec); requesting trip-safe restart");
            encoder = null;
            try {
                com.overdrive.app.daemon.CameraDaemon.requestProcessRestartPreservingTrip(
                    "encoder worker wedged during release()");
            } catch (Throwable t) {
                logger.error("release(): process-restart request failed: " + t.getMessage());
            }
        }

        // Wait for any in-flight rotation finalizers AFTER stopRecording so
        // the close path's rename has already finished but rotation finalizers
        // (which run on independent threads) are joined. Otherwise the
        // pipeline tear-down can outpace a rename + onFileSaved that's still
        // in flight, leaving the StorageManager probe with a dangling encoder
        // ref. 3-second budget covers worst-case stop+release+rename.
        if (!waitForFinalizers(3_000)) {
            logger.warn("release() proceeding with finalizers still in flight");
        }

        // Callback-ownership bump: release() is a teardown boundary that can
        // be reached WITHOUT closeEventRecording's post-wait bump (e.g. after
        // a writer abort already flipped isWritingToFile, making the stop
        // path short-circuit). Any finalizer still in flight past this wait
        // must not deliver its callback into the torn-down pipeline.
        //
        // SINGLE-OWNER RULE (same as the abort branch): defer to an
        // in-progress close. release() can reach this point CONCURRENTLY
        // with an active close — close sets `recording=false` early, so a
        // parallel release's stopRecording() fast-path returns without ever
        // taking startStopLock — and an unconditional bump here would land
        // inside close's wait window, dropping the callbacks those waits
        // exist to deliver. When close owns the epoch, close's own bump
        // (post-wait or wedge-abort) provides the fencing.
        synchronized (listenerEpochLock) {
            if (!closeInProgress) {
                listenerGeneration++;
            }
        }

        if (encoder != null) {
            // Note: by the time we reach release(), stopRecording() above
            // has already finalized any active recording (drained and stopped
            // the muxer). Final-frame-loss is handled there. We just stop
            // and release the codec.
            try {
                encoder.stop();
            } catch (Exception e) {
                logger.error( "Error stopping encoder", e);
            }

            try {
                encoder.release();
            } catch (Exception e) {
                logger.error( "Error releasing encoder", e);
            }

            encoder = null;
        }
        
        if (inputSurface != null) {
            inputSurface.release();
            inputSurface = null;
        }
        releaseWriterInput();

        // Drop our reference to the byte ring. Two paths:
        //
        //   (a) shared (default, pano case). We deliberately do NOT clear()
        //       — the next encoder's init() will clear() the shared buffer
        //       at the right moment (under bufferLock, with the new encoder's
        //       parameters known). Clearing here on every release had two
        //       harmful effects: bitrate-only reinit wiped the still-valid
        //       pre-record window, and shutdown mid-flush left an orphaned
        //       cursor pin. The init reuse path is the canonical boundary.
        //
        //   (b) per-instance (OEM case). The arena is owned by THIS encoder
        //       — no other consumer references it. Drop the reference so
        //       the JVM Cleaner can reclaim the direct ByteBuffer at the
        //       next GC. clear() isn't needed because nothing else is going
        //       to read from it.
        preRecordBuffer = null;
        preRecordBufferIsInstance = false;
        if (holdsSharedRing) {
            holdsSharedRing = false;
            onSharedRingDetached(android.os.SystemClock.elapsedRealtime());
        }

        // Drain the per-instance muxer packet pools. Without this drain,
        // a bitrate-only reinit (release → new encoder) leaves the old
        // pools holding their direct ByteBuffers until the JVM Cleaner
        // reclaims them at next GC, while the new encoder's pools grow
        // in parallel. Steady-state native footprint is unchanged; this
        // just reclaims the peak-memory blip during the reinit window.
        // Setting buffer fields to null lets the Cleaner reclaim each
        // direct ByteBuffer at the next GC instead of waiting for the
        // entire encoder instance to become unreachable.
        drainPool(muxerPacketPoolMicro, muxerPacketPoolMicroSize);
        drainPool(muxerPacketPoolSmall, muxerPacketPoolSmallSize);
        drainPool(muxerPacketPoolLarge, muxerPacketPoolLargeSize);

        logger.info(releaseClean ? "Released" : "Released DEGRADED (worker wedged)");
        return releaseClean;
    }

    private static void drainPool(java.util.concurrent.ConcurrentLinkedDeque<MuxerPacket> pool,
                                  java.util.concurrent.atomic.AtomicInteger size) {
        MuxerPacket p;
        while ((p = pool.poll()) != null) {
            p.data = null;
        }
        size.set(0);
    }
    
    // ==================== SOTA: Background Drainer Thread ====================
    
    /**
     * Starts the background drainer thread.
     * This moves SD card I/O off the GL thread to prevent freezes.
     */
    private void startDrainerThread() {
        synchronized (drainerLock) {
        if (drainerRunning) {
            logger.warn("Drainer thread already running");
            return;
        }
        // A previous drainer that FAILED its verified stop is still referenced
        // (sticky — see stopDrainerThread). Refuse: the loop condition is the
        // SHARED drainerRunning flag, so spawning a replacement would re-raise
        // it and REACTIVATE the wedged original the moment its native call
        // returns — two threads dequeuing one codec — while the camera-close
        // guard would see only the healthy replacement and wrongly declare the
        // close safe.
        if (drainerThread != null && drainerThread.isAlive()) {
            logger.error("startDrainerThread refused — previous drainer is still "
                + "alive (wedged); a replacement would duplicate the dequeue loop");
            return;
        }
        if (drainerRestartSuppressed) {
            logger.info("Drainer restart suppressed (release in progress)");
            return;
        }
        if (drainerSuppressedForCameraClose) {
            logger.info("Drainer restart suppressed (camera close in progress)");
            return;
        }

        drainerRunning = true;
        drainerThread = new Thread(() -> {
            // Audit-driven: drainer is on the realtime-critical path. If it
            // gets scheduled out for >50ms, the encoder's output pool fills
            // and eglSwap on the GL thread backpressures. So it runs on the
            // camera's tier with the GL thread it feeds and the disk writer.
            com.overdrive.app.daemon.DaemonThreads.apply(com.overdrive.app.daemon.DaemonThreads.Work.CAMERA);
            logger.info("Encoder drainer thread started");
            // SOTA Tier-A: replace poll+sleep with the encoder's native
            // blocking dequeue. Previously we did dequeueOutputBuffer(timeout=0)
            // + Thread.sleep(16) which added up to 16 ms of
            // post-encode latency between every drain tick. At 15 fps the
            // per-frame budget is 66 ms, so 16 ms idle was ~24% of budget; on
            // bursty pre-record flushes the encoder's output queue saturated
            // before the next drain woke up, back-pressuring the input
            // surface and producing the 207ms "mosaic+swap" outliers
            // observed in field logs. The blocking dequeue inside
            // drainEncoderInternal() now wakes us the instant a packet is
            // ready — no idle time, no polling.
            //
            // FIX H1: adaptive empty-drain backoff. The blocking dequeue
            // inside drainEncoderInternal() (DRAINER_DEQUEUE_TIMEOUT_US) paces
            // idle ticks; an unconditional 4 ms sleep on top of it just stacks
            // wakeups (~250 wakeups/s when the encoder is idle, e.g. when
            // recording is paused but the pipeline is still running). When
            // frames flow we want zero added sleep so the next iteration's
            // 10 ms blocking dequeue is the only pacing knob. When no
            // frames came out we add an exponentially backed off sleep up
            // to 16 ms — at idle we converge to ~50 wakeups/s instead of
            // ~250, halving CPU at idle while preserving sub-frame
            // responsiveness when the encoder restarts producing.
            //
            // The first dequeue now blocks up to DRAINER_DEQUEUE_TIMEOUT_US,
            // so a pass that waited that long in the codec needs no sleep on
            // top. The backoff stays for passes that returned without waiting
            // (no encoder, codec error, writer abort, format change) so those
            // cannot hot-spin.
            long emptyDrainSleepMs = 4L;
            final long minEmptySleepMs = 4L;
            final long maxEmptySleepMs = 16L;
            while (drainerRunning) {
                try {
                    int drained = drainEncoderInternal(DRAINER_DEQUEUE_TIMEOUT_US, true);
                    if (drained > 0) {
                        // Real work flowed — reset backoff and skip sleep.
                        // Next iteration's blocking dequeue paces us.
                        emptyDrainSleepMs = minEmptySleepMs;
                    } else if (lastDrainPassWaitedInCodec) {
                        // The codec wait was the idle pacing; go straight back.
                        emptyDrainSleepMs = minEmptySleepMs;
                    } else {
                        // Returned without waiting in the codec — back off
                        // (4..16) ms so this path cannot spin.
                        Thread.sleep(emptyDrainSleepMs);
                        emptyDrainSleepMs = Math.min(maxEmptySleepMs,
                                emptyDrainSleepMs * 2L);
                    }
                } catch (InterruptedException e) {
                    break;
                } catch (Throwable t) {
                    // Catch Throwable, NOT just Exception. The flush block
                    // re-throws Errors after logging+cleanup; if we only
                    // catch Exception, an OOMError silently kills this
                    // thread — drainerRunning stays true, encoder output
                    // queue saturates, eglSwapBuffers stalls, the GL thread
                    // freezes, and there is no daemon-level watchdog to
                    // notice. We'd rather burn a log line and keep
                    // draining: the next iteration picks up where we left
                    // off, the encoder pipeline keeps moving, and the
                    // (recoverable) recording continues. If the Error is
                    // genuinely fatal (e.g. native crash), the JVM will
                    // tear down regardless — we lose nothing by trying.
                    logger.error("Drainer error (caught Throwable): " + t.getMessage());
                    if (t instanceof Error) {
                        // Log a stack trace for post-mortem.
                        try {
                            java.io.StringWriter sw = new java.io.StringWriter();
                            t.printStackTrace(new java.io.PrintWriter(sw));
                            logger.error("Drainer Error trace: " + sw.toString());
                        } catch (Throwable ignored) {}
                    }
                    // Brief backoff so a hot loop of repeated Errors doesn't
                    // pin the CPU. 50ms is a few frames at worst.
                    try { Thread.sleep(50); } catch (InterruptedException ie) { break; }
                }
            }
            logger.info("Encoder drainer thread stopped");
        }, "GpuEncoderDrainer");

        drainerThread.start();

        // Start disk writer thread (handles muxer I/O separately from encoder dequeue)
        startDiskWriterThread();
        } // end synchronized (drainerLock)
    }

    /**
     * Stops the background drainer thread.
     *
     * <p>STICKY on failure (audit follow-up: the recording-close path used to null
     * the reference after an unverified 2s timeout and then START A REPLACEMENT —
     * the replacement re-raised the shared {@code drainerRunning} flag, so the
     * wedged original resumed looping when its native call returned (two drainers
     * dequeuing one codec), and the later camera-close guard saw only the healthy
     * replacement and declared the close safe — straight back into the FORTIFY
     * destroyed-mutex abort). The reference is dropped only on a VERIFIED exit;
     * on failure it is retained so {@link #startDrainerThread()} refuses to spawn
     * a duplicate and {@link #stopDrainerForCameraClose()} keeps answering false.
     *
     * @return true when the drainer exited (or none was running); false when it is
     *         still alive after the full deadline — the caller MUST NOT drain
     *         synchronously, stop the muxer, or restart the drainer.
     */
    private boolean stopDrainerThread(long writerJoinMs) {
        synchronized (drainerLock) {
            drainerRunning = false;
            boolean exited = true;
            if (drainerThread != null) {
                // SOTA: 2 s join matches the disk writer's join. The drainer can
                // be inside a single drainEncoderInternal() pass that takes
                // 100+ ms under SD-card pressure; the old 500 ms ceiling let
                // the close path move on while the drainer was still pushing
                // packets to the queue, racing the muxer.stop() call.
                // FIX (audit follow-up): full-deadline join across interrupts —
                // the old join(2000) returned instantly when THIS thread was
                // interrupted, so the wait never happened and the muxer race
                // this join exists to prevent was back.
                final Thread deadDrainer = drainerThread;
                deadDrainer.interrupt();
                final boolean[] interrupted = { Thread.interrupted() };
                try {
                    exited = com.overdrive.app.util.ThreadJoins
                        .joinFullDeadline(deadDrainer, 2000, interrupted);
                } finally {
                    if (interrupted[0]) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (exited) {
                    drainerThread = null;
                } else {
                    teardownWedged = true;
                    logger.error("stopDrainerThread: drainer still alive after its full "
                        + "2s deadline — reference retained (sticky); draining, muxer "
                        + "stop and drainer restart are NOT safe");
                }
            }

            // Stop disk writer after drainer (drainer may still be pushing to the
            // queue). Runs on the drainer-failure path too: it bounds further muxer
            // writes from the queue side while the close path bails out. The verdict
            // is COMBINED — a wedged disk writer (possibly inside writeSampleData,
            // holding muxerLock) makes the subsequent muxer stop exactly as unsafe
            // as a wedged drainer does.
            boolean writerExited = stopDiskWriterThread(writerJoinMs);
            return exited && writerExited;
        }
    }
    
    /**
     * FORTIFY FIX: Stops the drainer thread before camera close.
     * 
     * The drainer thread calls MediaCodec.dequeueOutputBuffer() which internally
     * accesses the camera's SurfaceTexture buffer queue. If the camera is closed
     * (destroying the native mutex) while the drainer is mid-dequeue, we get:
     *   FORTIFY: pthread_mutex_lock called on a destroyed mutex
     * 
     * This method stops the drainer and waits for it to fully exit before returning,
     * making it safe to close the camera afterwards.
     * 
     * Call restartDrainerAfterCameraClose() after the camera is reopened.
     *
     * @return true when the drainer exited (or none was running) and the camera is
     *         safe to close; false when it is STILL ALIVE after the full deadline.
     *         Callers MUST NOT close the camera on false — doing so races the
     *         mid-dequeue drainer into the FORTIFY destroyed-mutex abort this
     *         method exists to prevent, which kills the process before the
     *         trip-safe restart coordinator can checkpoint the trip.
     */
    public boolean stopDrainerForCameraClose() {
        // startStopLock FIRST (audit follow-up): serializes this teardown with
        // triggerEventRecording, whose locked re-check of the terminal latch is
        // only sound if the latch cannot flip while a trigger holds the lock.
        // Lock order startStopLock → drainerLock matches the existing
        // closeEventRecording (under startStopLock) → stopDrainerThread
        // (drainerLock) nesting; nothing acquires them in the reverse order.
        // Worst-case wait is a bounded in-flight close (~seconds), during which
        // closing the camera would have been unsafe anyway.
        synchronized (startStopLock) {
        synchronized (drainerLock) {
            logger.info("Stopping drainer for camera close...");
            drainerSuppressedForCameraClose = true;
            drainerRunning = false;
            if (drainerThread != null) {
                // FIX (audit follow-up): the old join(1000) returned instantly
                // when THIS thread was interrupted (swallowed exception) — so
                // the wait this method exists for never happened, and the
                // camera close raced a mid-dequeue drainer into the FORTIFY
                // destroyed-mutex abort. Wait out the full deadline across
                // interrupts (restoring the caller's interrupt status after),
                // and report a wedged drainer HONESTLY via the return value —
                // the "log a warning and proceed anyway" it replaced walked
                // straight into the documented abort.
                //
                // STICKY failure: the reference is dropped only on a VERIFIED
                // exit. An earlier revision nulled it before the join, so a
                // SECOND stop saw no drainer, returned "safe", and the caller
                // closed the camera over the still-running thread — the exact
                // abort this method exists to prevent. A retained reference
                // makes every subsequent call re-attempt the join and keep
                // answering false until the thread really exits.
                final Thread deadDrainer = drainerThread;
                deadDrainer.interrupt();
                final boolean[] interrupted = { Thread.interrupted() };
                boolean exited;
                try {
                    // 2s deadline (audit follow-up): aligned with the teardown
                    // standard everywhere else (stopDrainerThread's join, the
                    // disk-writer join, GpuSurveillancePipeline's bounded
                    // release). The old 1s was the outlier: a single
                    // drainEncoderInternal() pass can overrun under SD/FUSE
                    // pressure (the 500ms→2s history on stopDrainerThread
                    // records real overruns) and the native dequeue is not
                    // interruptible, so this join rides the pass-latency
                    // tail. A false "wedged" verdict now costs a bounded
                    // URGENT process restart (camera-release halt), so the
                    // wider grace is the false-positive control that makes
                    // that escalation safe to ship.
                    exited = com.overdrive.app.util.ThreadJoins
                        .joinFullDeadline(deadDrainer, 2000, interrupted);
                } finally {
                    if (interrupted[0]) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (!exited) {
                    teardownWedged = true;
                    logger.error("Drainer thread still alive after its full 2s deadline — "
                        + "camera close is NOT safe (FORTIFY destroyed-mutex risk)");
                    return false;
                }
                drainerThread = null;
            }
            logger.info("Drainer stopped for camera close");
            return true;
        }
        } // end synchronized (startStopLock)
    }
    
    /**
     * Restarts the drainer thread after camera has been reopened.
     * Call this after startCamera() succeeds.
     */
    public void restartDrainerAfterCameraClose() {
        // Defensive: a prior release() may have left drainerRestartSuppressed
        // true. The camera-close-then-reopen path is a normal-lifecycle event
        // that must NOT be silently no-op'd. Only release() ↔ a new encoder
        // instance is supposed to permanently stop the drainer.
        drainerRestartSuppressed = false;
        drainerSuppressedForCameraClose = false;
        if (!drainerRunning) {
            startDrainerThread();
            logger.info("Drainer restarted after camera reopen");
        }
    }

    /** Before init(): leave the drainer to {@link #startDeferredDrainer()}. */
    public void setDeferDrainerStart(boolean defer) {
        deferDrainerStart = defer;
    }

    /**
     * Pipeline start: starts the drainer init() deferred. A no-op when it is
     * already running. Unlike restartDrainerAfterCameraClose() it keeps the
     * release latch, so it can never revive a released encoder.
     */
    public void startDeferredDrainer() {
        if (!deferDrainerStart) return;
        deferDrainerStart = false;
        if (!drainerRunning) {
            startDrainerThread();
        }
    }
    
    // ==================== SOTA: Disk Writer Thread ====================
    
    /**
     * Starts the disk writer thread that polls the muxer write queue
     * and writes to the SD card. This decouples SD card I/O from the
     * encoder dequeue loop, preventing I/O stalls from dropping frames.
     */
    private void startDiskWriterThread() {
        if (diskWriterRunning) return;
        // A previous writer that FAILED its verified stop is still referenced
        // (sticky — see stopDiskWriterThread). Refuse: the loop condition is the
        // SHARED diskWriterRunning flag, so a replacement would re-raise it and
        // reactivate the wedged original when its blocked call returns — two
        // writers on one muxer.
        if (diskWriterThread != null && diskWriterThread.isAlive()) {
            logger.error("startDiskWriterThread refused — previous disk writer is "
                + "still alive (wedged); a replacement would duplicate the writer");
            return;
        }

        diskWriterRunning = true;
        // Each disk writer instance starts with a clean abort flag. The flag is
        // only set when this writer hits the unrecoverable failure threshold; the
        // close/rotate paths read it to decide whether to keep or quarantine the
        // current tempFile.
        writerAbortedCorrupt = false;
        outputVolumeRemoved = false;
        writerAbortedErrorMessage = null;
        // SD-unmount detection: if writes start failing repeatedly, the underlying
        // file descriptor is dead (typical when BYD/Android unmounts the SD card
        // mid-recording). The MP4's moov atom is written only on stopRecording, so
        // continuing to drain into a broken FD produces an unrecoverable corrupt
        // file. Track consecutive write failures and abort the recording cleanly
        // once we cross a threshold — at least the MP4 prefix on disk has the
        // partial frames already written, and the user gets a clear log instead
        // of a silent corruption.
        final int[] consecutiveWriteFailures = {0};
        final int writeFailureAbortThreshold = 5;
        diskWriterThread = new Thread(() -> {
            // Disk writer is on the realtime-critical path. If it falls
            // behind, the muxer write queue saturates and eglSwap stalls
            // the GL thread → freeze+skip in the encoded MP4.
            //
            // The camera's tier, with the drainer and GL thread: the daemon (shell UID)
            // may set -4, unlike an app, and the gap to background work (+10) is
            // what keeps the encoder's output moving under load.
            com.overdrive.app.daemon.DaemonThreads.apply(com.overdrive.app.daemon.DaemonThreads.Work.CAMERA);
            logger.info("Disk writer thread started");
            // Blocking poll: an offer wakes the writer at once. Stops clear
            // diskWriterRunning then interrupt (stopDiskWriterThread), so the
            // timeout is only a backstop; new stop paths must go through it.
            while (diskWriterRunning || !muxerWriteQueue.isEmpty()) {
                MuxerPacket packet = null;
                try {
                    packet = muxerWriteQueue.pollFirst(DISK_WRITER_IDLE_POLL_MS,
                            java.util.concurrent.TimeUnit.MILLISECONDS);
                    if (packet == null) continue;
                    // FLUSH_HISTORY control job (pre-record/slow-SD fix):
                    // stream the pre-record history from the pinned ring
                    // cursor straight into the muxer on THIS thread. All
                    // internal failures are contained (partial history,
                    // recording continues live); the cursor is always
                    // closed. See processFlushHistoryJob.
                    if (packet.isFlushHistory()) {
                        MuxerPacket job = packet;
                        packet = null;
                        processFlushHistoryJob(job);
                        continue;
                    }
                    // WRITER-OWNED ROTATION: execute the segment swap when
                    // the ROTATE ticket reaches the queue head. FIFO
                    // guarantees every old-segment packet has already been
                    // written into the old muxer — no drain, no seam drops.
                    // The handler is self-contained: it never throws, always
                    // consumes the ticket, and settles the rotation gate on
                    // every path (so it can't feed the consecutive-failure
                    // abort accounting below).
                    if (packet.trackKind == TRACK_KIND_ROTATE) {
                        MuxerPacket rotateTicket = packet;
                        packet = null;
                        handleWriterRotatePacket(rotateTicket);
                        continue;
                    }
                    // SOTA: serialize against rotateSegment / closeEventRecording.
                    // Without this lock, a concurrent muxer.stop() corrupts the
                    // moov atom and produces a sized-but-unplayable .mp4.
                    synchronized (muxerLock) {
                        if (muxerStarted && muxer != null) {
                            // Route by track-kind. Video uses the canonical
                            // writeRebased path so its PTS tracking and
                            // duration computation stay intact. Audio shares
                            // ptsOriginUs with video so A/V remain aligned;
                            // we route via writeRebasedAudio which seeds the
                            // origin if the very first packet of the segment
                            // happens to be audio (rare but possible).
                            packet.rewindForWrite();
                            if (packet.trackKind == TRACK_KIND_AUDIO) {
                                if (audioTrackIndex >= 0) {
                                    writeRebasedAudio(muxer, audioTrackIndex,
                                        packet.data, packet.info);
                                }
                                // else: audio not provisioned for this segment
                                // (toggle off, CSD missing) — packet dropped
                                // silently. The encoder upstream is allowed
                                // to keep producing frames; we just don't
                                // mux them.
                            } else {
                                writeRebased(muxer, trackIndex,
                                    packet.data, packet.info, packet.drainUs);
                                // PTS tracking handled inside writeRebased.
                                recordedFrames++;
                                // FIX (false-GREEN): a VIDEO sample actually
                                // reached the muxer (disk). This is the only
                                // honest "bytes are landing" signal — see the
                                // field doc. RMM's wedge ticker reads it to
                                // catch "muxer open but nothing written."
                                lastDiskWrittenMs = System.currentTimeMillis();
                            }
                            consecutiveWriteFailures[0] = 0;
                        }
                    }
                    releaseMuxerPacket(packet);
                    packet = null;
                } catch (InterruptedException e) {
                    // Drain remaining packets before exiting. We deliberately do
                    // NOT write here: by the time the writer is interrupted, the
                    // close/rotate path is about to (or has already) called
                    // muxer.stop(), so any further writeSampleData would corrupt
                    // the moov. The close path drains the queue itself under the
                    // lock before stopping the muxer.
                    if (packet != null) discardQueuedPacket(packet);
                    break;
                } catch (Exception e) {
                    if (packet != null) discardQueuedPacket(packet);
                    consecutiveWriteFailures[0]++;
                    logger.error("Disk writer error (#" + consecutiveWriteFailures[0]
                        + "): " + e.getMessage());
                    if (consecutiveWriteFailures[0] >= writeFailureAbortThreshold) {
                        String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                        logger.error("Aborting recording: " + writeFailureAbortThreshold
                            + " consecutive write failures (likely SD card unmounted). "
                            + "Partial file at " + (tempFile != null ? tempFile.getAbsolutePath() : "unknown")
                            + " will not be playable.");
                        // Mark the current segment corrupt so the close/rotate
                        // path quarantines it rather than promoting tempFile to
                        // outputPath. The user must never see a final .mp4
                        // filename for a file whose moov was never written.
                        writerAbortedCorrupt = true;
                        writerAbortedErrorMessage = reason;
                        // ONE immutable generation for this abort, captured AT
                        // THE LATCH. Both notify sites (here and the drainer's
                        // abort-stop branch) use this value — capturing at
                        // notification time let a close's generation bump land
                        // between the two sites, making the once-only gate
                        // treat the second site as a brand-new abort.
                        abortGenerationAtLatch = recordingGeneration;
                        // Notify any registered listener — OEM uses this to flip
                        // its `recording` flag and surface lastWriteError into
                        // UCM so the UI status badge transitions from "recording"
                        // to "errored" immediately, instead of lying until the
                        // next user action. ASYNC dispatch: this code runs ON
                        // the disk writer, and the OEM listener responds with
                        // stopEventRecording — whose close path joins THIS
                        // thread. A synchronous callback self-joins, fails the
                        // 2s stop deadline, and falsely latches the terminal
                        // wedge.
                        notifyWriterAbortedAsync(reason, abortGenerationAtLatch);
                        // Drain queue and recycle so the writer loop exits
                        // promptly without leaking pooled buffers. A queued
                        // FLUSH_HISTORY job's cursor is closed (ring pin
                        // released) by the discard helper.
                        MuxerPacket drained;
                        while ((drained = muxerWriteQueue.poll()) != null) {
                            discardQueuedPacket(drained);
                        }
                        diskWriterRunning = false;
                        // Don't call stopRecording() from here — that's a heavyweight
                        // operation that touches state owned by other threads. Just
                        // exit the writer; the main pipeline's existing watchdog or
                        // the next user action will trigger cleanup.
                        break;
                    }
                }
            }
            logger.info("Disk writer thread stopped");
        }, "GpuDiskWriter");
        
        diskWriterThread.start();
    }
    
    /**
     * Stops the disk writer thread, flushing any remaining packets.
     */
    private boolean stopDiskWriterThread(long joinMs) {
        diskWriterRunning = false;
        if (diskWriterThread != null) {
            // STICKY, same contract as stopDrainerThread (audit follow-up: this
            // used an interrupt-fragile join, never checked isAlive, and always
            // nulled the reference — so a writer wedged inside writeSampleData
            // could be silently replaced, and the replacement's shared
            // diskWriterRunning=true reactivated the original when its blocked
            // native call returned). Reference dropped only on a VERIFIED exit;
            // on failure the terminal latch trips and startDiskWriterThread
            // refuses a replacement.
            final Thread deadWriter = diskWriterThread;
            deadWriter.interrupt();
            final boolean[] interrupted = { Thread.interrupted() };
            boolean exited;
            try {
                exited = com.overdrive.app.util.ThreadJoins
                    .joinFullDeadline(deadWriter, joinMs, interrupted);
            } finally {
                if (interrupted[0]) {
                    Thread.currentThread().interrupt();
                }
            }
            if (!exited) {
                teardownWedged = true;
                logger.error("stopDiskWriterThread: disk writer still alive after its "
                    + "full " + joinMs + "ms deadline — reference retained (sticky); muxer stop is "
                    + "NOT safe and this encoder instance is terminal");
                return false;
            }
            diskWriterThread = null;
        }
        return true;
    }
    
    /**
     * Public drainEncoder() - now just a no-op since draining happens on background thread.
     * Kept for API compatibility with existing code that calls it.
     */
    public void drainEncoder() {
        // SOTA: Draining now happens on background thread, not GL thread
        // This method is kept for API compatibility but does nothing
    }

    /**
     * Processes a FLUSH_HISTORY control job on the DISK WRITER thread
     * (pre-record/slow-SD fix). Streams the pinned pre-record video cursor
     * from the byte ring straight into the muxer through the reusable
     * {@link #historyReadBuffer}, then writes the staged historical AAC —
     * video first, so writeRebased seeds the shared PTS origin before
     * writeRebasedAudio sees old AAC (same ordering contract as before).
     *
     * <p>muxerLock is taken per packet, never across the whole job, so
     * rotation/close can interleave. All failures are contained: the
     * recording continues live with a truncated pre-record window, and the
     * cursor is ALWAYS closed (releasing the ring pin — a leaked pin would
     * collapse the NEXT event's pre-record window to keyframes-only).
     */
    private void processFlushHistoryJob(MuxerPacket job) {
        H264ByteRingBuffer.Cursor cursor = job.historyCursor;
        java.util.List<AacCircularBuffer.Packet> stagedAudio = job.historyAudio;
        job.historyCursor = null;
        job.historyAudio = null;
        int selectedCount = cursor != null ? cursor.remaining() : 0;
        int flushedCount = 0;
        long flushedSpanUs = 0L;
        String videoStopReason = null;
        boolean videoFlushComplete = false;
        try {
            if (cursor != null) {
                try {
                    while (flushedCount < selectedCount) {
                        // Writer shutdown check: stopDiskWriterThread flips
                        // diskWriterRunning and interrupts this thread, then
                        // joins for only 2s — under slow SD this loop could
                        // otherwise outlive the join and race close/release
                        // against the muxer. Bail out; the finally below
                        // closes the cursor and clears flushInProgress.
                        if (!diskWriterRunning
                                || Thread.currentThread().isInterrupted()) {
                            videoStopReason = "writer shutdown";
                            break;
                        }
                        int sz = cursor.peekSize();
                        if (sz <= 0) break;
                        if (historyReadBuffer == null
                                || historyReadBuffer.capacity() < sz) {
                            historyReadBuffer = ByteBuffer.allocateDirect(
                                    Math.max(sz, historyReadBuffer == null
                                        ? 256 * 1024
                                        : historyReadBuffer.capacity() * 2));
                        }
                        historyReadBuffer.position(0);
                        historyReadBuffer.limit(historyReadBuffer.capacity());
                        if (!cursor.next(historyReadBuffer, historyReadInfo)) {
                            // Aborted (pin broken) or exhausted.
                            break;
                        }
                        synchronized (muxerLock) {
                            if (!muxerStarted || muxer == null) {
                                videoStopReason = "muxer closed";
                                break;
                            }
                            historyReadBuffer.position(0);
                            historyReadBuffer.limit(historyReadInfo.size);
                            writeRebased(muxer, trackIndex,
                                    historyReadBuffer, historyReadInfo);
                            recordedFrames++;
                            flushedSpanUs = writtenVideoSpanUs;
                            lastDiskWrittenMs = System.currentTimeMillis();
                        }
                        flushedCount++;
                    }
                    videoFlushComplete = selectedCount > 0 && flushedCount == selectedCount;
                    if (!videoFlushComplete && videoStopReason == null) {
                        // Both an incoming keyframe and a ring reset can invalidate a pin.
                        videoStopReason = cursor.aborted() ? "cursor invalidated" : "cursor ended";
                    }
                } catch (Throwable t) {
                    // Catch Throwable, not Exception: an OOMError inside
                    // cursor.next()/put() must not leave the pin stuck on an
                    // orphaned cursor (the producer would refuse to evict
                    // P-frames until the next encoder reinit, silently
                    // collapsing the pre-record window to keyframes-only).
                    // The cursor is closed in the finally below; recording
                    // continues with a truncated pre-record window — exactly
                    // the right degraded behaviour.
                    videoStopReason = "write failure";
                    logger.error("Pre-record history write failed at packet "
                        + flushedCount + " — partial history, continuing recording: "
                        + t.getMessage());
                } finally {
                    cursor.close();
                }
            }
            if (stagedAudio != null && !stagedAudio.isEmpty()) {
                if (videoFlushComplete) {
                    int audioCount = 0;
                    String audioStopReason = "packets rejected";
                    try {
                        for (AacCircularBuffer.Packet ap : stagedAudio) {
                            // Same writer-shutdown bail-out as the video loop.
                            if (!diskWriterRunning
                                    || Thread.currentThread().isInterrupted()) {
                                audioStopReason = "writer shutdown";
                                break;
                            }
                            int len = ap.data.length;
                            if (historyReadBuffer == null
                                    || historyReadBuffer.capacity() < len) {
                                historyReadBuffer =
                                    ByteBuffer.allocateDirect(Math.max(len, 256 * 1024));
                            }
                            historyReadBuffer.clear();
                            historyReadBuffer.put(ap.data);
                            historyReadBuffer.flip();
                            historyReadInfo.set(0, len, ap.ptsUs, 0);
                            synchronized (muxerLock) {
                                if (!muxerStarted || muxer == null
                                        || audioTrackIndex < 0 || audioConfig == null) {
                                    audioStopReason = "audio track unavailable";
                                    break;
                                }
                                if (writeRebasedAudio(muxer, audioTrackIndex,
                                        historyReadBuffer, historyReadInfo)) {
                                    audioCount++;
                                }
                            }
                        }
                    } catch (Throwable t) {
                        audioStopReason = "write failure";
                        logger.warn("History audio write failed after "
                            + audioCount + " packets: " + t.getMessage());
                    }
                    String audioResult = audioCount + "/" + stagedAudio.size()
                        + " audio packets written";
                    if (audioCount == stagedAudio.size()) {
                        logger.info("Pre-record audio complete: " + audioResult);
                    } else {
                        logger.warn("Pre-record audio incomplete: " + audioResult
                            + "; " + audioStopReason);
                    }
                } else {
                    logger.warn("Audio pre-record discarded: matching video history incomplete");
                }
            }
            if (cursor != null) {
                String historyResult = flushedCount + "/" + selectedCount
                    + " video packets written, span=" + flushedSpanUs / 1000L + "ms";
                if (videoFlushComplete) {
                    logger.info("Pre-record history complete: " + historyResult);
                } else {
                    logger.warn("Pre-record history incomplete: " + historyResult
                        + "; " + videoStopReason);
                }
            }
        } finally {
            flushInProgress = false;
        }
    }

    /**
     * Returns a drained queue entry to its owner: a FLUSH_HISTORY job's
     * cursor is closed (releasing the ring pin) and flushInProgress is
     * cleared; an unexecuted ROTATE ticket's payload is recycled (arm-flag
     * cleanup stays with the drain context); regular data packets go back to
     * the pool. Every path that empties {@link #muxerWriteQueue} without
     * writing (writer abort, close flush, writer teardown) must use this
     * instead of calling releaseMuxerPacket directly.
     */
    private void discardQueuedPacket(MuxerPacket packet) {
        if (packet.isFlushHistory()) {
            H264ByteRingBuffer.Cursor c = packet.historyCursor;
            packet.historyCursor = null;
            packet.historyAudio = null;
            if (c != null) {
                try { c.close(); } catch (Throwable ignored) {}
            }
            flushInProgress = false;
            logger.warn("FLUSH_HISTORY job discarded unprocessed — cursor closed "
                + "(pre-record window lost for this event)");
            return;
        }
        if (packet.trackKind == TRACK_KIND_ROTATE) {
            // Unexecuted rotation ticket drained during teardown. Release the
            // payload only — arm-flag cleanup belongs to the drain CONTEXT
            // (close / writer abort / trigger boundary reset), which knows
            // whether the live arm is its own or a successor recording's.
            logger.warn("ROTATE ticket discarded unprocessed (teardown drain)");
            releaseMuxerPacket(packet);
            return;
        }
        releaseMuxerPacket(packet);
    }
    
    /**
     * Internal drain method called by background thread.
     * Handles all encoder output and SD card I/O.
     *
     * @return number of encoded video/audio frames drained from the encoder
     *         on this call. Used by the drainer loop's adaptive backoff
     *         (Fix H1): zero means we can sleep before the next call;
     *         non-zero means another packet may be immediately available
     *         and we should re-enter without sleeping. Pre-record flush
     *         packets and CODEC_CONFIG packets are NOT counted (they're
     *         not new frames produced by the encoder this tick).
     */
    private int drainEncoderInternal() {
        return drainEncoderInternal(SYNC_DRAIN_DEQUEUE_TIMEOUT_US, false);
    }

    /**
     * True when a pass's first, blocking dequeue really waited in the codec:
     * it timed out with nothing to hand back after most of its timeout. A codec
     * that answers "try again" early does not count, so the drainer keeps its
     * backoff sleep instead of spinning on it.
     */
    static boolean drainPassWaitedInCodec(int firstResult, long timeoutUs, long waitedNs) {
        return firstResult == MediaCodec.INFO_TRY_AGAIN_LATER
            && timeoutUs > 0
            && waitedNs >= timeoutUs * 1000L / 2L;
    }

    private int drainEncoderInternal(long firstDequeueTimeoutUs, boolean oneFramePerPass) {
        lastDrainPassWaitedInCodec = false;
        if (encoder == null) {
            return 0;
        }
        
        // Pre-record history is no longer flushed here (pre-record/slow-SD
        // fix): the trigger thread hands the pinned ring cursor + staged AAC
        // to the disk writer as a single FLUSH_HISTORY control job, and the
        // WRITER streams the history into the muxer (processFlushHistoryJob).
        // This loop only ever handles live encoder output, so a slow SD card
        // can no longer park the codec drain behind the history write.

        // Check if segment rotation needed (only when actively writing to file).
        // SOTA: rotation requires a live disk writer + drainer; if either is
        // shutting down (e.g., we're inside the synchronous final drain in
        // closeEventRecording) the rotation logic would deadlock or produce a
        // stranded muxer. Skip in that case.
        // Don't rotate if the disk writer has aborted on SD-card death. The
        // hot-swap path would build a new muxer with no consumer (writer
        // already exited), and queued packets would pile up in
        // muxerWriteQueue forever. Stop the recording cleanly instead.
        // (Audit Finding R3.)
        if (writerAbortedCorrupt && isWritingToFile) {
            logger.warn("Writer aborted — stopping recording, no rotation");
            awaitLiveMuxerKeyframe = false;
            videoResyncPending = false;
            // Kill any outstanding rotation arm: the writer that would have
            // executed the ROTATE ticket is dead (a queued ticket is recycled
            // by the writer's own abort drain via discardQueuedPacket).
            rotationAwaitingSplice = false;
            rotationInFlight.set(false);
            // Callback-ownership bump HERE, because this abort path bypasses
            // closeEventRecording entirely: isWritingToFile flips false below,
            // so the owner's subsequent stop call short-circuits and close's
            // post-wait listenerGeneration bump never runs. Without this, a
            // rotation finalizer completing after the abort would deliver its
            // callback into the abort-recovery flow (racing RMM's wedge-cycle
            // cleanup of the same engine state).
            //
            // SINGLE-OWNER RULE: defer to an in-progress close. This branch
            // can fire on the drainer while close sits in its finalizer
            // waits — bumping then would drop the legitimate callbacks those
            // waits exist to deliver. Close performs its own bump (normal
            // post-wait path AND wedge-abort path), so nothing is left
            // unfenced by deferring. Check+bump are ATOMIC under the epoch
            // lock: a bare volatile check could read false, lose the race to
            // close's flag set, and still land the bump inside close's wait
            // window.
            synchronized (listenerEpochLock) {
                if (!closeInProgress) {
                    listenerGeneration++;
                }
            }
            isWritingToFile = false;
            try { com.overdrive.app.server.timeline.RecordingSpanHints.close(outputPath); } catch (Throwable ignored) { }
            recording = false;
            dropPendingSegmentMove();  // this abort bypasses close, which would drop it
            // FIX (audit R2): also propagate the abort up to the wrapper so
            // GpuMosaicRecorder.recording flips false and StorageManager's
            // recordingActive sentinel clears. Without this, RMM's wedge
            // detector continues to read pipeline.isRecording()==true (from
            // the wrapper) even though the encoder side has already given up,
            // and the SD-watchdog's pendingOutputDirOverride never gets
            // consumed because activateMode short-circuits on
            // !shouldRetryActivation.
            // ASYNC dispatch: this branch runs ON the drainer, and listeners
            // respond with stopEventRecording — whose close path joins THIS
            // thread. A synchronous callback would self-join (same false-
            // wedge mechanics as the disk writer's abort site). Uses the
            // generation captured AT THE LATCH — this branch and the writer's
            // site describe the SAME abort, and the once-only gate must see
            // the same stamp even if a close bumped the live generation in
            // between.
            notifyWriterAbortedAsync(writerAbortedErrorMessage != null
                ? writerAbortedErrorMessage
                : "rotation aborted (writerAbortedCorrupt latched)",
                abortGenerationAtLatch);
            return 0;
        }
        // Two-phase rotation liveness: an arm is outstanding but the splice
        // keyframe hasn't arrived (encoder hiccup / dropped setParameters).
        // Re-request on a ROTATION_SYNC_REREQUEST_MS cadence; the current
        // segment keeps recording until a keyframe arrives.
        if (rotationAwaitingSplice && isWritingToFile
                && rotationClockMs() - rotationLastSyncReqMs
                    > ROTATION_SYNC_REREQUEST_MS) {
            rotationLastSyncReqMs = rotationClockMs();
            logger.warn("Rotation splice keyframe not seen "
                + (rotationLastSyncReqMs - rotationArmedAtMs)
                + "ms after arming — re-requesting sync frame");
            requestSyncFrame();
        }
        // Video resync after a refused frame: one paced sync request once the
        // queue has room again, instead of waiting out the natural GOP.
        if (videoResyncPending && isWritingToFile
                && muxerWriteQueue.remainingCapacity() * 4 >= MUXER_WRITE_QUEUE_CAPACITY
                && rotationClockMs() - lastResyncSyncReqMs >= RESYNC_SYNC_REQUEST_INTERVAL_MS) {
            lastResyncSyncReqMs = rotationClockMs();
            requestSyncFrame();
        }
        // Natural rotation tick. Gated on !rotationInFlight so an armed /
        // queued / executing rotation isn't re-logged and re-armed on every
        // ~16 ms drain pass (segmentStartTime only resets at the writer's
        // swap).
        if (isWritingToFile && segmentStartTime > 0 && drainerRunning && diskWriterRunning
                && !writerAbortedCorrupt && !rotationInFlight.get()) {
            long elapsed = System.currentTimeMillis() - segmentStartTime;
            long cachedDuration = segmentDurationMs;
            if (elapsed >= cachedDuration) {
                if (savedFormat == null) {
                    // Encoder hasn't published its format yet — no frames have
                    // been encoded since segment start. rotateSegment() would
                    // bail on savedFormat==null without updating
                    // segmentStartTime, so the drainer
                    // would re-enter this branch on every loop iteration
                    // (~16 ms cadence) and spam the log. Push the timer
                    // forward by a small slice so we re-check in 5 s instead
                    // of spinning. Real recovery is the rest of the audit:
                    // figure out why frames aren't flowing.
                    long now = System.currentTimeMillis();
                    if (now - lastNoFormatRotationLogMs > 30_000) {
                        logger.error("Segment duration reached (" + (elapsed / 1000)
                            + "s) but encoder has not published format — frames are not flowing");
                        lastNoFormatRotationLogMs = now;
                    }
                    segmentStartTime = now - cachedDuration + 5_000;
                } else {
                    logger.info("Segment duration reached (" + (elapsed / 1000) + "s), rotating to new file...");
                    rotateSegment();
                }
            }
        }
        
        MediaCodec.BufferInfo bufferInfo = reusableBufferInfo;

        // FIX H1: track frames produced so the drainer's adaptive backoff
        // can decide whether to skip the empty-tick sleep. We count any
        // outputBufferIndex >= 0 with bufferInfo.size > 0 that is NOT a
        // CODEC_CONFIG (i.e. real coded video/audio). Format-changes and
        // CODEC_CONFIG packets don't count — they don't represent the
        // encoder making forward progress on a frame queue we can drain.
        int framesDrained = 0;

        // SOTA Tier-A: first dequeue uses a short blocking timeout so the
        // drainer wakes the moment the encoder produces a packet (no 16 ms
        // poll-sleep gap between encoder-finish and drain). Subsequent
        // dequeues in the same call stay non-blocking (timeout=0). The close
        // path drains every available packet; a drainer pass stops after one
        // coded frame (oneFramePerPass, end of the loop).
        boolean firstDequeue = true;
        while (true) {
            int outputBufferIndex;
            try {
                long dequeueTimeoutUs = firstDequeue ? firstDequeueTimeoutUs : 0L;
                long waitStartNs = firstDequeue ? System.nanoTime() : 0L;
                outputBufferIndex = encoder.dequeueOutputBuffer(bufferInfo, dequeueTimeoutUs);
                if (firstDequeue) {
                    lastDrainPassWaitedInCodec = drainPassWaitedInCodec(outputBufferIndex,
                        dequeueTimeoutUs, System.nanoTime() - waitStartNs);
                }
                firstDequeue = false;
            } catch (Exception e) {
                // Encoder may have been released
                break;
            }

            if (outputBufferIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                break;  // No more output available
            } else if (outputBufferIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // Format changed - add track to muxer and send SPS/PPS to stream
                MediaFormat format = encoder.getOutputFormat();
                activeOutputMimeType = format.getString(MediaFormat.KEY_MIME);
                // ImageWriter input: retag before any muxer, journal or saved format sees it.
                if (writerSession && !retagWriterFormat(format)) continue;

                // Save format for reuse in subsequent recordings
                if (savedFormat == null) {
                    savedFormat = format;
                    String mime = format.getString(MediaFormat.KEY_MIME);
                    logger.info("Saved encoder format for reuse (codec=" +
                        (mime != null && mime.contains("hevc") ? "H.265" : "H.264") + ", " + width + "x" + height + ", sps level_idc=" + spsLevelIdc(format, mime) + ")");

                    // Notify any waiter (one-shot). This is the canonical
                    // moment isFormatAvailable() flips false→true.
                    FormatAvailableListener l = formatAvailableListener;
                    if (l != null) {
                        formatAvailableListener = null;
                        try { l.onFormatAvailable(); }
                        catch (Exception e) { logger.warn("FormatAvailableListener error: " + e.getMessage()); }
                    }
                }
                
                if (recording && !muxerStarted) {
                    synchronized (muxerLock) {
                        if (muxer != null && !muxerStarted) {
                            trackIndex = muxer.addTrack(format);
                            AudioConfig audioCfg = audioConfig;
                            audioTrackIndex = maybeAddAudioTrack(muxer, audioCfg);
                            muxer.start();
                            muxerStarted = true;
                            openJournalLocked(tempFile, format, audioTrackIndex >= 0 ? audioCfg : null);
                            logger.info("Muxer started (videoTrack=" + trackIndex
                                + ", audioTrack=" + audioTrackIndex + ")");
                        }
                    }
                }
                
                // Every connected sink receives the format before the next
                // packet. The lock also prevents a just-added client from
                // racing a packet dispatch ahead of its SPS/PPS.
                synchronized (streamCallbackLock) {
                    for (StreamCallback callback : streamCallbacks) {
                        sendSpsPps(callback, format);
                    }
                }
                
            } else if (outputBufferIndex >= 0) {
                // Got encoded data. The WHOLE branch is wrapped in a single
                // try/finally so the output buffer is ALWAYS returned to
                // MediaCodec exactly once — an exception (or the
                // CODEC_CONFIG continue) anywhere in the body must never
                // strand a codec buffer: with only 4-10 output slots, a few
                // stranded buffers starve the encoder's input surface and
                // freeze the GL thread.
                try {
                // Body indentation deliberately unchanged (single-purpose
                // wrapper; keeps the diff reviewable).
                ByteBuffer outputBuffer = encoder.getOutputBuffer(outputBufferIndex);

                // CODEC_CONFIG filter. HEVC encoders (notably Adreno 610) can
                // emit a BUFFER_FLAG_CODEC_CONFIG packet at outputBufferIndex
                // >= 0 with bufferInfo.size > 0 and presentationTimeUs = 0
                // — typically right after a format renegotiation, dynamic
                // IDR request, or a camera close-then-reopen. SPS/PPS for
                // the muxer is taken from the saved MediaFormat at trigger
                // time, so a CODEC_CONFIG packet at this site is redundant
                // for the muxer AND has a stale PTS=0 that would inject an
                // out-of-order sample into the queue (corrupting playback
                // the same way the flush-window bug did). Drop it cleanly,
                // release the buffer, and continue.
                //
                // Also drop from the pre-record ring: the ring stores
                // already-decoded-by-format packets, and a stale CODEC_CONFIG
                // with PTS=0 in the ring would fail the cursor's monotonic
                // PTS chain on flush.
                if (outputBuffer != null
                        && (bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    continue;  // finally releases the buffer
                }
                // ImageWriter input: the in-band SPS before each IDR gets the same retag
                // before the ring or any sink copies it. Nothing is written once it failed.
                if (writerSession && outputBuffer != null) {
                    if (writerFailed) continue;
                    if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                        outputBuffer = retagWriterKeyFrame(outputBuffer, bufferInfo);
                        if (outputBuffer == null) continue;
                    }
                }

                if (outputBuffer != null && bufferInfo.size > 0) {
                    // FIX H1: a real coded frame — count it for adaptive backoff.
                    framesDrained++;
                    // FIX (audit R5): stamp last-encoded timestamp for the
                    // wedge ticker. Real coded frames only (CODEC_CONFIG
                    // already filtered above).
                    lastEncodedFrameMs = System.currentTimeMillis();
                    lastEncodedFrameElapsedMs = android.os.SystemClock.elapsedRealtime();
                    PipelineStats.count(PipelineStats.CODEC_OUTPUT);
                    codedFrameCount++;
                    logEncodedFps(lastEncodedFrameElapsedMs);
                    dispatchFreshFrameListener();
                    // ALWAYS add to circular buffer (for pre-record) - unless stream-only mode
                    if (usePreRecordBuffer && preRecordBuffer != null) {
                        preRecordBuffer.add(outputBuffer, bufferInfo);
                    }
                    
                    // PATH A: Write to disk (if event recording active).
                    //
                    // SOTA: Don't write to muxer directly — push to the muxer
                    // write queue. The disk writer thread handles the actual
                    // SD card I/O, preventing I/O stalls from blocking the
                    // encoder dequeue loop. Pooled packet avoids per-frame
                    // ByteBuffer.allocateDirect on the drainer thread (5–50
                    // ms native heap stalls observed during pre-record flush
                    // bursts).
                    //
                    // CRITICAL: do NOT gate on `!flushInProgress`. The previous
                    // version gated live frames behind the flush window, so the
                    // ~30ms of live-encoder output produced WHILE the flush was
                    // streaming the cursor was silently dropped (released back
                    // to the encoder, never enqueued). At 15 fps that's
                    // ~10–30 H.265 frames missing right at the pre-record→live
                    // boundary; the decoder runs out of reference frames and
                    // the playback corrupts at exactly that moment (≈the
                    // pre-record duration, e.g. 6s for the 6.7s pre-record
                    // window we observed).
                    //
                    // Why it's safe to enqueue during flush: the disk writer
                    // is a single thread that drains muxerWriteQueue in FIFO
                    // order. The flush enqueues pre-record packets first; the
                    // drainer at this site enqueues live packets after them.
                    // PTS is monotonic across the boundary (encoder's clock
                    // is the source for pre-record stored PTSs AND live PTSs).
                    // The muxer sees one continuous, ordered stream.
                    boolean writingLive = isWritingToFile && muxerStarted;
                    boolean isKeyFrame = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    boolean oldLaneInput = writingLive && RecordingStartHistory.rejectsInitialVideo(
                            awaitLiveMuxerKeyframe, initialLiveLaneFloorPtsUs, bufferInfo.presentationTimeUs);
                    // A queued keyframe from the retired lane may use the start sync request.
                    // Let the existing paced resync request obtain a fresh keyframe instead.
                    if (oldLaneInput && isKeyFrame) videoResyncPending = true;
                    if (writingLive && !oldLaneInput) {
                        // WRITER-OWNED ROTATION splice capture: an armed
                        // rotation consumes the next KEYFRAME as the ROTATE
                        // ticket's payload (swap command + the new segment's
                        // first sample in ONE queue entry) instead of
                        // enqueueing it as an ordinary packet. Gated on
                        // diskWriterRunning: closeEventRecording runs this
                        // drain loop on the CLOSE thread after the writer
                        // stopped — a ticket queued then would never execute.
                        boolean spliceCaptured = false;
                        if (rotationAwaitingSplice && isKeyFrame && !awaitLiveMuxerKeyframe
                                && diskWriterRunning) {
                            MuxerPacket rot = acquireMuxerPacket(bufferInfo.size);
                            fillMuxerPacket(rot, outputBuffer, bufferInfo);
                            rot.trackKind = TRACK_KIND_ROTATE;
                            rot.rotateGeneration = recordingGeneration;
                            rot.sessionId = recordingSessionId;
                            if (offerControlToQueue(rot)) {
                                // Ownership of the arm transfers to the
                                // queued ticket; the disk writer (or a
                                // teardown drain) settles the gate.
                                rotationAwaitingSplice = false;
                                spliceCaptured = true;
                                videoResyncPending = false;
                            } else {
                                // Full queue with no audio to displace: keep
                                // the arm; the frame is offered as an
                                // ordinary packet below.
                                releaseMuxerPacket(rot);
                            }
                        }
                        boolean videoGated = awaitLiveMuxerKeyframe || videoResyncPending;
                        if (!spliceCaptured && (!videoGated || isKeyFrame)) {
                            MuxerPacket mp = acquireMuxerPacket(bufferInfo.size);
                            fillMuxerPacket(mp, outputBuffer, bufferInfo);
                            boolean admitted = offerMuxerPacket(mp);
                            if (admitted) {
                                if (awaitLiveMuxerKeyframe) {
                                    // Enqueue FIRST, then clear the gate — NO
                                    // muxerLock (pre-record/slow-SD fix): taking
                                    // muxerLock here parked the codec-drain loop
                                    // behind the writer's blocking writeSampleData
                                    // on slow SD cards. FIFO ordering makes the
                                    // lock unnecessary: any audio admitted after
                                    // this gate-clear lands BEHIND the IDR already
                                    // in the queue; audio racing the clear still
                                    // observes the gate and is dropped (same as
                                    // before).
                                    awaitLiveMuxerKeyframe = false;
                                }
                                if (isKeyFrame) {
                                    videoResyncPending = false;
                                }
                            } else if (!awaitLiveMuxerKeyframe) {
                                // Later P-frames reference the refused frame:
                                // skip video until a keyframe is admitted.
                                videoResyncPending = true;
                            }
                        } else if (RecordingStartHistory.countsRecoveryDrop(
                                spliceCaptured, awaitLiveMuxerKeyframe, videoResyncPending)) {
                            noteQueueDrop(TRACK_KIND_VIDEO);
                        }
                    }
                    
                    // PATH B: Send to network (if streaming).
                    // Save+restore position/limit on the original buffer
                    // instead of allocating a fresh ByteBuffer.duplicate()
                    // per packet. Path A (muxer enqueue) finished above; the
                    // callback runs synchronously on this drainer thread and
                    // returns before encoder.releaseOutputBuffer() at the end
                    // of this iteration, so outputBuffer's mutation here is
                    // confined to the current thread and bounded to the
                    // stream-callback duration.
                    StreamCallback[] callbacks;
                    synchronized (streamCallbackLock) {
                        callbacks = streamCallbacks.toArray(new StreamCallback[0]);
                    }
                    if (callbacks.length > 0) {
                        int savedPos = outputBuffer.position();
                        int savedLim = outputBuffer.limit();
                        try {
                            outputBuffer.position(bufferInfo.offset);
                            outputBuffer.limit(bufferInfo.offset + bufferInfo.size);
                            for (StreamCallback callback : callbacks) {
                                try {
                                    callback.onH264Packet(outputBuffer, bufferInfo);
                                } catch (Exception e) {
                                    logger.error("Stream callback error", e);
                                }
                            }
                        } finally {
                            outputBuffer.limit(savedLim);
                            outputBuffer.position(savedPos);
                        }
                    }
                }
                } finally {
                    // ALWAYS release, even if the body threw or bailed via
                    // continue. Wrapped so a concurrent encoder teardown
                    // (IllegalStateException) doesn't mask the body's result;
                    // the loop's next dequeue observes the dead codec and
                    // exits.
                    try {
                        encoder.releaseOutputBuffer(outputBufferIndex, false);
                    } catch (Exception releaseErr) {
                        // Encoder released mid-iteration — nothing to return.
                    }
                }
            }
            // Drainer pass: one coded frame, then return; the next blocking dequeue
            // returns at once if another is ready. Saves the empty dequeue each pass ended with.
            if (oneFramePerPass && framesDrained > 0) break;
        }
        return framesDrained;
    }

    /**
     * Monotonic clock for the rotation arm and sync re-request timers. Package-private
     * seam so unit tests can override it (the android.jar stub for
     * SystemClock throws in the JVM harness). Production behavior is exactly
     * {@code SystemClock.elapsedRealtime()}.
     */
    long rotationClockMs() {
        return android.os.SystemClock.elapsedRealtime();
    }

    /**
     * ARMS a rotation to a new segment file (writer-owned rotation). The
     * actual close-old/open-new swap executes on the DISK WRITER when the
     * splice frame's ROTATE ticket reaches the queue head; this method is
     * non-blocking (volatile writes + one setParameters call — no I/O, no
     * muxerLock) precisely so a storage stall can never park the calling
     * thread (drainer tick / HTTP force path) behind rotation work.
     *
     * <p>The new segment continues the same event — the pre-record buffer is
     * NOT flushed into it.
     */
    private void rotateSegment() {
        if (!isWritingToFile) {
            return;
        }
        if (savedFormat == null) {
            // Can't build a new segment without the encoder's published
            // format; the drainer's rotation-due branch owns log pacing
            // for this state.
            return;
        }
        // Gate concurrent arms (drainer tick vs forceSegmentRotation). Two
        // live arms would produce two ROTATE tickets, and the second swap's
        // "old muxer" would be the first's brand-new (empty) muxer → empty
        // middle .mp4. NO finally-reset here: ownership rides with the arm →
        // queued ticket → disk writer (see the ownership protocol at the
        // rotation field docs).
        if (!rotationInFlight.compareAndSet(false, true)) {
            logger.debug("rotateSegment skipped — another rotation in flight");
            return;
        }
        // MONOTONIC clock (elapsedRealtime), not wall time: a GPS/NTP clock
        // correction stepping the wall clock backward must not postpone the
        // re-request cadence.
        long now = rotationClockMs();
        rotationArmedAtMs = now;
        rotationLastSyncReqMs = now;
        rotationAwaitingSplice = true;
        logger.info("Rotation armed for segment " + segmentNumber
            + " — waiting for splice keyframe");
        // Non-blocking codec nudge (setParameters). The splice IDR both cuts
        // the file at a decodable boundary and, written as the new muxer's
        // first sample, seeds the new segment's PTS origin exactly at the cut.
        requestSyncFrame();
    }

    /**
     * Writer-owned rotation: executes the segment swap on the DISK WRITER
     * thread when a {@link #TRACK_KIND_ROTATE} ticket (queued by the drainer
     * at splice capture) reaches the queue head. FIFO ordering guarantees
     * every old-segment packet was already written to the old muxer — no
     * backlog drain, no seam drops. All rotation storage I/O (MediaMuxer fd
     * open, start(), first-sample write) happens on the one thread that is
     * ALLOWED to block; the drainer no longer touches muxerLock for rotation.
     *
     * <p>The ticket carries the splice frame's bytes; on success that frame
     * becomes the new file's first sample, seeding the rebased PTS origin
     * exactly at the cut. On any failure the OLD muxer stays (or is restored
     * as) the active write target and the drainer tick re-arms after
     * {@link #ROTATION_RETRY_BACKOFF_MS}.
     *
     * <p>Always consumes the ticket (payload back to the pool). A ticket
     * whose swap does not commit has its frame written to the segment it was
     * cut from, which stays the target of the frames queued behind it. Clears
     * {@link #rotationInFlight} on every path except a stale-generation
     * ticket, where the arm flags are left untouched because they belong to
     * the successor recording (close already cleared the stale arm).
     */
    private void handleWriterRotatePacket(MuxerPacket ticket) {
        try {
            handleWriterRotatePacketInner(ticket);
        } catch (Throwable t) {
            // Containment: an unexpected throw must not bubble into the disk
            // writer's consecutive-failure abort accounting (the loop already
            // nulled its packet reference), and must never leave the rotation
            // gate latched forever.
            logger.error("Writer-side rotation failed unexpectedly: " + t.getMessage(), t);
            rotationInFlight.set(false);
        } finally {
            try { writeTicketToItsSegment(ticket); } catch (Throwable ignored) {}
            try { releaseMuxerPacket(ticket); } catch (Throwable ignored) {}
            SegmentMove move = takenSegmentMove;
            if (move != null) {
                takenSegmentMove = null;
                move.done.countDown();  // outcome was set by the swap (FAILED unless it said otherwise)
            }
        }
    }

    /**
     * Writes an unspliced ticket's frame into the live muxer, where the frames
     * queued behind it go, as long as that is still the ticket's recording.
     */
    private void writeTicketToItsSegment(MuxerPacket ticket) {
        if (ticket.sessionId < 0) return;
        synchronized (muxerLock) {
            if (ticket.sessionId != recordingSessionId || !muxerStarted || muxer == null
                    || !isWritingToFile || trackIndex < 0 || ticket.data == null) {
                ticket.sessionId = -1;
                return;
            }
            try {
                ticket.rewindForWrite();
                writeRebased(muxer, trackIndex, ticket.data, ticket.info, ticket.drainUs);
                recordedFrames++;
                lastDiskWrittenMs = System.currentTimeMillis();
            } catch (Exception e) {
                logger.warn("Splice frame write to the continuing segment failed: "
                    + e.getMessage());
            } finally {
                ticket.sessionId = -1;
            }
        }
    }

    private void handleWriterRotatePacketInner(MuxerPacket ticket) {
        // Stale ticket from a previous recording (close + retrigger while the
        // writer was blocked with this ticket already dequeued): DO NOT touch
        // the arm flags — any current arm state belongs to the successor
        // recording.
        if (ticket.rotateGeneration != recordingGeneration) {
            logger.warn("Stale ROTATE ticket discarded (gen " + ticket.rotateGeneration
                + " != live " + recordingGeneration + ")");
            return;
        }
        if (!isWritingToFile) {
            // Recording ended between splice capture and ticket processing.
            // Same generation ⇒ this ticket's own arm is the one being
            // abandoned, so clearing the gate is safe.
            rotationInFlight.set(false);
            return;
        }

        logger.info("Rotating segment " + segmentNumber
            + " — writer-side swap at splice frame");

        // Capture old segment identity for the background finalizer.
        final File oldTemp = tempFile;
        final String oldOutputPath = outputPath;
        final int oldSegmentNumber = segmentNumber;

        // === Step 1: pre-construct the new muxer OFF the lock ===
        // segmentNumber is bumped INSIDE the locked section below, only after
        // the liveness/generation re-check passes — bumping here would
        // corrupt a successor recording's counter if this rotation is
        // abandoned (close + retrigger can land during the blocking muxer
        // construction). nextSegmentPath reads segmentNumber only for the
        // rare same-second disambiguation suffix; pre-bump value is fine.
        //
        // Geo stash/refresh + setLocation ALSO moved into the locked section:
        // mutating closedStartGeo*/startGeo* before the swap is committed
        // corrupted the CONTINUING segment's geo on every failed rotation,
        // and could race a successor trigger's own location capture.
        // A requested folder move is tried on this segment only. If it fails, the current segment
        // keeps going (no retry backoff, so no extra cut) and the requester sees FAILED.
        final SegmentMove move = takeSegmentMove(ticket);
        final String movedBasePath = (move != null) ? rebasedSegmentPath(move.dir) : null;
        String newPath = nextSegmentPath(movedBasePath != null ? movedBasePath : segmentBasePath);
        File newTempFile = new File(newPath + ".tmp");
        MediaMuxer newMuxer = null;
        int newTrackIndex = -1;
        int newAudioTrackIndex = -1;
        AudioConfig newAudioCfg = audioConfig;

        try {
            newMuxer = RemovableStorageFs.newMuxer(new java.io.File(newTempFile.getAbsolutePath()), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (savedFormat != null) {
                newTrackIndex = newMuxer.addTrack(savedFormat);
                // Re-evaluate audio for the new segment so a mid-recording
                // toggle flip OR a fresh CSD upload from the app takes
                // effect at the rotation boundary.
                newAudioTrackIndex = maybeAddAudioTrack(newMuxer, newAudioCfg);
            } else {
                logger.error("Cannot rotate: savedFormat is null (encoder hasn't published format)");
                try { newMuxer.release(); } catch (Exception ignored) {}
                abortRotationKeepOldSegment(newTempFile, move == null);
                return;
            }
        } catch (Exception e) {
            logger.error("Failed to pre-construct new segment muxer: " + e.getMessage(), e);
            // Release a muxer whose CONSTRUCTOR succeeded but whose
            // addTrack/audio wiring threw — otherwise its fd leaks until GC.
            if (newMuxer != null) {
                try { newMuxer.release(); } catch (Exception ignored) {}
            }
            if (isEnospc(e)) {
                // The next rotation attempt (seconds away) lands in the freed entries.
                try {
                    com.overdrive.app.storage.StorageManager.getInstance()
                            .relieveFolderEntries(newTempFile.getParentFile(), true);
                } catch (Throwable ignored) {
                    // StorageManager may not be initialised in every process.
                }
            }
            abortRotationKeepOldSegment(newTempFile, move == null);
            return;
        }

        // === Writer-side lock window: verify, stash, swap, first write ===
        //
        // No backlog drain here: this code runs on the DISK WRITER itself,
        // and the ROTATE ticket's FIFO position guarantees every packet
        // queued before the splice has already been written into the old
        // muxer. Nothing is dropped at the seam.
        final MediaMuxer oldMuxer;
        final int oldRecordedFrames;
        final int oldLensRawFrames;
        final int oldLensOtherFrames;
        final int oldLensStripFrames;
        final long oldFirstPtsUs;
        final long oldLastPtsUs;
        final long oldSegStartWallMs;
        final long listenerGenAtCommit;
        final SegmentListener listenerAtCommit;
        final com.overdrive.app.geo.GeoSnapshot closedGeoAtCommit;
        SegmentJournal retiredJournal;
        File retiredPendingTmp;
        MediaFormat retiredPendingFormat;
        AudioConfig retiredPendingAudio;
        synchronized (muxerLock) {
            // COMMIT-POINT CAPTURE for the finalizer's callback fencing —
            // taken BEFORE the liveness re-check below, deliberately. The
            // ordering invariant that makes this safe: every close bumps
            // recordingGeneration at ENTRY, strictly before it ever bumps
            // listenerGeneration (wedge-abort or post-wait). So:
            //   - capture BEFORE close's listener bump → the fence drops the
            //     late callback (captured epoch < live epoch);
            //   - capture AFTER close's listener bump → close entered before
            //     it, so recordingGeneration is already bumped and the
            //     re-check below abandons this rotation outright.
            // Capturing AFTER the re-check (the previous layout) left a hole:
            // a writer descheduled between re-check and capture for close's
            // full join budget would capture the post-bump epoch with the
            // re-check already passed — both fence sides poisoned alike.
            final long lgAtCommit;
            final SegmentListener slAtCommit;
            synchronized (listenerEpochLock) {
                lgAtCommit = listenerGeneration;
                slAtCommit = segmentListener;
            }
            listenerGenAtCommit = lgAtCommit;
            listenerAtCommit = slAtCommit;

            // AUTHORITATIVE liveness re-check. closeEventRecording bumps
            // recordingGeneration at ENTRY and holds muxerLock for its final
            // flush + muxer stop; if close got ahead of us on either, this
            // rotation must abandon — swapping a fresh muxer into a closed
            // (or successor) recording would strand it with no owner.
            // !diskWriterRunning covers the teardown window where the stop
            // request has been issued but this thread is still draining its
            // backlog: committing a swap then would spawn a finalizer close
            // may no longer be waiting for.
            if (!isWritingToFile || !muxerStarted || muxer == null
                    || !diskWriterRunning
                    || ticket.rotateGeneration != recordingGeneration) {
                logger.warn("Rotation abandoned at swap — recording closed or"
                    + " superseded (ticket gen " + ticket.rotateGeneration
                    + ", live gen " + recordingGeneration + ")");
                try { newMuxer.release(); } catch (Exception ignored) {}
                if (RemovableStorageFs.exists(newTempFile)) RemovableStorageFs.delete(newTempFile);
                if (move != null) move.outcome = SegmentMove.NOT_TAKEN;  // the recording ended, not the card
                // No segmentNumber back-out: the bump only happens below,
                // after this re-check passes.
                if (ticket.rotateGeneration == recordingGeneration) {
                    // Same generation ⇒ this ticket's own arm is being
                    // abandoned; a stale ticket's flags belong to a successor.
                    rotationInFlight.set(false);
                }
                return;
            }

            // Stash the old muxer + its stats for the background finalizer,
            // plus the full pre-swap PTS/identity/geo state so any failure
            // below can ROLL BACK to the old muxer with nothing corrupted.
            // Anything updated on `this.*` past this point belongs to the
            // new segment.
            oldMuxer = muxer;
            oldRecordedFrames = recordedFrames;
            oldLensRawFrames = segLensRawFrames;
            oldLensOtherFrames = segLensOtherFrames;
            oldLensStripFrames = segLensStripFrames;
            oldFirstPtsUs = firstFramePtsUs;
            oldLastPtsUs = lastFramePtsUs;
            final int oldTrackIndexStash = trackIndex;
            final int oldAudioTrackIndexStash = audioTrackIndex;
            final long oldPtsOriginUs = ptsOriginUs;
            final long oldLastSourcePtsUs = lastSourcePtsUs;
            final long oldLastSourceDrainUs = lastSourceDrainUs;
            final long oldLastAudioPtsUs = lastAudioPtsUs;
            final long oldSegmentStartTime = segmentStartTime;
            oldSegStartWallMs = oldSegmentStartTime;
            final long oldLastDiskWrittenMs = lastDiskWrittenMs;
            final double prevStartGeoLat = startGeoLat;
            final double prevStartGeoLng = startGeoLng;
            final float  prevStartGeoAccuracy = startGeoAccuracy;
            final long   prevStartGeoAgeMs = startGeoAgeMs;
            final long   prevStartGeoCapturedAtMs = startGeoCapturedAtMs;
            final double prevClosedGeoLat = closedStartGeoLat;
            final double prevClosedGeoLng = closedStartGeoLng;
            final float  prevClosedGeoAccuracy = closedStartGeoAccuracy;
            final long   prevClosedGeoAgeMs = closedStartGeoAgeMs;
            final long   prevClosedGeoCapturedAtMs = closedStartGeoCapturedAtMs;

            // Stash the OUTGOING segment's start-geo (read by the finalizer's
            // scheduling-time snapshot and the engine's segment listener via
            // getClosedStartGeo*()), then refresh the active fields for the
            // NEW segment. Under muxerLock the re-check above guarantees the
            // recording is live and close/trigger are excluded, so these
            // writes can't race a successor's capture; the failure paths
            // below restore both sets so an aborted rotation leaves the
            // continuing segment's geo untouched.
            closedStartGeoLat          = startGeoLat;
            closedStartGeoLng          = startGeoLng;
            closedStartGeoAccuracy     = startGeoAccuracy;
            closedStartGeoAgeMs        = startGeoAgeMs;
            closedStartGeoCapturedAtMs = startGeoCapturedAtMs;
            captureStartLocationSnapshot();
            // Immutable closed-segment geo for the finalizer, built at the
            // commit point alongside the epoch/listener captures above.
            closedGeoAtCommit = hasClosedStartGeo()
                ? new com.overdrive.app.geo.GeoSnapshot(
                        closedStartGeoLat, closedStartGeoLng,
                        closedStartGeoAccuracy, closedStartGeoAgeMs,
                        closedStartGeoCapturedAtMs, 0L)
                : null;

            // ISO 6709 geotag for the new segment (must precede start()).
            // The explicit per-flow preference controls MP4 metadata;
            // JSON place tagging may be enabled independently.
            try {
                String geoFlow = inferGeocodingFlow(outputPath);
                if (com.overdrive.app.config.UnifiedConfigManager
                            .isClipLocationMetadataEnabledForFlow(geoFlow)
                        && !Double.isNaN(startGeoLat) && !Double.isNaN(startGeoLng)) {
                    float lat = (float) Math.max(-90.0, Math.min(90.0, startGeoLat));
                    float lng = (float) Math.max(-180.0, Math.min(180.0, startGeoLng));
                    newMuxer.setLocation(lat, lng);
                }
            } catch (Throwable geoErr) {
                logger.warn("Rotation MediaMuxer.setLocation failed: " + geoErr.getMessage());
            }

            try {
                newMuxer.start();
            } catch (Exception e) {
                logger.error("Failed to start new segment muxer: " + e.getMessage(), e);
                // Old muxer stays the active target; the old segment simply
                // continues until the drainer re-arms after the backoff.
                // Restore the geo sets mutated above.
                startGeoLat = prevStartGeoLat;
                startGeoLng = prevStartGeoLng;
                startGeoAccuracy = prevStartGeoAccuracy;
                startGeoAgeMs = prevStartGeoAgeMs;
                startGeoCapturedAtMs = prevStartGeoCapturedAtMs;
                closedStartGeoLat = prevClosedGeoLat;
                closedStartGeoLng = prevClosedGeoLng;
                closedStartGeoAccuracy = prevClosedGeoAccuracy;
                closedStartGeoAgeMs = prevClosedGeoAgeMs;
                closedStartGeoCapturedAtMs = prevClosedGeoCapturedAtMs;
                try { newMuxer.release(); } catch (Exception ignored) {}
                abortRotationKeepOldSegment(newTempFile, move == null);
                return;
            }

            // Hot-swap: this.muxer now points at the new muxer. Reset the
            // per-segment counters (captured above) — ptsOriginUs especially,
            // so the carried splice frame written below seeds the new
            // segment's own PTS=0 origin exactly at the cut.
            muxer = newMuxer;
            trackIndex = newTrackIndex;
            audioTrackIndex = newAudioTrackIndex;
            muxerStarted = true;
            tempFile = newTempFile;
            outputPath = newPath;
            segmentNumber++;  // committed with the swap; rollback decrements
            recordedFrames = 0;
            segLensRawFrames = 0;
            segLensOtherFrames = 0;
            segLensStripFrames = 0;
            firstFramePtsUs = -1;
            lastFramePtsUs = -1;
            writtenVideoSpanUs = -1L;
            ptsOriginUs = -1;
            lastSourcePtsUs = -1;
            lastSourceDrainUs = -1;
            lastAudioPtsUs = -1L;
            // Re-seed the disk-write clock on rotation so the new segment
            // gets a fresh grace window (mirrors the trigger-open seed).
            lastDiskWrittenMs = System.currentTimeMillis();
            segmentStartTime = System.currentTimeMillis();
            retiredJournal = activeJournal;
            retiredPendingTmp = journalPendingTmp;
            retiredPendingFormat = journalPendingFormat;
            retiredPendingAudio = journalPendingAudio;
            activeJournal = null;
            journalPendingTmp = newTempFile;
            journalPendingFormat = savedFormat;
            journalPendingAudio = newAudioTrackIndex >= 0 ? newAudioCfg : null;

            // First write: the carried splice frame becomes the new file's
            // first sample. writeRebased THROWS on failure — roll the entire
            // swap back so the writer keeps a valid target (the old muxer,
            // still un-stopped) and the old segment continues.
            try {
                ticket.rewindForWrite();
                writeRebased(muxer, trackIndex, ticket.data, ticket.info, ticket.drainUs);
                long lensCut = lensCutPendingPts.get();
                if (lensCut != Long.MIN_VALUE && ticket.info.presentationTimeUs >= lensCut) {
                    lensCutPendingPts.compareAndSet(lensCut, Long.MIN_VALUE);
                }
                ticket.sessionId = -1;  // spliced: the frame now belongs to the new segment
                recordedFrames = 1;
                lastDiskWrittenMs = System.currentTimeMillis();
                if (movedBasePath != null) {
                    segmentBasePath = movedBasePath;
                    move.outcome = SegmentMove.MOVED;  // committed: the file is in the new folder
                }
            } catch (Exception e) {
                logger.error("First write to new segment failed — rolling back"
                    + " to old muxer: " + e.getMessage());
                muxer = oldMuxer;
                trackIndex = oldTrackIndexStash;
                audioTrackIndex = oldAudioTrackIndexStash;
                muxerStarted = true;
                tempFile = oldTemp;
                outputPath = oldOutputPath;
                segmentNumber--;  // back out the swap-committed bump
                recordedFrames = oldRecordedFrames;
                segLensRawFrames = oldLensRawFrames;
                segLensOtherFrames = oldLensOtherFrames;
                segLensStripFrames = oldLensStripFrames;
                firstFramePtsUs = oldFirstPtsUs;
                lastFramePtsUs = oldLastPtsUs;
                writtenVideoSpanUs = oldFirstPtsUs >= 0 && oldLastPtsUs >= oldFirstPtsUs
                        ? oldLastPtsUs - oldFirstPtsUs : -1L;
                ptsOriginUs = oldPtsOriginUs;
                lastSourcePtsUs = oldLastSourcePtsUs;
                lastSourceDrainUs = oldLastSourceDrainUs;
                lastAudioPtsUs = oldLastAudioPtsUs;
                segmentStartTime = oldSegmentStartTime;
                lastDiskWrittenMs = oldLastDiskWrittenMs;
                startGeoLat = prevStartGeoLat;
                startGeoLng = prevStartGeoLng;
                startGeoAccuracy = prevStartGeoAccuracy;
                startGeoAgeMs = prevStartGeoAgeMs;
                startGeoCapturedAtMs = prevStartGeoCapturedAtMs;
                closedStartGeoLat = prevClosedGeoLat;
                closedStartGeoLng = prevClosedGeoLng;
                closedStartGeoAccuracy = prevClosedGeoAccuracy;
                closedStartGeoAgeMs = prevClosedGeoAgeMs;
                closedStartGeoCapturedAtMs = prevClosedGeoCapturedAtMs;
                if (activeJournal != null) activeJournal.abandon();
                activeJournal = retiredJournal;
                journalPendingTmp = retiredPendingTmp;
                journalPendingFormat = retiredPendingFormat;
                journalPendingAudio = retiredPendingAudio;
                try { newMuxer.stop(); } catch (Exception ignored) {}
                try { newMuxer.release(); } catch (Exception ignored) {}
                abortRotationKeepOldSegment(newTempFile, move == null);
                return;
            }
        }
        if (retiredJournal != null) retiredJournal.close();

        // Swap committed. Release the gate BEFORE the housekeeping below so
        // an exception in finalize/verify can never latch rotation shut.
        rotationInFlight.set(false);
        // Splice frame's capture time: the writer runs behind by any SD backlog.
        try {
            com.overdrive.app.server.timeline.RecordingSpanHints.close(oldOutputPath);
            long tlBacklogMs = ticket.drainUs > 0 ? Math.max(0L, System.nanoTime() / 1000L - ticket.drainUs) / 1000L : 0L;
            com.overdrive.app.server.timeline.RecordingSpanHints.open(newPath, null, System.currentTimeMillis() - tlBacklogMs);
        } catch (Throwable ignored) { }
        logger.info("Segment " + segmentNumber + " started: " + newTempFile.getName()
            + " (keyframe splice)");
        if (move != null) {
            logger.info("Segment " + segmentNumber + " moved to " + newTempFile.getParent());
        }

        // Hand the old muxer to the background finalizer. stop() takes
        // 50-200 ms (writes the moov atom); rename blocks on metadata — both
        // stay off the writer's per-packet path.
        //
        // Snapshot writerAbortedCorrupt at rotation time (audit Finding R2:
        // the live volatile is shared across all in-flight finalizers; a
        // later transient hiccup must not poison this fine segment).
        rememberLensTag(oldOutputPath, oldLensRawFrames > oldLensOtherFrames,
                oldLensStripFrames * 2 > oldLensRawFrames, oldSegStartWallMs);
        finalizeOldSegmentAsync(oldMuxer, oldTemp, oldOutputPath,
                oldSegmentNumber, oldRecordedFrames, oldFirstPtsUs, oldLastPtsUs,
                writerAbortedCorrupt, new File(newPath),
                listenerAtCommit, closedGeoAtCommit, listenerGenAtCommit);

        // forceSegmentRotation's audio verification, against POST-swap state
        // (the old synchronous check right after rotateSegment() returned
        // would read the OUTGOING segment's audioTrackIndex now that
        // rotation is asynchronous).
        if (pendingForceAudioVerify) {
            pendingForceAudioVerify = false;
            if (newAudioTrackIndex < 0 && hasAudioConfig()) {
                logger.info("force-rotation verify: new segment has no audio track"
                    + " — scheduling 1.5s follow-up rotation");
                scheduleForceAudioFollowUp();
            }
        }
    }

    /**
     * Common cleanup for a failed writer-side rotation where the OLD segment
     * remains (or was restored as) the active write target. Deletes the
     * orphan tmp, clears the rotation gate (the ticket's frame goes to the
     * old segment via handleWriterRotatePacket), and (optionally) pushes the
     * drainer's re-arm out by
     * {@link #ROTATION_RETRY_BACKOFF_MS} — field logs showed rotation
     * retries spinning at drainer-tick cadence during an SD stall without
     * this. segmentNumber is NOT touched here: the bump commits with the
     * swap, and only the first-write rollback (which restores the pre-swap
     * state inline) backs it out.
     */
    private void abortRotationKeepOldSegment(File newTempFile, boolean applyBackoff) {
        if (newTempFile != null && RemovableStorageFs.exists(newTempFile)) {
            try { RemovableStorageFs.delete(newTempFile); } catch (Throwable ignored) {}
        }
        if (applyBackoff) {
            segmentStartTime = System.currentTimeMillis() - segmentDurationMs
                + ROTATION_RETRY_BACKOFF_MS;
        }
        rotationInFlight.set(false);
    }

    /**
     * Single-shot 1.5 s follow-up rotation for the force-rotation audio
     * verification (scheduled by the disk writer post-swap when the new
     * segment failed to pick up an audio track despite a live audio config).
     * The delay lets the next AAC DATA packet trigger AacIngestServer's
     * identity-changed replay so audio is wired up by the time the follow-up
     * rotation's muxer is constructed. Re-checks everything at fire time
     * under startStopLock; daemon thread so JVM shutdown never blocks on it.
     */
    private void scheduleForceAudioFollowUp() {
        Thread followup = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                synchronized (startStopLock) {
                    if (!isWritingToFile) return;
                    // Already wired up by the next natural rotation tick or
                    // by another forceSegmentRotation call.
                    if (audioTrackIndex >= 0) return;
                    // Audio gone again — nothing to gain by rotating.
                    if (!hasAudioConfig()) return;
                    rotateSegment();
                    logger.info("forceSegmentRotation follow-up fired");
                }
            }
        }, "ForceRotateFollowup");
        followup.setDaemon(true);
        followup.start();
    }

    /**
     * Background worker that runs muxer.stop() + release() + rename for the
     * old segment after the hot-swap. Idempotent rename failure handling and
     * SegmentListener notification mirror the synchronous path's logic.
     *
     * Exceptions inside this lambda are logged and swallowed — the rotation
     * has already succeeded for the new segment by the time we get here, so
     * a finalizer failure shouldn't crash the process.
     */
    private void finalizeOldSegmentAsync(final MediaMuxer oldMuxer,
                                         final File oldTemp, final String oldOutputPath,
                                         final int oldSegmentNumber, final int oldRecordedFrames,
                                         final long oldFirstPtsUs, final long oldLastPtsUs,
                                         final boolean wasAbortedAtRotation,
                                         final File newSegmentFile,
                                         final SegmentListener listenerAtCommit,
                                         final com.overdrive.app.geo.GeoSnapshot closedGeoAtCommit,
                                         final long listenerGenerationAtCommit) {
        // The listener, closed-segment geo, and callback-ownership epoch are
        // COMMIT-POINT captures passed in by the rotation handler (taken
        // under muxerLock right after its authoritative re-check, BEFORE the
        // blocking muxer I/O). Capturing them here at scheduling time was a
        // fence bypass: a writer wedged inside start()/first-write can be
        // out-waited by a wedge-aborting close that bumps the epoch — a
        // scheduling-time capture then reads the POST-bump epoch and the
        // late callback sails through dispatchSegmentClosedFenced into a
        // terminal (or successor) recording's engine state.
        // Dispatch-order ticket. Callbacks must reach the engine in segment
        // order, but native finalization must NOT be serialized (a wedged
        // stop() on dead storage would head-of-line-block every later
        // finalizer, leaking muxers and .tmp files across successor
        // recordings). Per-rotation threads keep finalization isolated; the
        // sequenced gate in deliverSegmentClosedInOrder orders ONLY the
        // callback hand-off.
        final long dispatchSeq;
        synchronized (finalizerDispatchLock) {
            dispatchSeq = ++finalizerSeqLast;
            if (listenerGenerationAtCommit > finalizerLastScheduledGen) {
                // Strictly ADVANCING generations only: a stale finalizer
                // scheduling LATE (wedged writer, old epoch) must not
                // re-trigger the supersede and wipe out a successor's
                // pending range.
                finalizerLastScheduledGen = listenerGenerationAtCommit;
                // First finalizer of a new callback-ownership generation:
                // the entire previous seq range belongs to a dead recording
                // whose callbacks the fence will drop anyway. Supersede it
                // NOW so this recording's callbacks never queue behind a
                // dead recording's wedged stragglers (and so a doomed waiter
                // wakes and drops immediately instead of colliding with
                // close's finalizer budgets 5 s later).
                if (finalizerDispatchedUpTo < dispatchSeq - 1) {
                    finalizerDispatchedUpTo = dispatchSeq - 1;
                    finalizerDispatchLock.notifyAll();
                }
            }
        }
        // Increment BEFORE starting the thread so a close() that arrives
        // immediately after this method returns sees the in-flight count.
        inFlightFinalizers.incrementAndGet();
        Thread t = new Thread(() -> {
          try {
            boolean stopOk = false;
            try {
                if (oldMuxer != null) {
                    oldMuxer.stop();
                    stopOk = true;
                }
            } catch (Exception e) {
                logger.warn("Old-segment muxer.stop error: " + e.getMessage());
            }
            try {
                if (oldMuxer != null) oldMuxer.release();
            } catch (Exception e) {
                logger.warn("Old-segment muxer.release error: " + e.getMessage());
            }

            // Use the snapshot taken at rotation time, NOT the live volatile.
            // Otherwise a transient SD-card hiccup that flips the live flag
            // during this finalizer's stop() would also poison the next
            // finalizer's perfectly-fine segment. (Audit Finding R2.)
            boolean segmentBroken = !stopOk || wasAbortedAtRotation;
            try { com.overdrive.app.server.timeline.RecordingSpanHints.close(oldOutputPath); } catch (Throwable ignored) { }
            File finalisedSegment = null;
            if (oldTemp != null && RemovableStorageFs.exists(oldTemp)) {
                if (!segmentBroken && oldRecordedFrames > 0 && RemovableStorageFs.length(oldTemp) > 1024) {
                    File finalFile = new File(oldOutputPath);
                    // Retried only while this recording still owns the segment callback.
                    int renameErrno = renameWithFolderRelief(oldTemp, finalFile,
                            () -> FOLDER_RELIEF_ROTATION_WAIT_MS,
                            () -> listenerGeneration == listenerGenerationAtCommit);
                    if (renameErrno == 0) {
                        finalisedSegment = finalFile;
                        float durationSec = (oldFirstPtsUs >= 0 && oldLastPtsUs > oldFirstPtsUs)
                                ? (oldLastPtsUs - oldFirstPtsUs) / 1_000_000.0f
                                : oldRecordedFrames / (float) fps;
                        logger.info(String.format("Segment %d saved: %s (%d frames, %.1f sec, %d KB)",
                                oldSegmentNumber, finalFile.getName(), oldRecordedFrames,
                                durationSec, RemovableStorageFs.length(finalFile) / 1024));
                        try {
                            com.overdrive.app.storage.StorageManager.getInstance().onFileSaved(finalFile);
                        } catch (Exception e) {
                            logger.warn("onFileSaved error: " + e.getMessage());
                        }

                        // Same eager-seed pattern as the synchronous close
                        // path — rotation produces a finalised .mp4 that
                        // should appear in /api/recordings without waiting
                        // on the FileObserver.
                        try {
                            com.overdrive.app.server.RecordingsIndex.getInstance().upsert(finalFile);
                        } catch (Throwable e) {
                            logger.warn("Index upsert failed for " + finalFile.getName() + ": " + e.getMessage());
                        }

                        // Geo sidecar for non-sentry rotated segments
                        // (cam_*, proximity_*). Sentry segments go via
                        // SurveillanceEngineGpu's listener which writes
                        // the richer v3 sidecar. The CLOSED-segment geo
                        // is in closedStartGeo* (stashed at the top of
                        // the writer-side rotation handler before the
                        // active fields were refreshed for the new
                        // segment). Off-thread executor inside
                        // LocationSidecarWriter.
                        try {
                            String flow = inferGeocodingFlow(finalFile.getName());
                            if (!"surveillance".equals(flow)) {
                                // Commit-point snapshot, NOT the live
                                // closedStartGeo* fields — a later rotation
                                // may have overwritten them by now.
                                com.overdrive.app.geo.GeoSnapshot startGeo =
                                    (closedGeoAtCommit != null)
                                        ? closedGeoAtCommit
                                        : com.overdrive.app.geo.GeoSnapshot.empty();
                                com.overdrive.app.geo.LocationSidecarWriter
                                        .getInstance()
                                        .submit(finalFile, flow, startGeo);
                            }
                        } catch (Throwable e) {
                            logger.warn("Rotation geo sidecar submit failed: "
                                    + e.getMessage());
                        }
                    } else {
                        logger.error("Failed to rename segment " + oldSegmentNumber + " ("
                                + errnoLabel(renameErrno) + ") — deleting orphan");
                        RemovableStorageFs.delete(oldTemp);
                    }
                } else if (segmentBroken) {
                    File broken = new File(oldOutputPath + ".broken");
                    if (!RemovableStorageFs.renameTo(oldTemp, broken)) {
                        logger.warn("Quarantine rename failed; deleting broken tmp: " + oldTemp.getName());
                        RemovableStorageFs.delete(oldTemp);
                    } else {
                        logger.warn("Quarantined broken segment " + oldSegmentNumber
                                + " (stopOk=" + stopOk + ", writerAborted=" + wasAbortedAtRotation
                                + ", " + (RemovableStorageFs.length(broken) / 1024) + " KB): " + broken.getName());
                    }
                } else {
                    logger.warn("Deleting empty segment " + oldSegmentNumber + " tmp file");
                    RemovableStorageFs.delete(oldTemp);
                }

                // Same reason as closeEventRecording: the failure branches unlink a
                // size-counted *.mp4.tmp for a COMPLETE rotated segment, and only
                // the success branch reaches onFileSaved. Without this the reported
                // size keeps counting a segment that is already gone.
                try {
                    com.overdrive.app.storage.StorageManager.getInstance()
                            .invalidateSizeCacheFor(oldTemp);
                } catch (Throwable ignored) {
                    // StorageManager may not be initialised in every process.
                }
            }
            SegmentJournal.deleteFor(oldTemp);

            // Notify the engine after the rename so consumers can read the
            // finalised file. COMMIT-POINT listener + OWNERSHIP FENCE +
            // ORDER GATE — right object, right time, right order (see
            // dispatchSegmentClosedFenced / deliverSegmentClosedInOrder).
            deliverSegmentClosedInOrder(dispatchSeq, listenerAtCommit,
                    listenerGenerationAtCommit, finalisedSegment, newSegmentFile);
          } finally {
            // Decrement and notify any close()/release() waiter. Must be in
            // finally so an exception inside the body still releases the
            // join. Without this, a buggy SegmentListener could lock the
            // pipeline shutdown forever.
            int remaining = inFlightFinalizers.decrementAndGet();
            if (remaining == 0) {
                synchronized (finalizerJoinLock) {
                    finalizerJoinLock.notifyAll();
                }
            }
          }
        }, "GpuSegmentFinalizer-" + oldSegmentNumber);
        t.setDaemon(true);
        // The recording's own file work: muxer stop, rename, index.
        com.overdrive.app.daemon.DaemonThreads.prepare(t,
                com.overdrive.app.daemon.DaemonThreads.Work.RECORDING_IO);
        t.start();
    }

    // ==================== finalizer callback ordering ====================
    // Rotations can be as little as ~1–1.5 s apart (forceSegmentRotation +
    // its audio follow-up), and finalizers run on independent per-rotation
    // threads (deliberately: serializing native finalization on one worker
    // would let a single wedged MediaMuxer.stop() on dead storage
    // head-of-line-block every later finalizer, leaking muxers and .tmp
    // files across successor recordings). So segment N+1's finalizer (tiny
    // file, fast stop) can FINISH before segment N's (large file, slow
    // stop) — and delivering their callbacks in completion order would roll
    // the engine's currentEventFile/timeline state backward. The gate below
    // orders ONLY the callback hand-off: each finalizer waits (bounded) for
    // its predecessor's dispatch, then delivers under the gate's lock. A
    // predecessor wedged past the bound is skipped; when its callback
    // finally arrives it is dropped as superseded (delivering it late would
    // recreate the rollback). Its FILE-side work still completes whenever
    // its stop() unwedges — only the engine callback is sacrificed.
    private final Object finalizerDispatchLock = new Object();
    private long finalizerSeqLast = 0;          // guarded by finalizerDispatchLock
    private long finalizerDispatchedUpTo = 0;   // guarded by finalizerDispatchLock
    // Generation whose finalizers were last scheduled. Lets the FIRST
    // finalizer of a new callback-ownership generation supersede the entire
    // previous seq range at SCHEDULING time (writer thread, no lifecycle
    // locks involved) — a healthy successor recording must never queue
    // behind a dead recording's wedged stragglers.
    private long finalizerLastScheduledGen = 0; // guarded by finalizerDispatchLock
    // Seqs currently READY inside the order gate. On a wait expiry the gate
    // bridges the cursor only up to the LOWEST ready waiter — not to the
    // expirer's own seq — so a timeout burst drains ready callbacks in
    // order instead of letting monitor-acquisition luck drop lower ready
    // sequences as superseded.
    private final java.util.TreeSet<Long> finalizerWaitingSeqs =
        new java.util.TreeSet<>();
    // Instance field (not a constant) so the unit harness can shrink it.
    private long finalizerDispatchOrderWaitMs = 5_000L;

    /** Monotonic millis for the dispatch gate's deadline arithmetic. Wall
     *  time (currentTimeMillis) steps under GPS/NTP corrections — common on
     *  this head unit — which would stretch or prematurely expire the order
     *  bound. nanoTime is monotonic on both Android and the JVM test
     *  harness (unlike SystemClock, whose stub throws in unit tests). */
    private static long monotonicNowMs() {
        return System.nanoTime() / 1_000_000L;
    }

    private void deliverSegmentClosedInOrder(long seq,
                                             SegmentListener listenerAtSchedule,
                                             long listenerGenerationAtSchedule,
                                             File finalisedSegment,
                                             File newSegmentFile) {
        synchronized (finalizerDispatchLock) {
          finalizerWaitingSeqs.add(seq);
          try {
            long lastObservedCursor = finalizerDispatchedUpTo;
            long deadline = monotonicNowMs() + finalizerDispatchOrderWaitMs;
            while (finalizerDispatchedUpTo < seq - 1) {
                if (finalizerDispatchedUpTo != lastObservedCursor) {
                    // Predecessor progress — grant a fresh window. The
                    // deadline punishes STALLED gaps, not long ordered
                    // chains that are actively draining.
                    lastObservedCursor = finalizerDispatchedUpTo;
                    deadline = monotonicNowMs() + finalizerDispatchOrderWaitMs;
                }
                long remaining = deadline - monotonicNowMs();
                if (remaining <= 0) {
                    // No predecessor progress for a full window: the gap
                    // ahead is wedged (or gone). Bridge the cursor up to the
                    // LOWEST ready waiter — possibly us — so ready callbacks
                    // drain in order and only truly absent seqs are skipped.
                    long lowestReady = finalizerWaitingSeqs.first();
                    if (finalizerDispatchedUpTo < lowestReady - 1) {
                        logger.warn("Finalizer dispatch order wait expired (seq "
                            + seq + ", dispatched through "
                            + finalizerDispatchedUpTo + ") — bridging wedged gap"
                            + " to seq " + lowestReady + "; stragglers will be"
                            + " dropped as superseded");
                        finalizerDispatchedUpTo = lowestReady - 1;
                        finalizerDispatchLock.notifyAll();
                    }
                    if (finalizerDispatchedUpTo >= seq - 1) {
                        break;  // we were the lowest — our turn
                    }
                    // A lower READY waiter drains first. Yield the monitor
                    // briefly; the progress check above grants a fresh
                    // window the moment the cursor moves.
                    try {
                        finalizerDispatchLock.wait(50);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    continue;
                }
                try {
                    finalizerDispatchLock.wait(remaining);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (finalizerDispatchedUpTo >= seq) {
                // A successor already skipped past us: we wedged beyond the
                // order bound, it delivered, and advanced the cursor.
                // Delivering now would roll engine state backward.
                logger.warn("Segment-closed callback dropped — superseded"
                    + " (seq " + seq + ", dispatched through "
                    + finalizerDispatchedUpTo + ")");
            } else {
                if (finalizerDispatchedUpTo < seq - 1) {
                    logger.warn("Finalizer dispatch order interrupted/expired"
                        + " ahead of seq " + seq + " (dispatched through "
                        + finalizerDispatchedUpTo + ") — delivering past the"
                        + " gap; stragglers will be dropped as superseded");
                }
                // Delivery INSIDE the gate: callbacks are engine Java code
                // (bounded; "consumers should not block" per the interface
                // contract), unlike native stop() which is what actually
                // wedges — so serializing here cannot head-of-line-block on
                // storage, only on listener code.
                dispatchSegmentClosedFenced(listenerAtSchedule,
                        listenerGenerationAtSchedule, finalisedSegment,
                        newSegmentFile);
                finalizerDispatchedUpTo = seq;
            }
            if (finalizerDispatchedUpTo < seq) {
                finalizerDispatchedUpTo = seq;
            }
            finalizerDispatchLock.notifyAll();
          } finally {
            finalizerWaitingSeqs.remove(seq);
          }
        }
    }

    /**
     * Reclaims the dangling muxer of a writer-aborted recording whose flags
     * were already cleared by the drainer's abort branch — in that state
     * neither the owner's stop nor the abort listener's quarantine ever ran
     * (both short-circuit on the cleared flags), so the native MediaMuxer
     * handle and the half-written .mp4.tmp would otherwise dangle until the
     * next trigger silently overwrote the reference. Stops/releases the
     * muxer (errors expected and contained on dead storage) and quarantines
     * the tmp as .broken so the user never sees a corrupt file with a final
     * .mp4 name. Caller holds startStopLock; muxer ops run under muxerLock.
     */
    private void quarantineAbortedMuxer() {
        synchronized (muxerLock) {
            // Purge stale queue residue FIRST, unconditionally. The aborted
            // writer's one-time queue drain races the still-running
            // drainer's in-flight pass, which can enqueue more old-recording
            // packets right after it (the drainer only observes the abort at
            // its NEXT pass's top). Nothing else drains them — the writer is
            // dead — and the replacement writer would otherwise write them
            // into the SUCCESSOR muxer once it starts, seeding the new
            // segment's PTS origin from a dead recording's timestamp with a
            // P-frame lead.
            MuxerPacket stale;
            int purged = 0;
            while ((stale = muxerWriteQueue.poll()) != null) {
                discardQueuedPacket(stale);
                purged++;
            }
            if (purged > 0) {
                logger.warn("Purged " + purged + " stale queued packet(s) from "
                    + "the aborted recording before starting the successor");
            }
            SegmentJournal abandoned = takeJournalLocked();
            if (abandoned != null) {
                if (outputVolumeRemoved) abandoned.leaveForRecovery(); else abandoned.abandon();
            }
            try { com.overdrive.app.server.timeline.RecordingSpanHints.close(outputPath); } catch (Throwable ignored) { }
            if (muxer == null) {
                return;
            }
            logger.warn("Trigger found a writer-aborted recording's dangling "
                + "muxer — quarantining before starting the new recording");
            try {
                muxer.stop();
            } catch (Exception e) {
                logger.warn("Aborted-muxer stop error (expected on dead storage): "
                    + e.getMessage());
            }
            try {
                muxer.release();
            } catch (Exception e) {
                logger.warn("Aborted-muxer release error: " + e.getMessage());
            }
            muxer = null;
            muxerStarted = false;
            trackIndex = -1;
            audioTrackIndex = -1;
            if (tempFile != null && !outputVolumeRemoved && RemovableStorageFs.exists(tempFile)) {
                File broken = new File(outputPath + ".broken");
                if (RemovableStorageFs.renameTo(tempFile, broken)) {
                    logger.warn("Quarantined writer-aborted segment: "
                        + broken.getName());
                } else {
                    logger.warn("Quarantine rename failed; deleting aborted tmp: "
                        + tempFile.getName());
                    RemovableStorageFs.delete(tempFile);
                }
            }
            tempFile = null;
        }
    }

    /**
     * Wait for any in-flight segment finalizers to complete. Bounded by
     * timeoutMs (returns false on timeout — caller must decide whether to
     * proceed anyway). Called from closeEventRecording and release() so a
     * rapid stop+restart can't race a still-running rename + onFileSaved.
     */
    /**
     * Generation-fenced segment-closed dispatch (finalizer tail). Close's
     * finalizer waits are bounded (2 s at entry, 3 s post-worker-stop):
     * after a long storage stall a finalizer blocked in {@code muxer.stop()}
     * can outlive BOTH, close proceeds, a successor recording starts, and
     * only then does this dispatch run. The scheduling-time listener capture
     * prevents delivering to the WRONG listener object, but the engine's
     * handlers mutate LIVE engine state (currentEventFile re-point,
     * thumbnail drain, timeline restart) — running them for a dead recording
     * corrupts the successor's event. If callback ownership
     * ({@link #listenerGeneration} — NOT {@link #recordingGeneration}, which
     * close bumps at entry for ticket invalidation and which must not
     * suppress the closing recording's own valid callbacks) moved on, the
     * callback is DROPPED; the closed segment's file-side work (rename,
     * index seed, sidecar with the scheduling-time geo snapshot) has already
     * completed above and remains valid.
     *
     * <p>Residual (accepted): the fence check and the callback are not one
     * atomic step — a callback that passed the check can still be executing
     * when a timed-out close proceeds to bump. That window exists only when
     * a wait OVERRUNS its bound, and closing it would mean an unbounded
     * close or a lock shared between close and arbitrary listener code
     * (deadlock bait). The waits make the normal path race-free: an
     * executing callback holds the in-flight count, and the bump happens
     * after the wait drains it.
     *
     * <p>Package-private so the unit harness can exercise the fence
     * deterministically.
     */
    void dispatchSegmentClosedFenced(SegmentListener listenerAtSchedule,
                                     long listenerGenerationAtSchedule,
                                     File finalisedSegment, File newSegmentFile) {
        if (listenerAtSchedule == null) {
            return;
        }
        if (listenerGeneration != listenerGenerationAtSchedule) {
            logger.warn("Segment-closed callback dropped — callback ownership moved on ("
                + listenerGenerationAtSchedule + " -> " + listenerGeneration
                + "); late finalizer dispatch after close/retrigger");
            return;
        }
        try {
            listenerAtSchedule.onSegmentClosed(finalisedSegment, newSegmentFile);
        } catch (Throwable th) {
            logger.warn("SegmentListener error: " + th.getMessage());
        }
    }

    private boolean waitForFinalizers(long timeoutMs) {
        long deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs;
        synchronized (finalizerJoinLock) {
            while (inFlightFinalizers.get() > 0) {
                long remaining = deadline
                        - android.os.SystemClock.elapsedRealtime();
                if (remaining <= 0) {
                    logger.warn("waitForFinalizers timed out with "
                        + inFlightFinalizers.get() + " still in flight");
                    return false;
                }
                try {
                    finalizerJoinLock.wait(remaining);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return true;
    }
    
    /**
     * Flushes and closes muxer immediately.
     * 
     * Used when ACC state changes during recording to ensure
     * file is properly closed before shutdown.
     */
    public void flushAndClose() {
        if (recording) {
            logger.info( "Flushing and closing muxer (ACC state change)");
            stopRecording();
        }
    }
    
    /**
     * Gets the path of the file currently being written to.
     * Used by cleanup to avoid deleting active files.
     */
    public String getCurrentOutputPath() {
        return outputPath;
    }

    /**
     * Build the path for the next rotated segment.
     *
     * <p>Input is the base path of the original recording (no extension), e.g.
     * {@code /sdcard/.../cam_20260513_140523}. The original filename is
     * {@code <prefix>_yyyyMMdd_HHmmss}; we drop the trailing timestamp and
     * append a fresh one so each segment is a self-describing
     * {@code <prefix>_yyyyMMdd_HHmmss.mp4}, never {@code _1}, {@code _2}, etc.
     *
     * <p>If the basename can't be parsed (unexpected format), falls back to
     * the legacy {@code <base>_<n>.mp4} naming so a single bad recording
     * doesn't lose its rotation.
     */
    private String nextSegmentPath(String basePath) {
        String fresh = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss",
                java.util.Locale.US).format(new java.util.Date());
        try {
            int slash = basePath.lastIndexOf('/');
            String dir = slash >= 0 ? basePath.substring(0, slash + 1) : "";
            String name = slash >= 0 ? basePath.substring(slash + 1) : basePath;
            // Strip the original _yyyyMMdd_HHmmss suffix (last two underscore
            // segments — date and time). Anything else is the prefix.
            int lastUnderscore = name.lastIndexOf('_');
            if (lastUnderscore > 0) {
                int prevUnderscore = name.lastIndexOf('_', lastUnderscore - 1);
                if (prevUnderscore > 0) {
                    String prefix = name.substring(0, prevUnderscore);
                    String candidate = dir + prefix + "_" + fresh + ".mp4";
                    // Same-second rotation (or pre-existing file) — disambiguate
                    // with a short suffix rather than overwriting.
                    if (RemovableStorageFs.exists(new java.io.File(candidate))
                            || candidate.equals(outputPath)) {
                        // Underscore (not dash) so the UI regexes in
                        // RecordingsApiHandler — CAM_PATTERN / EVENT_PATTERN /
                        // PROXIMITY_PATTERN, all `(?:_\d+)?` — accept the
                        // disambiguated filename. A dash made the segment
                        // invisible to the web UI, calendar, and storage stats.
                        candidate = dir + prefix + "_" + fresh + "_" + segmentNumber + ".mp4";
                    }
                    return candidate;
                }
            }
        } catch (Exception ignored) {}
        return basePath + "_" + segmentNumber + ".mp4";
    }

    /** The current base path moved into {@code dir}; null when there is no move or no base. */
    private String rebasedSegmentPath(String dir) {
        String base = segmentBasePath;
        if (dir == null || base == null) return null;
        return new File(dir, new File(base).getName()).getAbsolutePath();
    }
    
    /**
     * Implements loop recording by deleting oldest segments when storage is low.
     * 
     * CRITICAL: Protects files that are currently being written to prevent corruption.
     * 
     * @param directory Directory containing recordings
     * @param maxSizeBytes Maximum total size in bytes
     */
    public static void cleanupOldSegments(File directory, long maxSizeBytes) {
        cleanupOldSegments(directory, maxSizeBytes, null);
    }

    /**
     * Clean up orphaned .tmp files that were left behind by crashed recordings,
     * and reap *.broken quarantine sidecars produced by the close/rotate paths
     * when a muxer.stop() failed or the disk writer aborted. Files older than
     * 5 minutes are removed.
     */
    public static void cleanupOrphanedTmpFiles(File directory) {
        if (!RemovableStorageFs.exists(directory) || !RemovableStorageFs.isDirectory(directory)) return;

        File[] orphans = RemovableStorageFs.listFiles(directory, (dir, name) ->
                name.endsWith(".tmp") || name.endsWith(".broken")
                        || name.endsWith(SegmentJournal.SUFFIX));
        if (orphans == null) {
            // FUSE-bridged SD/USB returns null under daemon UID 2000. Without this
            // fallback the external dir is skipped and .tmp/.broken partials pile up
            // on the card (counted by StorageManager's size gate but unreapable),
            // parking the folder over its limit. Use StorageManager's shell-ls
            // fallback for each suffix and merge.
            try {
                com.overdrive.app.storage.StorageManager sm =
                        com.overdrive.app.storage.StorageManager.getInstance();
                java.util.List<File> merged = new java.util.ArrayList<>();
                java.util.Collections.addAll(merged, sm.listFilesWithFallback(directory, ".tmp"));
                java.util.Collections.addAll(merged, sm.listFilesWithFallback(directory, ".broken"));
                java.util.Collections.addAll(merged,
                        sm.listFilesWithFallback(directory, SegmentJournal.SUFFIX));
                orphans = merged.toArray(new File[0]);
            } catch (Throwable t) {
                logger.warn("cleanupOrphanedTmpFiles: shell fallback failed for "
                        + directory.getAbsolutePath() + ": " + t.getMessage());
                return;
            }
        }
        if (orphans == null || orphans.length == 0) return;

        long now = System.currentTimeMillis();
        boolean anyDeleted = false;
        com.overdrive.app.storage.StorageManager relief = null;
        try {
            relief = com.overdrive.app.storage.StorageManager.getInstance();
        } catch (Throwable ignored) {
            // StorageManager may not be initialised in every process.
        }
        for (File f : orphans) {
            // A clip may wait under a FAT32 relief name (OD??????.TMP); StorageManager removes those itself.
            if (relief != null && relief.isFolderReliefHopFile(f)) continue;
            String name = f.getName();
            if (SegmentRecovery.isPending(f)) continue;
            if (name.endsWith(SegmentJournal.SUFFIX)
                    && RemovableStorageFs.exists(new File(f.getPath().substring(0,
                            f.getPath().length() - SegmentJournal.SUFFIX.length())))) {
                continue;  // goes with its .mp4.tmp
            }
            long age = now - RemovableStorageFs.lastModified(f);
            if (age > 5 * 60 * 1000) { // Older than 5 minutes
                long size = RemovableStorageFs.length(f);
                boolean ok = RemovableStorageFs.delete(f);
                if (!ok) {
                    // Java delete fails on the SD FUSE mount under UID 2000 the same
                    // way listFiles() does — fall back to a shell rm so the partial
                    // is actually freed.
                    ok = deleteViaShell(f);
                }
                if (ok && name.endsWith(".mp4.tmp")) {
                    SegmentJournal.deleteFor(f);
                }
                if (ok) {
                    anyDeleted = true;
                    logger.info("Cleaned orphan: " + f.getName() + " (" + (size / 1024)
                            + " KB, age=" + (age / 1000) + "s)");
                }
            }
        }

        // These .tmp/.broken partials ARE counted by StorageManager's reported size
        // (partialExtensionsForCategory), and an aborted segment partial is a full
        // clip — hundreds of MB. This sweep is separate from cleanupOldSegments and
        // from StorageManager.sweepOrphanTempFiles, so nothing else invalidates the
        // reporting cache for it; without this the storage card keeps counting bytes
        // that are already freed.
        if (anyDeleted) {
            try {
                com.overdrive.app.storage.StorageManager.getInstance()
                        .invalidateCategorySizeCache(null);
            } catch (Throwable ignored) {
                // StorageManager may not be initialised in every process.
            }
        }
    }

    /** Shell {@code rm} fallback for files Java {@link File#delete()} can't remove
     *  (SD/USB FUSE mount owned by a different UID). Bounded so a stuck FUSE volume
     *  can't pin the sweep. Returns true on exit code 0. */
    private static boolean deleteViaShell(File file) {
        // Routed volumes are only reachable through MediaStore: a shell rm cannot help.
        if (RemovableStorageFs.isRouted(file)) return RemovableStorageFs.delete(file);
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"rm", file.getAbsolutePath()});
            boolean exited = p.waitFor(4, java.util.concurrent.TimeUnit.SECONDS);
            if (!exited) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (Exception e) {
            if (p != null) {
                try { p.destroyForcibly(); } catch (Exception ignored) {}
            }
            return false;
        }
    }
    
    /**
     * Implements loop recording by deleting oldest segments when storage is low.
     * 
     * CRITICAL: Protects files that are currently being written to prevent corruption.
     * 
     * @param directory Directory containing recordings
     * @param maxSizeBytes Maximum total size in bytes
     * @param activeRecorder Optional recorder to check for active file (null = no protection)
     */
    public static void cleanupOldSegments(File directory, long maxSizeBytes, HardwareEventRecorderGpu activeRecorder) {
        if (!RemovableStorageFs.exists(directory) || !RemovableStorageFs.isDirectory(directory)) {
            return;
        }
        
        File[] files = RemovableStorageFs.listFiles(directory, (dir, name) -> name.endsWith(".mp4"));
        if (files == null || files.length == 0) {
            return;
        }
        
        // Get the currently active file path (if any)
        String activeFilePath = null;
        String activeTempPath = null;
        if (activeRecorder != null && activeRecorder.isWritingToFile()) {
            activeFilePath = activeRecorder.outputPath;
            if (activeRecorder.tempFile != null) {
                activeTempPath = activeRecorder.tempFile.getAbsolutePath();
            }
        }
        
        // Calculate total size (excluding active files)
        long totalSize = 0;
        for (File file : files) {
            // Skip files currently being written
            String filePath = file.getAbsolutePath();
            if (filePath.equals(activeFilePath) || filePath.equals(activeTempPath)) {
                logger.debug("Skipping active file in size calculation: " + file.getName());
                continue;
            }
            // Skip temp files (*.tmp) - they're being written
            if (file.getName().endsWith(".tmp")) {
                logger.debug("Skipping temp file in size calculation: " + file.getName());
                continue;
            }
            totalSize += RemovableStorageFs.length(file);
        }
        
        // Delete oldest files if over limit
        boolean anyDeleted = false;
        if (totalSize > maxSizeBytes) {
            // Sort by last modified (oldest first)
            java.util.Arrays.sort(files, (f1, f2) -> 
                Long.compare(RemovableStorageFs.lastModified(f1), RemovableStorageFs.lastModified(f2)));
            
            for (File file : files) {
                if (totalSize <= maxSizeBytes) {
                    break;
                }
                
                String filePath = file.getAbsolutePath();
                
                // CRITICAL: Never delete the file currently being written
                if (filePath.equals(activeFilePath) || filePath.equals(activeTempPath)) {
                    logger.warn("Skipping deletion of active file: " + file.getName());
                    continue;
                }
                
                // Skip temp files - they're being written
                if (file.getName().endsWith(".tmp")) {
                    logger.warn("Skipping deletion of temp file: " + file.getName());
                    continue;
                }
                
                // Skip very recent files (less than 5 seconds old) - may still be finalizing
                long fileAge = System.currentTimeMillis() - RemovableStorageFs.lastModified(file);
                if (fileAge < 5000) {
                    logger.warn("Skipping deletion of recent file (age=" + fileAge + "ms): " + file.getName());
                    continue;
                }
                
                long fileSize = RemovableStorageFs.length(file);
                if (RemovableStorageFs.delete(file)) {
                    totalSize -= fileSize;
                    anyDeleted = true;
                    long sidecarBytes = deleteSegmentSidecars(file);
                    logger.info("Deleted old segment: " + file.getName() +
                            " (" + (fileSize / 1024) + " KB"
                            + (sidecarBytes > 0 ? ", +" + (sidecarBytes / 1024) + " KB sidecars" : "")
                            + ")");
                } else {
                    logger.warn("Failed to delete file: " + file.getName());
                }
            }
        }

        // This rotation frees size-counted .mp4s AND their .json/.jpg/thumb_
        // sidecars, but it is the recorder's OWN loop-rotation — it does not go
        // through StorageManager's reap, so nothing else invalidates the reporting
        // size/count cache. Without this the storage card keeps reporting the
        // rotated-away bytes until some other mutation happens to invalidate.
        if (anyDeleted) {
            try {
                com.overdrive.app.storage.StorageManager.getInstance()
                        .invalidateCategorySizeCache(null);
            } catch (Throwable ignored) {
                // StorageManager may not be initialised in every process.
            }
        }
    }

    /**
     * Removes the sidecar files that accompany an .mp4 segment: JSON event
     * timeline, v3 hero JPEG, and per-actor thumbnails {@code thumb_<base>_a*.jpg}.
     *
     * Without this, the loop-rotation deletion only frees the .mp4's bytes —
     * sidecars accumulate as orphans because future passes continue to skip
     * non-.mp4 files. Returns the freed bytes.
     */
    private static long deleteSegmentSidecars(File mp4File) {
        // Drop the API-handler cache entry for this segment so /api/recordings
        // doesn't keep returning a phantom row for a file that's been rotated.
        try {
            com.overdrive.app.server.RecordingsApiHandler.invalidateRecordingCache(
                    mp4File.getAbsolutePath());
        } catch (Throwable ignored) {}

        File parent = mp4File.getParentFile();
        if (parent == null) return 0L;
        String mp4Name = mp4File.getName();
        if (!mp4Name.endsWith(".mp4")) return 0L;
        String base = mp4Name.substring(0, mp4Name.length() - 4);
        long freed = 0L;

        File jsonFile = new File(parent, base + ".json");
        if (RemovableStorageFs.exists(jsonFile)) {
            long s = RemovableStorageFs.length(jsonFile);
            if (RemovableStorageFs.delete(jsonFile)) freed += s;
        }
        File heroFile = new File(parent, base + ".jpg");
        if (RemovableStorageFs.exists(heroFile)) {
            long s = RemovableStorageFs.length(heroFile);
            if (RemovableStorageFs.delete(heroFile)) freed += s;
        }
        // Anchor with "_a" so sibling segment thumbs (e.g. <base>_2's actor
        // thumbs at "thumb_<base>_2_a*.jpg") aren't swept when this segment
        // is rotated out. ThumbnailBuffer always writes "thumb_<base>_a<id>...".
        final String perActorPrefix = "thumb_" + base + "_a";
        File[] perActor = RemovableStorageFs.listFiles(parent, (d, name) ->
                name.startsWith(perActorPrefix) && name.endsWith(".jpg"));
        if (perActor != null) {
            for (File f : perActor) {
                long s = RemovableStorageFs.length(f);
                if (RemovableStorageFs.delete(f)) freed += s;
            }
        }
        return freed;
    }

    /** level_idc the encoder wrote into its SPS (AVC 10×level, HEVC 30×level); -1 if unreadable. */
    private static int spsLevelIdc(MediaFormat format, String mime) {
        try {
            ByteBuffer csd = format.getByteBuffer("csd-0");
            return csd == null ? -1 : parseSpsLevelIdc(csd, mime != null && mime.contains("hevc"));
        } catch (Throwable t) {
            return -1;
        }
    }

    static int parseSpsLevelIdc(ByteBuffer csd, boolean hevc) {
        ByteBuffer b = csd.duplicate();
        byte[] a = new byte[b.remaining()];
        b.get(a);
        int n = a.length;
        for (int i = 0; i + 3 < n; i++) {
            if (a[i] != 0 || a[i + 1] != 0 || a[i + 2] != 1) continue;
            int h = i + 3;
            int type = hevc ? (a[h] >> 1) & 0x3F : a[h] & 0x1F;
            if (type != (hevc ? 33 : 7)) continue;
            // level_idc byte index in the unescaped NAL: AVC 3; HEVC 14 (2-byte header + 12 PTL bytes).
            int want = hevc ? 14 : 3;
            int zeros = 0;
            int k = 0;
            for (int j = h; j < n; j++) {
                int v = a[j] & 0xFF;
                if (zeros >= 2 && v == 3) { zeros = 0; continue; }
                if (k == want) return v;
                zeros = v == 0 ? zeros + 1 : 0;
                k++;
            }
            return -1;
        }
        return -1;
    }
}
