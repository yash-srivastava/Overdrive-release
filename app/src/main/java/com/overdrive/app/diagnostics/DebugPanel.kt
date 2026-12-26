package com.overdrive.app.diagnostics

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewStub
import android.view.Window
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
import com.overdrive.app.diagnostics.DebugControls.State
import java.io.File

internal class DebugPanel(private val fragment: Fragment, private val sessions: DebugControls) {
    private var full = false
    private var selected: String? = null
    private val picker = fragment.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (result.resultCode == Activity.RESULT_OK && uri != null && selected != null) {
            sessions.export(fragment.requireContext(), File(selected!!), uri, full)
        }
        selected = null
    }

    fun save(out: Bundle) {
        out.putString("captureExport", selected)
        out.putBoolean("captureFull", full && selected != null)
    }

    private fun choose(file: File, includeDetails: Boolean) {
        selected = file.path
        full = includeDetails
        try {
            picker.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/zip"
                putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                putExtra(Intent.EXTRA_TITLE, if (full) "OverDrive-${file.name}.zip" else "OverDrive-metrics.zip")
            })
        } catch (_: ActivityNotFoundException) {
            selected = null
            Toast.makeText(fragment.requireContext(), R.string.debug_capture_missing_picker, Toast.LENGTH_LONG).show()
        }
    }

    fun bind(view: View, saved: Bundle?) {
        full = saved?.getBoolean("captureFull") == true
        selected = saved?.getString("captureExport")
        view.findViewById<ViewStub>(R.id.debugModeCard).inflate()
        val context = view.context
        val owner = fragment.viewLifecycleOwner
        val toggle = view.findViewById<MaterialSwitch>(R.id.debugModeSwitch)
        val info = view.findViewById<TextView>(R.id.debugModeStatus)
        val export = view.findViewById<TextView>(R.id.debugModeExport)
        val detail = view.findViewById<TextView>(R.id.debugModeDetail)
        val quota = view.findViewById<TextView>(R.id.debugModeQuota)
        val prefs = context.getSharedPreferences("debugOptions", Context.MODE_PRIVATE)
        val levels = arrayOf(R.string.debug_capture_standard, R.string.debug_capture_detailed,
            R.string.debug_capture_exhaustive).map { context.getString(it) }.toTypedArray()
        val limits = sessions.limits.map { context.getString(R.string.debug_capture_mib, it) }.toTypedArray()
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
            if (toggle.isChecked) sessions.start(context, level, sessions.limits[limit])
            else sessions.stop()
        }
        export.setOnClickListener {
            val files = sessions.history.value.orEmpty()
            val labels = files.map {
                val n = it.name
                "${n.take(4)}-${n.substring(4, 6)}-${n.substring(6, 8)}   ${n.substring(9, 11)}:${n.substring(11, 13)}:${n.substring(13, 15)}   ·   ${n.takeLast(6)}"
            }.toTypedArray()
            MaterialAlertDialogBuilder(context).setTitle(R.string.debug_capture_pick)
                .setItems(labels) { _, index ->
                    val file = files[index]
                    MaterialAlertDialogBuilder(context)
                        .setMessage(R.string.debug_capture_privacy)
                        .setPositiveButton(R.string.debug_capture_reduced) { _, _ -> choose(file, false) }
                        .setNeutralButton(R.string.debug_capture_full) { _, _ -> choose(file, true) }
                        .setNegativeButton(android.R.string.cancel, null).show()
                }.show()
        }
        fun render() {
            val state = sessions.state.value ?: State.OFF
            val active = state == State.LOCAL || state == State.CONNECTED
            val idle = !active && state != State.SAVING && state != State.STARTING && state != State.EXPORTING
            toggle.isChecked = active || state == State.STARTING
            toggle.isEnabled = idle || active
            detail.isEnabled = idle
            quota.isEnabled = idle
            export.isEnabled = idle && !sessions.history.value.isNullOrEmpty()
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
        sessions.state.observe(owner) { render() }
        sessions.history.observe(owner) { render() }
        sessions.refresh(context)
    }
}

internal fun AppCompatActivity.bindDebugIndicator(sessions: DebugControls) {
    var attached: ((Window, Boolean) -> Unit)? = null
    var badge: TextView? = null
    sessions.recording.observe(this) { current ->
        if (attached === current) return@observe
        attached?.invoke(window, false)
        attached = current
        if (current != null) {
            runCatching { current(window, true) }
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
        override fun onDestroy(owner: LifecycleOwner) { attached?.invoke(window, false) }
    })
}
