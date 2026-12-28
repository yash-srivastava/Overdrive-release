package com.overdrive.app.server.hls;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Arrays;

import static com.overdrive.app.server.hls.Boxes.*;

/**
 * A read-only view of a finalized recorder MP4. Only the small prefix and trailing index are
 * copied. Moving moov just before mdat shifts every media byte by exactly the same amount.
 */
public final class Mp4FastStart {
    private static final int PREFIX_LIMIT = 4096;
    private static final int INDEX_LIMIT = 512 * 1024;
    private static final int[] TRACK_PATH = {TRAK, MDIA, MINF, STBL};

    private final byte[] prefix;
    private final int shift;

    private Mp4FastStart(byte[] prefix, int shift) {
        this.prefix = prefix;
        this.shift = shift;
    }

    /** Returns null for front-indexed, fragmented, unusual or malformed files. */
    public static Mp4FastStart inspect(FileChannel source, long length) throws IOException {
        if (length < 32) return null;
        byte[] head = new byte[(int) Math.min(length, PREFIX_LIMIT)];
        Mp4Index.readFully(source, ByteBuffer.wrap(head), 0);
        if (s32(head, 4) != fourcc("ftyp")) return null;
        int media = s32(head, 0);
        if (media < 16 || media > head.length - 8) return null;
        if (s32(head, media + 4) == fourcc("free")) {
            int padding = s32(head, media);
            if (padding < 8 || padding > head.length - media - 8) return null;
            media += padding;
        }
        if (s32(head, media + 4) != fourcc("mdat")) return null;
        long size = u32(head, media);
        int header = size == 1 ? 16 : 8;
        if (media + header > head.length) return null;
        if (header == 16) size = u64(head, media + 8);
        if (size <= header || size > length - media) return null;
        long index = media + size;
        long tail = length - index;
        if (tail < 8 || tail > INDEX_LIMIT) return null;

        byte[] prefix = Arrays.copyOf(head, media + (int) tail);
        ByteBuffer data = ByteBuffer.wrap(prefix);
        data.position(media);
        Mp4Index.readFully(source, data, index);
        if (u32(prefix, media) != tail || s32(prefix, media + 4) != MOOV) return null;
        Mp4FastStart view = new Mp4FastStart(prefix, (int) tail);
        try {
            return view.relocate(data, media + 8, prefix.length, 0, media + header, index) ? view : null;
        } catch (Mp4Exception invalid) {
            return null;
        }
    }

    // Follow only the fixed sample-table path. Every track must have its own valid offset table.
    private boolean relocate(ByteBuffer data, int start, int end, int depth, long first, long limit)
            throws Mp4Exception {
        Iter box = new Iter(prefix, start, end);
        boolean found = false;
        while (box.next()) {
            if (box.type == MVEX || box.type == fourcc("saio") || box.type == fourcc("cmov")) return false;
            if (depth < TRACK_PATH.length) {
                if (box.type != TRACK_PATH[depth]) continue;
                if (!relocate(data, box.payload, box.boxEnd, depth + 1, first, limit)) return false;
            } else {
                if (box.type != STCO && box.type != CO64) continue;
                int width = box.type == STCO ? 4 : 8;
                int p = box.payload;
                if (found || box.boxEnd - p < 8 || s32(prefix, p) != 0) return false;
                long count = u32(prefix, p + 4);
                if (count == 0 || count * width != box.boxEnd - p - 8) return false;
                for (p += 8; p < box.boxEnd; p += width) {
                    long pos = width == 4 ? u32(prefix, p) : u64(prefix, p);
                    if (pos < first || pos >= limit || (width == 4 && pos + shift > 0xffffffffL)) return false;
                    if (width == 4) data.putInt(p, (int) (pos + shift));
                    else data.putLong(p, pos + shift);
                }
            }
            found = true;
        }
        return found;
    }

    /** Write the requested overlap with the virtual header, leaving the rest for the file reader. */
    public int writePrefix(java.io.OutputStream out, long start, long count) throws IOException {
        if (start >= prefix.length) return 0;
        int n = (int) Math.min(count, prefix.length - start);
        out.write(prefix, (int) start, n);
        return n;
    }

    /** Translate a virtual position past the prefix to the unchanged mdat on disk. */
    public long filePosition(long position) {
        return position - shift;
    }
}
