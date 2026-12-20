package com.overdrive.app.mcp.tools;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;

import java.io.ByteArrayOutputStream;

/**
 * Android side of {@link CameraImageFit}: stills decoded down (never at full resolution), cropped or composed, and
 * encoded within the budget. Every bitmap is recycled before returning.
 */
final class CameraImages {

    private static final String JPEG = "image/jpeg";

    private CameraImages() {}

    /** {@code jpeg} unchanged when it already fits, else decoded down and re-encoded; null when it isn't a picture. */
    static byte[] fit(byte[] jpeg) {
        BitmapFactory.Options bounds = bounds(jpeg);
        if (bounds == null) return null;
        if (JPEG.equals(bounds.outMimeType)
                && CameraImageFit.fitsAsIs(bounds.outWidth, bounds.outHeight, jpeg.length)) {
            return jpeg;
        }
        int[] size = CameraImageFit.fitSize(bounds.outWidth, bounds.outHeight, CameraImageFit.MAX_WIDTH);
        if (size == null) return null;
        Bitmap decoded = decode(jpeg, CameraImageFit.sampleSize(bounds.outWidth, size[0]));
        if (decoded == null) return null;
        try {
            return encode(decoded, size[0], size[1]);
        } finally {
            decoded.recycle();
        }
    }

    /** A decoded frame, fitted to the budget. */
    static byte[] encodeFitted(Bitmap frame) {
        int[] size = CameraImageFit.fitSize(frame.getWidth(), frame.getHeight(), CameraImageFit.MAX_WIDTH);
        return size == null ? null : encode(frame, size[0], size[1]);
    }

    /** Quadrant {@code q} (0 top-left .. 3 bottom-right) of a decoded frame, fitted to the budget. */
    static byte[] encodeQuadrant(Bitmap frame, int q) {
        int[] r = CameraViews.quadrantRect(q, frame.getWidth(), frame.getHeight());
        Bitmap tile = Bitmap.createBitmap(frame, r[0], r[1], r[2], r[3]);
        try {
            return encodeFitted(tile);
        } finally {
            if (tile != frame) tile.recycle();
        }
    }

    /** Four tile JPEGs in mosaic order drawn into one 2x2 picture, each decoded down to its cell. */
    static byte[] mosaic(byte[][] tiles) {
        if (tiles == null || tiles.length != 4) return null;
        BitmapFactory.Options first = bounds(tiles[0]);
        if (first == null) return null;
        int[] cell = CameraImageFit.mosaicTile(first.outWidth, first.outHeight);
        if (cell == null) return null;
        Bitmap out = Bitmap.createBitmap(cell[0] * 2, cell[1] * 2, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(out);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
            for (int i = 0; i < 4; i++) {
                BitmapFactory.Options b = bounds(tiles[i]);
                if (b == null) return null;
                Bitmap tile = decode(tiles[i], CameraImageFit.sampleSize(b.outWidth, cell[0]));
                if (tile == null) return null;
                try {
                    int[] r = CameraViews.quadrantRect(i, out.getWidth(), out.getHeight());
                    canvas.drawBitmap(tile, null, new Rect(r[0], r[1], r[0] + r[2], r[1] + r[3]), paint);
                } finally {
                    tile.recycle();
                }
            }
            return encode(out, out.getWidth(), out.getHeight());
        } finally {
            out.recycle();
        }
    }

    /** {@code src} at {@code w}x{@code h}, lowering quality then size until it fits; null when it never does. */
    static byte[] encode(Bitmap src, int w, int h) {
        for (int attempt = 0; attempt < CameraImageFit.ATTEMPTS; attempt++) {
            int[] target = CameraImageFit.attemptSize(w, h, attempt);
            Bitmap scaled = src.getWidth() == target[0] && src.getHeight() == target[1]
                    ? src : Bitmap.createScaledBitmap(src, target[0], target[1], true);
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream(96 * 1024);
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, CameraImageFit.quality(attempt), out)) {
                    return null;
                }
                if (out.size() <= CameraImageFit.MAX_BYTES) return out.toByteArray();
            } finally {
                if (scaled != src) scaled.recycle();
            }
        }
        return null;
    }

    private static BitmapFactory.Options bounds(byte[] jpeg) {
        if (jpeg == null || jpeg.length == 0) return null;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
        return o.outWidth > 0 && o.outHeight > 0 ? o : null;
    }

    private static Bitmap decode(byte[] jpeg, int sampleSize) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = Math.max(1, sampleSize);
        o.inPreferredConfig = Bitmap.Config.ARGB_8888;
        return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
    }
}
