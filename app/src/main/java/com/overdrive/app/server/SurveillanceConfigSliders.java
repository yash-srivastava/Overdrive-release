package com.overdrive.app.server;

/** Shared HTTP/IPC mapping for the legacy surveillance sliders. */
final class SurveillanceConfigSliders {
    private SurveillanceConfigSliders() {}

    static int requiredBlocks(int level) {
        switch (level) {
            case 1: return 4;
            case 2: return 3;
            case 5: return 1;
            default: return 2;
        }
    }

    static int sensitivityLevel(int blocks) {
        if (blocks >= 4) return 1;
        if (blocks == 3) return 2;
        // Levels 3 and 4 both use two blocks; the legacy readback chooses 3.
        return blocks == 2 ? 3 : 5;
    }

    static int distanceLevel(float minObjectSize) {
        if (minObjectSize >= 0.22f) return 1;
        if (minObjectSize >= 0.15f) return 2;
        if (minObjectSize >= 0.10f) return 3;
        return minObjectSize >= 0.06f ? 4 : 5;
    }

    enum Distance {
        CLOSE(0.25f, "CLOSE (~3m)"),
        NEAR(0.18f, "NEAR (~5m)"),
        MEDIUM(0.12f, "MEDIUM (~8m)"),
        FAR(0.08f, "FAR (~10m)"),
        VERY_FAR(0.05f, "VERY_FAR (~15m)");

        final float minObjectSize;
        final String label;

        Distance(float minObjectSize, String label) {
            this.minObjectSize = minObjectSize;
            this.label = label;
        }

        static Distance forSlider(int level) {
            switch (level) {
                case 1: return CLOSE;
                case 2: return NEAR;
                case 4: return FAR;
                case 5: return VERY_FAR;
                default: return MEDIUM;
            }
        }

        // HTTP's numeric values above 5 are interpreted as metres, not indices.
        static Distance forMetres(int metres) {
            if (metres <= 8) return MEDIUM;
            return metres <= 12 ? FAR : VERY_FAR;
        }

        static Distance forName(String name) {
            try {
                return valueOf(name.toUpperCase());
            } catch (IllegalArgumentException e) {
                return MEDIUM;
            }
        }
    }
}
