package com.overdrive.app.rails.bundle;

import com.overdrive.rails.bundle.BundleContract;

/**
 * lv2-contribcore: which installed launcher core manages, by its signer. Signed like the main app, it is ours. A main
 * app that carries no launcher (a contributor's build, signed with its own key) also accepts the official launcher
 * already installed: it has nothing to install over it, and never removes it. Any other is foreign, left alone.
 */
final class LauncherSigner {
    private LauncherSigner() {}

    /** The installed launcher's BundleContract.SIGNER_*. */
    static int of(boolean signedLikeApp, boolean appCarriesLauncher, boolean officialLauncher) {
        if (signedLikeApp) return BundleContract.SIGNER_MATCH;
        return !appCarriesLauncher && officialLauncher ? BundleContract.SIGNER_OFFICIAL : BundleContract.SIGNER_FOREIGN;
    }

    /** Whether core manages the installed launcher: on, off and HOME. */
    static boolean accepted(int signer) {
        return signer == BundleContract.SIGNER_MATCH || signer == BundleContract.SIGNER_OFFICIAL;
    }
}
