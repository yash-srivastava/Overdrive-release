package android.hardware.bydauto.multimedia;

// Compile-only stub. The real class is the DiLink 3/4 framework's (android.hardware.bydauto.multimedia, beside
// BYDAutoMultimediaDevice, whose registerListener takes it and calls it back on the main looper); absent on firmware
// without it, where core never registers one. We only declare the callbacks we actually override (audiosrc: BYD's
// media centre changed its source or its play state).
public abstract class AbsBYDAutoMultimediaListener {
    public AbsBYDAutoMultimediaListener() {}
    public void onMediaTypeChanged(int type) {}
    public void onPlayStateChanged(int state) {}
}
