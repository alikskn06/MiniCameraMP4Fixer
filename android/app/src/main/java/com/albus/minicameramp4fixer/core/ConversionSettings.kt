package com.albus.minicameramp4fixer.core

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * PC sürümü ile birebir aynı varsayılanlara sahip dönüştürme ayarları.
 * Tümü SharedPreferences ("mkf_settings") içinde kalıcı saklanır.
 */
data class ConversionSettings(
    val mode: String = MODE_RETRO_GRAIN,
    val useGpu: Boolean = true,
    val gpuUserPref: Boolean = true,
    val dateSource: String = DATE_SMART,
    val timezone: String = TZ_SYSTEM,
    val defaultRotate: Int = 0,
    /** Ses düzeltme seviyesi: [AudioRepair.LEVELS] (varsayılan kapalı). */
    val audioLevel: String = AudioRepair.LEVEL_OFF,
    val copyMetadata: Boolean = true,
    val writeFileDateIfMissing: Boolean = true,
    val googlePhotosTzFix: Boolean = true,
    val verifyOutput: Boolean = true,
    /** Eski alan (geriye dönük uyum). Gerçek kaynak [conflictPolicy] alanıdır. */
    val skipExisting: Boolean = true,
    val scanSubfolders: Boolean = true,
    val includeExtraExts: Boolean = false,
    val namingScheme: String = NAMING_ORIGINAL,
    val afterAction: String = AFTER_NONE,
    val themeMode: String = THEME_DARK,
    val language: String = LocaleHelper.AUTO,
    val conflictPolicy: String = CONFLICT_RENAME,
    val keepScreenOn: Boolean = false,
    val manualDateMillis: Long? = null,
    val dateOffsetHours: Long = 0L,
    val deleteOriginalAfterVerify: Boolean = false,
    val outputTreeUri: String? = null,
    val outputTreeLabel: String? = null,
    val lastSourceTreeUri: String? = null,
    val lastSourceTreeLabel: String? = null
) {
    companion object {
        const val MODE_RETRO_GRAIN = "retro_grain"
        const val MODE_RETRO_FAST = "retro_fast"
        const val MODE_LOSSLESS = "lossless"

        /** Kaldırılan modların kayıtlı kimlikleri: GPU'lu olanlar Hızlı Retro'ya geçer. */
        private val REMOVED_GPU_MODES = setOf("smart", "quality", "balanced")

        fun normalizeMode(value: String?): String = when (value) {
            MODE_RETRO_GRAIN, MODE_RETRO_FAST, MODE_LOSSLESS -> value
            in REMOVED_GPU_MODES -> MODE_RETRO_FAST
            else -> MODE_RETRO_GRAIN
        }

        const val DATE_SMART = "smart"
        const val DATE_FILE = "file"
        const val DATE_EMBEDDED = "embedded"
        const val DATE_MANUAL = "manual"

        val DATE_SOURCES = listOf(DATE_SMART, DATE_FILE, DATE_EMBEDDED, DATE_MANUAL)

        const val CONFLICT_RENAME = "rename"
        const val CONFLICT_SKIP = "skip"
        const val CONFLICT_OVERWRITE = "overwrite"

        val CONFLICT_POLICIES = listOf(CONFLICT_RENAME, CONFLICT_SKIP, CONFLICT_OVERWRITE)

        /** ± saat kaydırma sınırı (10 yıl). */
        const val MAX_DATE_OFFSET_HOURS = 24L * 365L * 10L

        const val TZ_SYSTEM = "system"

        const val NAMING_ORIGINAL = "original"
        const val NAMING_DATE_PREFIX = "date_prefix"

        const val AFTER_NONE = "none"
        const val AFTER_SOUND = "sound"
        const val AFTER_OPEN_FOLDER = "open_folder"

        const val THEME_SYSTEM = "system"
        const val THEME_DARK = "dark"
        const val THEME_LIGHT = "light"

        /** Ayarlarda sunulan saat dilimi değerleri (ilk değer "system"). */
        val TIMEZONE_VALUES = listOf(
            TZ_SYSTEM, "+03:00", "+00:00", "UTC", "-05:00", "-08:00",
            "+01:00", "+02:00", "+04:00", "+05:30", "+08:00", "+09:00"
        )

        fun zoneIdFor(value: String): ZoneId = try {
            when (value) {
                TZ_SYSTEM -> ZoneId.systemDefault()
                "UTC", "+00:00", "-00:00" -> ZoneOffset.UTC
                else -> ZoneOffset.of(value)
            }
        } catch (_: Exception) {
            ZoneId.systemDefault()
        }

        fun normalizeConflictPolicy(value: String?): String =
            if (value != null && value in CONFLICT_POLICIES) value else CONFLICT_RENAME

        fun normalizeDateSource(value: String?): String =
            if (value != null && value in DATE_SOURCES) value else DATE_SMART

        fun normalizeOffsetHours(value: Long): Long =
            value.coerceIn(-MAX_DATE_OFFSET_HOURS, MAX_DATE_OFFSET_HOURS)
    }
}

object SettingsStore {
    private const val KEY_MODE = "mode"
    private const val KEY_USE_GPU = "useGpu"
    private const val KEY_GPU_PREF = "gpuUserPref"
    private const val KEY_DATE_SOURCE = "dateSource"
    private const val KEY_TIMEZONE = "timezone"
    private const val KEY_ROTATE = "defaultRotate"
    private const val KEY_AUDIO_LEVEL = "audioLevel"
    /** Eski açık/kapalı anahtarı; yalnızca göç için okunur. */
    private const val KEY_ENHANCE_AUDIO = "enhanceAudio"
    private const val KEY_COPY_METADATA = "copyMetadata"
    private const val KEY_WRITE_FILE_DATE = "writeFileDateIfMissing"
    private const val KEY_GPHOTOS_FIX = "googlePhotosTzFix"
    private const val KEY_VERIFY = "verifyOutput"
    private const val KEY_SKIP_EXISTING = "skipExisting"
    private const val KEY_SCAN_SUBFOLDERS = "scanSubfolders"
    private const val KEY_EXTRA_EXTS = "includeExtraExts"
    private const val KEY_NAMING = "namingScheme"
    private const val KEY_AFTER_ACTION = "afterAction"
    private const val KEY_THEME = "themeMode"
    private const val KEY_CONFLICT_POLICY = "conflictPolicy"
    private const val KEY_KEEP_SCREEN_ON = "keepScreenOn"
    private const val KEY_MANUAL_DATE = "manualDateMillis"
    private const val KEY_DATE_OFFSET = "dateOffsetHours"
    private const val KEY_DELETE_ORIGINAL = "deleteOriginalAfterVerify"
    private const val KEY_OUTPUT_TREE_URI = "outputTreeUri"
    private const val KEY_OUTPUT_TREE_LABEL = "outputTreeLabel"
    private const val KEY_LAST_SOURCE_TREE_URI = "lastSourceTreeUri"
    private const val KEY_LAST_SOURCE_TREE_LABEL = "lastSourceTreeLabel"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(LocaleHelper.PREFS_NAME, Context.MODE_PRIVATE)

    fun load(context: Context): ConversionSettings {
        val p = prefs(context)
        val defaults = ConversionSettings()
        val gpuPref = p.getBoolean(KEY_GPU_PREF, defaults.gpuUserPref)
        val safeMode = ConversionSettings.normalizeMode(p.getString(KEY_MODE, null))
        // Geriye dönük göç: eski "skipExisting" tercihi okunur (true -> skip, false -> rename).
        val conflictPolicy = ConversionSettings.normalizeConflictPolicy(
            p.getString(KEY_CONFLICT_POLICY, null) ?: when {
                p.contains(KEY_SKIP_EXISTING) ->
                    if (p.getBoolean(KEY_SKIP_EXISTING, true)) ConversionSettings.CONFLICT_SKIP
                    else ConversionSettings.CONFLICT_RENAME
                else -> ConversionSettings.CONFLICT_RENAME
            }
        )
        val manualDate = if (p.contains(KEY_MANUAL_DATE)) {
            p.getLong(KEY_MANUAL_DATE, 0L).takeIf { it > 0L }
        } else {
            null
        }
        return ConversionSettings(
            mode = safeMode,
            useGpu = gpuPref && !MediaEngine.isCpuOnly(safeMode),
            gpuUserPref = gpuPref,
            dateSource = ConversionSettings.normalizeDateSource(p.getString(KEY_DATE_SOURCE, defaults.dateSource)),
            timezone = p.getString(KEY_TIMEZONE, defaults.timezone) ?: defaults.timezone,
            defaultRotate = normalizeRotate(p.getInt(KEY_ROTATE, defaults.defaultRotate)),
            audioLevel = AudioRepair.normalizeLevel(
                p.getString(KEY_AUDIO_LEVEL, null)
                    ?: if (p.getBoolean(KEY_ENHANCE_AUDIO, false)) AudioRepair.LEVEL_LIGHT else defaults.audioLevel
            ),
            copyMetadata = p.getBoolean(KEY_COPY_METADATA, defaults.copyMetadata),
            writeFileDateIfMissing = p.getBoolean(KEY_WRITE_FILE_DATE, defaults.writeFileDateIfMissing),
            googlePhotosTzFix = p.getBoolean(KEY_GPHOTOS_FIX, defaults.googlePhotosTzFix),
            verifyOutput = p.getBoolean(KEY_VERIFY, defaults.verifyOutput),
            skipExisting = conflictPolicy == ConversionSettings.CONFLICT_SKIP,
            scanSubfolders = p.getBoolean(KEY_SCAN_SUBFOLDERS, defaults.scanSubfolders),
            includeExtraExts = p.getBoolean(KEY_EXTRA_EXTS, defaults.includeExtraExts),
            namingScheme = p.getString(KEY_NAMING, defaults.namingScheme) ?: defaults.namingScheme,
            afterAction = p.getString(KEY_AFTER_ACTION, defaults.afterAction) ?: defaults.afterAction,
            themeMode = p.getString(KEY_THEME, defaults.themeMode) ?: defaults.themeMode,
            language = LocaleHelper.getLanguagePref(context),
            conflictPolicy = conflictPolicy,
            keepScreenOn = p.getBoolean(KEY_KEEP_SCREEN_ON, defaults.keepScreenOn),
            manualDateMillis = manualDate,
            dateOffsetHours = ConversionSettings.normalizeOffsetHours(
                p.getLong(KEY_DATE_OFFSET, defaults.dateOffsetHours)
            ),
            deleteOriginalAfterVerify = p.getBoolean(KEY_DELETE_ORIGINAL, defaults.deleteOriginalAfterVerify),
            outputTreeUri = p.getString(KEY_OUTPUT_TREE_URI, null),
            outputTreeLabel = p.getString(KEY_OUTPUT_TREE_LABEL, null),
            lastSourceTreeUri = p.getString(KEY_LAST_SOURCE_TREE_URI, null),
            lastSourceTreeLabel = p.getString(KEY_LAST_SOURCE_TREE_LABEL, null)
        )
    }

    fun save(context: Context, settings: ConversionSettings) {
        val cpuOnly = MediaEngine.isCpuOnly(settings.mode)
        val policy = ConversionSettings.normalizeConflictPolicy(settings.conflictPolicy)
        val e = prefs(context).edit()
            .putString(KEY_MODE, settings.mode)
            .putBoolean(KEY_GPU_PREF, settings.gpuUserPref)
            .putBoolean(KEY_USE_GPU, settings.gpuUserPref && !cpuOnly)
            .putString(KEY_DATE_SOURCE, ConversionSettings.normalizeDateSource(settings.dateSource))
            .putString(KEY_TIMEZONE, settings.timezone)
            .putInt(KEY_ROTATE, normalizeRotate(settings.defaultRotate))
            .putString(KEY_AUDIO_LEVEL, AudioRepair.normalizeLevel(settings.audioLevel))
            .putBoolean(KEY_COPY_METADATA, settings.copyMetadata)
            .putBoolean(KEY_WRITE_FILE_DATE, settings.writeFileDateIfMissing)
            .putBoolean(KEY_GPHOTOS_FIX, settings.googlePhotosTzFix)
            .putBoolean(KEY_VERIFY, settings.verifyOutput)
            // Eski anahtar da yazılır (geriye dönük uyum)
            .putBoolean(KEY_SKIP_EXISTING, policy == ConversionSettings.CONFLICT_SKIP)
            .putString(KEY_CONFLICT_POLICY, policy)
            .putBoolean(KEY_SCAN_SUBFOLDERS, settings.scanSubfolders)
            .putBoolean(KEY_EXTRA_EXTS, settings.includeExtraExts)
            .putString(KEY_NAMING, settings.namingScheme)
            .putString(KEY_AFTER_ACTION, settings.afterAction)
            .putString(KEY_THEME, settings.themeMode)
            .putBoolean(KEY_KEEP_SCREEN_ON, settings.keepScreenOn)
            .putLong(KEY_DATE_OFFSET, ConversionSettings.normalizeOffsetHours(settings.dateOffsetHours))
            .putBoolean(KEY_DELETE_ORIGINAL, settings.deleteOriginalAfterVerify)
        val manual = settings.manualDateMillis
        if (manual != null && manual > 0L) e.putLong(KEY_MANUAL_DATE, manual) else e.remove(KEY_MANUAL_DATE)
        val treeUri = settings.outputTreeUri
        if (!treeUri.isNullOrBlank()) {
            e.putString(KEY_OUTPUT_TREE_URI, treeUri)
            e.putString(KEY_OUTPUT_TREE_LABEL, settings.outputTreeLabel)
        } else {
            e.remove(KEY_OUTPUT_TREE_URI)
            e.remove(KEY_OUTPUT_TREE_LABEL)
        }
        val srcUri = settings.lastSourceTreeUri
        if (!srcUri.isNullOrBlank()) {
            e.putString(KEY_LAST_SOURCE_TREE_URI, srcUri)
            e.putString(KEY_LAST_SOURCE_TREE_LABEL, settings.lastSourceTreeLabel)
        } else {
            e.remove(KEY_LAST_SOURCE_TREE_URI)
            e.remove(KEY_LAST_SOURCE_TREE_LABEL)
        }
        e.apply()
        LocaleHelper.setLanguagePref(context, settings.language)
    }

    fun normalizeRotate(value: Int): Int = when (value) {
        90, 180, 270 -> value
        else -> 0
    }

    // ------------------------------------------------------------------
    // Özel çıktı klasörü (SAF ağaç URI) ve kaynak klasör yardımcıları
    // ------------------------------------------------------------------

    fun outputTreeUri(context: Context): String? = prefs(context).getString(KEY_OUTPUT_TREE_URI, null)

    fun outputTreeLabel(context: Context): String? = prefs(context).getString(KEY_OUTPUT_TREE_LABEL, null)

    fun sourceTreeUri(context: Context): String? = prefs(context).getString(KEY_LAST_SOURCE_TREE_URI, null)

    fun sourceTreeLabel(context: Context): String? = prefs(context).getString(KEY_LAST_SOURCE_TREE_LABEL, null)

    /** Özel çıktı klasörünü kalıcı okuma+yazma izniyle kaydeder; görünen etiketi döner. */
    fun saveOutputTree(context: Context, uri: Uri): String? {
        val label = StorageHelper.treeDisplayLabel(context, uri)
        StorageHelper.takePersistableReadWrite(context, uri)
        prefs(context).edit()
            .putString(KEY_OUTPUT_TREE_URI, uri.toString())
            .putString(KEY_OUTPUT_TREE_LABEL, label)
            .apply()
        return label
    }

    /** Özel çıktı klasörünü kaldırır (varsayılan Movies/MiniKameraMP4'e döner). */
    fun clearOutputTree(context: Context) {
        val old = prefs(context).getString(KEY_OUTPUT_TREE_URI, null)
        prefs(context).edit()
            .remove(KEY_OUTPUT_TREE_URI)
            .remove(KEY_OUTPUT_TREE_LABEL)
            .apply()
        if (!old.isNullOrBlank()) {
            try {
                StorageHelper.releasePersistable(context, Uri.parse(old))
            } catch (_: Exception) {
                // yoksay
            }
        }
    }

    /** Kaydedilmiş özel çıktı klasörünün yazma izni hâlâ geçerli mi? */
    fun hasValidOutputTreePermission(context: Context): Boolean =
        StorageHelper.hasValidOutputTreePermission(context, outputTreeUri(context))

    /** Kaynak klasör seçimini kalıcı OKUMA izniyle saklar; görünen etiketi döner. */
    fun saveSourceTree(context: Context, uri: Uri): String? {
        val label = StorageHelper.treeDisplayLabel(context, uri)
        StorageHelper.takePersistableRead(context, uri)
        prefs(context).edit()
            .putString(KEY_LAST_SOURCE_TREE_URI, uri.toString())
            .putString(KEY_LAST_SOURCE_TREE_LABEL, label)
            .apply()
        return label
    }
}
