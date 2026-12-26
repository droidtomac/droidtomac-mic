package com.droidtomac.mic.prefs

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.util.Locale

enum class AppLanguage(
    val storageKey: String,
    val languageTag: String?,
) {
    SYSTEM("system", null),
    KOREAN("ko", "ko"),
    ENGLISH("en", "en");

    fun toLocaleListCompat(): LocaleListCompat =
        if (languageTag != null) {
            LocaleListCompat.forLanguageTags(languageTag)
        } else {
            LocaleListCompat.getEmptyLocaleList()
        }

    companion object {
        fun fromLanguageTag(tag: String?): AppLanguage {
            val normalized = tag?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return when {
                normalized.isEmpty() || normalized == "system" -> SYSTEM
                normalized == "ko" || normalized.startsWith("ko-") || normalized.startsWith("ko_") -> KOREAN
                normalized == "en" || normalized.startsWith("en-") || normalized.startsWith("en_") -> ENGLISH
                else -> SYSTEM
            }
        }
    }
}

object AppLanguageManager {
    private const val PREFS_NAME = "droidtomac_language_prefs"
    private const val KEY_LANGUAGE = "app_language"

    fun currentLanguage(context: Context): AppLanguage {
        val appLocales = AppCompatDelegate.getApplicationLocales()
        if (!appLocales.isEmpty) {
            return AppLanguage.fromLanguageTag(appLocales[0]?.toLanguageTag())
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return AppLanguage.SYSTEM
        }
        return loadSavedLanguage(context)
    }

    fun loadSavedLanguage(context: Context): AppLanguage {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return AppLanguage.fromLanguageTag(prefs.getString(KEY_LANGUAGE, AppLanguage.SYSTEM.storageKey))
    }

    fun applyLanguage(context: Context, language: AppLanguage) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_LANGUAGE, language.storageKey).apply()
        AppCompatDelegate.setApplicationLocales(language.toLocaleListCompat())
    }

    /**
     * Returns a [Context] whose Resources reflect the currently selected per-app locale.
     * Ensures [android.app.Service] notifications match the in-app language on both API 33+
     * and API 26–32 (where AppCompat only wraps Activity contexts automatically).
     */
    fun localizedContext(base: Context): Context {
        val selected = currentLanguage(base)
        val tag = selected.languageTag ?: return base
        val targetLocale = Locale.forLanguageTag(tag)
        val config = Configuration(base.resources.configuration)
        config.setLocale(targetLocale)
        return base.createConfigurationContext(config)
    }
}
