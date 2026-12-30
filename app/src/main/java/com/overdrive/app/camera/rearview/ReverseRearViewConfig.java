package com.overdrive.app.camera.rearview;

import androidx.annotation.Nullable;

import com.overdrive.app.config.UnifiedConfigManager;

import org.json.JSONObject;

/** The settings of {@link ReverseRearView}: the config's {@link #SECTION} section, and where they put the view. */
public final class ReverseRearViewConfig {
    public static final String SECTION = "reverseView";

    static final int MIN_SIZE_PCT = 15;
    static final int MAX_SIZE_PCT = 40;
    static final int DEFAULT_SIZE_PCT = 25;
    /** From the edges of the screen, as the blind-spot card. */
    static final int INSET_PX = 24;

    final boolean enabled;
    /** The view's width in percent of the screen's longer side, so it is as large in portrait as in landscape. */
    final int sizePct;
    /** The top left corner instead of the top right. Never a bottom one: BYD's guidelines and buttons are there. */
    final boolean left;

    ReverseRearViewConfig(boolean enabled, int sizePct, boolean left) {
        this.enabled = enabled;
        this.sizePct = sizePct;
        this.left = left;
    }

    static ReverseRearViewConfig parse(@Nullable JSONObject o) {
        if (o == null) return new ReverseRearViewConfig(false, DEFAULT_SIZE_PCT, false);
        int size = o.optInt("sizePct", DEFAULT_SIZE_PCT);
        return new ReverseRearViewConfig(o.optBoolean("enabled", false),
                Math.max(MIN_SIZE_PCT, Math.min(MAX_SIZE_PCT, size)), "tl".equals(o.optString("corner")));
    }

    static ReverseRearViewConfig load() {
        return parse(UnifiedConfigManager.loadConfig().optJSONObject(SECTION));
    }

    /** The view on a screen of {@code panelW} x {@code panelH}: {x, y, w, h}, 4:3 as the camera, top half at most. */
    int[] rect(int panelW, int panelH) {
        int w = Math.min(Math.round(Math.max(panelW, panelH) * sizePct / 100f), panelW - 2 * INSET_PX);
        int h = Math.round(w * 3f / 4f);
        int maxH = panelH / 2 - INSET_PX;
        if (h > maxH) {
            h = maxH;
            w = Math.round(h * 4f / 3f);
        }
        return new int[]{left ? INSET_PX : panelW - w - INSET_PX, INSET_PX, w, h};
    }
}
