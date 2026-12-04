package com.overdrive.app.rails.bundle

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import com.overdrive.rails.bundle.BundleContract
import com.overdrive.rails.bundle.BundleStatus

/**
 * Make default home as the owner's own choice (lv2-fixcore), shared by Settings → Home launcher and the invitation to
 * try the launcher (lv2-optin): once core made the launcher a home candidate (ACTION_PREPARE_DEFAULT), the launcher
 * asks Android for the HOME role with Android's own dialog. Refused, or where it can't be asked, the caller falls back to
 * core's silent ACTION_MAKE_DEFAULT. Main thread.
 */
internal class HomeRoleRequest(private val activity: ComponentActivity, private val key: String) {
    private var launcher: ActivityResultLauncher<Intent>? = null

    /**
     * Starts the launcher's HOME role request; false when it can't (an older launcher, or it doesn't start), else
     * [answer] hears whether the launcher holds HOME afterwards.
     */
    fun launch(answer: (held: Boolean) -> Unit): Boolean {
        release()
        val l = activity.activityResultRegistry.register(key, ActivityResultContracts.StartActivityForResult()) { r ->
            release()
            answer(r.resultCode == Activity.RESULT_OK)
        }
        launcher = l
        return try {
            l.launch(Intent().setComponent(ComponentName(
                BundleContract.LAUNCHER_PACKAGE, BundleContract.LAUNCHER_HOME_ROLE_ACTIVITY)))
            true
        } catch (_: Throwable) {
            release()
            false
        }
    }

    /** Forgets a request in flight (its answer is dropped). */
    fun release() {
        launcher?.unregister()
        launcher = null
    }

    companion object {
        /**
         * Whether the role path applies: core knows ACTION_PREPARE_DEFAULT, HOME isn't merely being put back (taken by
         * another app: core's own path, as the owner chose the launcher before), Android 10+, and an activity to ask from.
         */
        fun applies(s: BundleStatus?, activity: ComponentActivity?): Boolean =
            s != null && !s.homeTaken && s.coreVersion >= 2 && Build.VERSION.SDK_INT >= 29 && activity != null

        /** The activity behind [context], or null. */
        fun activityOf(context: Context): ComponentActivity? {
            var c: Context? = context
            while (c is ContextWrapper) {
                if (c is ComponentActivity) return c
                c = c.baseContext
            }
            return null
        }
    }
}
