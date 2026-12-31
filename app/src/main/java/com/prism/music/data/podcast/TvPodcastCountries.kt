package com.prism.music.data.podcast

import java.text.Collator
import java.text.Normalizer
import java.util.Locale

/**
 * The 175 countries/regions with free audio podcasts in Apple's published
 * availability table (2026-12-31):
 * https://podcasters.apple.com/support/904-availability-of-apple-podcasts-features
 * Keep this separate from the user's short, ordered list. Apple may not offer
 * every chart/episode in every listed store; request errors are reported per store.
 */
internal val tvPodcastCountries: Set<String> = listOf(
    // United States and Canada
    "US CA",
    // Africa, Middle East, India
    "AF DZ AO AM AZ BH BJ BW BF CM CV TD CG CD CI EG SZ GA GM GE GH GW IN IQ IL JO KE KW LB LR LY MG MW ML MR MU MA MZ NA NE NG OM QA RW ST SA SN SC SL ZA TZ TN UG AE YE ZM ZW",
    // Asia Pacific
    "AU BT BN KH CN FJ HK ID JP KZ KG LA MO MY MV FM MN MM NR NP NZ PK PW PG PH SG SB KR LK TW TJ TH TO TM UZ VU VN",
    // Europe
    "AL AT BY BE BA BG HR CY CZ DK EE FI FR DE GR HU IS IE IT XK LV LT LU MT MD ME NL MK NO PL PT RO RU RS SK SI ES SE CH TR UA GB",
    // Latin America and the Caribbean
    "AI AG AR BS BB BZ BM BO BR VG KY CL CO CR DM DO EC SV GD GT GY HN JM MX MS NI PA PY PE KN LC VC SR TT TC UY VE",
).flatMap { it.split(' ') }.toSet()

internal fun validTvPodcastCountries(codes: List<String>): List<String> =
    codes.map { it.trim().uppercase(Locale.ROOT) }.filter { it in tvPodcastCountries }.distinct()

private fun parseCountries(raw: String?): List<String> = validTvPodcastCountries(raw.orEmpty().split(','))

internal fun tvPodcastCountryName(code: String, locale: Locale): String {
    val localized = Locale("", code).getDisplayCountry(locale)
    if (code == "XK" && (localized.isBlank() || localized == code)) return if (locale.language == "pl") "Kosowo" else "Kosovo"
    return localized.ifBlank { code }
}

private fun countrySearchText(value: String): String =
    Normalizer.normalize(value.trim().lowercase(Locale.ROOT), Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").replace('ł', 'l')

internal fun sortedTvPodcastCountries(codes: Collection<String>, locale: Locale): List<String> {
    val collation = Collator.getInstance(locale).apply { strength = Collator.PRIMARY }
    return codes.sortedWith { a, b ->
        collation.compare(tvPodcastCountryName(a, locale), tvPodcastCountryName(b, locale))
            .takeUnless { it == 0 } ?: a.compareTo(b)
    }
}

internal fun searchableTvPodcastCountries(saved: List<String>, query: String, locale: Locale): List<String> {
    val term = countrySearchText(query)
    return sortedTvPodcastCountries(tvPodcastCountries - saved.toSet(), locale).filter { code ->
        term.isBlank() || listOf(code, tvPodcastCountryName(code, locale), tvPodcastCountryName(code, Locale.ENGLISH))
            .any { countrySearchText(it).contains(term) }
    }
}

/** Ordered editable list; checking/unchecking only changes membership in the active subset. */
internal data class TvPodcastCountrySelection(val countries: List<String>, val checked: List<String>) {
    val active: List<String> get() = countries.filter { it in checked }

    fun toggle(code: String): TvPodcastCountrySelection =
        if (code !in countries) this else copy(checked = if (code in checked) checked - code else checked + code)

    /** Adding changes only the list; the listener checks it separately. */
    fun add(code: String): TvPodcastCountrySelection =
        if (code !in tvPodcastCountries || code in countries) this else copy(countries = countries + code)

    /** Removing also removes any checked membership for this country. */
    fun remove(code: String): TvPodcastCountrySelection =
        copy(countries = countries - code, checked = checked - code)

    fun move(code: String, delta: Int): TvPodcastCountrySelection {
        val old = countries.indexOf(code)
        val new = old + delta
        if (old < 0 || new !in countries.indices) return this
        val order = countries.toMutableList().apply { add(new, removeAt(old)) }
        return copy(countries = order)
    }

    fun sort(locale: Locale): TvPodcastCountrySelection = copy(countries = sortedTvPodcastCountries(countries, locale))

    companion object {
        /**
         * TV1 only had a checked subset ("stores") or single legacy "store".
         * Promote existing selections into the editable list, preserving order.
         * Fresh installs start with Poland, independent of device locale.
         * Once the editable list has been saved, empty is a real user choice.
         */
        fun restore(saved: String?, checked: String?, legacy: String?): TvPodcastCountrySelection {
            if (saved == null) {
                val migrated = parseCountries(checked).ifEmpty { parseCountries(legacy) }.ifEmpty { listOf("PL") }
                return TvPodcastCountrySelection(migrated, migrated)
            }
            val countries = parseCountries(saved)
            val active = if (checked == null) countries.take(1) else parseCountries(checked)
            return TvPodcastCountrySelection(countries, countries.filter { it in active })
        }
    }
}
