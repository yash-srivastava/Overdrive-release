package com.overdrive.app.rails.bundle

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.overdrive.app.R
import com.overdrive.app.config.ServiceVisit
import com.overdrive.app.util.AppLocaleContext
import com.overdrive.rails.bundle.BundleContract

/**
 * lv2-fixcore: the main app's half of core's HOME watch. Core (the shell-UID daemon, which has no notifications of its
 * own) calls the app's rails provider with [BundleContract.METHOD_HOME_NOTICE] when HOME was taken from the OverDrive
 * launcher, when the launcher keeps stopping while it is the home, and when either is over; this posts or clears the
 * one notification. "Restore OverDrive home" puts the launcher back with one tap ([HomeActionReceiver]); the
 * notification itself opens the recovery screen ([HomeRecoveryActivity]).
 */
object HomeNotices {
    private const val TAG = "HomeNotices"
    private const val CHANNEL_ID = "launcher_home"
    const val NOTIFICATION_ID = 9312

    /** Binder thread of the provider call: posts or clears the notice. Never throws. */
    @JvmStatic
    fun onCoreNotice(context: Context?, notice: Int, homePackage: String?) {
        val ctx = context?.applicationContext ?: return
        try {
            // A hidden Service Mode visit hands HOME to BYD's launcher on purpose: no notice, so no sound, and one
            // left from before goes.
            if (ServiceVisit.isHiddenInConfig()) {
                cancel(ctx)
                return
            }
            when (notice) {
                BundleContract.NOTICE_HOME_TAKEN -> post(ctx, taken = true, homePackage = homePackage)
                BundleContract.NOTICE_HOME_FAILING -> post(ctx, taken = false, homePackage = null)
                else -> cancel(ctx)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "home notice $notice not shown: $t")
        }
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    private fun post(ctx: Context, taken: Boolean, homePackage: String?) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        val strings = AppLocaleContext.of(ctx)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, strings.getString(R.string.home_notice_channel),
                    NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = strings.getString(R.string.home_notice_channel_desc)
                    setShowBadge(false)
                }
            )
        }
        val open = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, HomeRecoveryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val title: String
        val text: String
        if (taken) {
            val who = label(ctx, homePackage)
            title = strings.getString(R.string.home_notice_taken_title)
            text = if (who != null) strings.getString(R.string.home_notice_taken_text, who)
            else strings.getString(R.string.home_notice_taken_text_unset)
        } else {
            title = strings.getString(R.string.home_notice_failing_title)
            text = strings.getString(R.string.home_notice_failing_text)
        }
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(ctx, CHANNEL_ID)
        else @Suppress("DEPRECATION") Notification.Builder(ctx)
        b.setSmallIcon(R.drawable.ic_saved_home)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
        if (taken) {
            val restore = PendingIntent.getBroadcast(
                ctx, 1,
                Intent(ctx, HomeActionReceiver::class.java).setAction(HomeActionReceiver.ACTION_RESTORE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            @Suppress("DEPRECATION")
            b.addAction(Notification.Action.Builder(null, strings.getString(R.string.home_notice_restore), restore).build())
        }
        nm.notify(NOTIFICATION_ID, b.build())
    }

    /** The app label of [pkg], or null for none (Android asks which home to use). */
    fun label(ctx: Context, pkg: String?): String? {
        if (pkg == null) return null
        return try {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString().takeIf { it.isNotBlank() } ?: pkg
        } catch (_: Throwable) {
            pkg
        }
    }
}
