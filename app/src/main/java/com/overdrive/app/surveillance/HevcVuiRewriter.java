package com.overdrive.app.surveillance;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/**
 * Sets the VUI colour description of HEVC SPS NAL units (H.265 7.3.2.2, E.2.1):
 * video_full_range_flag, colour_primaries, transfer_characteristics, matrix_coeffs.
 * ImageWriter input makes the device encoder tag BT.709 although the pixels are BT.601
 * limited; this gives the stream the tags buffer input gets. Anything it does not parse
 * (no VUI, scaling lists, inter-predicted RPS, truncated data) returns null.
 */
final class HevcVuiRewriter {

    private final boolean fullRange;
    private final int primaries;
    private final int transfer;
    private final int matrix;
    private boolean sawSps;

    HevcVuiRewriter(boolean fullRange, int primaries, int transfer, int matrix) {
        this.fullRange = fullRange;
        this.primaries = primaries;
        this.transfer = transfer;
        this.matrix = matrix;
    }

    /** BT.601 625-line primaries, SMPTE 170M transfer and matrix, limited range. */
    static HevcVuiRewriter bt601Limited() {
        return new HevcVuiRewriter(false, 5, 6, 6);
    }

    /**
     * Rewrites each SPS of Annex-B data found before the first slice; everything else is
     * copied as is. Returns {@code data} when nothing changed, a new array when an SPS was
     * rewritten, or null when an SPS could not be parsed.
     */
    byte[] rewriteAnnexB(byte[] data, int len) {
        ByteArrayOutputStream out = null;
        int copied = 0;
        sawSps = false;
        int nal = afterStartCode(data, 0, len);
        while (nal >= 0) {
            int next = startCode(data, nal, len);
            int end = next;
            while (end > nal && data[end - 1] == 0) end--;
            int type = end > nal ? (data[nal] >> 1) & 0x3F : 0;
            if (type < 32) break;  // first slice: the rest of the access unit is left alone
            if (type == 33) {
                sawSps = true;
                byte[] sps = Arrays.copyOfRange(data, nal, end);
                byte[] fixed = rewriteSps(sps);
                if (fixed == null) return null;
                if (fixed != sps) {
                    if (out == null) out = new ByteArrayOutputStream(len + 16);
                    out.write(data, copied, nal - copied);
                    out.write(fixed, 0, fixed.length);
                    copied = end;
                }
            }
            nal = afterStartCode(data, next, len);
        }
        if (out == null) return data;
        out.write(data, copied, len - copied);
        return out.toByteArray();
    }

    /**
     * Offset of the start code of the first slice NAL unit in Annex-B data, or -1 when no
     * slice header starts within {@code len}. Every parameter set lies before it, so
     * {@link #rewriteAnnexB} of that prefix followed by the rest equals a rewrite of the whole.
     */
    static int firstSliceOffset(byte[] d, int len) {
        int nal = afterStartCode(d, 0, len);
        while (nal >= 0 && nal < len) {
            if (((d[nal] >> 1) & 0x3F) < 32) return nal - 3;
            nal = afterStartCode(d, nal, len);
        }
        return -1;
    }

    /** Whether the last {@link #rewriteAnnexB} call met an SPS. */
    boolean sawSps() {
        return sawSps;
    }

    /** One SPS NAL unit without start code: itself if already tagged so, a new array, or null. */
    byte[] rewriteSps(byte[] nal) {
        if (nal.length < 3 || ((nal[0] >> 1) & 0x3F) != 33) return null;
        byte[] rbsp = unescape(nal);
        int stop = stopBit(rbsp);
        try {
            Bits r = new Bits(rbsp);
            r.skip(16 + 4);                      // NAL header, sps_video_parameter_set_id
            int maxSubLayers = r.u(3);
            r.skip(1 + 96);                      // temporal nesting, general profile and level
            int[] subLayerFlags = new int[maxSubLayers];
            for (int i = 0; i < maxSubLayers; i++) subLayerFlags[i] = r.u(2);
            if (maxSubLayers > 0) r.skip(2 * (8 - maxSubLayers));
            for (int flags : subLayerFlags) r.skip(((flags >> 1) * 88) + ((flags & 1) * 8));
            r.ue();                              // sps_seq_parameter_set_id
            if (r.ue() == 3) r.skip(1);          // chroma_format_idc, separate_colour_plane_flag
            r.skipUe(2);                         // picture size
            if (r.u(1) == 1) r.skipUe(4);        // conformance window
            r.skipUe(2);                         // bit depths
            int pocLsbBits = r.ue() + 4;
            r.skipUe(3 * (r.u(1) == 1 ? maxSubLayers + 1 : 1));  // sub-layer ordering info
            r.skipUe(6);                         // block sizes, transform hierarchy depths
            if (r.u(1) == 1 && r.u(1) == 1) return null;  // scaling list data
            r.skip(2);                           // amp, sample adaptive offset
            if (r.u(1) == 1) {                   // pcm
                r.skip(8);
                r.skipUe(2);
                r.skip(1);
            }
            int rpsCount = r.ue();
            for (int i = 0; i < rpsCount; i++) {
                if (i != 0 && r.u(1) == 1) return null;  // inter-predicted RPS
                int pics = r.ue() + r.ue();
                for (int k = 0; k < pics; k++) {
                    r.ue();
                    r.skip(1);
                }
            }
            if (r.u(1) == 1) r.skip(r.ue() * (pocLsbBits + 1));  // long-term reference pictures
            r.skip(2);                           // temporal MVP, strong intra smoothing
            if (r.u(1) == 0) return null;        // no VUI
            if (r.u(1) == 1 && r.u(8) == 255) r.skip(32);  // aspect ratio
            if (r.u(1) == 1) r.skip(1);          // overscan
            int signalStart = r.pos;
            int signalEnd = signalStart + 1;
            int videoFormat = 5;                 // unspecified
            if (r.u(1) == 1) {
                videoFormat = r.u(3);
                boolean full = r.u(1) == 1;
                signalEnd = r.pos + 1;
                if (r.u(1) == 1) {
                    int p = r.u(8);
                    int t = r.u(8);
                    int m = r.u(8);
                    signalEnd = r.pos;
                    if (full == fullRange && p == primaries && t == transfer && m == matrix) {
                        return signalEnd <= stop ? nal : null;
                    }
                }
            }
            if (signalEnd > stop) return null;
            Bits w = new Bits(new byte[rbsp.length + 8]);
            w.copy(rbsp, 0, signalStart);
            w.put(1, 1);                         // video_signal_type_present_flag
            w.put(videoFormat, 3);
            w.put(fullRange ? 1 : 0, 1);
            w.put(1, 1);                         // colour_description_present_flag
            w.put((primaries << 16) | (transfer << 8) | matrix, 24);
            w.copy(rbsp, signalEnd, stop);
            w.put(1, 1);                         // rbsp_stop_one_bit, then byte alignment
            return escape(Arrays.copyOf(w.d, (w.pos + 7) >> 3));
        } catch (IndexOutOfBoundsException truncated) {
            return null;
        }
    }

    private static int afterStartCode(byte[] d, int from, int len) {
        int at = startCode(d, from, len);
        return at + 3 <= len ? at + 3 : -1;
    }

    /** Index of the next 00 00 01 at or after {@code from}, or {@code len}. */
    private static int startCode(byte[] d, int from, int len) {
        for (int i = from; i + 2 < len; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) return i;
        }
        return len;
    }

    private static byte[] unescape(byte[] nal) {
        byte[] out = new byte[nal.length];
        int n = 0;
        int zeros = 0;
        for (byte b : nal) {
            if (zeros < 2 || b != 3) out[n++] = b;
            zeros = b == 0 ? zeros + 1 : 0;
        }
        return Arrays.copyOf(out, n);
    }

    static byte[] escape(byte[] rbsp) {
        byte[] out = new byte[rbsp.length * 3 / 2 + 1];
        int n = 0;
        int zeros = 0;
        for (byte b : rbsp) {
            if (zeros >= 2 && (b & 0xFF) <= 3) {
                out[n++] = 3;
                zeros = 0;
            }
            out[n++] = b;
            zeros = b == 0 ? zeros + 1 : 0;
        }
        return Arrays.copyOf(out, n);
    }

    /** Bit position of rbsp_stop_one_bit, or -1. */
    private static int stopBit(byte[] rbsp) {
        for (int i = rbsp.length - 1; i >= 0; i--) {
            if (rbsp[i] != 0) return i * 8 + 7 - Integer.numberOfTrailingZeros(rbsp[i] & 0xFF);
        }
        return -1;
    }

    /** MSB-first bit reader and writer. */
    private static final class Bits {
        final byte[] d;
        int pos;

        Bits(byte[] d) {
            this.d = d;
        }

        int u(int n) {
            int v = 0;
            for (int i = 0; i < n; i++, pos++) v = (v << 1) | ((d[pos >> 3] >> (7 - (pos & 7))) & 1);
            return v;
        }

        int ue() {
            int zeros = 0;
            while (u(1) == 0) {
                if (++zeros > 30) throw new IndexOutOfBoundsException("ue");
            }
            return (1 << zeros) - 1 + u(zeros);
        }

        void skipUe(int n) {
            for (int i = 0; i < n; i++) ue();
        }

        void skip(int n) {
            if (n < 0 || pos + n > d.length * 8) throw new IndexOutOfBoundsException("skip");
            pos += n;
        }

        void put(int v, int n) {
            for (int i = n - 1; i >= 0; i--, pos++) {
                if (((v >> i) & 1) != 0) d[pos >> 3] |= (byte) (0x80 >> (pos & 7));
            }
        }

        void copy(byte[] src, int from, int to) {
            for (int i = from; i < to; i++) put((src[i >> 3] >> (7 - (i & 7))) & 1, 1);
        }
    }
}
