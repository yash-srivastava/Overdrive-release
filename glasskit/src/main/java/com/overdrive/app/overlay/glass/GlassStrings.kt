package com.overdrive.app.overlay.glass

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.util.Log
import androidx.annotation.StringRes
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.text.NumberFormat
import java.util.Locale

/**
 * The widgets' text, in the language the host picked.
 *
 * A bare Service's resources follow the system locale, not a per-app language set through
 * AppCompatDelegate. So the host hands [attach] a way to turn its context into one in its own language
 * (the app's widgets overlay passes AppLocaleContext, like its RoadSense and status overlays use); an
 * Activity's context already is. Every view reads its labels from here, at draw time, so a language
 * change shows on the next redraw.
 */
object GlassStrings {
    @Volatile private var res: Resources? = null
    @Volatile private var english: Resources? = null
    @Volatile private var warned = false
    @Volatile private var separator = '.'
    @Volatile private var symbolAfter = false

    /** [localize] maps [base] to a context in the host's language; a throw falls back to [base]'s own. */
    fun attach(base: Context, localize: (Context) -> Context = { it }) {
        res = try { localize(base).resources } catch (t: Throwable) { base.resources }
        separator = try { res?.let { DecimalFormatSymbols.getInstance(it.configuration.locales[0]).decimalSeparator } ?: '.' } catch (t: Throwable) { '.' }
        symbolAfter = try { res?.let { currencyAfter(it.configuration.locales[0]) } ?: false } catch (t: Throwable) { false }
        english = try {
            base.createConfigurationContext(
                Configuration(base.resources.configuration).apply { setLocale(Locale.ENGLISH) }).resources
        } catch (t: Throwable) { base.resources }
    }

    fun get(@StringRes id: Int): String =
        try { res?.getString(id) ?: "" } catch (t: Throwable) { fallback(t) { english?.getString(id) } }

    // Locale.US keeps ASCII digits, like the widgets' other numbers (ar would get Arabic-Indic ones).
    fun get(@StringRes id: Int, vararg args: Any): String =
        try { res?.getString(id)?.let { String.format(Locale.US, it, *args) } ?: "" }
        catch (t: Throwable) { fallback(t) { english?.getString(id)?.let { String.format(Locale.US, it, *args) } } }

    /** The host language's decimal separator: "2,4" in French, "2.4" in English. */
    val decimalSeparator: Char get() = separator

    /** The host's language (its weekday and month names, AM and PM). */
    val locale: Locale get() = try { res?.configuration?.locales?.get(0) } catch (t: Throwable) { null } ?: Locale.getDefault()

    /** [v] with [digits] decimals: ASCII digits like [get], with the host language's [decimalSeparator]. */
    fun fixed(v: Double, digits: Int): String {
        val s = String.format(Locale.US, "%.${digits}f", v)
        val d = separator
        return if (d == '.') s else s.replace('.', d)
    }

    /** [amount] with [currency] where the host language writes it: "€11.1" in English, "11,1 €" in French. */
    fun money(currency: String, amount: String): String {
        if (!symbolAfter) return currency + amount
        val c = currency.trim()
        return if (c.isEmpty()) amount else amount + '\u00A0' + c
    }

    /** Whether [locale] writes a currency after the amount, as its currency format does ("11,08 €" in French). */
    fun currencyAfter(locale: Locale): Boolean = try {
        val p = (NumberFormat.getCurrencyInstance(locale) as? DecimalFormat)?.toPattern() ?: ""
        val digit = p.indexOfFirst { it == '0' || it == '#' }
        digit >= 0 && p.indexOf('\u00A4') > digit
    } catch (t: Throwable) { false }

    // A broken translation shows the English label, not a blank one.
    private inline fun fallback(t: Throwable, english: () -> String?): String {
        if (!warned) { warned = true; Log.w("GlassStrings", "label lookup failed; using English", t) }
        return try { english() ?: "" } catch (e: Throwable) { "" }
    }
}

internal fun gs(@StringRes id: Int): String = GlassStrings.get(id)

internal fun gs(@StringRes id: Int, vararg args: Any): String = GlassStrings.get(id, *args)
