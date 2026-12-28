package com.albus.minicameramp4fixer.core

import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/** Her frekans bandında ölçülen gürültü tabanı ve gür/sakin anların seviye farkı (dB). */
data class NoiseProfile(val floors: List<Double>, val spread: Double = 60.0) {
    /** Bütün bantların toplam gürültü seviyesi (günlükte gösterilir). */
    val floorDb: Double get() = powerSumDb(floors)
}

/** dB değerlerinin güç toplamı (dB). */
private fun powerSumDb(levels: List<Double>): Double = 10 * log10(levels.sumOf { 10.0.pow(it / 10) })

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
    private const val HIGHPASS = "highpass=f=100,highpass=f=100"
    private const val FILTER_BANDS = 15 // afftdn "bn" bant sayısı
    private const val BAND_LIMIT = 24.0 // afftdn "bn" sınırı (±dB)

    // afftdn bantlarının sınırları (Hz). Mini kamera gürültüsü beyaz değildir: enerjisi
    // kalın seslerde toplanır, bu yüzden taban her bantta ayrı ölçülür.
    private val SPLITS = listOf(98, 147, 220, 333, 504, 759, 1141, 1715, 2572, 3868)
    val NOISE_BANDS = SPLITS.size + 1
    private val BAND_LEVEL = Regex("""astats\.(\d+)\.RMS_level=(\S+)""")

    fun normalizeLevel(value: String?): String = if (value != null && value in LEVELS) value else LEVEL_OFF

    /** Sesi bantlara ayırıp her bandın 0,1 sn'lik seviyelerini [report] dosyasına yazan filtre. */
    fun noiseScanFilter(report: String): String {
        val labels = (0 until NOISE_BANDS).joinToString("") { "[b$it]" }
        return "$HIGHPASS,aresample=16000,aformat=channel_layouts=mono," +
            "acrossover=split=${SPLITS.joinToString(" ")}:order=4th$labels;" +
            "${labels}amerge=inputs=$NOISE_BANDS,asetnsamples=n=1600," +
            "astats=metadata=1:reset=1:measure_overall=none:measure_perchannel=RMS_level," +
            "ametadata=print:file=$report"
    }

    fun noiseScanArgs(inputPath: String, reportPath: String): List<String> = listOf(
        "-y", "-hide_banner", "-nostdin", "-t", NOISE_SCAN_SECONDS.toString(), "-i", inputPath,
        "-map", "0:a:0", "-vn", "-af", noiseScanFilter(reportPath), "-f", "null", "-"
    )

    /** Tarama çıktısından bant başına gürültü tabanını (10. yüzdelik) çıkarır. */
    fun parseNoiseReport(report: String): NoiseProfile? {
        val all = mutableListOf<MutableList<Double>>()
        for (match in BAND_LEVEL.findAll(report)) {
            val (channel, text) = match.destructured
            if (channel == "1") all += mutableListOf<Double>()
            // -inf / nan: bantta hiç ses yok
            all.lastOrNull()?.add(maxOf(-120.0, text.toDoubleOrNull()?.takeIf { it.isFinite() } ?: -120.0))
        }
        val windows = all.filter { it.size == NOISE_BANDS && it.max() > SILENCE_DB }
        if (windows.size < 5) return null
        val low = windows.size / 10
        val totals = windows.map { powerSumDb(it) }.sorted()
        return NoiseProfile(
            floors = List(NOISE_BANDS) { band -> windows.map { it[band] }.sorted()[low] },
            spread = totals[windows.size * 9 / 10] - totals[low]
        )
    }

    private fun denoiseFilter(level: String, noise: NoiseProfile?): String {
        val strong = level == LEVEL_STRONG
        val reduction = if (strong) 24 else 12
        // Ölçüm yoksa (ör. komut önizlemesi) FFmpeg'in kendi gürültü izlemesi kullanılır.
        if (noise == null) return "afftdn=nr=$reduction:nf=-40:tn=1"
        // Sürekli sesli kayıtlarda (müzik, dalga) seviye farkı küçüktür; tabanı fark kadar
        // yükseltmek asıl sesin gürültü sanılıp silinmesini önler.
        val offset = minOf(if (strong) 6.0 else 3.0, maxOf(0.0, noise.spread))
        // afftdn bant seviyesini, aynı yoğunluktaki beyaz gürültünün 0-24 kHz toplamı olarak
        // bekler; bu yüzden önündeki aresample örneklemeyi 48 kHz'e sabitler.
        val edges = listOf(60) + SPLITS + 8000
        val measured = noise.floors.mapIndexed { i, value ->
            value + 10 * log10(24000.0 / (edges[i + 1] - edges[i])) + offset
        }
        val levels = measured + List(FILTER_BANDS - measured.size) { measured.last() }
        // afftdn "bn" değerlerinin ortalamasını kendisi çıkarır; ortalama seviye "nf"dir.
        val mean = levels.sum() / levels.size
        val nf = floor(mean + 0.5).coerceIn(FLOOR_MIN, FLOOR_MAX).toInt()
        val bands = levels.joinToString("|") {
            floor(it - mean + 0.5).coerceIn(-BAND_LIMIT, BAND_LIMIT).toInt().toString()
        }
        return "aresample=48000,afftdn=nr=$reduction:nf=$nf:rf=-80:nt=custom:bn=$bands"
    }

    /**
     * Seçilen seviyenin filtre zinciri. afftdn sesi sabit 25 ms geciktirir; asetpts bunu geri
     * alır, sondaki aresample başlangıcı 0'a hizalar (dudak senkronu korunur).
     * [knockGain]: takırtı anlarını kısan eğri dosyası, yoksa boş.
     */
    fun filterChain(level: String, noise: NoiseProfile? = null, knockGain: String = ""): String {
        val normalized = normalizeLevel(level)
        if (normalized == LEVEL_OFF) return ALIGN
        val strong = normalized == LEVEL_STRONG
        val filters = mutableListOf<String>()
        if (knockGain.isNotEmpty()) filters += KnockRepair.repairFilter(knockGain)
        if (strong) filters += "adeclick"
        filters += HIGHPASS
        filters += denoiseFilter(normalized, noise)
        filters += "asetpts=PTS-0.025/TB"
        if (strong) filters += "equalizer=f=2800:t=q:w=0.9:g=3"
        filters += "loudnorm=I=-16:TP=-1.5:LRA=11"
        filters += ALIGN
        return filters.joinToString(",")
    }
}
