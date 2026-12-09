package com.overdrive.app.keygrab;

/** JNI surface of libkeygrab.so (cpp/keygrab/keygrab.c). Daemon process only. */
final class KeyGrabNative {

    private static volatile boolean loaded;
    private static volatile String loadError = "not loaded";

    private KeyGrabNative() {}

    /** Explicit-path load: the app_process daemon can't resolve libraries by name. */
    static synchronized boolean load(String nativeLibDir) {
        if (loaded) return true;
        try {
            if (nativeLibDir != null) System.load(nativeLibDir + "/libkeygrab.so");
            else System.loadLibrary("keygrab");
            loaded = true;
        } catch (Throwable t) {
            loadError = t.getClass().getSimpleName() + ": " + t.getMessage();
        }
        return loaded;
    }

    static String loadError() { return loadError; }

    /** "name|phys" of an evdev node, or null if it can't be opened. */
    static native String nativeDeviceInfo(String device);

    /** Opens the source device and creates the uinput clone. 0, or a negative errno. */
    static native int nativeOpen(String device);

    /** EVIOCGRAB on/off on the source. 0, or a negative errno. */
    static native int nativeGrab(boolean on);

    /**
     * Next key event into out[0]=raw code, out[1]=value, out[2]/out[3]=event time (realtime
     * seconds / microseconds). 1 event, 0 timeout, <0 errno. out needs 4 slots.
     */
    static native int nativeRead(int[] out, int timeoutMs);

    /** One key event + SYN to the clone. 0, or a negative errno. */
    static native int nativeForward(int rawCode, int value);

    /** Releases the grab, destroys the clone, closes both. Idempotent. */
    static native void nativeClose();

    /**
     * "name|phys|bus|vendor|product|version|flags" of an evdev node (ids hex; flags k=keys,
     * a=abs, r=rel), or null if it can't be opened. For the passive observer.
     */
    static native String nativeDescribe(String device);

    /** Passive observer: replaces the observed device set (read-only, no grab). Returns how many opened. */
    static native int nativeObserveSet(String[] devices);

    /**
     * Passive observer: next key event, out[0]=device index (into the last set), out[1]=raw
     * code, out[2]=value, out[3]/out[4]=event time sec/usec. 1 event, 0 timeout, <0 errno.
     */
    static native int nativeObserveRead(int[] out, int timeoutMs);

    /** Passive observer: closes every observed device. */
    static native void nativeObserveClose();
}
