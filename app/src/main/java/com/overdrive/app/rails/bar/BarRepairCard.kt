package com.overdrive.app.rails.bar

import android.os.Build
import android.view.View
import android.widget.TextView
import com.overdrive.app.R
import com.overdrive.rails.bar.BarContract

/** Settings → Appearance: the Repair BYD bar card (Android 10 head units, where the system bar can hide BYD's bar). */
object BarRepairCard {
    @JvmStatic
    fun bind(root: View) {
        if (Build.VERSION.SDK_INT >= 30) return
        val card = root.findViewById<View>(R.id.cardBarRepair) ?: return
        val row = root.findViewById<View>(R.id.rowBarRepair) ?: return
        val status = root.findViewById<TextView>(R.id.tvBarRepairStatus) ?: return
        card.visibility = View.VISIBLE
        status.setText(R.string.settings_bar_repair_status_idle)
        row.setOnClickListener {
            row.isEnabled = false
            status.setText(R.string.settings_bar_repair_status_running)
            val app = root.context.applicationContext
            Thread({
                val r = BarAppRepair.repair(app)
                root.post {
                    row.isEnabled = true
                    status.setText(when (r.status) {
                        BarContract.REPAIR_NOTHING -> R.string.settings_bar_repair_status_nothing
                        BarContract.REPAIR_FIXED -> R.string.settings_bar_repair_status_fixed
                        else -> R.string.settings_bar_repair_status_failed
                    })
                }
            }, "BarRepair").start()
        }
    }
}
