package com.overdrive.app.ui.home

import android.content.res.ColorStateList
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.text.BidiFormatter
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.navigation.fragment.findNavController
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.overdrive.app.R
import com.overdrive.app.config.ServiceModeFeatureGate
import com.overdrive.app.config.UnifiedConfigManager
import com.overdrive.app.ui.dashboard.DashboardStatusParser
import com.overdrive.app.ui.dashboard.DashboardStatusResult
import com.overdrive.app.ui.dashboard.DashboardVehicleSnapshot
import com.overdrive.app.ui.home.SimpleHomeState.Action
import com.overdrive.app.ui.home.SimpleHomeState.Tone
import com.overdrive.app.ui.fragment.DashboardFragment
import com.overdrive.app.ui.util.NavOptionsExt
import com.overdrive.app.ui.util.PreferencesManager
import com.overdrive.app.ui.vehicle.PaintedVehicleArt
import com.overdrive.app.ui.vehicle.VehicleArt
import com.overdrive.app.ui.widget.AppToast
import com.overdrive.app.ui.viewmodel.DaemonsViewModel
import com.overdrive.app.util.DaemonHttpClient
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Home in the new interface: one sentence, one picture, one button. What it says is decided in [SimpleHomeState]. */
class SimpleHomeFragment : Fragment(R.layout.fragment_simple_home) {

    private class Car(val model: String?, val paint: String?, val interior: String?)

    private class Reading(val home: SimpleHomeState.Home, val vehicle: DashboardVehicleSnapshot?, val answered: Boolean, val closeQuestion: Boolean)

    private val main = Handler(Looper.getMainLooper())
    private val refresh = Runnable { read(full = ++passes % FULL_EVERY == 0) }
    private val io: ExecutorService = Executors.newSingleThreadExecutor()
    private val daemons: DaemonsViewModel by activityViewModels()
    private var generation = 0
    private var passes = 0
    private var openedAt = 0L
    private var saidDown = false
    private var saving = false
    private var shownCar: String? = null
    private var toast: AppToast? = null
    private var question: AlertDialog? = null
    private var painting: PaintedVehicleArt.Pending? = null

    // Touched on the reader thread only. The settings and the car change rarely: not read on every pass.
    private var faultSince = 0L
    private var sentry: JSONObject? = null
    private var parking: JSONObject? = null
    private var car: Car? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        generation++
        shownCar = null
        saving = false
        toast = AppToast(view)
        ViewCompat.setAccessibilityHeading(view.findViewById(R.id.homeTitle), true)
        bindRow(R.id.homeDashcam, R.drawable.ic_recording, R.string.home_dashcam, R.id.recordingSettingsWebFragment)
        bindRow(R.id.homeSentry, R.drawable.ic_sentry, R.string.home_sentry, R.id.surveillanceSettingsWebFragment)
        view.findViewById<View>(R.id.homePhone).setOnClickListener { host()?.openRemote() }
        view.findViewById<View>(R.id.homeCar).setOnClickListener { host()?.openVehicleProfile { if (this.view != null) read(full = true) } }
        view.findViewById<View>(R.id.homeBattery).setOnClickListener { go(R.id.chargingFragment) }
        view.findViewById<View>(R.id.homeLater).setOnClickListener {
            PreferencesManager.setHomeInviteDismissed()
            read(full = false)
        }
        if (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) stack(view)
        // The answer of a check asked for by read() comes a second later: not left for the next pass.
        daemons.daemonStates.observe(viewLifecycleOwner) { if (isResumed && serviceDown() != saidDown) read(full = false) }
    }

    override fun onResume() {
        super.onResume()
        openedAt = SystemClock.elapsedRealtime()
        // A reading from before the pause says nothing about now.
        io.execute { faultSince = 0 }
        read(full = true)
    }

    override fun onPause() {
        main.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onDestroyView() {
        generation++
        painting?.cancel()
        painting = null
        toast?.cancel()
        toast = null
        question?.dismiss()
        question = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        // What was queued still runs: it can be a setting the driver has just confirmed.
        io.shutdown()
        super.onDestroy()
    }

    private fun host() = parentFragment as? HomeFragment

    private fun go(destination: Int) = findNavController().navigate(destination, null, NavOptionsExt.m3FadeThrough())

    /** Portrait: the picture goes under the words, and the two rows one under the other. */
    private fun stack(view: View) {
        view.findViewById<LinearLayout>(R.id.homeHeroRow).orientation = LinearLayout.VERTICAL
        view.findViewById<View>(R.id.homeWords).layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        view.findViewById<View>(R.id.homePicture).layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
        val rows = view.findViewById<LinearLayout>(R.id.homeRows)
        rows.orientation = LinearLayout.VERTICAL
        for (n in 0 until rows.childCount) {
            rows.getChildAt(n).layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                if (n > 0) topMargin = resources.getDimensionPixelSize(R.dimen.od_space_12)
            }
        }
    }

    // ── Reading ──────────────────────────────────────────────────────────

    private fun read(full: Boolean) {
        main.removeCallbacks(refresh)
        val now = generation
        val waiting = SystemClock.elapsedRealtime() - openedAt < STARTING_MS
        val serviceDown = serviceDown().also { saidDown = it }
        io.execute {
            val reading = runCatching { readAll(full, waiting, serviceDown) }.getOrNull()
            main.post {
                if (view == null || now != generation) return@post
                if (reading != null) render(reading)
                enableButtons()
                if (isResumed) main.postDelayed(refresh, if (waiting && reading?.answered != true) RETRY_MS else REFRESH_MS)
            }
        }
    }

    /** The services' state is read when the app starts only: one found stopped is checked again before Home says so. */
    private fun serviceDown(): Boolean {
        if (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime() < STARTING_MS) return false
        val stopped = DashboardFragment.stoppedCoreServices(daemons.daemonStates.value)
        val now = System.currentTimeMillis()
        // The clock can step back: a check from the future is an old one too.
        stopped.filter { it.lastUpdated > 0 && now - it.lastUpdated !in 0..SERVICE_RECHECK_MS }.forEach { daemons.refreshDaemonStatus(it.type) }
        return SimpleHomeState.isServiceDown(stopped, now)
    }

    private fun readAll(full: Boolean, waiting: Boolean, serviceDown: Boolean): Reading {
        val body = get("/status")
        val status = body?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (status != null && (full || sentry == null)) readRest()
        val input = SimpleHomeState.Input(
            status, sentry, parking,
            inviteDismissed = PreferencesManager.isHomeInviteDismissed(),
            waiting = waiting,
            faultBefore = faultSince != 0L && SystemClock.elapsedRealtime() - faultSince >= FAULT_SURE_MS,
            dashcamPaused = ServiceModeFeatureGate.isPausedInConfig("dashcam"),
            serviceDown = serviceDown,
            windshield = UnifiedConfigManager.getOemRecordingMode() == "continuous",
        )
        val home = SimpleHomeState.of(input)
        if (!SimpleHomeState.isFault(input)) faultSince = 0 else if (faultSince == 0L) faultSince = SystemClock.elapsedRealtime()
        val vehicle = body?.let { DashboardStatusParser.parse(it, get("/api/trips/range")) } as? DashboardStatusResult.Available
        // What the open question was about has changed. A reading that failed says nothing about that.
        val settled = status != null && (SimpleHomeState.isDriving(status) || (sentry != null && !SimpleHomeState.applies(Action.KEEP_RUNNING, sentry, parking)))
        return Reading(home, vehicle?.snapshot, status != null, settled)
    }

    private fun readSetting(action: Action) {
        if (action == Action.KEEP_RUNNING) sentry = json("/api/surveillance/config")?.optJSONObject("config")
        // An error reply is not "off".
        else parking = json("/api/parking/config")?.takeIf { it.optBoolean("success") }?.optJSONObject("config")
    }

    private fun readRest() {
        readSetting(Action.KEEP_RUNNING)
        // Only needed for the offer.
        if (!PreferencesManager.isHomeInviteDismissed()) readSetting(Action.PARKING_HISTORY)
        json("/api/models/selected")?.let { m ->
            fun text(key: String) = m.optString(key).takeIf { it.isNotBlank() && it != "null" }
            // modelId is the renderer's own default until the owner has chosen.
            val chosen = if (m.has("selectedModelId")) text("selectedModelId") else text("modelId").takeIf { m.optString("modelSource") != "unset" }
            car = Car(chosen, text("color"), text("interior"))
        }
    }

    private fun json(path: String) = get(path)?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun get(path: String): String? = runCatching {
        val conn = DaemonHttpClient.open(path, "GET", 2_000, 4_000)
        try {
            if (conn.responseCode == 200) conn.inputStream.bufferedReader().use { it.readText() } else null
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun post(path: String, body: JSONObject): Boolean = runCatching {
        val conn = DaemonHttpClient.open(path, "POST", 2_000, 8_000)
        try {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            conn.responseCode == 200 && JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optBoolean("success")
        } finally {
            conn.disconnect()
        }
    }.getOrDefault(false)

    // ── Drawing ──────────────────────────────────────────────────────────

    private fun render(r: Reading) {
        val view = view ?: return
        val home = r.home
        say(R.id.homeTitle, getString(home.title.id))
        say(R.id.homeSub, home.sub?.let { getString(it.id) }.orEmpty())
        view.findViewById<View>(R.id.homeSub).isVisible = home.sub != null
        view.findViewById<MaterialButton>(R.id.homeAction).apply {
            isVisible = home.action != null
            home.action?.let { action ->
                setText(action.label)
                setOnClickListener { act(action) }
            }
        }
        view.findViewById<View>(R.id.homeLater).isVisible = home.action == Action.PARKING_HISTORY
        if (r.closeQuestion) question?.dismiss()
        drawRow(R.id.homeDashcam, home.dashcam)
        drawRow(R.id.homeSentry, home.sentry)
        drawBattery(r.vehicle)
        drawCar()
    }

    /** Unchanged text stays put, so a screen reader hears only real changes. */
    private fun say(id: Int, text: String) {
        val target = view?.findViewById<TextView>(id) ?: return
        if (target.text.toString() != text) target.text = text
    }

    private fun bindRow(id: Int, @DrawableRes icon: Int, @StringRes title: Int, destination: Int) {
        val row = requireView().findViewById<View>(id)
        row.findViewById<ImageView>(R.id.homeRowIcon).setImageResource(icon)
        row.findViewById<TextView>(R.id.homeRowTitle).setText(title)
        row.setOnClickListener { go(destination) }
    }

    private fun drawRow(id: Int, state: SimpleHomeState.Row) {
        val row = requireView().findViewById<View>(id)
        val words = getString(state.text.id)
        row.findViewById<TextView>(R.id.homeRowState).let { if (it.text.toString() != words) it.text = words }
        val icon = row.findViewById<ImageView>(R.id.homeRowIcon)
        icon.imageTintList = ColorStateList.valueOf(
            when (state.tone) {
                Tone.ON -> MaterialColors.getColor(icon, androidx.appcompat.R.attr.colorPrimary)
                Tone.IDLE -> MaterialColors.getColor(icon, com.google.android.material.R.attr.colorOnSurfaceVariant)
                Tone.WARN -> ContextCompat.getColor(requireContext(), R.color.status_warning)
            }
        )
    }

    private fun drawBattery(v: DashboardVehicleSnapshot?) {
        val percent = v?.socPercent?.let { getString(R.string.dashboard_modern_percent, it) }
        // Same choice of range as the dashboard.
        val learned = v?.rangeDetails?.personalized
        val range = (if (v?.personalizedRangeFirst == false && v.range != null) v.range else learned ?: v?.range)
            ?.let { getString(R.string.dashboard_modern_distance, it.value, it.unit.label) }
        val charging = when {
            v?.charging?.fault == true -> getString(R.string.dashboard_modern_charge_fault)
            v?.charging?.full == true -> getString(R.string.dashboard_modern_charge_complete)
            v?.charging?.charging == true -> getString(R.string.dashboard_modern_charging)
            else -> null
        }
        // Each figure keeps its own order in a right-to-left language.
        val line = listOfNotNull(charging, percent, range.takeIf { charging == null })
            .joinToString(" · ") { BidiFormatter.getInstance().unicodeWrap(it) }
        say(R.id.homeBattery, line)
        requireView().findViewById<View>(R.id.homeBattery).isVisible = line.isNotEmpty()
    }

    /** The owner's car in its colours, or the "which car?" picture once the car said that none was chosen. */
    private fun drawCar() {
        val art = requireView().findViewById<ImageView>(R.id.homeCar)
        val known = car
        art.isVisible = known != null
        if (known == null) return
        val key = "${known.model}|${known.paint}|${known.interior}|${art.width}"
        if (key == shownCar) return
        shownCar = key
        painting?.cancel()
        art.setImageResource(VehicleArt.drawableFor(known.model))
        if (known.model == null || art.width == 0) return
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        painting = PaintedVehicleArt.request(requireContext(), known.model, known.paint, known.interior, art.width, night) { b ->
            if (view == null || shownCar != key) return@request
            if (b == null) shownCar = null else art.setImageBitmap(b)
        }
    }

    // ── Buttons ──────────────────────────────────────────────────────────

    private fun act(action: Action) {
        when (action) {
            Action.SERVICES -> go(R.id.daemonsFragment)
            Action.DASHCAM -> go(R.id.recordingSettingsWebFragment)
            Action.SENTRY -> go(R.id.surveillanceSettingsWebFragment)
            Action.PARKING_HISTORY -> save(action, "/api/parking/config", JSONObject().put("enabled", true))
            Action.KEEP_RUNNING -> {
                question?.dismiss()
                question = MaterialAlertDialogBuilder(requireContext(), R.style.Theme_Overdrive_M3_Dialog)
                    .setTitle(R.string.home_keep_running_title)
                    .setMessage(R.string.home_keep_running_body)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(action.label) { _, _ ->
                        save(action, "/api/surveillance/config", JSONObject().put("operatingMode", "onAndOff"))
                    }
                    .show()
            }
        }
    }

    private fun enableButtons() {
        for (id in listOf(R.id.homeAction, R.id.homeLater)) view?.findViewById<View>(id)?.isEnabled = !saving
    }

    private fun save(action: Action, path: String, body: JSONObject) {
        val now = generation
        saving = true
        enableButtons()
        io.execute {
            val (said, kind) = runCatching { send(action, path, body) }.getOrDefault(R.string.home_save_failed to AppToast.Kind.WARNING)
            main.post {
                if (view == null || now != generation) return@post
                saving = false
                val words = getString(said)
                toast?.show(words, kind)
                view?.announceForAccessibility(words)
                // The buttons come back with what it finds.
                read(full = true)
            }
        }
    }

    /** Reads the setting, then the car, again: the offer may be out of date by now. Returns what to say. */
    private fun send(action: Action, path: String, body: JSONObject): Pair<Int, AppToast.Kind> {
        fun done() = SimpleHomeState.isDone(action, sentry, parking)
        val saved = (if (action == Action.KEEP_RUNNING) R.string.home_saved_running else R.string.home_saved_history) to AppToast.Kind.SUCCESS
        val failed = R.string.home_save_failed to AppToast.Kind.WARNING
        readSetting(action)
        if (done()) return saved
        if ((if (action == Action.KEEP_RUNNING) sentry else parking) == null) return failed
        if (!SimpleHomeState.applies(action, sentry, parking)) return R.string.home_save_changed to AppToast.Kind.INFO
        val status = json("/status") ?: return failed
        if (SimpleHomeState.isDriving(status)) return R.string.home_save_driving to AppToast.Kind.INFO
        val accepted = post(path, body)
        // Read back: Home must not offer it again, and no answer is not a refusal.
        readSetting(action)
        return if (accepted || done()) saved else failed
    }

    private companion object {
        const val REFRESH_MS = 15_000L
        const val RETRY_MS = 3_000L
        /** The services start a little after the app: no failure is announced before. */
        const val STARTING_MS = 30_000L
        /** Settings are read again on every fourth pass, one minute. */
        const val FULL_EVERY = 4
        /** A dashcam that starts, or changes file, writes again well before. */
        const val FAULT_SURE_MS = 10_000L
        const val SERVICE_RECHECK_MS = 30_000L
    }
}
