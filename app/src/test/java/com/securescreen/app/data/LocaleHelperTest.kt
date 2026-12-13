package com.securescreen.app.data

import androidx.core.os.LocaleListCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class LocaleHelperTest {

    @Test
    fun `resolveTargetLocale returns null for null or empty locale list`() {
        assertNull(LocaleHelper.resolveTargetLocale(null))
        assertNull(LocaleHelper.resolveTargetLocale(LocaleListCompat.getEmptyLocaleList()))
    }

    @Test
    fun `resolveTargetLocale returns primary locale for supported app language tags`() {
        val esLocale = LocaleHelper.resolveTargetLocale(LocaleListCompat.forLanguageTags("es"))
        assertEquals("es", esLocale?.language)

        val frLocale = LocaleHelper.resolveTargetLocale(LocaleListCompat.forLanguageTags("fr"))
        assertEquals("fr", frLocale?.language)

        val jaLocale = LocaleHelper.resolveTargetLocale(LocaleListCompat.forLanguageTags("ja"))
        assertEquals("ja", jaLocale?.language)

        val zhCnLocale = LocaleHelper.resolveTargetLocale(LocaleListCompat.forLanguageTags("zh-CN"))
        assertEquals("zh", zhCnLocale?.language)
        assertEquals("CN", zhCnLocale?.country)
    }

    @Test
    fun `shouldApplyLocale avoids unnecessary reconfiguration only on exact match`() {
        val spanish = Locale.forLanguageTag("es")
        val spanishArgentina = Locale.forLanguageTag("es-AR")
        val french = Locale.forLanguageTag("fr")

        assertFalse(LocaleHelper.shouldApplyLocale(spanish, spanish))
        assertTrue(LocaleHelper.shouldApplyLocale(spanishArgentina, spanish))
        assertTrue(LocaleHelper.shouldApplyLocale(french, spanish))
        assertTrue(LocaleHelper.shouldApplyLocale(null, spanish))
    }
}
