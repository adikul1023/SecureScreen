package com.securescreen.app.data

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.util.Locale

object LocaleHelper {

    fun localizedContext(context: Context): Context {
        val selectedLocale = getSelectedAppLocale() ?: return context
        return applyLocaleToContext(context, selectedLocale)
    }

    internal fun getSelectedAppLocale(): Locale? {
        val appLocales = runCatching { AppCompatDelegate.getApplicationLocales() }.getOrNull()
        return resolveTargetLocale(appLocales)
    }

    internal fun resolveTargetLocale(appLocales: LocaleListCompat?): Locale? {
        if (appLocales == null || appLocales.isEmpty) return null
        return appLocales.get(0)
    }

    internal fun shouldApplyLocale(currentLocale: Locale?, targetLocale: Locale): Boolean {
        return currentLocale != targetLocale
    }

    internal fun applyLocaleToContext(context: Context, locale: Locale): Context {
        val currentLocale = context.resources.configuration.locales.let { list ->
            if (list.isEmpty) null else list.get(0)
        }
        if (!shouldApplyLocale(currentLocale, locale)) return context

        val config = Configuration(context.resources.configuration)
        config.setLocale(locale)
        return context.createConfigurationContext(config)
    }
}
