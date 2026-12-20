package com.overdrive.app.diagnostics

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.overdrive.app.R
import com.overdrive.app.diagnostics.DebugSessions.State
import java.io.File

internal class DebugPanel(private val fragment: Fragment) {
    private var selected: String? = null
    private val picker = fragment.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (result.resultCode == Activity.RESULT_OK && uri != null && selected != null) {
            DebugSessions.export(fragment.requireContext(), File(selected!!), uri)
        }
        selected = null
    }

    fun save(out: Bundle) = out.putString("captureExport", selected)

    fun bind(view: View, saved: Bundle?) {
        selected = saved?.getString("captureExport")
        val context = view.context
        val owner = fragment.viewLifecycleOwner
        val toggle = view.findViewById<MaterialSwitch>(R.id.debugModeSwitch)
        val info = view.findViewById<TextView>(R.id.debugModeStatus)
        val export = view.findViewById<TextView>(R.id.debugModeExport)
        val detail = view.findViewById<TextView>(R.id.debugModeDetail)
        val quota = view.findViewById<TextView>(R.id.debugModeQuota)
        val prefs = context.getSharedPreferences("debugOptions", Context.MODE_PRIVATE)
        val levels = context.resources.getStringArray(R.array.debug_capture_levels)
        val limits = DebugSessions.limits.map { context.getString(R.string.debug_capture_mib, it) }.toTypedArray()
        var level = prefs.getInt("detail", 0).coerceIn(levels.indices)
        var limit = prefs.getInt("limit", 1).coerceIn(limits.indices)
        detail.text = levels[level]
        quota.text = limits[limit]
        detail.setOnClickListener {
            MaterialAlertDialogBuilder(context).setTitle(R.string.debug_capture_detail)
                .setSingleChoiceItems(levels, level) { dialog, index ->
                    level = index
                    detail.text = levels[index]
                    prefs.edit().putInt("detail", index).apply()
                    dialog.dismiss()
                }.show()
        }
        quota.setOnClickListener {
            MaterialAlertDialogBuilder(context).setTitle(R.string.debug_capture_limit)
                .setSingleChoiceItems(limits, limit) { dialog, index ->
                    limit = index
                    quota.text = limits[index]
                    prefs.edit().putInt("limit", index).apply()
                    dialog.dismiss()
                }.show()
        }
        toggle.setOnClickListener {
            if (toggle.isChecked) DebugSessions.start(context, Detail.entries[level], DebugSessions.limits[limit])
            else DebugSessions.stop()
        }
        export.setOnClickListener {
            val files = DebugSessions.history.value.orEmpty()
            val labels = files.map {
                val n = it.name
                "${n.take(4)}-${n.substring(4, 6)}-${n.substring(6, 8)}   ${n.substring(9, 11)}:${n.substring(11, 13)}:${n.substring(13, 15)}   ·   ${n.takeLast(6)}"
            }.toTypedArray()
            MaterialAlertDialogBuilder(context).setTitle(R.string.debug_capture_pick)
                .setItems(labels) { _, index ->
                    val file = files[index]
                    selected = file.path
                    try {
                        picker.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "application/zip"
                            putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                            putExtra(Intent.EXTRA_TITLE, "OverDrive-${file.name}.zip")
                        })
                    } catch (_: ActivityNotFoundException) {
                        Toast.makeText(context, R.string.debug_capture_missing_picker, Toast.LENGTH_LONG).show()
                    }
                }.show()
        }
        fun render() {
            val state = DebugSessions.state.value ?: State.OFF
            val active = state == State.LOCAL || state == State.CONNECTED
            val idle = !active && state != State.SAVING && state != State.STARTING && state != State.EXPORTING
            toggle.isChecked = active || state == State.STARTING
            toggle.isEnabled = idle || active
            detail.isEnabled = idle
            quota.isEnabled = idle
            export.isEnabled = idle && !DebugSessions.history.value.isNullOrEmpty()
            info.setText(when (state) {
                State.OFF -> R.string.debug_capture_off
                State.STARTING -> R.string.debug_capture_starting
                State.LOCAL -> R.string.debug_capture_local
                State.CONNECTED -> R.string.debug_capture_connected
                State.SAVING -> R.string.debug_capture_saving
                State.SAVED -> R.string.debug_capture_saved
                State.EXPORTING -> R.string.debug_capture_exporting
                State.EXPORTED -> R.string.debug_capture_exported
                State.FAILED -> R.string.debug_capture_failed
            })
        }
        DebugSessions.state.observe(owner) { render() }
        DebugSessions.history.observe(owner) { render() }
        DebugSessions.refresh(context)
    }
}

internal fun AppCompatActivity.bindDebugIndicator() {
    var attached: AndroidSampler? = null
    var badge: TextView? = null
    DebugSessions.recording.observe(this) { current ->
        if (attached === current) return@observe
        attached?.detach(window)
        attached = current
        if (current != null) {
            runCatching { current.attach(window) }
            if (badge == null) {
                val padding = (resources.displayMetrics.density * 8).toInt()
                val label = TextView(this).apply {
                    setText(R.string.debug_capture_badge)
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelMedium)
                    setTextColor(com.google.android.material.color.MaterialColors.getColor(this, androidx.appcompat.R.attr.colorError))
                    setBackgroundResource(R.drawable.bg_route_status_pill)
                    setPadding(padding, padding / 2, padding, padding / 2)
                    elevation = padding.toFloat()
                }
                addContentView(label, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                    setMargins(padding, padding, padding, padding)
                })
                badge = label
            }
        }
        badge?.visibility = if (current == null) View.GONE else View.VISIBLE
    }
    lifecycle.addObserver(object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) { attached?.detach(window) }
        override fun onResume(owner: LifecycleOwner) {
            DebugTrace.active?.event("ui", "resume", site = "ui.MainActivity#onResume")
        }
        override fun onPause(owner: LifecycleOwner) {
            DebugTrace.active?.event("ui", "pause", site = "ui.MainActivity#onPause")
        }
    })
}
