package com.overdrive.app.navmap.cluster;

import java.util.Map;

/** Matches a navigation notification's turn picture against the sender's own drawables. Pure Java. */
public final class ClusterManeuverIcons {
    private static final String PREFIX = "maneuver_";
    private static final int GRID = 24, INK = 40, MAX_DISTANCE = 200, AMBIGUOUS = 40;
    // Pictures this close are the same picture under another name; the earlier name wins.
    private static final int SAME_PICTURE = 15, DISTINCT_PICTURE = 60;

    /**
     * Every drawable name a navigation notification can show, in priority order: the plain
     * maneuver names first, the ramp variants last, so a shared picture keeps the plain name.
     */
    public static final String[] NAMES = names();

    private static String[] names() {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String base : new String[]{"turn_normal", "turn_sharp", "turn_slight", "u_turn"})
            for (String side : new String[]{"left", "right"}) out.add(PREFIX + base + "_" + side);
        for (String base : new String[]{"keep_left", "keep_right", "straight", "merge"})
            out.add(PREFIX + base);
        for (String turn : new String[]{"", "_normal_left", "_normal_right", "_sharp_left",
                "_sharp_right", "_slight_left", "_slight_right", "_straight", "_u_turn"})
            for (String cw : new String[]{"cw", "ccw"})
                out.add(PREFIX + "roundabout_enter_and_exit_" + cw + turn);
        for (String base : new String[]{"destination", "destination_left", "destination_right",
                "destination_straight", "depart", "name_change"}) out.add(PREFIX + base);
        for (String part : new String[]{"enter", "exit"}) for (String cw : new String[]{"cw", "ccw"})
            out.add(PREFIX + "roundabout_" + part + "_" + cw);
        for (String base : new String[]{"fork_left", "fork_right", "merge_left", "merge_right"})
            out.add(PREFIX + base);
        for (String ramp : new String[]{"on_ramp", "off_ramp"})
            for (String side : new String[]{"keep", "normal", "sharp", "slight", "u_turn"})
                for (String left : new String[]{"left", "right"})
                    out.add(PREFIX + ramp + "_" + side + "_" + left);
        return out.toArray(new String[0]);
    }

    private ClusterManeuverIcons() {}

    /** A 24x24 grey signature of the turn picture, or null when it has no ink. */
    public static int[] signature(int[] argb, int width, int height) {
        if (argb == null || width <= 0 || height <= 0 || argb.length < width * height) return null;
        // Any clear corner means a transparent picture; only four opaque corners are a solid one.
        boolean transparent = alpha(argb[0]) < 32 || alpha(argb[width - 1]) < 32
                || alpha(argb[(height - 1) * width]) < 32 || alpha(argb[height * width - 1]) < 32;
        int corner = argb[0];
        float[] ink = new float[width * height];
        int minX = width, minY = height, maxX = -1, maxY = -1;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int pixel = argb[y * width + x];
                float value;
                if (transparent) {
                    value = alpha(pixel);
                } else if (alpha(pixel) < 32) {
                    value = 0;
                } else {
                    value = Math.min(255, Math.abs(red(pixel) - red(corner))
                            + Math.abs(green(pixel) - green(corner)) + Math.abs(blue(pixel) - blue(corner)));
                }
                ink[y * width + x] = value;
                if (value > INK) {
                    minX = Math.min(minX, x); maxX = Math.max(maxX, x);
                    minY = Math.min(minY, y); maxY = Math.max(maxY, y);
                }
            }
        }
        if (maxX < 0) return null;
        int boxWidth = maxX - minX + 1, boxHeight = maxY - minY + 1;
        float scale = (float) GRID / Math.max(boxWidth, boxHeight);
        int drawWidth = Math.max(1, Math.round(boxWidth * scale));
        int drawHeight = Math.max(1, Math.round(boxHeight * scale));
        int offsetX = (GRID - drawWidth) / 2, offsetY = (GRID - drawHeight) / 2;
        int[] out = new int[GRID * GRID];
        for (int dy = 0; dy < drawHeight; dy++) {
            float top = minY + dy * (float) boxHeight / drawHeight;
            float bottom = minY + (dy + 1) * (float) boxHeight / drawHeight;
            for (int dx = 0; dx < drawWidth; dx++) {
                float left = minX + dx * (float) boxWidth / drawWidth;
                float right = minX + (dx + 1) * (float) boxWidth / drawWidth;
                out[(offsetY + dy) * GRID + offsetX + dx] = Math.round(
                        average(ink, height, width, left, top, right, bottom));
            }
        }
        return out;
    }

    /** Sum of absolute differences scaled to 0..1000; 0 = identical. */
    public static int distance(int[] a, int[] b) {
        if (a == null || b == null || a.length != b.length || a.length == 0) return Integer.MAX_VALUE;
        long diff = 0, sum = 0;
        for (int i = 0; i < a.length; i++) {
            diff += Math.abs(a[i] - b[i]);
            sum += a[i] + b[i];
        }
        return sum == 0 ? 0 : (int) (diff * 1000 / sum);
    }

    /**
     * The template that matches the picture, or null when nothing is close enough or two
     * different meanings are. Walks {@link #NAMES}, so the answer never depends on map order;
     * among shared pictures the earlier name keeps the win.
     */
    public static String best(int[] icon, Map<String, int[]> templates) {
        if (icon == null || templates == null || templates.isEmpty()) return null;
        if (icon.length != GRID * GRID) return null;
        String nearest = null;
        int shortest = Integer.MAX_VALUE;
        for (String name : NAMES) {
            int[] template = templates.get(name);
            if (template == null) continue;
            int value = distance(icon, template);
            if (nearest == null || value + SAME_PICTURE < shortest) {
                nearest = name;
                shortest = value;
            }
        }
        if (nearest == null || shortest > MAX_DISTANCE) return null;
        int[] winner = templates.get(nearest);
        for (String name : NAMES) {
            if (name.equals(nearest)) continue;
            int[] other = templates.get(name);
            if (other == null || Math.abs(distance(icon, other) - shortest) > AMBIGUOUS) continue;
            boolean differentMeaning = !meaning(name).equals(meaning(nearest));
            if (differentMeaning && distance(winner, other) > DISTINCT_PICTURE) return null;
        }
        return nearest;
    }

    /** CAN icon for a drawable name, or -1 when it says nothing about the direction. */
    public static int canIconFor(String name) {
        String n = body(name);
        if (n == null) return -1;
        boolean right = has(n, "right"), left = has(n, "left");
        if (n.startsWith("roundabout")) {
            if (!n.contains("ccw") && !n.contains("cw")) return -1;
            return n.contains("ccw") ? 25 : 35;
        }
        if (n.contains("u_turn") || n.contains("uturn")) return right ? 10 : left ? 9 : -1;
        if (n.startsWith("destination") || n.startsWith("arriv") || n.contains("finish")) return 48;
        if (n.contains("sharp")) return right ? 8 : left ? 7 : -1;
        if (n.startsWith("off_ramp")) return right ? 13 : left ? 14 : -1;
        if (n.contains("keep") || n.contains("fork")) return right ? 6 : left ? 4 : -1;
        if (n.contains("merge")) return right ? 5 : left ? 3 : 11;
        if (n.contains("slight")) return right ? 5 : left ? 3 : -1;
        if (n.contains("straight") || n.contains("depart") || n.contains("name_change")) return 11;
        if (n.contains("normal") || n.contains("turn")) return right ? 2 : left ? 1 : -1;
        return -1;
    }

    /** Two names mean the same thing when the parser and the HUD read them the same way. */
    private static String meaning(String name) {
        int icon = canIconFor(name);
        return ClusterNavigationParser.typeForCanIcon(icon) + ":" + hudIconFor(name);
    }

    /** The windshield picture for a roundabout name; 0 for anything else. */
    public static int hudIconFor(String name) {
        String n = body(name);
        if (n == null || !n.startsWith("roundabout")) return 0;
        boolean ccw = n.contains("ccw"), cw = !ccw && n.contains("cw");
        if (!ccw && !cw) return 0;
        int angle;
        if (n.contains("straight")) angle = 0;
        else if (n.contains("u_turn") || n.contains("uturn")) angle = 180;
        else if (n.contains("sharp")) angle = 135;
        else if (n.contains("slight")) angle = 40;
        else if (n.contains("normal")) angle = 90;
        else return 0;
        if (has(n, "left")) angle = -angle;
        // Clockwise runs are the traffic-on-the-left picture.
        return ClusterGuidanceFrame.hudRoundaboutIcon(angle, cw);
    }

    private static String body(String name) {
        return name != null && name.startsWith(PREFIX) ? name.substring(PREFIX.length()) : null;
    }

    private static boolean has(String name, String token) {
        for (String part : name.split("_")) if (part.equals(token)) return true;
        return false;
    }

    /** Area-averaged ink over one output cell, in source pixels. */
    private static float average(float[] ink, int height, int width,
            float left, float top, float right, float bottom) {
        float total = 0f, area = 0f;
        for (int y = Math.max(0, (int) top); y <= (int) bottom && y < height; y++) {
            float overlapY = Math.min(bottom, y + 1) - Math.max(top, y);
            if (overlapY <= 0) continue;
            for (int x = Math.max(0, (int) left); x <= (int) right && x < width; x++) {
                float overlapX = Math.min(right, x + 1) - Math.max(left, x);
                if (overlapX <= 0) continue;
                total += ink[y * width + x] * overlapX * overlapY;
                area += overlapX * overlapY;
            }
        }
        return area == 0f ? 0f : total / area;
    }

    private static int alpha(int pixel) { return pixel >>> 24; }
    private static int red(int pixel) { return (pixel >> 16) & 0xff; }
    private static int green(int pixel) { return (pixel >> 8) & 0xff; }
    private static int blue(int pixel) { return pixel & 0xff; }
}
