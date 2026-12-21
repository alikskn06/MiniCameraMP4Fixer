package com.albus.minicameramp4fixer.core

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * Uygulama dili yönetimi.
 * Tercih: "auto" (varsayılan), "tr", "en".
 *  - "auto": sistem dili tr ise Türkçe, diğer tüm diller için İngilizce (varsayılan kaynaklar).
 *  - API 33+: LocaleManager.setApplicationLocales.
 *  - API 26-32: Activity.attachBaseContext + Configuration.setLocale ve recreate().
 *  - Servis/bildirim bağlamları için [wrapContext] kullanılır.
 */
object LocaleHelper {
    const val AUTO = "auto"
    const val TURKISH = "tr"
    const val ENGLISH = "en"

    const val PREFS_NAME = "mkf_settings"
    const val KEY_LANGUAGE = "language"

    fun getLanguagePref(context: Context): String {
        val value = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LANGUAGE, AUTO) ?: AUTO
        return if (value == TURKISH || value == ENGLISH) value else AUTO
    }

    fun setLanguagePref(context: Context, value: String) {
        val normalized = if (value == TURKISH || value == ENGLISH) value else AUTO
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_LANGUAGE, normalized).apply()
    }

    /** "auto" için sistem dilini çözer: tr -> Türkçe, diğer tüm diller -> İngilizce. */
    fun resolvedTag(context: Context, pref: String = getLanguagePref(context)): String = when (pref) {
        TURKISH -> TURKISH
        ENGLISH -> ENGLISH
        else -> if (Locale.getDefault().language.equals(TURKISH, ignoreCase = true)) TURKISH else ENGLISH
    }

    /** API 33+: sistem LocaleManager üzerinden uygulama dillerini uygular. */
    fun applyToApplication(context: Context, pref: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val manager = context.getSystemService(LocaleManager::class.java) ?: return
            manager.applicationLocales = when (pref) {
                TURKISH -> LocaleList.forLanguageTags(TURKISH)
                ENGLISH -> LocaleList.forLanguageTags(ENGLISH)
                else -> LocaleList.getEmptyLocaleList()
            }
        }
    }

    /**
     * Activity.attachBaseContext içinde çağrılır.
     * API 33+ cihazlarda LocaleManager devraldığı için bağlam değiştirilmez.
     * API 26-32: açık dil seçiminde yeni Configuration üretilir; "auto" sistem kaynaklarına bırakılır.
     */
    fun wrapBaseContext(context: Context): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return context
        val pref = getLanguagePref(context)
        if (pref == AUTO) return context
        return withLocale(context, Locale(pref))
    }

    /**
     * Servis ve bildirim metinlerinde seçili dili korumak için kullanılır.
     * "auto" durumunda sistem dili kullanılır (tr -> Türkçe, diğerleri -> İngilizce varsayılan).
     */
    fun wrapContext(context: Context): Context {
        val pref = getLanguagePref(context)
        if (pref == AUTO) return context
        return withLocale(context, Locale(pref))
    }

    private fun withLocale(base: Context, locale: Locale): Context {
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        return base.createConfigurationContext(config)
    }

    /**
     * Dil tercihini kaydeder.
     * API 33+: LocaleManager uygular (sistem Activity'yi yeniden oluşturur) -> false döner.
     * API 26-32: değişim varsa çağıran Activity.recreate() çağırmalıdır -> true döner.
     */
    fun applyLanguage(activity: Activity, pref: String): Boolean {
        val normalized = if (pref == TURKISH || pref == ENGLISH) pref else AUTO
        val changed = getLanguagePref(activity) != normalized
        if (!changed) return false
        setLanguagePref(activity, normalized)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            applyToApplication(activity, normalized)
            return false
        }
        return true
    }
}
