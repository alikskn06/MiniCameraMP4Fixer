package com.albus.minicameramp4fixer.core

import java.util.Locale

/** Kaynak sesin ölçülen gürültü tabanı ve gür bölümlerinin seviyesi (dB). */
data class NoiseProfile(val floorDb: Double, val loudDb: Double)

/**
 * İsteğe bağlı ses düzeltme (mini kameraların hışırtılı / kısık sesi için).
 * Filtre zincirleri PC sürümündeki core/media_engine.py ile birebir aynıdır.
 */
object AudioRepair {
    const val LEVEL_OFF = "off"
    const val LEVEL_LIGHT = "light"
    const val LEVEL_STRONG = "strong"
    val LEVELS = listOf(LEVEL_OFF, LEVEL_LIGHT, LEVEL_STRONG)

    /** Gürültü tabanı en fazla bu kadar saniyelik bölümden ölçülür. */
    const val NOISE_SCAN_SECONDS = 180

    private const val SILENCE_DB = -85.0 // dijital sessizlik ölçüme katılmaz
    private const val FLOOR_MIN = -80.0 // afftdn "nf" sınırları
    private const val FLOOR_MAX = -20.0
    private const val ALIGN = "aresample=async=1:first_pts=0"
    private val RMS_LEVEL = Regex("""RMS_level=(-?\d+(?:\.\d+)?)""")

    fun normalizeLevel(value: String?): String = if (value != null && value in LEVELS) value else LEVEL_OFF

    /** Ses seviyelerini 0,1 sn'lik pencerelerle [reportPath] dosyasına yazan FFmpeg argümanları. */
    fun noiseScanArgs(inputPath: String, reportPath: String): List<String> = listOf(
        "-y", "-hide_banner", "-nostdin", "-t", NOISE_SCAN_SECONDS.toString(), "-i", inputPath,
        "-map", "0:a:0", "-vn",
        "-af", "highpass=f=100,highpass=f=100,aresample=16000,asetnsamples=n=1600," +
            "astats=metadata=1:reset=1:measure_perchannel=none:measure_overall=RMS_level," +
            "ametadata=print:key=lavfi.astats.Overall.RMS_level:file=$reportPath",
        "-f", "null", "-"
    )

    fun parseNoiseReport(report: String): NoiseProfile? =
        profileFromLevels(RMS_LEVEL.findAll(report).map { it.groupValues[1].toDouble() }.toList())

    /** Pencere seviyelerinden gürültü profilini (10. ve 90. yüzdelik) çıkarır. */
    fun profileFromLevels(levels: List<Double>): NoiseProfile? {
        val values = levels.filter { it > SILENCE_DB }.sorted()
        if (values.size < 5) return null
        return NoiseProfile(floorDb = values[values.size / 10], loudDb = values[values.size * 9 / 10])
    }

    private fun denoiseFilter(level: String, noise: NoiseProfile?): String {
        val strong = level == LEVEL_STRONG
        val reduction = if (strong) 30 else 12
        // Ölçüm yoksa (ör. komut önizlemesi) FFmpeg'in kendi gürültü izlemesi kullanılır.
        if (noise == null) return "afftdn=nr=$reduction:nf=-40:tn=1"
        // Sürekli sesli kayıtlarda (müzik, dalga) seviye farkı küçüktür; tabanı fark kadar
        // yükseltmek asıl sesin gürültü sanılıp silinmesini önler.
        val offset = minOf(if (strong) 8.0 else 5.0, maxOf(0.0, noise.loudDb - noise.floorDb))
        val floor = (noise.floorDb + offset).coerceIn(FLOOR_MIN, FLOOR_MAX)
        val residual = maxOf(FLOOR_MIN, floor - reduction)
        return String.format(Locale.US, "afftdn=nr=%d:nf=%.1f:rf=%.1f", reduction, floor, residual)
    }

    /**
     * Seçilen seviyenin filtre zinciri. afftdn sesi sabit 25 ms geciktirir; asetpts bunu geri
     * alır, sondaki aresample başlangıcı 0'a hizalar (dudak senkronu korunur).
     */
    fun filterChain(level: String, noise: NoiseProfile? = null): String {
        val normalized = normalizeLevel(level)
        if (normalized == LEVEL_OFF) return ALIGN
        val strong = normalized == LEVEL_STRONG
        val filters = mutableListOf<String>()
        if (strong) filters += "adeclick"
        filters += if (strong) "highpass=f=100,highpass=f=100" else "highpass=f=80"
        filters += denoiseFilter(normalized, noise)
        filters += "asetpts=PTS-0.025/TB"
        if (strong) filters += "equalizer=f=2800:t=q:w=0.9:g=3"
        filters += "loudnorm=I=-16:TP=-1.5:LRA=11"
        filters += ALIGN
        return filters.joinToString(",")
    }
}
