package io.github.realtvop.pixelcardemulator

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class AppLanguageTest {
    @Test
    fun nullLocaleResolvesToSystemDefault() {
        assertEquals(AppLanguage.SystemDefault, resolveAppLanguage(null))
    }

    @Test
    fun englishLocalesResolveToEnglish() {
        assertEquals(AppLanguage.English, resolveAppLanguage(Locale.forLanguageTag("en")))
        assertEquals(AppLanguage.English, resolveAppLanguage(Locale.forLanguageTag("en-US")))
    }

    @Test
    fun traditionalChineseLocalesResolveToTraditionalChinese() {
        assertEquals(AppLanguage.TraditionalChinese, resolveAppLanguage(Locale.forLanguageTag("zh-Hant")))
        assertEquals(AppLanguage.TraditionalChinese, resolveAppLanguage(Locale.forLanguageTag("zh-Hant-TW")))
        assertEquals(AppLanguage.TraditionalChinese, resolveAppLanguage(Locale.forLanguageTag("zh-TW")))
        assertEquals(AppLanguage.TraditionalChinese, resolveAppLanguage(Locale.forLanguageTag("zh-HK")))
        assertEquals(AppLanguage.TraditionalChinese, resolveAppLanguage(Locale.forLanguageTag("zh-MO")))
    }

    @Test
    fun simplifiedChineseLocalesResolveToSimplifiedChinese() {
        assertEquals(AppLanguage.SimplifiedChinese, resolveAppLanguage(Locale.forLanguageTag("zh-Hans")))
        assertEquals(AppLanguage.SimplifiedChinese, resolveAppLanguage(Locale.forLanguageTag("zh-Hans-CN")))
        assertEquals(AppLanguage.SimplifiedChinese, resolveAppLanguage(Locale.forLanguageTag("zh-CN")))
        assertEquals(AppLanguage.SimplifiedChinese, resolveAppLanguage(Locale.forLanguageTag("zh-SG")))
        assertEquals(AppLanguage.SimplifiedChinese, resolveAppLanguage(Locale.forLanguageTag("zh")))
    }

    @Test
    fun unsupportedLocalesFallBackToSystemDefault() {
        assertEquals(AppLanguage.SystemDefault, resolveAppLanguage(Locale.forLanguageTag("ja")))
        assertEquals(AppLanguage.SystemDefault, resolveAppLanguage(Locale.forLanguageTag("fr")))
    }
}
