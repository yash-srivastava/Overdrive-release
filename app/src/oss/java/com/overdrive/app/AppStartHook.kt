package com.overdrive.app

import android.app.Application

/** Where a build's own additions start with the main process. The open-source build has none. */
object AppStartHook {
    @JvmStatic
    fun onMainProcess(app: Application) {}
}
