package com.overdrive.app.surveillance;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.zip.CRC32;

import org.junit.Test;

/**
 * The journal the recorder writes for a cabin-audio segment is what recovery reads: written
 * here with SegmentJournal itself, read back with SegmentJournalWalk.
 */
public class SegmentJournalWriterTest {

    private static final byte[] HEVC_CSD = {0, 0, 0, 1, 0x40, 0x01};
    private static final byte[] AAC_CSD = {0x11, (byte) 0x88};

    private static byte[] video(int i, int size) {
        byte[] b = new byte[size];
        int len = size - 4;
        b[0] = (byte) (len >>> 24);
        b[1] = (byte) (len >>> 16);
        b[2] = (byte) (len >>> 8);
        b[3] = (byte) len;
        b[4] = 0x26;
        for (int k = 5; k < size; k++) b[k] = (byte) (i + k);
        return b;
    }

    private static byte[] audio(int i) {
        byte[] b = new byte[170 + i % 5];
        b[0] = 0x21;
        for (int k = 1; k < b.length; k++) b[k] = (byte) (i * 7 + k);
        return b;
    }

    private static SegmentJournal.Audio aac() {
        return new SegmentJournal.Audio(SegmentJournalWalk.AAC_MIME, 48_000, 1, 64_000, 2, AAC_CSD);
    }

    @Test
    public void aCabinAudioSegmentIsRecoveredFromTheJournalTheRecorderWrites() throws IOException {
        ByteArrayOutputStream jnl = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(jnl);
        SegmentJournal.writeHeader(out, "video/hevc", 2560, 1920, HEVC_CSD, null, aac());
        SegmentJournal journal = new SegmentJournal(new File("writer-test.mp4.tmp.jnl"), out, true);

        // The muxer lays the samples out in runs per track; the journal keeps write order.
        ByteArrayOutputStream mdat = new ByteArrayOutputStream();
        ByteArrayOutputStream videoRun = new ByteArrayOutputStream();
        ByteArrayOutputStream audioRun = new ByteArrayOutputStream();
        for (int second = 0; second < 3; second++) {
            for (int f = 0; f < 15; f++) {
                int i = second * 15 + f;
                byte[] v = video(i, 300 + i);
                journal.appendVideo(i % 15 == 0 ? 1 : 0, v.length, i * 66_667L);
                videoRun.write(v, 0, v.length);
                for (int a = i * 3; a < i * 3 + 3; a++) {
                    byte[] frame = audio(a);
                    journal.appendAudio(1, ByteBuffer.wrap(frame), 0, frame.length, a * 21_333L);
                    audioRun.write(frame, 0, frame.length);
                }
            }
            videoRun.writeTo(mdat);
            audioRun.writeTo(mdat);
            videoRun.reset();
            audioRun.reset();
        }
        journal.close();

        SegmentJournalWalk.Journal j = SegmentJournalWalk.read(
                new DataInputStream(new ByteArrayInputStream(jnl.toByteArray())));
        assertEquals("video/hevc", j.mime);
        assertEquals(2560, j.width);
        assertEquals(1920, j.height);
        assertArrayEquals(HEVC_CSD, j.csd0);
        assertNull(j.csd1);
        assertEquals(SegmentJournalWalk.AAC_MIME, j.audioMime);
        assertEquals(48_000, j.sampleRate);
        assertEquals(1, j.channels);
        assertEquals(64_000, j.bitrate);
        assertEquals(2, j.aacProfile);
        assertArrayEquals(AAC_CSD, j.audioCsd0);
        assertEquals(45, j.video.size());
        assertEquals(135, j.audio.size());

        byte[] file = new byte[8 + mdat.size()];
        file[3] = 8;  // mdat header with an unset size, as mid-write
        file[4] = 'm';
        file[5] = 'd';
        file[6] = 'a';
        file[7] = 't';
        System.arraycopy(mdat.toByteArray(), 0, file, 8, mdat.size());
        SegmentJournalWalk.Source src = new SegmentJournalWalk.Source() {
            @Override
            public long length() {
                return file.length;
            }

            @Override
            public void readFully(long pos, byte[] dst, int len) {
                System.arraycopy(file, (int) pos, dst, 0, len);
            }
        };
        SegmentJournalWalk.Walk w = SegmentJournalWalk.walk(j, src, SegmentJournalWalk.findMdatPayload(src));
        assertEquals(45, w.video.size());
        assertEquals(135, w.audio.size());
        assertEquals("journal exhausted", w.stopReason);
        assertNull(SegmentJournalWalk.audioVerdict(j, w));
    }

    @Test
    public void theAudioCrcCoversExactlyTheBytesTheMuxerWrote() throws IOException {
        ByteArrayOutputStream jnl = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(jnl);
        SegmentJournal.writeHeader(out, "video/hevc", 2560, 1920, HEVC_CSD, null, aac());
        SegmentJournal journal = new SegmentJournal(new File("writer-crc.mp4.tmp.jnl"), out, true);
        byte[] frame = audio(3);
        ByteBuffer pooled = ByteBuffer.allocateDirect(frame.length + 40);
        pooled.position(16);
        pooled.put(frame);
        pooled.position(5);  // the muxer reads offset/size, whatever the position
        journal.appendAudio(1, pooled, 16, frame.length, 1234L);
        journal.close();

        SegmentJournalWalk.Journal j = SegmentJournalWalk.read(
                new DataInputStream(new ByteArrayInputStream(jnl.toByteArray())));
        CRC32 crc = new CRC32();
        crc.update(frame);
        assertEquals(1, j.audio.size());
        assertEquals((int) crc.getValue(), j.audio.get(0).crc);
        assertEquals(frame.length, j.audio.get(0).size);
        assertEquals(1234L, j.audio.get(0).ptsUs);
        assertEquals(5, pooled.position());
    }

    @Test
    public void aSegmentWithoutAudioKeepsTheOdj1Format() throws IOException {
        ByteArrayOutputStream jnl = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(jnl);
        SegmentJournal.writeHeader(out, "video/hevc", 2560, 1920, HEVC_CSD, null, null);
        int header = out.size();
        SegmentJournal journal = new SegmentJournal(new File("writer-video.mp4.tmp.jnl"), out, false);
        journal.appendVideo(1, 400, 0L);
        journal.appendVideo(0, 300, 66_667L);
        journal.appendAudio(1, ByteBuffer.wrap(audio(0)), 0, 170, 1L);  // ignored: no audio track
        journal.close();
        // Older builds still recover it: ODJ1 magic and 13-byte records.
        byte[] bytes = jnl.toByteArray();
        assertEquals(SegmentJournal.MAGIC, ByteBuffer.wrap(bytes).getInt());
        assertEquals(header + 2 * 13, bytes.length);

        SegmentJournalWalk.Journal j = SegmentJournalWalk.read(
                new DataInputStream(new ByteArrayInputStream(jnl.toByteArray())));
        assertFalse(j.hasAudio());
        assertEquals(2, j.video.size());
        assertEquals(66_667L, j.video.get(1).ptsUs);
    }

    @Test
    public void cabinAudioSegmentsAreJournaledIncludingGapFill() throws IOException {
        String recorder = read("app/src/main/java/com/overdrive/app/surveillance/HardwareEventRecorderGpu.java");
        // The video-only gates are gone: every segment gets a journal.
        assertFalse(recorder.contains("audioTrackIndex < 0) ? tmp : null"));
        assertFalse(recorder.contains("journalPendingTmp = newAudioTrackIndex < 0 ? newTempFile : null;"));
        assertTrue(recorder.contains("journalPendingAudio = newAudioTrackIndex >= 0 ? newAudioCfg : null;"));
        // Live audio is journaled after the muxer took it, gap-fill frames too.
        int write = recorder.indexOf("mux.writeSampleData(trackIdx, data, info);\n            lastAudioPtsUs = rebasedPts;");
        assertTrue(write > 0);
        assertTrue(recorder.indexOf("journal.appendAudio(info.flags, data, info.offset, info.size, rebasedPts);") > write);
        assertTrue(recorder.contains("fill.sink = (frame, size, pts) -> journal.appendAudio(0, frame, 0, size, pts);"));
        // Leftovers written while the segment closes are journaled, and only then is it closed.
        assertTrue(recorder.contains("if (seg.journal != null) seg.journal.appendVideo(info.flags, info.size, rebasedPts);"));
        assertTrue(recorder.contains("seg.journal.appendAudio(info.flags, packet.data, info.offset, info.size, rebasedPts);"));
        int finalize = recorder.indexOf("private void finalizeClosedSegment(");
        int leftovers = recorder.indexOf("java.util.Iterator<MuxerPacket> it = seg.leftovers.iterator();", finalize);
        assertTrue(recorder.indexOf("if (seg.journal != null) seg.journal.close();", finalize) > leftovers);
        String gapFill = read("app/src/main/java/com/overdrive/app/surveillance/AacGapFill.java");
        assertEquals(2, count(gapFill, "if (sink != null) sink.written(frame, "));
    }

    private static int count(String text, String needle) {
        int n = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) n++;
        return n;
    }

    private static String read(String relative) throws IOException {
        Path p = Paths.get(relative);
        if (!Files.exists(p)) p = Paths.get("..").resolve(relative);
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }
}
