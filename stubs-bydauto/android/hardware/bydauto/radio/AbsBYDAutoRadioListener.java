package android.hardware.bydauto.radio;

import android.hardware.IBYDAutoListener;

// Compile-only stub. The real class (DiLink 3/4 framework) implements IBYDAutoListener itself and turns the radio
// device's events into these callbacks; BYDAutoRadioDevice.registerListener takes it. We only declare the callbacks we
// actually override (audiosrc: the radio's station while it is the source).
public abstract class AbsBYDAutoRadioListener implements IBYDAutoListener {
    public AbsBYDAutoRadioListener() {}
    public void onRadioStateChanged(int state) {}
    public void onCurFreqChanged(int radioState, int band, int frequency) {}
}
