package com.seifa.cloud

import android.content.Context
import android.telephony.TelephonyManager
import java.util.Locale

/** A country for the sign-in number: "IL" → +972, 🇮🇱, "Israel" (in the app's language). */
data class Country(val iso: String, val dial: String) {
    val flag: String get() = iso.uppercase(Locale.US).map { Character.toChars(0x1F1E6 + (it - 'A')).concatToString() }.joinToString("")
    fun name(locale: Locale): String = Locale("", iso).getDisplayCountry(locale).ifBlank { iso }
}

object Countries {
    /** Dialling codes. Countries sharing +1 / +7 are listed separately so people find their own. */
    private val dialCodes = linkedMapOf(
        "IL" to "972", "US" to "1", "CA" to "1", "GB" to "44", "FR" to "33", "DE" to "49",
        "AU" to "61", "NZ" to "64", "ZA" to "27", "AR" to "54", "BR" to "55", "MX" to "52",
        "CL" to "56", "CO" to "57", "PE" to "51", "UY" to "598", "PA" to "507", "VE" to "58",
        "BE" to "32", "NL" to "31", "LU" to "352", "CH" to "41", "AT" to "43", "IT" to "39",
        "ES" to "34", "PT" to "351", "IE" to "353", "DK" to "45", "SE" to "46", "NO" to "47",
        "FI" to "358", "IS" to "354", "PL" to "48", "CZ" to "420", "SK" to "421", "HU" to "36",
        "RO" to "40", "BG" to "359", "GR" to "30", "CY" to "357", "MT" to "356", "HR" to "385",
        "SI" to "386", "RS" to "381", "UA" to "380", "MD" to "373", "BY" to "375", "RU" to "7",
        "KZ" to "7", "GE" to "995", "AM" to "374", "AZ" to "994", "UZ" to "998", "LT" to "370",
        "LV" to "371", "EE" to "372", "TR" to "90", "AE" to "971", "BH" to "973", "MA" to "212",
        "EG" to "20", "JO" to "962", "IN" to "91", "SG" to "65", "HK" to "852", "TH" to "66",
        "PH" to "63", "JP" to "81", "KR" to "82", "CN" to "86", "TW" to "886", "ET" to "251",
        "KE" to "254", "NG" to "234", "GI" to "350", "MC" to "377"
    )

    val all: List<Country> = dialCodes.map { (iso, dial) -> Country(iso, dial) }

    fun byIso(iso: String?): Country? = iso?.uppercase(Locale.US)?.let { code -> all.firstOrNull { it.iso == code } }

    /**
     * The phone's own country: its SIM, else the mobile network, else the
     * phone's time zone, else Hebrew → Israel, else the language region.
     * (The language region alone is unreliable: phones in Israel set to
     * English often report "US", which turned 058… into +1 58….)
     */
    fun guess(context: Context): Country {
        val tm = runCatching { context.getSystemService(TelephonyManager::class.java) }.getOrNull()
        val zone = runCatching { java.util.TimeZone.getDefault().id }.getOrNull().orEmpty()
        val fromZone = when (zone) {
            "Asia/Jerusalem", "Asia/Tel_Aviv", "Israel" -> "IL"
            "Europe/London" -> "GB"
            "Europe/Paris" -> "FR"
            "Europe/Berlin" -> "DE"
            "Australia/Sydney", "Australia/Melbourne" -> "AU"
            "America/Toronto", "America/Vancouver" -> "CA"
            "America/New_York", "America/Chicago", "America/Denver", "America/Los_Angeles" -> "US"
            else -> null
        }
        val language = Locale.getDefault().language
        val fromLanguage = if (language == "iw" || language == "he") "IL" else null
        val candidates = listOf(
            runCatching { tm?.simCountryIso }.getOrNull(),
            runCatching { tm?.networkCountryIso }.getOrNull(),
            fromZone,
            fromLanguage,
            Locale.getDefault().country
        )
        return candidates.firstNotNullOfOrNull { byIso(it?.takeIf { c -> c.isNotBlank() }) } ?: all.first()
    }

    /** The country a +international number belongs to (longest matching code; the SIM's country wins ties like +1). */
    fun ofNumber(phone: String?, context: Context? = null): Country? {
        val t = phone?.trim() ?: return null
        val digits = when {
            t.startsWith("+") -> t.filter { it.isDigit() }
            t.filter { it.isDigit() }.startsWith("00") -> t.filter { it.isDigit() }.drop(2)
            else -> return null
        }
        val matches = all.filter { digits.startsWith(it.dial) }
        val best = matches.maxOfOrNull { it.dial.length } ?: return null
        val top = matches.filter { it.dial.length == best }
        val mine = context?.let { guess(it) }
        return top.firstOrNull { it == mine } ?: top.first()
    }

    /** The person's own country: from their confirmed Seifa number, else from the phone. */
    fun home(context: Context): Country {
        val confirmed = runCatching {
            val user = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser
            user?.phoneNumber ?: user?.multiFactor?.enrolledFactors
                ?.filterIsInstance<com.google.firebase.auth.PhoneMultiFactorInfo>()?.firstOrNull()?.phoneNumber
        }.getOrNull()
        return ofNumber(confirmed, context) ?: guess(context)
    }

    /** True when [phone] has a country code different from [home]'s (local numbers count as home). */
    fun isAbroad(phone: String, home: Country): Boolean {
        val t = phone.trim()
        val all = t.filter { it.isDigit() }
        val digits = when {
            t.startsWith("+") -> all
            all.startsWith("00") -> all.drop(2)
            else -> return false
        }
        val c = ofNumber(phone)
        return if (c != null) c.dial != home.dial else !digits.startsWith(home.dial)
    }

    /**
     * The number in international form for sign-in. Starting with + or 00
     * means it already includes a country code; otherwise [country]'s code is
     * added and a leading 0 dropped ("058…" in Israel → "+97258…").
     */
    fun international(phone: String, country: Country): String? {
        val trimmed = phone.trim()
        val digits = trimmed.filter { it.isDigit() }
        if (digits.length < 6) return null
        return when {
            trimmed.startsWith("+") -> "+$digits"
            digits.startsWith("00") -> "+" + digits.drop(2)
            // Typed with the country code but without "+" (e.g. 972501234567).
            digits.startsWith(country.dial) && digits.length >= country.dial.length + 8 -> "+$digits"
            else -> "+" + country.dial + digits.trimStart('0')
        }
    }
}
