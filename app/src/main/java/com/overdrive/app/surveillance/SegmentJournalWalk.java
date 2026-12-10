package com.overdrive.app.surveillance;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Reads a {@link SegmentJournal} and finds each journaled sample in an interrupted
 * {@code .mp4.tmp}. With one track the muxer writes samples back to back. With video and
 * audio it writes runs of about a second per track, in an order decided at run time, so each
 * track is followed in its own journal order and every kept sample is positively matched:
 * video by its exact NAL length chain, audio by its CRC32. Pure Java, so it is unit-tested.
 */
final class SegmentJournalWalk {

    static final int MAGIC_V1 = SegmentJournal.MAGIC;  // "ODJ1": video records only
    static final int MAGIC_V2 = SegmentJournal.MAGIC_V2;  // "ODJ2": video and audio records
    static final int TRACK_VIDEO = 0;
    static final int TRACK_AUDIO = 1;
    static final int FLAG_KEY_FRAME = 1;     // MediaCodec.BUFFER_FLAG_KEY_FRAME
    static final String AAC_MIME = "audio/mp4a-latm";
    static final int MAX_SAMPLE_BYTES = 8 * 1024 * 1024;
    /** Less matched audio than this is dropped instead of kept as a stub. */
    static final long MIN_AUDIO_US = 1_000_000L;

    private SegmentJournalWalk() {
    }

    /** Random access to the {@code .tmp}. */
    interface Source {
        long length();

        void readFully(long pos, byte[] dst, int len) throws IOException;
    }

    static final class Sample {
        final int track;
        final int flags;
        final int size;
        final long ptsUs;
        final int crc;
        final long offset;  // in the .tmp, or -1 before the walk

        Sample(int track, int flags, int size, long ptsUs, int crc, long offset) {
            this.track = track;
            this.flags = flags;
            this.size = size;
            this.ptsUs = ptsUs;
            this.crc = crc;
            this.offset = offset;
        }
    }

    static final class Journal {
        String mime;
        int width;
        int height;
        byte[] csd0;
        byte[] csd1;
        String audioMime;  // null when the journal carries no audio format
        int sampleRate;
        int channels;
        int bitrate;
        int aacProfile;  // MediaCodecInfo.CodecProfileLevel.AACObject*
        byte[] audioCsd0;
        final List<Sample> video = new ArrayList<>();
        final List<Sample> audio = new ArrayList<>();

        boolean hasAudio() {
            return audioMime != null || !audio.isEmpty();
        }
    }

    static final class Walk {
        final List<Sample> video = new ArrayList<>();
        final List<Sample> audio = new ArrayList<>();
        long stopOffset;
        String stopReason;
    }

    /** @return the journal, or null when its magic or video header is unusable. */
    static Journal read(DataInputStream in) throws IOException {
        int magic = in.readInt();
        if (magic != MAGIC_V1 && magic != MAGIC_V2) return null;
        boolean v2 = magic == MAGIC_V2;
        Journal j = new Journal();
        j.mime = in.readUTF();
        j.width = in.readInt();
        j.height = in.readInt();
        j.csd0 = readBuffer(in);
        j.csd1 = readBuffer(in);
        if (j.csd0 == null) return null;
        if (v2 && in.readUnsignedByte() == 1) {
            j.audioMime = in.readUTF();
            j.sampleRate = in.readInt();
            j.channels = in.readInt();
            j.bitrate = in.readInt();
            j.aacProfile = in.readInt();
            j.audioCsd0 = readBuffer(in);
        }
        try {
            while (true) {
                int track = v2 ? in.readUnsignedByte() : TRACK_VIDEO;
                int flags = in.readUnsignedByte();
                int size = in.readInt();
                long pts = in.readLong();
                int crc = v2 ? in.readInt() : 0;
                if (size <= 0 || size > MAX_SAMPLE_BYTES || track > TRACK_AUDIO) break;
                (track == TRACK_AUDIO ? j.audio : j.video)
                        .add(new Sample(track, flags, size, pts, crc, -1));
            }
        } catch (EOFException truncatedTail) {
            // A record cut by the crash is simply not recovered.
        }
        return j;
    }

    private static byte[] readBuffer(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0) return null;
        if (len > 64 * 1024) throw new IOException("csd too large: " + len);
        byte[] b = new byte[len];
        in.readFully(b);
        return b;
    }

    /** Offset of the first mdat payload (8- or 16-byte header), or -1. */
    static long findMdatPayload(Source src) throws IOException {
        long len = src.length();
        byte[] h = new byte[16];
        long pos = 0;
        while (pos + 8 <= len) {
            src.readFully(pos, h, pos + 16 <= len ? 16 : 8);
            long size = u32(h, 0);
            long header = 8;
            if (size == 1) {
                if (pos + 16 > len) return -1;
                size = (u32(h, 8) << 32) | u32(h, 12);
                header = 16;
            }
            if (u32(h, 4) == 0x6D646174L) return pos + header;  // "mdat": size is unset mid-write
            if (size < 8) return -1;
            pos += size;
        }
        return -1;
    }

    /**
     * Follows both tracks from {@code payload}: at each offset it takes the next video sample if
     * its NAL chain fills exactly its journaled size, or the next audio sample if its CRC32
     * matches, and stops when neither (or both) does. PTS must rise within each track.
     */
    static Walk walk(Journal j, Source src, long payload) throws IOException {
        Walk w = new Walk();
        long len = src.length();
        long pos = payload;
        int vi = 0;
        int ai = 0;
        long lastV = Long.MIN_VALUE;
        long lastA = Long.MIN_VALUE;
        byte[] buf = new byte[4096];
        CRC32 crc = new CRC32();
        while (true) {
            Sample v = vi < j.video.size() ? j.video.get(vi) : null;
            Sample a = ai < j.audio.size() ? j.audio.get(ai) : null;
            if (v == null && a == null) {
                w.stopReason = "journal exhausted";
                break;
            }
            boolean vOk = v != null && pos + v.size <= len && v.ptsUs > lastV
                    && isLengthPrefixedSample(src, pos, v.size);
            boolean aOk = false;
            if (a != null && pos + a.size <= len && a.ptsUs > lastA) {
                if (buf.length < a.size) buf = new byte[a.size];
                src.readFully(pos, buf, a.size);
                crc.reset();
                crc.update(buf, 0, a.size);
                aOk = (int) crc.getValue() == a.crc;
            }
            if (vOk == aOk) {
                w.stopReason = vOk ? "ambiguous sample" : pos >= len ? "end of file" : "no journaled sample matches";
                break;
            }
            Sample s = vOk ? v : a;
            (vOk ? w.video : w.audio).add(new Sample(s.track, s.flags, s.size, s.ptsUs, s.crc, pos));
            pos += s.size;
            if (vOk) {
                vi++;
                lastV = v.ptsUs;
            } else {
                ai++;
                lastA = a.ptsUs;
            }
        }
        w.stopOffset = pos;
        return w;
    }

    /** At least two video samples, the first a keyframe. */
    static boolean videoUsable(Walk w) {
        return w.video.size() >= 2 && (w.video.get(0).flags & FLAG_KEY_FRAME) != 0;
    }

    /**
     * Trims the matched audio to the matched video's span and decides whether to keep it.
     * @return null when the audio is kept, otherwise why the clip is rebuilt video-only.
     */
    static String audioVerdict(Journal j, Walk w) {
        if (!j.hasAudio()) return "no audio";
        if (!AAC_MIME.equals(j.audioMime) || j.sampleRate <= 0 || j.sampleRate > 96000
                || j.channels < 1 || j.channels > 2 || j.aacProfile <= 0 || j.audioCsd0 == null
                || j.audioCsd0.length < 1 || j.audioCsd0.length > 64) {
            w.audio.clear();
            return "bad audio header";
        }
        if (w.video.isEmpty()) return "no video";
        long first = w.video.get(0).ptsUs;
        long last = w.video.get(w.video.size() - 1).ptsUs;
        w.audio.removeIf(s -> s.ptsUs < first || s.ptsUs > last);
        if (w.audio.isEmpty()
                || w.audio.get(w.audio.size() - 1).ptsUs - w.audio.get(0).ptsUs < MIN_AUDIO_US) {
            w.audio.clear();
            return "under 1 s of audio matched";
        }
        return null;
    }

    private static boolean isLengthPrefixedSample(Source src, long start, int size)
            throws IOException {
        byte[] h = new byte[5];
        long end = start + size;
        long p = start;
        while (p < end) {
            if (p + 5 > end) return false;
            src.readFully(p, h, 5);
            long nal = u32(h, 0);
            if (nal == 0 || (h[4] & 0x80) != 0 || p + 4 + nal > end) return false;
            p += 4 + nal;
        }
        return p == end;
    }

    private static long u32(byte[] b, int o) {
        return ((b[o] & 0xFFL) << 24) | ((b[o + 1] & 0xFFL) << 16) | ((b[o + 2] & 0xFFL) << 8)
                | (b[o + 3] & 0xFFL);
    }
}
