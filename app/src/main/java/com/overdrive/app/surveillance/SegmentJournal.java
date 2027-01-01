package com.overdrive.app.surveillance;

import com.overdrive.app.storage.removable.RemovableStorageFs;

import android.media.MediaFormat;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.zip.CRC32;

/**
 * Append-only sample journal written next to a {@code .mp4.tmp} ({@code <tmp>.jnl}). It
 * records the codec configs and each written sample's flags, size and rebased PTS (ODJ1); a
 * segment with audio also records each sample's track and a CRC32 of each audio payload
 * (ODJ2), so {@link SegmentRecovery} can rebuild a clip whose muxer never wrote its moov.
 * Never throws: an I/O error drops the journal.
 */
final class SegmentJournal {

    static final String SUFFIX = ".jnl";
    /** Video-only journals written by older builds; still read by recovery. */
    static final int MAGIC = 0x4F444A31;  // "ODJ1"
    static final int MAGIC_V2 = 0x4F444A32;  // "ODJ2"
    static final int TRACK_VIDEO = 0;
    static final int TRACK_AUDIO = 1;
    private static final long FLUSH_INTERVAL_NS = 1_000_000_000L;
    /** Journals of this process's unfinalized segments; any other journal belongs to a dead writer. */
    private static final java.util.Set<String> ACTIVE =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** The segment's audio track, as added to the muxer. */
    static final class Audio {
        final String mime;
        final int sampleRate;
        final int channels;
        final int bitrate;
        final int profile;  // MediaCodecInfo.CodecProfileLevel.AACObject*
        final byte[] csd0;

        Audio(String mime, int sampleRate, int channels, int bitrate, int profile, byte[] csd0) {
            this.mime = mime;
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.bitrate = bitrate;
            this.profile = profile;
            this.csd0 = csd0;
        }
    }

    private final File file;
    private final boolean withAudio;  // ODJ2 records; ODJ1 for a video-only segment
    private final CRC32 crc = new CRC32();
    private DataOutputStream out;
    private long lastFlushNs;

    SegmentJournal(File file, DataOutputStream out, boolean withAudio) {
        this.file = file;
        this.withAudio = withAudio;
        this.out = out;
        this.lastFlushNs = System.nanoTime();
        ACTIVE.add(file.getAbsolutePath());
    }

    static File fileFor(File tmp) {
        return new File(tmp.getPath() + SUFFIX);
    }

    static boolean isActive(File journal) {
        return ACTIVE.contains(journal.getAbsolutePath());
    }

    /** @return the open journal, or null when the format can't be journaled. */
    static SegmentJournal open(File tmp, MediaFormat format, Audio audio) {
        if (tmp == null || format == null) return null;
        File f = fileFor(tmp);
        DataOutputStream out = null;
        try {
            String mime = format.getString(MediaFormat.KEY_MIME);
            ByteBuffer csd0 = format.getByteBuffer("csd-0");
            if (mime == null || csd0 == null) return null;
            ByteBuffer csd1 = format.containsKey("csd-1") ? format.getByteBuffer("csd-1") : null;
            out = new DataOutputStream(new BufferedOutputStream(RemovableStorageFs.openOutput(f), 16 * 1024));
            writeHeader(out, mime, format.getInteger(MediaFormat.KEY_WIDTH),
                    format.getInteger(MediaFormat.KEY_HEIGHT), bytes(csd0), bytes(csd1), audio);
            out.flush();
            return new SegmentJournal(f, out, audio != null);
        } catch (Throwable t) {
            if (out != null) {
                try { out.close(); } catch (Throwable ignored) {}
            }
            RemovableStorageFs.delete(f);
            return null;
        }
    }

    /**
     * A video-only segment keeps the ODJ1 header (older builds can still recover it); a segment
     * with audio gets ODJ2: the same video block, then its audio block.
     */
    static void writeHeader(DataOutputStream out, String mime, int width, int height,
            byte[] csd0, byte[] csd1, Audio audio) throws IOException {
        out.writeInt(audio != null ? MAGIC_V2 : MAGIC);
        out.writeUTF(mime);
        out.writeInt(width);
        out.writeInt(height);
        writeBytes(out, csd0);
        writeBytes(out, csd1);
        if (audio != null) {
            out.writeByte(1);
            out.writeUTF(audio.mime);
            out.writeInt(audio.sampleRate);
            out.writeInt(audio.channels);
            out.writeInt(audio.bitrate);
            out.writeInt(audio.profile);
            writeBytes(out, audio.csd0);
        }
    }

    private static byte[] bytes(ByteBuffer buf) {
        if (buf == null) return null;
        ByteBuffer b = buf.duplicate();
        b.position(0);
        byte[] bytes = new byte[b.remaining()];
        b.get(bytes);
        return bytes;
    }

    private static void writeBytes(DataOutputStream out, byte[] bytes) throws IOException {
        if (bytes == null) {
            out.writeInt(-1);
            return;
        }
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    /** One video sample as written to the muxer (rebased PTS). */
    void appendVideo(int flags, int size, long ptsUs) {
        append(TRACK_VIDEO, flags, size, ptsUs, 0);
    }

    /** One audio sample as written to the muxer: {@code size} bytes of {@code data} from {@code offset}. */
    void appendAudio(int flags, ByteBuffer data, int offset, int size, long ptsUs) {
        if (out == null || !withAudio) return;
        try {
            ByteBuffer payload = data.duplicate();
            payload.limit(offset + size);
            payload.position(offset);
            crc.reset();
            crc.update(payload);
        } catch (Throwable t) {
            abandon();
            return;
        }
        append(TRACK_AUDIO, flags, size, ptsUs, (int) crc.getValue());
    }

    private void append(int track, int flags, int size, long ptsUs, int payloadCrc) {
        DataOutputStream o = out;
        if (o == null) return;
        try {
            if (withAudio) o.writeByte(track);
            o.writeByte(flags);
            o.writeInt(size);
            o.writeLong(ptsUs);
            if (withAudio) o.writeInt(payloadCrc);
            long now = System.nanoTime();
            if (now - lastFlushNs >= FLUSH_INTERVAL_NS) {
                o.flush();
                lastFlushNs = now;
            }
        } catch (Throwable t) {
            abandon();
        }
    }

    /** Flushes and closes; the file stays until the segment is finalized. */
    void close() {
        DataOutputStream o = out;
        out = null;
        if (o == null) return;
        try {
            o.close();
        } catch (Throwable ignored) {
        }
    }

    /** Closes the journal and leaves it beside its clip, for {@link SegmentRecovery} once the volume is back. */
    void leaveForRecovery() {
        close();
        ACTIVE.remove(file.getAbsolutePath());
    }

    /** Closes and deletes the journal (segment discarded or journal unusable). */
    void abandon() {
        close();
        RemovableStorageFs.delete(file);
        ACTIVE.remove(file.getAbsolutePath());
    }

    /** Deletes the journal that belongs to {@code tmp}, if any. */
    static void deleteFor(File tmp) {
        if (tmp == null) return;
        File f = fileFor(tmp);
        try {
            RemovableStorageFs.delete(f);
        } catch (Throwable ignored) {
        }
        ACTIVE.remove(f.getAbsolutePath());
    }
}
