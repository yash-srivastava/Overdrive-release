package com.overdrive.app.rails.bar

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.overdrive.app.R
import com.overdrive.rails.bar.BarContract

/**
 * Settings → Appearance: the Bottom margin card (Android 10 head units, where OverDrive's system bar can replace
 * BYD's). Edits [BarMargins] in its global setting; core applies the margin of the app in front the next time it
 * comes forward. Steps of [STEP] px.
 */
object BarMarginsCard {
    private const val STEP = 2

    @JvmStatic
    fun bind(root: View) {
        if (Build.VERSION.SDK_INT >= 30) return
        val card = root.findViewById<View>(R.id.cardBarMargins) ?: return
        val rows = root.findViewById<LinearLayout>(R.id.barMarginsRows) ?: return
        val add = root.findViewById<View>(R.id.btnBarMarginsAdd) ?: return
        val note = root.findViewById<TextView>(R.id.tvBarMarginsNote) ?: return
        Binder(root.context, rows, note).also { b ->
            add.setOnClickListener { b.pickApp() }
            b.render()
        }
        card.visibility = View.VISIBLE
    }

    private class Binder(val context: Context, val rows: LinearLayout, val note: TextView) {
        private val margins = BarMargins()

        init {
            margins.set(try {
                Settings.Global.getString(context.contentResolver, BarMargins.SETTING)
            } catch (t: Throwable) {
                null
            })
        }

        fun render() {
            rows.removeAllViews()
            addRow(BarMargins.DEFAULT_KEY, context.getString(R.string.settings_bar_margins_all), margins.defaultOffset())
            for ((pkg, offset) in margins.overrides()) addRow(pkg, label(pkg), offset)
        }

        private fun addRow(key: String, label: CharSequence, offset: Int) {
            val row = LayoutInflater.from(context).inflate(R.layout.item_bar_margin_row, rows, false)
            val value = row.findViewById<TextView>(R.id.tvBarMarginValue)
            row.findViewById<TextView>(R.id.tvBarMarginApp).text = label
            var current = offset
            fun show() {
                value.text = when {
                    current > 0 -> context.getString(R.string.settings_bar_margins_more_fmt, current)
                    current < 0 -> context.getString(R.string.settings_bar_margins_less_fmt, -current)
                    else -> context.getString(R.string.settings_bar_margins_same)
                }
            }
            fun step(by: Int) {
                current = (current + by).coerceIn(BarMargins.MIN_OFFSET, BarMargins.MAX_OFFSET)
                margins.put(key, current)
                show()
                save()
            }
            row.findViewById<View>(R.id.btnBarMarginLess).setOnClickListener { step(-STEP) }
            row.findViewById<View>(R.id.btnBarMarginMore).setOnClickListener { step(STEP) }
            if (key != BarMargins.DEFAULT_KEY) {
                row.findViewById<ImageButton>(R.id.btnBarMarginRemove).apply {
                    visibility = View.VISIBLE
                    setOnClickListener {
                        margins.remove(key)
                        save()
                        render()
                    }
                }
            }
            show()
            rows.addView(row)
        }

        /** The apps a driver opens (launcher entries), less ours and those with a margin already. */
        fun pickApp() {
            val pm = context.packageManager
            val taken = margins.overrides().keys
            val apps = try {
                pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            } catch (t: Throwable) {
                emptyList()
            }.mapNotNull { it.activityInfo?.packageName }
                .distinct()
                .filter { it != BarContract.LAUNCHER_PACKAGE && it !in taken }
                .map { it to label(it) }
                .sortedBy { it.second.toString().lowercase() }
            if (apps.isEmpty()) {
                note.setText(R.string.settings_bar_margins_none_left)
                return
            }
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.settings_bar_margins_pick)
                .setItems(apps.map { it.second }.toTypedArray()) { _, which ->
                    margins.put(apps[which].first, margins.defaultOffset())
                    save()
                    render()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        private fun label(pkg: String): CharSequence = try {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0))
        } catch (e: PackageManager.NameNotFoundException) {
            pkg
        }

        private fun save() {
            val ok = try {
                Settings.Global.putString(context.contentResolver, BarMargins.SETTING, margins.format())
            } catch (t: Throwable) {
                false
            }
            note.setText(if (ok) R.string.settings_bar_margins_note else R.string.settings_bar_margins_failed)
        }
    }
}
