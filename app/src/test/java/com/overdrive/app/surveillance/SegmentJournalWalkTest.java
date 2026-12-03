package com.overdrive.app.surveillance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;

import org.junit.Test;

/**
 * The muxer writes a two-track .tmp as runs of about a second per track, in an order decided at
 * run time, and up to a second of each track is still in memory when the process dies. These
 * tests build such files byte by byte and check what the walk keeps.
 */
public class SegmentJournalWalkTest {

    private static final long VIDEO_STEP_US = 66_667;  // 15 fps
    private static final long AUDIO_STEP_US = 21_333;  // AAC at 48 kHz

    /** One sample: its bytes as written in the mdat and its journal record. */
    private static final class S {
        final int track;
        final int flags;
        final long pts;
        final byte[] bytes;

        S(int track, int flags, long pts, byte[] bytes) {
            this.track = track;
            this.flags = flags;
            this.pts = pts;
            this.bytes = bytes;
        }
    }

    private static List<S> video(int count) {
        List<S> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int size = 300 + (i * 37) % 200;
            byte[] b = new byte[size];
            for (int k = 0; k < size; k++) b[k] = (byte) (i * 31 + k);
            boolean key = i % 15 == 0;
            // A keyframe carries a 20-byte NAL before its slice, as an encoder's SEI would.
            int slice = key ? 20 : 0;
            if (key) nal(b, 0, 20, 0x4E);
            nal(b, slice, size - slice, 0x26);
            out.add(new S(0, key ? 1 : 0, i * VIDEO_STEP_US, b));
        }
        return out;
    }

    /** A 4-byte length prefix and an HEVC NAL header (forbidden bit clear) at {@code at}. */
    private static void nal(byte[] b, int at, int total, int header) {
        int len = total - 4;
        b[at] = (byte) (len >>> 24);
        b[at + 1] = (byte) (len >>> 16);
        b[at + 2] = (byte) (len >>> 8);
        b[at + 3] = (byte) len;
        b[at + 4] = (byte) header;
    }

    private static List<S> audio(int count, long startUs) {
        List<S> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            byte[] b = new byte[170 + i % 7];
            b[0] = (byte) 0xFF;  // never a plausible NAL length
            for (int k = 1; k < b.length; k++) b[k] = (byte) (i * 13 + k * 7);
            out.add(new S(1, 1, startUs + i * AUDIO_STEP_US, b));
        }
        return out;
    }

    /** ftyp + free + mdat header + the given runs, as MPEG4Writer lays out a .tmp. */
    private static byte[] tmpFile(boolean largeMdat, List<List<S>> runs) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        box(out, "ftyp", 24);
        box(out, "free", 3222);
        if (largeMdat) {
            writeInt(out, 1);
            out.write('m');
            out.write('d');
            out.write('a');
            out.write('t');
            writeInt(out, 0);
            writeInt(out, 0);  // 64-bit size, unset mid-write
        } else {
            writeInt(out, 0x3F3F3F3F);  // size placeholder, as seen in a live .tmp
            out.write('m');
            out.write('d');
            out.write('a');
            out.write('t');
        }
        for (List<S> run : runs) for (S s : run) out.write(s.bytes, 0, s.bytes.length);
        return out.toByteArray();
    }

    private static void box(ByteArrayOutputStream out, String type, int size) {
        writeInt(out, size);
        for (char c : type.toCharArray()) out.write(c);
        for (int i = 8; i < size; i++) out.write(0);
    }

    private static void writeInt(ByteArrayOutputStream out, int v) {
        out.write(v >>> 24);
        out.write(v >>> 16);
        out.write(v >>> 8);
        out.write(v);
    }

    private static final byte[] AAC_CSD = {0x11, (byte) 0x88};

    /**
     * An ODJ2 journal with this audio sample rate, an ODJ2 journal without an audio block when
     * it is negative, or ODJ1 when it is null.
     */
    private static byte[] journal(Integer audioSampleRate, List<S> records) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        boolean v2 = audioSampleRate != null;
        out.writeInt(v2 ? SegmentJournalWalk.MAGIC_V2 : SegmentJournalWalk.MAGIC_V1);
        out.writeUTF("video/hevc");
        out.writeInt(2560);
        out.writeInt(1920);
        out.writeInt(4);
        out.write(new byte[] {0, 0, 0, 1});
        out.writeInt(-1);
        if (v2 && audioSampleRate < 0) {
            out.writeByte(0);
        } else if (v2) {
            out.writeByte(1);
            out.writeUTF(SegmentJournalWalk.AAC_MIME);
            out.writeInt(audioSampleRate);
            out.writeInt(1);
            out.writeInt(64_000);
            out.writeInt(2);  // AAC-LC
            out.writeInt(AAC_CSD.length);
            out.write(AAC_CSD);
        }
        for (S s : records) {
            if (v2) out.writeByte(s.track);
            out.writeByte(s.flags);
            out.writeInt(s.bytes.length);
            out.writeLong(s.pts);
            if (v2) {
                CRC32 crc = new CRC32();
                crc.update(s.bytes);
                out.writeInt(s.track == 1 ? (int) crc.getValue() : 0);
            }
        }
        out.flush();
        return bytes.toByteArray();
    }

    private static SegmentJournalWalk.Journal parse(byte[] jnl) throws IOException {
        return SegmentJournalWalk.read(new DataInputStream(new ByteArrayInputStream(jnl)));
    }

    private static SegmentJournalWalk.Source source(byte[] file) {
        return new SegmentJournalWalk.Source() {
            @Override
            public long length() {
                return file.length;
            }

            @Override
            public void readFully(long pos, byte[] dst, int len) {
                System.arraycopy(file, (int) pos, dst, 0, len);
            }
        };
    }

    private static SegmentJournalWalk.Walk walk(byte[] file, byte[] jnl) throws IOException {
        SegmentJournalWalk.Source src = source(file);
        long payload = SegmentJournalWalk.findMdatPayload(src);
        assertTrue(payload > 0);
        return SegmentJournalWalk.walk(parse(jnl), src, payload);
    }

    private static List<S> concat(List<S> a, List<S> b) {
        List<S> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }

    @Test
    public void interleavedRunsCutMidSegmentKeepBothTracksUpToTheCut() throws IOException {
        List<S> v = video(60);
        List<S> a = audio(188, 0);
        // History video then history audio, then about a second per track; the last second of
        // each track (v 45..59, a 141..187) was still in memory and never reached the file.
        byte[] file = tmpFile(false, Arrays.asList(v.subList(0, 15), a.subList(0, 47),
                v.subList(15, 30), a.subList(47, 94), v.subList(30, 45), a.subList(94, 141)));
        SegmentJournalWalk.Journal j = parse(journal(48_000, concat(v, a)));
        SegmentJournalWalk.Walk w = SegmentJournalWalk.walk(j, source(file),
                SegmentJournalWalk.findMdatPayload(source(file)));
        assertEquals(45, w.video.size());
        assertEquals(141, w.audio.size());
        assertEquals("end of file", w.stopReason);
        assertEquals(file.length, w.stopOffset);
        long firstAudio = 24 + 3222 + 8;
        for (S s : v.subList(0, 15)) firstAudio += s.bytes.length;
        assertEquals(firstAudio, w.audio.get(0).offset);
        assertTrue(SegmentJournalWalk.videoUsable(w));
        assertEquals(2, j.aacProfile);
        assertNull(SegmentJournalWalk.audioVerdict(j, w));
        // Audio past the last kept video frame (44 * 66.667 ms) is trimmed.
        long lastVideo = 44 * VIDEO_STEP_US;
        assertEquals(lastVideo / AUDIO_STEP_US + 1, w.audio.size());
        assertTrue(w.audio.get(w.audio.size() - 1).ptsUs <= lastVideo);
    }

    @Test
    public void aCutInsideASampleOrALengthPrefixStopsBeforeThatSample() throws IOException {
        List<S> v = video(30);
        List<S> a = audio(94, 0);
        byte[] full = tmpFile(false, Arrays.asList(v.subList(0, 15), a.subList(0, 47),
                v.subList(15, 30), a.subList(47, 94)));
        byte[] jnl = journal(48_000, concat(v, a));
        long secondVideoRun = 24 + 3222 + 8;
        for (S s : v.subList(0, 15)) secondVideoRun += s.bytes.length;
        for (S s : a.subList(0, 47)) secondVideoRun += s.bytes.length;
        // Inside video sample 15, then inside its 4-byte length prefix.
        for (long cut : new long[] {secondVideoRun + 100, secondVideoRun + 2}) {
            SegmentJournalWalk.Walk w = walk(Arrays.copyOf(full, (int) cut), jnl);
            assertEquals(15, w.video.size());
            assertEquals(47, w.audio.size());
            assertEquals(secondVideoRun, w.stopOffset);
        }
        // Inside audio sample 47, after the second video run.
        long secondAudioRun = secondVideoRun;
        for (S s : v.subList(15, 30)) secondAudioRun += s.bytes.length;
        SegmentJournalWalk.Walk w = walk(Arrays.copyOf(full, (int) secondAudioRun + 50), jnl);
        assertEquals(30, w.video.size());
        assertEquals(47, w.audio.size());
        assertEquals(secondAudioRun, w.stopOffset);
    }

    @Test
    public void aJournalAheadOfTheMdatKeepsWhatReachedTheFile() throws IOException {
        List<S> v = video(40);
        byte[] file = tmpFile(true, Arrays.asList(v.subList(0, 22)));
        SegmentJournalWalk.Walk w = walk(file, journal(48_000, v));
        assertEquals(22, w.video.size());
        assertEquals("end of file", w.stopReason);
    }

    @Test
    public void anOdj1JournalRecoversVideoAsBefore() throws IOException {
        List<S> v = video(30);
        byte[] file = tmpFile(false, Arrays.asList(v));
        byte[] jnl = journal(null, v);
        byte[] cutRecord = Arrays.copyOf(jnl, jnl.length + 5);  // a record cut by the crash
        SegmentJournalWalk.Journal j = parse(cutRecord);
        assertFalse(j.hasAudio());
        assertEquals(30, j.video.size());
        SegmentJournalWalk.Walk w = walk(file, cutRecord);
        assertEquals(30, w.video.size());
        assertEquals("journal exhausted", w.stopReason);
        assertEquals("no audio", SegmentJournalWalk.audioVerdict(j, w));
        assertNull(parse(new byte[] {'O', 'D', 'J', '9', 0, 0}));
    }

    @Test
    public void anOdj2JournalWithoutAnAudioBlockReadsAsVideoOnly() throws IOException {
        List<S> v = video(30);
        SegmentJournalWalk.Journal j = parse(journal(-1, v));
        assertFalse(j.hasAudio());
        assertEquals(30, j.video.size());
        assertTrue(j.audio.isEmpty());
        SegmentJournalWalk.Walk w = walk(tmpFile(false, Arrays.asList(v)), journal(-1, v));
        assertEquals(30, w.video.size());
        assertEquals("no audio", SegmentJournalWalk.audioVerdict(j, w));
    }

    @Test
    public void bothMdatHeaderFormsAreFound() throws IOException {
        List<S> v = video(2);
        assertEquals(24 + 3222 + 8,
                SegmentJournalWalk.findMdatPayload(source(tmpFile(false, Arrays.asList(v)))));
        assertEquals(24 + 3222 + 16,
                SegmentJournalWalk.findMdatPayload(source(tmpFile(true, Arrays.asList(v)))));
        byte[] broken = new byte[64];
        broken[3] = 4;  // a box smaller than its own header
        assertEquals(-1, SegmentJournalWalk.findMdatPayload(source(broken)));
    }

    @Test
    public void audioMissingFromTheJournalStopsTheWalk() throws IOException {
        List<S> v = video(30);
        List<S> a = audio(95, 0);
        // Frame 47 reached the file but not the journal.
        byte[] file = tmpFile(false, Arrays.asList(v.subList(0, 15), a.subList(0, 48),
                v.subList(15, 30), a.subList(48, 95)));
        List<S> journaled = concat(v, concat(a.subList(0, 47), a.subList(48, 95)));
        SegmentJournalWalk.Walk w = walk(file, journal(48_000, journaled));
        assertEquals(15, w.video.size());
        assertEquals(47, w.audio.size());
        assertEquals("no journaled sample matches", w.stopReason);
    }

    @Test
    public void aBadHeaderOrTooLittleAudioGivesVideoOnly() throws IOException {
        List<S> v = video(30);
        List<S> a = audio(94, 0);
        byte[] file = tmpFile(false, Arrays.asList(v.subList(0, 15), a.subList(0, 47),
                v.subList(15, 30), a.subList(47, 94)));
        SegmentJournalWalk.Journal bad = parse(journal(0, concat(v, a)));
        SegmentJournalWalk.Walk w = SegmentJournalWalk.walk(bad, source(file),
                SegmentJournalWalk.findMdatPayload(source(file)));
        assertEquals("bad audio header", SegmentJournalWalk.audioVerdict(bad, w));
        assertTrue(w.audio.isEmpty());
        assertTrue(SegmentJournalWalk.videoUsable(w));

        // Audio that starts 1.5 s late overlaps only half a second of the matched video.
        List<S> late = audio(94, 1_500_000);
        byte[] lateFile = tmpFile(false, Arrays.asList(v, late));
        SegmentJournalWalk.Journal j = parse(journal(48_000, concat(v, late)));
        SegmentJournalWalk.Walk lw = SegmentJournalWalk.walk(j, source(lateFile),
                SegmentJournalWalk.findMdatPayload(source(lateFile)));
        assertEquals(94, lw.audio.size());
        assertEquals("under 1 s of audio matched", SegmentJournalWalk.audioVerdict(j, lw));
        assertTrue(lw.audio.isEmpty());
    }

    @Test
    public void aZeroFilledTailStopsTheWalk() throws IOException {
        List<S> v = video(20);
        byte[] data = tmpFile(false, Arrays.asList(v.subList(0, 12)));
        byte[] file = Arrays.copyOf(data, data.length + 4096);
        SegmentJournalWalk.Walk w = walk(file, journal(48_000, v));
        assertEquals(12, w.video.size());
        assertEquals(data.length, w.stopOffset);
        assertEquals("no journaled sample matches", w.stopReason);
    }
}
