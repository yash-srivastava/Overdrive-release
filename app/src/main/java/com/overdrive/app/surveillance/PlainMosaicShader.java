package com.overdrive.app.surveillance;

import java.util.Locale;

/** Shader variant for a legacy four-camera grid without optional effects. */
final class PlainMosaicShader {
    private PlainMosaicShader() { }

    // Same transform as the general vertex shader with manual Y-flip enabled.
    static final String VERTEX =
        "attribute vec4 aPosition;\n" +
        "attribute vec2 aTexCoord;\n" +
        "uniform mat4 uTexMatrix;\n" +
        "varying vec2 vTexCoord;\n" +
        "void main() {\n" +
        "    gl_Position = aPosition;\n" +
        "    vec2 src = vec2(aTexCoord.x, 1.0 - aTexCoord.y);\n" +
        "    vTexCoord = (uTexMatrix * vec4(src, 0.0, 1.0)).xy;\n" +
        "}\n";

    // Shared with the general shader so the quadrant boundaries and UVs agree.
    static final String GRID_COORDS =
        "        vec2 gridPos = step(0.5, vTexCoord);\n" +
        "        float stripOffsetX;\n" +
        "        if (gridPos.x < 0.5) {\n" +
        "            stripOffsetX = gridPos.y < 0.5 ? frontOffset : rearOffset;\n" +
        "        } else {\n" +
        "            stripOffsetX = gridPos.y < 0.5 ? rightOffset : leftOffset;\n" +
        "        }\n" +
        "        float localX = mod(vTexCoord.x, 0.5) * 0.5;\n" +
        "        float localY = mod(vTexCoord.y, 0.5) * 2.0;\n";

    static final String GRID_OFFSETS =
        "    float frontOffset = %.5f;\n" +
        "    float rightOffset = %.5f;\n" +
        "    float rearOffset  = %.5f;\n" +
        "    float leftOffset  = %.5f;\n";

    static final String GRID_SAMPLE = "vec2(stripOffsetX + localX, localY)";

    static boolean eligible(int cameraLayout, int recordLayout, float k1, float k2,
                            boolean redMask, boolean overlayActive) {
        return cameraLayout == 0 && recordLayout == 0 && k1 == 0f && k2 == 0f
            && !redMask && !overlayActive;
    }

    static String fragment(float[] offsets, boolean texture2D) {
        String sampler = texture2D
            ? "precision highp float;\nuniform sampler2D uCameraTex;\n"
            : "#extension GL_OES_EGL_image_external : require\n" +
                "precision highp float;\nuniform samplerExternalOES uCameraTex;\n";
        return String.format(Locale.US, sampler +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" + GRID_OFFSETS + GRID_COORDS +
            "    gl_FragColor = texture2D(uCameraTex, " + GRID_SAMPLE + ");\n" +
            "}\n", offsets[0], offsets[1], offsets[2], offsets[3]);
    }
}
