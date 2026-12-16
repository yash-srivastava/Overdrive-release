package com.overdrive.app.surveillance;

import java.util.Locale;

/**
 * Which engine builds the recording grid: the GPU mosaic shader, or the CPU
 * copy straight into the encoder's YUV input (camera.recordingEngine).
 * Unset = platform default: CPU on {@link #isLegacyCpuReaderHeadUnit() legacy CPU-reader
 * head units}, GPU elsewhere.
 */
public final class RecordingEngine {

    public static final String CONFIG_KEY = "recordingEngine";
    // "<why>@<versionCode>": a failure that keeps this build on the GPU across restarts.
    public static final String BLOCK_KEY = "recordingEngineBlock";
    public static final String CPU = "cpu";
    public static final String GPU = "gpu";

    // Why recording stays on the GPU (reported to the Camera probe dialog).
    public static final String WHY_GPU_SELECTED = "gpu_selected";
    public static final String WHY_CAMERA_MODE = "camera_mode";
    public static final String WHY_DECOUPLED_LANE = "decoupled_lane";
    public static final String WHY_NATIVE_MISSING = "native_missing";
    public static final String WHY_CODEC_REJECTED = "codec_rejected";
    public static final String WHY_FRAMES_UNREADABLE = "frames_unreadable";
    public static final String WHY_RESTART_PENDING = "restart_pending";
    // Car off: sentry records on the GPU so its AI keeps the CPU.
    public static final String WHY_ACC_OFF = "acc_off";

    // A runtime failure keeps this process on the GPU until the daemon restarts.
    private static volatile String sessionBlock;

    // Set by the pipeline before it builds the camera: true when the CPU engine
    // can run on it (car on). The CPU engine never stalls the camera on the
    // encoder, so the decoupled lane steps aside, and the camera keeps a
    // CPU-readable reader for both ACC states.
    private static volatile boolean cpuEngineEnabled;

    private RecordingEngine() {}

    /** "cpu", "gpu", or "" when unset. */
    public static String configured() {
        try {
            org.json.JSONObject cam = com.overdrive.app.config.UnifiedConfigManager
                .loadConfig().optJSONObject("camera");
            return normalize(cam != null ? cam.optString(CONFIG_KEY, "") : "");
        } catch (Throwable t) {
            return "";
        }
    }

    public static boolean defaultIsCpu() {
        try {
            return defaultIsCpu(android.os.Build.PRODUCT, android.os.Build.DEVICE,
                isLegacyCpuReaderHeadUnit(), windshieldConfigured());
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * #2039 follow-up: a D50F only defaults to the CPU engine while no windshield view is
     * configured. With camera 0 running too, the CPU copy maxed the D50F (about 8 fps, 1 s
     * freezes on a drive), so it keeps the GPU engine it had before #2040. DiLink 3 is unchanged.
     */
    static boolean defaultIsCpu(String product, String device, boolean legacyCpuReader,
            boolean windshieldConfigured) {
        if (isDiLink3HeadUnit(product, device)) return true;
        return legacyCpuReader && !windshieldConfigured;
    }

    /** recording.dashcamUseWindshield is on (the CPU engine only records with the car on). */
    static boolean windshieldConfigured() {
        try {
            org.json.JSONObject rec = com.overdrive.app.config.UnifiedConfigManager
                .loadConfig().optJSONObject("recording");
            return rec != null && rec.optBoolean("dashcamUseWindshield", false);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Head units whose camera reader records best on the CPU engine and is paced by
     * capture time: every DiLink 3, and (#2039) a BYD D50F on the Snapdragon trinket
     * board (SM6125, Adreno 610) while it runs the "default" legacy AVM ImageReader
     * mode. On that GPU the mosaic engine falls to ~7 fps with BYD's map open; the CPU
     * engine holds 15 fps. Drives the engine default and the camera's capture-clock,
     * GPU-bind-skip and even-cadence gates. DiLink 3-only behaviour keeps
     * {@link #isDiLink3HeadUnit}.
     */
    public static boolean isLegacyCpuReaderHeadUnit() {
        try {
            return isLegacyCpuReaderHeadUnit(android.os.Build.PRODUCT, android.os.Build.DEVICE,
                android.os.Build.MODEL,
                com.overdrive.app.camera.dilink5.DiLink5Platform.currentActiveMode());
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean isLegacyCpuReaderHeadUnit(String product, String device, String model,
            String cameraMode) {
        if (isDiLink3HeadUnit(product, device)) return true;
        return isD50fTrinketHeadUnit(model, device) && isLegacyReaderMode(cameraMode);
    }

    /**
     * BYD D50F ({@code Build.MODEL} like "D50F_LC for BYD AUTO", same rule as
     * D50fDmsOffApplier / KeyFobD50fExperiment, not loaded here to keep this class light)
     * on the trinket board ({@code Build.DEVICE}).
     */
    static boolean isD50fTrinketHeadUnit(String model, String device) {
        return model != null && model.trim().toUpperCase(Locale.ROOT).startsWith("D50F")
            && device != null && "trinket".equals(device.trim().toLowerCase(Locale.ROOT));
    }

    /** camera.cameraMode "default": the legacy AVMCamera ImageReader strip path. */
    static boolean isLegacyReaderMode(String cameraMode) {
        return cameraMode != null && com.overdrive.app.setup.VehicleSetupPlan.MODE_DEFAULT
            .equals(cameraMode.trim().toLowerCase(Locale.ROOT));
    }

    public static boolean prefersCpu() {
        return prefersCpu(configured(), defaultIsCpu());
    }

    static boolean prefersCpu(String configured, boolean defaultCpu) {
        String v = normalize(configured);
        if (CPU.equals(v)) return true;
        if (GPU.equals(v)) return false;
        return defaultCpu;
    }

    public static String normalize(String value) {
        String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        return CPU.equals(v) || GPU.equals(v) ? v : "";
    }

    /** Core version from the build identity ("DiLink3.0"), product first, then device. */
    public static boolean isDiLink3HeadUnit(String product, String device) {
        int v = coreVersion(product);
        if (v <= 0) v = coreVersion(device);
        return v == 3;
    }

    private static int coreVersion(String value) {
        if (value == null) return -1;
        String s = value.toLowerCase(Locale.ROOT);
        int at = "dilink".length();
        if (!s.startsWith("dilink") || at >= s.length()) return -1;
        char c = s.charAt(at);
        if (c < '0' || c > '9') return -1;
        if (at + 1 < s.length() && Character.isDigit(s.charAt(at + 1))) return -1;
        return c - '0';
    }

    public static boolean isCpuEngineEnabled() {
        return cpuEngineEnabled;
    }

    static void setCpuEngineEnabled(boolean enabled) {
        cpuEngineEnabled = enabled;
    }

    static void blockForSession(String why) {
        if (why != null) sessionBlock = why;
    }

    static String sessionBlock() {
        String s = sessionBlock;
        return s != null ? s : persistedBlock();
    }

    /** Stored failure for this app build, or null (an update retries the CPU). */
    static String persistedBlock() {
        try {
            org.json.JSONObject cam = com.overdrive.app.config.UnifiedConfigManager
                .loadConfig().optJSONObject("camera");
            String v = cam != null ? cam.optString(BLOCK_KEY, "") : "";
            int at = v.lastIndexOf('@');
            if (at <= 0) return null;
            return v.substring(at + 1).equals(String.valueOf(com.overdrive.app.BuildConfig.VERSION_CODE))
                ? v.substring(0, at) : null;
        } catch (Throwable t) {
            return null;
        }
    }

    public static String blockEntry(String why) {
        return why + "@" + com.overdrive.app.BuildConfig.VERSION_CODE;
    }
}
