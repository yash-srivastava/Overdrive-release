package com.overdrive.app.telenav

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.R as MR
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.overdrive.app.R
import com.overdrive.app.config.UnifiedConfigManager
import com.overdrive.app.overlay.OverlayPermissionChecker
import com.overdrive.app.util.AppLocaleContext
import kotlin.math.abs

/**
 * Floating "navigate in the car?" card drawn over everything via the granted
 * SYSTEM_ALERT_WINDOW. Shown in the APP process by [TelenavIpcServer] when the
 * daemon's [DeferredNavManager] offers a target: a phone "navigate here" queued while
 * the car was off (Accept starts it in Telenav, as always), or a destination Muse sent
 * (the real place and its distance first, Muse's label under it; Accept opens it in the
 * driver's default navigation app through [NavCardLauncher]). Nothing starts without Accept.
 *
 * Styled with OverDrive's own Material 3 theme ([R.style.Theme_Overdrive_M3]) so it
 * matches the rest of the app and flips day/night with the head unit: the views are
 * built against a ContextThemeWrapper whose configuration carries the current night
 * state, and colours are resolved from theme attributes (surface / onSurface /
 * primary / outline), not hardcoded. Buttons are MaterialButtons. Text from Muse is
 * shown as plain text only.
 *
 * Draggable by its text (position persisted). Auto-dismisses after 20s. Must be shown
 * on the main thread.
 */
object NavPromptOverlay {

    private const val TAG = "NavPromptOverlay"
    private const val AUTO_DISMISS_MS = 20_000L
    // A tap this soon after a card appears was meant for what was under it.
    private const val TAP_GUARD_MS = 500L

    private val main = Handler(Looper.getMainLooper())
    private val dismissRunnable = Runnable { dismiss() }
    private var view: View? = null
    private var wm: WindowManager? = null
    // The Muse destination on screen, when that is what the card shows.
    private var museId: String? = null
    private var addedAtMs = 0L

    /** A phone "navigate here" target: the card as it always was; Accept starts it in Telenav. */
    @JvmStatic
    fun show(context: Context, name: String, lat: Double, lng: Double): Boolean {
        val app = context.applicationContext
        return present(app, null, { s ->
            listOf(
                s.title(),
                s.text(name, s.onSurfaceVar, 14f).apply { setPadding(0, s.dp(4), 0, s.dp(14)) },
            )
        }) {
            TelenavActions.navigate(app, name, lat, lng, true)
        }
    }

    /** A Muse destination: source and distance, the real place, then Muse's label as plain text. */
    @JvmStatic
    fun showDestination(context: Context, card: DeferredNavEntry.Prompt): Boolean {
        val app = context.applicationContext
        return present(app, card.id, { s ->
            val source = s.ctx.getString(R.string.muse_nav_card_source)
            val meta = if (card.km.isNaN()) source else source + " · " + s.ctx.getString(
                R.string.muse_nav_card_distance,
                DeferredNavEntry.distanceText(card.km, s.ctx.resources.configuration.locales[0]),
            )
            val lines = ArrayList<TextView>(4)
            lines.add(s.text(meta, s.primary, 12f, bold = true))
            lines.add(s.title().apply { setPadding(0, s.dp(2), 0, 0) })
            val labelShown = card.showsLabel()
            lines.add(s.text(card.place, s.onSurface, 15f).apply {
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, s.dp(4), 0, if (labelShown) s.dp(2) else s.dp(14))
            })
            if (labelShown) {
                lines.add(s.text(card.label, s.onSurfaceVar, 13f).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, 0, 0, s.dp(14))
                })
            }
            lines
        }) {
            NavCardLauncher.open(app, card.navName, card.lat, card.lng, card.apps)
        }
    }

    /** Takes the card down if it shows Muse destination [id]; false when it doesn't. Main thread. */
    @JvmStatic
    fun dismissMuse(id: String): Boolean {
        if (view == null || id.isEmpty() || museId != id) return false
        dismiss()
        return true
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun present(
        app: Context,
        museCard: String?,
        header: (Styled) -> List<TextView>,
        accept: () -> Unit,
    ): Boolean {
        if (!OverlayPermissionChecker.isGranted(app)) {
            Log.w(TAG, "no draw-overlay permission — cannot show prompt")
            return false
        }
        dismiss() // never stack two

        // Theme the context: match OverDrive's night choice (AppCompatDelegate has no
        // Activity here, so resolve it ourselves; over OverDrive's home, the home's look),
        // then wrap in Theme.Overdrive.M3 so the same day/night palette as the rest of the
        // app resolves from attributes.
        val nightYes = com.overdrive.app.overlay.HomeFront.night(app)
        // Start from the app language: below Android 13 the Application context keeps the system one.
        val base = AppLocaleContext.of(app)
        val cfg = Configuration(base.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (nightYes) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        val ctx: Context = ContextThemeWrapper(
            base.createConfigurationContext(cfg), R.style.Theme_Overdrive_M3,
        )
        val s = Styled(ctx)

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(s.dp(20), s.dp(16), s.dp(20), s.dp(16))
            background = GradientDrawable().apply {
                cornerRadius = s.dp(20).toFloat()
                setColor(s.surface)
                setStroke(s.dp(1), s.outline)
            }
            elevation = s.dp(8).toFloat()
        }
        val lines = header(s)
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val cancel = MaterialButton(ctx, null, MR.attr.materialButtonOutlinedStyle).apply {
            text = ctx.getString(R.string.carnav_deferred_cancel)
            setOnClickListener {
                if (tooSoon()) return@setOnClickListener
                dismiss()
            }
        }
        val yes = MaterialButton(ctx).apply {
            text = ctx.getString(R.string.carnav_deferred_yes)
            setOnClickListener {
                if (tooSoon()) return@setOnClickListener
                dismiss()
                Thread {
                    try {
                        accept()
                    } catch (t: Throwable) {
                        Log.w(TAG, "navigate failed: ${t.message}")
                    }
                }.start()
            }
        }
        // Accept (primary) on the left, Decline on the right.
        row.addView(
            yes,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = s.dp(6) },
        )
        row.addView(
            cancel,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = s.dp(6) },
        )
        for (line in lines) card.addView(line)
        card.addView(row)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        }
        val lp = WindowManager.LayoutParams(
            s.dp(320),
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            val pos = runCatching { UnifiedConfigManager.getNavPromptPos() }.getOrNull()
            if (pos != null) {
                gravity = Gravity.TOP or Gravity.START
                x = pos.first
                y = pos.second
            } else {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = s.dp(80)
            }
        }

        // Drag by the text; buttons keep their own clicks.
        val dragListener = object : View.OnTouchListener {
            private var startX = 0
            private var startY = 0
            private var downRawX = 0f
            private var downRawY = 0f
            private var dragging = false

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = lp.x; startY = lp.y
                        downRawX = e.rawX; downRawY = e.rawY
                        dragging = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (e.rawX - downRawX).toInt()
                        val dy = (e.rawY - downRawY).toInt()
                        if (!dragging && (abs(dx) > s.dp(6) || abs(dy) > s.dp(6))) dragging = true
                        if (dragging) {
                            lp.gravity = Gravity.TOP or Gravity.START
                            lp.x = startX + dx
                            lp.y = startY + dy
                            runCatching { wm?.updateViewLayout(card, lp) }
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (dragging) runCatching { UnifiedConfigManager.setNavPromptPos(lp.x, lp.y) }
                        return true
                    }
                }
                return false
            }
        }
        for (line in lines) line.setOnTouchListener(dragListener)

        wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        try {
            wm?.addView(card, lp)
            view = card
            museId = museCard
            addedAtMs = SystemClock.uptimeMillis()
            main.postDelayed(dismissRunnable, AUTO_DISMISS_MS)
            Log.i(TAG, "prompt shown (night=$nightYes, muse=${museCard != null})") // never the place
            return true
        } catch (t: Throwable) {
            Log.w(TAG, "addView failed: ${t.message}")
            view = null
            return false
        }
    }

    private fun tooSoon(): Boolean = SystemClock.uptimeMillis() - addedAtMs < TAP_GUARD_MS

    @JvmStatic
    fun dismiss() {
        main.removeCallbacks(dismissRunnable)
        museId = null
        val v = view ?: return
        runCatching { wm?.removeView(v) }
        view = null
    }

    /** The themed context's sizes, colours and text views. */
    private class Styled(val ctx: Context) {
        fun dp(v: Int): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics,
        ).toInt()

        private fun attr(a: Int, fallback: Int): Int = MaterialColors.getColor(ctx, a, fallback)

        val surface = attr(MR.attr.colorSurfaceContainer, attr(MR.attr.colorSurface, 0xFF2A2A2E.toInt()))
        val onSurface = attr(MR.attr.colorOnSurface, 0xFFFFFFFF.toInt())
        val onSurfaceVar = attr(MR.attr.colorOnSurfaceVariant, 0xFFDDDDDD.toInt())
        val outline = attr(MR.attr.colorOutlineVariant, 0x55FFFFFF)
        val primary = attr(androidx.appcompat.R.attr.colorPrimary, onSurface)

        fun title(): TextView = text(ctx.getString(R.string.carnav_deferred_prompt_title), onSurface, 16f, bold = true)

        // Plain text: never HTML or links.
        fun text(value: CharSequence, color: Int, sp: Float, bold: Boolean = false): TextView = TextView(ctx).apply {
            text = value
            setTextColor(color)
            textSize = sp
            if (bold) typeface = Typeface.create(typeface, Typeface.BOLD)
        }
    }
}
