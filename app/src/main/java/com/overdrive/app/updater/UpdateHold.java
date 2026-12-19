package com.overdrive.app.updater;

import com.overdrive.app.config.ServiceVisit;

/**
 * Updates wait while a hidden Service Mode visit ("Hide OverDrive") is on. OverDrive's post-update work needs
 * MainActivity, which the visit turns off, so every update path asks this first: the web, Telegram and in-app
 * installs refuse with {@code service_mode.update_held}, automatic updates are deferred, and the installer refuses
 * too, also when a visit starts during a download. An update that lands anyway is finished by
 * {@code HeadlessAppInit.afterUpdate}. False whenever no hidden visit is on.
 */
public final class UpdateHold {
    private UpdateHold() {}

    /**
     * True during a hidden Service Mode visit, as this process knows it: the camera daemon's own visit, elsewhere the
     * shared config (read at most every 2 s).
     */
    public static boolean isHeld() {
        return ServiceVisit.isHiddenInConfig();
    }
}
