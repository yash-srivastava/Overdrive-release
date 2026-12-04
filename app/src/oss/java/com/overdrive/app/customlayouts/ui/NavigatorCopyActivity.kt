// Public-build stub. The official build replaces this file with the private Custom Layouts implementation.
// Every member is inert: there is never an app on the cluster to copy.
package com.overdrive.app.customlayouts.ui

import android.app.Activity
import android.os.Bundle

class NavigatorCopyActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
    }
}
