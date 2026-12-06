package com.overdrive.app.surveillance;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;

import org.junit.Test;

/**
 * SPS bytes captured on a DiLink 3.0 from OMX.qcom.video.encoder.hevc (2560x1920): the
 * ByteBuffer-input SPS carries VUI colours 5/6/6, the ImageWriter-input SPS 1/1/1, and the
 * two differ only there. The kvazaar and x265 SPS come from those encoders, and the expected
 * outputs from ffmpeg's hevc_metadata bitstream filter set to the same colours.
 */
public class HevcVuiRewriterTest {

    private static final String OMX_WRITER_SPS =
            "420101016000000300b00000030000030096a0014020078165aee4c92ea5202020205da14250";
    private static final String OMX_BUFFER_SPS =
            "420101016000000300b00000030000030096a0014020078165aee4c92ea520a0c0c05da14250";
    private static final String OMX_VPS = "40010c01ffff016000000300b00000030000030096ac09";
    private static final String OMX_PPS = "4401c0e24f09c1e0f60840";
    // VUI without video_signal_type: the rewrite inserts 29 bits.
    private static final String KVAZAAR_SPS =
            "4201020160000003008000000300000300ba0000a0208105b04021924cab01010000030001000003000f08";
    private static final String KVAZAAR_BT601 =
            "4201020160000003008000000300000300ba0000a0208105b04021924cab016a0a0c0c080000030008000003007840";
    // Full range with unspecified colours.
    private static final String X265_SPS =
            "4201010408000003009e0800000300001e90041020b2cacd24995e02dc08080010000003001000000300f080";
    private static final String X265_BT601 =
            "4201010408000003009e0800000300001e90041020b2cacd24995e02d414181810000003001000000300f080";

    @Test
    public void imageWriterSpsBecomesTheByteBufferSps() {
        byte[] out = HevcVuiRewriter.bt601Limited().rewriteSps(hex(OMX_WRITER_SPS));
        assertArrayEquals(hex(OMX_BUFFER_SPS), out);
    }

    @Test
    public void spsThatAlreadyHasTheTagsIsReturnedAsIs() {
        byte[] sps = hex(OMX_BUFFER_SPS);
        assertSame(sps, HevcVuiRewriter.bt601Limited().rewriteSps(sps));
    }

    @Test
    public void missingSignalTypeIsInsertedAndTheSpsGrows() {
        byte[] out = HevcVuiRewriter.bt601Limited().rewriteSps(hex(KVAZAAR_SPS));
        assertArrayEquals(hex(KVAZAAR_BT601), out);
    }

    @Test
    public void fullRangeIsClearedWithTheColours() {
        byte[] out = HevcVuiRewriter.bt601Limited().rewriteSps(hex(X265_SPS));
        assertArrayEquals(hex(X265_BT601), out);
    }

    @Test
    public void emulationPreventionIsAddedAndReadBack() {
        // Colours 0/0/0 put 24 zero bits into the RBSP, so escape bytes must be inserted.
        HevcVuiRewriter zeros = new HevcVuiRewriter(false, 0, 0, 0);
        byte[] out = zeros.rewriteSps(hex(OMX_WRITER_SPS));
        for (int i = 2; i < out.length; i++) {
            boolean startCodeLike = out[i - 2] == 0 && out[i - 1] == 0 && (out[i] & 0xFF) <= 2;
            assertTrue("unescaped 00 00 0x at " + i, !startCodeLike);
        }
        assertTrue(out.length > hex(OMX_WRITER_SPS).length);
        assertSame(out, new HevcVuiRewriter(false, 0, 0, 0).rewriteSps(out));
        assertArrayEquals(hex(OMX_BUFFER_SPS), HevcVuiRewriter.bt601Limited().rewriteSps(out));
    }

    @Test
    public void annexBRewritesTheSpsAndStopsAtTheFirstSlice() {
        byte[] slice = hex("2601af1234");  // IDR_W_RADL header and payload stub
        byte[] keyframe = annexB(hex(OMX_VPS), hex(OMX_WRITER_SPS), hex(OMX_PPS), slice,
                hex(OMX_WRITER_SPS));
        // The recorder passes a reused scratch array longer than the frame.
        byte[] scratch = java.util.Arrays.copyOf(keyframe, keyframe.length + 64);
        java.util.Arrays.fill(scratch, keyframe.length, scratch.length, (byte) 0x42);
        HevcVuiRewriter r = HevcVuiRewriter.bt601Limited();
        byte[] out = r.rewriteAnnexB(scratch, keyframe.length);
        byte[] expected = annexB(hex(OMX_VPS), hex(OMX_BUFFER_SPS), hex(OMX_PPS), slice,
                hex(OMX_WRITER_SPS));
        assertArrayEquals(expected, out);
        assertTrue(r.sawSps());
    }

    @Test
    public void rewritingOnlyThePrefixBeforeTheFirstSliceGivesTheSameBytes() {
        byte[] slice = hex("2601af1234");
        byte[] keyframe = annexB(hex(OMX_VPS), hex(OMX_WRITER_SPS), hex(OMX_PPS), slice,
                hex(OMX_WRITER_SPS));
        int prefix = HevcVuiRewriter.firstSliceOffset(keyframe, keyframe.length);
        assertEquals(4 + hex(OMX_VPS).length + 3 + hex(OMX_WRITER_SPS).length + 3
                + hex(OMX_PPS).length, prefix);
        HevcVuiRewriter r = HevcVuiRewriter.bt601Limited();
        ByteArrayOutputStream joined = new ByteArrayOutputStream();
        byte[] head = r.rewriteAnnexB(keyframe, prefix);
        joined.write(head, 0, head.length);
        joined.write(keyframe, prefix, keyframe.length - prefix);
        assertArrayEquals(r.rewriteAnnexB(keyframe, keyframe.length), joined.toByteArray());
        // A window that ends on the slice's start code, before its header, finds no slice.
        assertEquals(-1, HevcVuiRewriter.firstSliceOffset(keyframe, prefix + 3));
        byte[] csd = annexB(hex(OMX_VPS), hex(OMX_BUFFER_SPS), hex(OMX_PPS));
        assertEquals(-1, HevcVuiRewriter.firstSliceOffset(csd, csd.length));
        // TRAIL_N has NAL type 0, so its header byte is 0x00.
        byte[] trailN = annexB(hex("0001d0"));
        assertEquals(1, HevcVuiRewriter.firstSliceOffset(trailN, trailN.length));
    }

    @Test
    public void annexBWithNothingToChangeReturnsTheSameArray() {
        byte[] csd = annexB(hex(OMX_VPS), hex(OMX_BUFFER_SPS), hex(OMX_PPS));
        HevcVuiRewriter r = HevcVuiRewriter.bt601Limited();
        assertSame(csd, r.rewriteAnnexB(csd, csd.length));
        assertTrue(r.sawSps());
        // An access unit without parameter sets is unchanged, and says so.
        byte[] slices = annexB(hex("2601af1234"));
        assertSame(slices, r.rewriteAnnexB(slices, slices.length));
        assertTrue(!r.sawSps());
    }

    @Test
    public void escapeGuardsEveryZeroZeroPrefixUpToThree() {
        byte[] rbsp = hex("000003000001000002000004");
        assertArrayEquals(hex("000003030000030100000302000004"), HevcVuiRewriter.escape(rbsp));
    }

    @Test
    public void growingSpsKeepsTheOtherNalUnits() {
        byte[] csd = annexB(hex(OMX_VPS), hex(KVAZAAR_SPS), hex(OMX_PPS));
        byte[] out = HevcVuiRewriter.bt601Limited().rewriteAnnexB(csd, csd.length);
        assertArrayEquals(annexB(hex(OMX_VPS), hex(KVAZAAR_BT601), hex(OMX_PPS)), out);
    }

    @Test
    public void unparseableSpsReturnsNull() {
        HevcVuiRewriter r = HevcVuiRewriter.bt601Limited();
        byte[] sps = hex(OMX_WRITER_SPS);
        byte[] truncated = java.util.Arrays.copyOf(sps, 20);
        assertNull(r.rewriteSps(truncated));
        assertNull(r.rewriteSps(hex(OMX_PPS)));
        byte[] csd = annexB(hex(OMX_VPS), truncated, hex(OMX_PPS));
        assertNull(r.rewriteAnnexB(csd, csd.length));
    }

    private static byte[] annexB(byte[]... nals) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < nals.length; i++) {
            byte[] startCode = i == 0 ? new byte[] {0, 0, 0, 1} : new byte[] {0, 0, 1};
            out.write(startCode, 0, startCode.length);
            out.write(nals[i], 0, nals[i].length);
        }
        return out.toByteArray();
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }
}
