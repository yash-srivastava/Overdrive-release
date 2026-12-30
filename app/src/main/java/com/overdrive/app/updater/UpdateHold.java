package com.overdrive.app.updater;

import com.overdrive.app.config.ServiceModeFeatureGate;
import com.overdrive.app.config.ServiceVisit;

/**
 * Updates wait while Hide OverDrive or the selectable App updates pause is on. OverDrive's post-update work needs
 * MainActivity, which Hide OverDrive turns off, so every update path asks this first: web, Telegram and in-app
 * installs refuse, automatic updates are deferred, and the installer refuses too, including a pause during download.
 * An update that lands anyway is finished by {@code HeadlessAppInit.afterUpdate}.
 */
public final class UpdateHold {
    private UpdateHold() {}

    /**
     * True during Hide OverDrive or an App updates pause, as this process knows it: the daemon's gate or the shared
     * config (read at most every 2 s).
     */
    public static boolean isHeld() {
        return ServiceVisit.isHiddenInConfig()
                || ServiceModeFeatureGate.isPausedInConfig("updates");
    }
}
