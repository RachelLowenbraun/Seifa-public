package com.seifa

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * The app's own language (English or Hebrew), independent of the phone's.
 * Screens, notifications, the floating button and the Safety Circle's
 * text messages all follow it.
 */
object AppLanguage {
    const val ENGLISH = "en"
    const val HEBREW = "iw"

    private const val PREFS = "seifa_language"
    private const val KEY = "lang"

    /** The chosen language, or the phone's if it's Hebrew, otherwise English. */
    fun current(context: Context): String {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        if (saved != null) return saved
        val phone = Locale.getDefault().language
        return if (phone == "iw" || phone == "he") HEBREW else ENGLISH
    }

    fun isHebrew(context: Context): Boolean = current(context) == HEBREW

    fun set(context: Context, language: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, language).commit()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                context.getSystemService(LocaleManager::class.java).applicationLocales =
                    LocaleList.forLanguageTags(if (language == HEBREW) "he" else "en")
            }
        }
        // Also update the running app's resources, so notifications and the
        // floating button switch without a restart.
        val app = context.applicationContext
        @Suppress("DEPRECATION")
        app.resources.updateConfiguration(configFor(app, language), app.resources.displayMetrics)
    }

    /** Applies the chosen language to the running app (call from Application.onCreate). */
    fun applyToApp(context: Context) {
        val app = context.applicationContext
        @Suppress("DEPRECATION")
        app.resources.updateConfiguration(configFor(app, current(app)), app.resources.displayMetrics)
    }

    /** Wraps a base context in the chosen language (Application and Activities). */
    fun wrap(base: Context): Context = base.createConfigurationContext(configFor(base, current(base)))

    private fun configFor(context: Context, language: String): Configuration {
        val locale = Locale(language)
        Locale.setDefault(locale)
        return Configuration(context.resources.configuration).apply {
            setLocale(locale)
            setLayoutDirection(locale)
        }
    }
}
