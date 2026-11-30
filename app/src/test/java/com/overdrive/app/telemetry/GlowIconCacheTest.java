package com.overdrive.app.telemetry;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

public class GlowIconCacheTest {

    private static final Object PEDAL = new Object();
    private static final Object BELT = new Object();

    /** Records every render call and returns a fresh value for each. */
    private static final class CountingRenderer implements GlowIconCache.Renderer<String> {
        final List<String> calls = new ArrayList<>();
        boolean fail;

        @Override
        public String render(Object icon, int color, float dx, float dy) {
            String key = (icon == PEDAL ? "pedal" : "belt") + "/" + Integer.toHexString(color)
                    + "/" + dx + "/" + dy;
            calls.add(key);
            return fail ? null : key + "#" + calls.size();
        }
    }

    @Test
    public void hitReturnsTheRenderedValueWithoutRenderingAgain() {
        GlowIconCache<String> cache = new GlowIconCache<>(4);
        CountingRenderer r = new CountingRenderer();

        String first = cache.get(PEDAL, 0xFF22DD22, 0.25f, 0f, r);
        String again = cache.get(PEDAL, 0xFF22DD22, 0.25f, 0f, r);

        assertSame(first, again);
        assertEquals(1, r.calls.size());
    }

    @Test
    public void iconColourAndOffsetAreAllPartOfTheKey() {
        GlowIconCache<String> cache = new GlowIconCache<>(8);
        CountingRenderer r = new CountingRenderer();

        cache.get(PEDAL, 0xFF888888, 0.5f, 0f, r);
        cache.get(BELT, 0xFF888888, 0.5f, 0f, r);
        cache.get(PEDAL, 0xFFFF2222, 0.5f, 0f, r);
        cache.get(PEDAL, 0xFF888888, 0.5000001f, 0f, r);
        cache.get(PEDAL, 0xFF888888, 0.5f, 0.5f, r);

        assertEquals(5, r.calls.size());
        assertEquals(5, cache.size());
    }

    @Test
    public void failedRenderIsNotCached() {
        GlowIconCache<String> cache = new GlowIconCache<>(4);
        CountingRenderer r = new CountingRenderer();
        r.fail = true;

        assertNull(cache.get(BELT, 0xFFFF2222, 0f, 0f, r));
        r.fail = false;
        assertEquals("belt/ffff2222/0.0/0.0#2", cache.get(BELT, 0xFFFF2222, 0f, 0f, r));
        assertEquals(1, cache.size());
    }

    @Test
    public void fullCacheReplacesTheLeastRecentlyUsedEntry() {
        GlowIconCache<String> cache = new GlowIconCache<>(2);
        CountingRenderer r = new CountingRenderer();

        cache.get(PEDAL, 1, 0f, 0f, r);   // A
        cache.get(PEDAL, 2, 0f, 0f, r);   // B
        cache.get(PEDAL, 1, 0f, 0f, r);   // A used again, B is now the oldest
        cache.get(PEDAL, 3, 0f, 0f, r);   // C replaces B
        assertEquals(3, r.calls.size());

        cache.get(PEDAL, 1, 0f, 0f, r);   // A still cached
        assertEquals(3, r.calls.size());
        cache.get(PEDAL, 2, 0f, 0f, r);   // B was evicted
        assertEquals(4, r.calls.size());
        assertEquals(2, cache.size());
    }

    @Test
    public void rendererDrawsIconsThroughTheCacheAndKeepsTheDirectPathForScaledContent()
            throws IOException {
        String src = read("app/src/main/java/com/overdrive/app/telemetry/OverlayBitmapRenderer.java");
        int start = src.indexOf("private void drawIcon(");
        String drawIcon = src.substring(start, src.indexOf("private Bitmap renderGlow(", start));

        assertTrue(drawIcon.contains("if (!contentScaled)"));
        assertTrue(drawIcon.contains("glowCache.get(alpha, color, x - left, y - top, glowRenderer)"));
        assertTrue(drawIcon.contains("c.drawBitmap(glow, left - GLOW_PAD, top - GLOW_PAD, null)"));
        assertTrue(drawIcon.contains("drawIconDirect(c, alpha, x, y, color)"));
        assertFalse(drawIcon.contains("setShadowLayer"));
        assertTrue(src.contains("c.scale(scaleX, 1.0f, innerL, HEIGHT / 2f);\n"
                + "                contentScaled = true;"));
        assertTrue(src.contains("drawIconDirect(new Canvas(glow), (Bitmap) icon, GLOW_PAD + dx, GLOW_PAD + dy, color)"));
        assertTrue(src.contains("glow.setDensity(Bitmap.DENSITY_NONE)"));
        // setShadowLayer(8f) blurs to about 3 sigma = 16 px; the pad must hold all of it.
        int pad = Integer.parseInt(src.replaceAll("(?s).*GLOW_PAD = (\\d+);.*", "$1"));
        assertTrue("GLOW_PAD " + pad, pad >= 16);
    }

    private static String read(String relative) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relative);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(relative.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate repository file: " + relative);
    }
}
