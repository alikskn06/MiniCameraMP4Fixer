package com.albus.minicameramp4fixer.core

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import com.albus.minicameramp4fixer.R
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/** Dönüştürme argümanı üretim sonucu (doğrulama beklentileriyle birlikte). */
data class BuildPlan(
    val args: List<String>,
    val copyVideo: Boolean,
    val usedMediacodec: Boolean,
    val expectedVideoCodec: String,
    val expectYuv420p: Boolean,
    val expectColorRange: String,
    val expectedSampleRate: Int,
    val audioCopied: Boolean,
    val enhanceAudio: Boolean,
    val rotateApplied: Int,
    val maxDurationSec: Int? = null
)

/** FFmpeg bağlı olmadan üretilen komut önizlemesi. */
data class CommandPreview(
    val args: List<String>,
    val commandLine: String,
    val outputName: String,
    val copyVideo: Boolean,
    val usedMediacodec: Boolean,
    val maxDurationSec: Int?
)

data class ModeMeta(
    val id: String,
    val nameRes: Int,
    val descRes: Int,
    val cpuOnly: Boolean
)

/**
 * PC sürümü ile birebir aynı FFmpeg komut kuralları:
 * kırpma/küçültme yok, full-range -> TV (lossless hariç), otomatik döndürme yok,
 * -map_metadata belirteçlerinde asla "?" kullanılmaz.
 */
object MediaEngine {
    const val MODE_RETRO_GRAIN = ConversionSettings.MODE_RETRO_GRAIN
    const val MODE_RETRO_FAST = ConversionSettings.MODE_RETRO_FAST
    const val MODE_SMART = ConversionSettings.MODE_SMART
    const val MODE_QUALITY = ConversionSettings.MODE_QUALITY
    const val MODE_BALANCED = ConversionSettings.MODE_BALANCED
    const val MODE_LOSSLESS = ConversionSettings.MODE_LOSSLESS
    const val MODE_CONTAINER = ConversionSettings.MODE_CONTAINER

    /** CPU'ya kilitli modlar (GPU kullanılmaz). */
    val CPU_ONLY_MODES: Set<String> = setOf(MODE_RETRO_GRAIN, MODE_LOSSLESS, MODE_CONTAINER)

    val ALL_MODES: List<String> = listOf(
        MODE_RETRO_GRAIN, MODE_RETRO_FAST, MODE_SMART, MODE_QUALITY,
        MODE_BALANCED, MODE_LOSSLESS, MODE_CONTAINER
    )

    val MODE_METAS: List<ModeMeta> = listOf(
        ModeMeta(MODE_RETRO_GRAIN, R.string.mode_retro_grain_name, R.string.mode_retro_grain_desc, true),
        ModeMeta(MODE_RETRO_FAST, R.string.mode_retro_fast_name, R.string.mode_retro_fast_desc, false),
        ModeMeta(MODE_SMART, R.string.mode_smart_name, R.string.mode_smart_desc, false),
        ModeMeta(MODE_QUALITY, R.string.mode_quality_name, R.string.mode_quality_desc, false),
        ModeMeta(MODE_BALANCED, R.string.mode_balanced_name, R.string.mode_balanced_desc, false),
        ModeMeta(MODE_LOSSLESS, R.string.mode_lossless_name, R.string.mode_lossless_desc, true),
        ModeMeta(MODE_CONTAINER, R.string.mode_container_name, R.string.mode_container_desc, true)
    )

    private val STD_SAMPLE_RATES = setOf(32000, 44100, 48000)

    fun isCpuOnly(mode: String): Boolean = mode in CPU_ONLY_MODES

    fun metaFor(mode: String): ModeMeta = MODE_METAS.firstOrNull { it.id == mode } ?: MODE_METAS.first()

    /** MediaCodecList üzerinden donanım H.264 kodlayıcı varlığını bir kez kontrol edip önbellekler. */
    @Volatile
    private var hardwareAvcCache: Boolean? = null

    fun hardwareAvcAvailable(): Boolean {
        hardwareAvcCache?.let { return it }
        val available = try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            list.codecInfos.any { info: MediaCodecInfo ->
                val isAvcEncoder = info.isEncoder &&
                    info.supportedTypes.any { it.equals("video/avc", ignoreCase = true) }
                if (!isAvcEncoder) {
                    false
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isHardwareAccelerated && !info.isSoftwareOnly
                } else {
                    val name = info.name.lowercase()
                    !name.startsWith("omx.google") && !name.contains("c2.android") && !name.contains(".sw.")
                }
            }
        } catch (_: Throwable) {
            false
        }
        hardwareAvcCache = available
        return available
    }

    fun hardwareAvcCached(): Boolean = hardwareAvcAvailable()

    /** Kopyalama uygunluğu: H.264 + yuv420p + çift boyut + döndürme yok + full-range değil. */
    fun isCopyEligible(info: MediaInfo, effectiveRotate: Int): Boolean {
        val codecOk = info.videoCodec.equals("h264", ignoreCase = true) ||
            info.videoCodec.equals("avc1", ignoreCase = true)
        val pixOk = info.pixFmt.equals("yuv420p", ignoreCase = true) || info.pixFmt.isEmpty()
        val evenDims = info.width > 0 && info.height > 0 && info.width % 2 == 0 && info.height % 2 == 0
        return codecOk && pixOk && evenDims && effectiveRotate == 0 && !MediaEngine.isFullRange(info)
    }

    fun isFullRange(info: MediaInfo): Boolean =
        info.colorRange.equals("pc", ignoreCase = true) || info.pixFmt.startsWith("yuvj", ignoreCase = true)

    /** scale filtresine yazılabilen (FFmpeg'in tanıdığı) kaynak renk matrisleri. */
    private val KNOWN_COLOR_MATRICES = setOf("bt470bg", "smpte170m", "bt709", "bt470m")

    /** Hedef renk matrisi: 720p ve üzeri bt709, altı smpte170m. */
    fun targetColorMatrix(height: Int): String = if (height >= 720) "bt709" else "smpte170m"

    /** Kaynak color_space geçerli bir matris ise döndürür ("unknown"/"gbr" için boş). */
    fun sourceColorMatrix(colorSpace: String): String {
        val cs = colorSpace.trim().lowercase(Locale.US)
        return if (cs in KNOWN_COLOR_MATRICES) cs else ""
    }

    /**
     * color_space=gbr (full-range RGB) kaynaklarda renk kaymasını önleyen scale filtresi:
     * kaynak matrisi biliniyorsa in_color_matrix, çıktı için out_range=tv + out_color_matrix yazılır.
     */
    private fun colorScaleFilter(info: MediaInfo): String {
        val target = targetColorMatrix(info.height)
        val sourceMatrix = sourceColorMatrix(info.colorSpace)
        val sb = StringBuilder()
        if (isFullRange(info)) {
            sb.append("scale=in_range=full:out_range=tv:flags=accurate_rnd+full_chroma_int")
        } else {
            sb.append("scale=out_range=tv")
        }
        if (sourceMatrix.isNotEmpty()) sb.append(":in_color_matrix=$sourceMatrix")
        sb.append(":out_color_matrix=$target")
        // VUI başlığında "unknown" kalmasını önlemek için hedef etiketleri zincire yaz.
        sb.append(",setparams=range=tv:color_primaries=$target:color_trc=$target:colorspace=$target")
        return sb.toString()
    }

    /** GPU (MediaCodec) bitrate hedefi: 1080p taban değeri piksel sayısına göre ölçeklenir. */
    fun targetBitrateKbps(mode: String, width: Int, height: Int): Int {
        val base = when (mode) {
            MODE_RETRO_FAST -> 20000.0
            MODE_QUALITY -> 24000.0
            MODE_SMART -> 14000.0
            MODE_BALANCED -> 9000.0
            else -> 14000.0
        }
        val pixels = if (width > 0 && height > 0) width.toLong() * height.toLong() else 1920L * 1080L
        val ratio = pixels.toDouble() / (1920.0 * 1080.0)
        val kbps = (base * ratio).coerceIn(1500.0, 120000.0)
        return ((kbps + 249.0) / 250.0).toInt() * 250
    }

    fun rotationFilters(rotate: Int): List<String> = when (normalizeRotate(rotate)) {
        90 -> listOf("transpose=1")
        180 -> listOf("hflip", "vflip")
        270 -> listOf("transpose=2")
        else -> emptyList()
    }

    private fun normalizeRotate(value: Int): Int = when (value) {
        90, 180, 270 -> value
        else -> 0
    }

    /** fps FFprobe'dan (geçersizse 30); gop = fps.roundToInt().coerceIn(15, 60). */
    fun gopFor(info: MediaInfo): Int {
        val fps = if (info.fps > 1.0 && info.fps < 240.0) info.fps else 30.0
        return fps.roundToInt().coerceIn(15, 60)
    }

    fun isStdSampleRate(rate: Int): Boolean = rate in STD_SAMPLE_RATES

    /**
     * Verilen ayar + medya bilgisi için tam FFmpeg argüman listesi üretir.
     * filters: (full-range -> TV) + (döndürme) + (pad) yalnız yeniden kodlamada uygulanır.
     */
    fun buildArgs(
        settings: ConversionSettings,
        info: MediaInfo,
        inputPath: String,
        outputPath: String,
        effectiveRotate: Int,
        metadata: Map<String, String>,
        gpuAvailable: Boolean,
        forceCpu: Boolean = false,
        maxDurationSec: Int? = null,
        noise: NoiseProfile? = null
    ): BuildPlan {
        val mode = settings.mode
        val rotate = normalizeRotate(effectiveRotate)
        val container = mode == MODE_CONTAINER
        val copyVideo = container || (
            mode in setOf(MODE_RETRO_GRAIN, MODE_RETRO_FAST, MODE_SMART) &&
                isCopyEligible(info, rotate)
            )
        val gpuEnabled = !forceCpu && !isCpuOnly(mode) && settings.gpuUserPref && gpuAvailable
        val useMediacodec = !copyVideo && gpuEnabled

        val args = mutableListOf<String>()
        args += listOf("-y", "-hide_banner", "-nostdin", "-fflags", "+genpts", "-i", inputPath)
        args += listOf("-map", "0:v:0")
        if (info.hasAudio) args += listOf("-map", "0:a:0") else args += "-an"
        // Metadata eşleme: belirteçlerde ASLA "?" yok.
        // Aktarım kapalıysa kaynaktaki hiçbir etiket (konum dahil) çıktıya geçmez.
        if (settings.copyMetadata) {
            args += listOf("-map_metadata", "0", "-map_metadata:s:v", "0:s:v")
            if (info.hasAudio) args += listOf("-map_metadata:s:a", "0:s:a")
        } else {
            args += listOf("-map_metadata", "-1")
        }
        // "date" anahtarı boş değerle de yazılır: sahte fabrika tarihini (2010-06-29) boşaltmak için.
        metadata.forEach { (key, value) ->
            if (value.isNotBlank() || key == "date") args += listOf("-metadata", "$key=$value")
        }
        // Format ve akış creation_time tek temiz değer olsun (kaynaktan kopyalanan çift/çoklu değeri ez).
        val creationTime = metadata["creation_time"]
        if (!creationTime.isNullOrBlank()) {
            args += listOf("-metadata:s:v:0", "creation_time=$creationTime")
            if (info.hasAudio) args += listOf("-metadata:s:a:0", "creation_time=$creationTime")
        }
        if (rotate != 0 && !copyVideo) args += listOf("-metadata:s:v:0", "rotate=0")

        var expectedCodec = info.videoCodec.ifEmpty { "h264" }
        var expectYuv = false
        var expectRange = ""
        var audioCopied = false
        var expectedRate = 0
        var enhanceApplied = false

        if (copyVideo) {
            args += listOf("-c:v", "copy")
        } else {
            val filters = mutableListOf<String>()
            // color_space=gbr / full-range kaynaklarda renk kaymasını önle (lossless hariç).
            val colorScale = mode != MODE_LOSSLESS && mode != MODE_CONTAINER
            if (colorScale) filters += colorScaleFilter(info)
            filters += rotationFilters(rotate)
            filters += "pad=ceil(iw/2)*2:ceil(ih/2)*2"
            args += listOf("-vf", filters.joinToString(","))
            if (useMediacodec) {
                val kbps = targetBitrateKbps(mode, info.width, info.height)
                args += listOf("-c:v", "h264_mediacodec", "-b:v", "${kbps}k", "-pix_fmt", "yuv420p")
                expectedCodec = "h264"
                expectYuv = true
                expectRange = ""
            } else {
                args += x264Args(mode)
                expectedCodec = "h264"
                expectYuv = true
                expectRange = if (mode == MODE_LOSSLESS) "" else "tv"
            }
            if (colorScale) {
                val target = targetColorMatrix(info.height)
                args += listOf(
                    "-color_range", "tv",
                    "-colorspace", target,
                    "-color_primaries", target,
                    "-color_trc", target
                )
            }
        }

        // Ses: -an yukarıda eklendi (sessiz video).
        if (info.hasAudio) {
            val aacAudio = info.audioCodec.equals("aac", ignoreCase = true)
            val enhanceNow = settings.audioLevel != AudioRepair.LEVEL_OFF && mode != MODE_CONTAINER
            val targetRate = if (isStdSampleRate(info.sampleRate)) info.sampleRate else 44100
            val bitrate = if (info.channels <= 1) "128k" else "192k"
            when {
                aacAudio && !enhanceNow -> {
                    args += listOf("-c:a", "copy")
                    audioCopied = true
                }
                enhanceNow -> {
                    args += listOf("-c:a", "aac", "-b:a", bitrate)
                    args += listOf("-af", AudioRepair.filterChain(settings.audioLevel, noise))
                    args += listOf("-ar", targetRate.toString())
                    expectedRate = targetRate
                    enhanceApplied = true
                }
                else -> {
                    // AAC dışı ses veya kapsayıcı dışı yeniden kodlama: AAC'ye çevir.
                    args += listOf("-af", "aresample=async=1:first_pts=0", "-c:a", "aac", "-b:a", bitrate)
                    args += listOf("-ar", targetRate.toString())
                    expectedRate = targetRate
                }
            }
        }

        // Hızlı sarma: yalnız yeniden kodlanan çıktılara GOP eklenir.
        val reencoded = !copyVideo
        if (reencoded) {
            val gop = gopFor(info)
            args += listOf("-g", gop.toString())
            if (!useMediacodec) {
                args += listOf("-keyint_min", max(1, gop / 2).toString())
            }
        }
        // Hızlı test: yalnızca ilk N saniyeyi dönüştür (-t N, çıktı seçeneği)
        val safeMaxSec = maxDurationSec?.takeIf { it > 0 }
        if (safeMaxSec != null) args += listOf("-t", safeMaxSec.toString())
        val movflags = if (settings.googlePhotosTzFix) {
            "+faststart+use_metadata_tags"
        } else {
            "+faststart"
        }
        args += listOf(
            "-fps_mode", "vfr",
            "-avoid_negative_ts", "make_zero",
            "-movflags", movflags,
            "-f", "mp4",
            outputPath
        )
        return BuildPlan(
            args = args,
            copyVideo = copyVideo,
            usedMediacodec = useMediacodec,
            expectedVideoCodec = expectedCodec,
            expectYuv420p = expectYuv,
            expectColorRange = expectRange,
            expectedSampleRate = expectedRate,
            audioCopied = audioCopied,
            enhanceAudio = enhanceApplied,
            rotateApplied = rotate,
            maxDurationSec = safeMaxSec
        )
    }

    /** Kuyruk öğesinden medya bilgisi üretir (önizleme için). */
    fun mediaInfoOf(item: QueueItem): MediaInfo = MediaInfo(
        durationMs = item.durationMs,
        fps = item.fps,
        videoCodec = item.videoCodec,
        width = item.width,
        height = item.height,
        pixFmt = item.pixFmt,
        colorRange = item.colorRange,
        colorSpace = item.colorSpace,
        hasAudio = item.hasAudio,
        audioCodec = item.audioCodec,
        channels = item.channels,
        sampleRate = item.sampleRate,
        sizeBytes = item.sizeBytes,
        formatTags = item.tags
    )

    /** Argüman listesini tek satırlık kabuk komutuna çevirir (boşluklu argümanlar tırnaklanır). */
    fun formatCommandLine(args: List<String>): String = args.joinToString(" ") { arg ->
        if (arg.isEmpty() || arg.any { it.isWhitespace() || it == '"' || it == '\'' }) {
            "\"" + arg.replace("\"", "\\\"") + "\""
        } else {
            arg
        }
    }

    /**
     * FFmpeg bağlı olmasa bile seçili ayarlarla üretilecek tam argüman listesini ve
     * çözülen hedef çıktı adını döndürür. [maxDurationSec] verilirse 5 sn hızlı test (-t N) uygulanır.
     */
    fun formatCommandPreview(
        settings: ConversionSettings,
        item: QueueItem,
        resolved: ResolvedDate?,
        gpuAvailable: Boolean = hardwareAvcAvailable(),
        maxDurationSec: Int? = null,
        inputPath: String = item.displayName,
        forceCpu: Boolean = false
    ): CommandPreview {
        val info = mediaInfoOf(item)
        val rotate = SettingsStore.normalizeRotate(item.rotateOverride ?: settings.defaultRotate)
        val metadata = MetadataHelper.buildMetadataTags(settings, resolved, item.tags)
        val preferred = StorageHelper.outputNameFor(item.displayName, settings.namingScheme, resolved)
        val outputName = if (maxDurationSec != null) {
            StorageHelper.suffixedName(preferred, StorageHelper.TEST_SUFFIX)
        } else {
            preferred
        }
        val plan = buildArgs(
            settings = settings,
            info = info,
            inputPath = inputPath,
            outputPath = outputName,
            effectiveRotate = rotate,
            metadata = metadata,
            gpuAvailable = gpuAvailable,
            forceCpu = forceCpu,
            maxDurationSec = maxDurationSec
        )
        return CommandPreview(
            args = plan.args,
            commandLine = formatCommandLine(listOf("ffmpeg") + plan.args),
            outputName = outputName,
            copyVideo = plan.copyVideo,
            usedMediacodec = plan.usedMediacodec,
            maxDurationSec = plan.maxDurationSec
        )
    }

    /** libx264 argümanları (mod bazlı CRF/preset; lossless'ta ASLA -profile:v high yok). */
    private fun x264Args(mode: String): List<String> {
        val crf = when (mode) {
            MODE_RETRO_GRAIN -> "15"
            MODE_RETRO_FAST -> "14"
            MODE_SMART -> "16"
            MODE_QUALITY -> "14"
            MODE_BALANCED -> "18"
            MODE_LOSSLESS -> "0"
            else -> "16"
        }
        val preset = when (mode) {
            MODE_BALANCED -> "medium"
            MODE_LOSSLESS -> "veryslow"
            else -> "slow"
        }
        val out = mutableListOf("-c:v", "libx264", "-preset", preset, "-crf", crf)
        if (mode == MODE_RETRO_GRAIN) out += listOf("-tune", "grain")
        if (mode != MODE_LOSSLESS) out += listOf("-profile:v", "high")
        out += listOf("-pix_fmt", "yuv420p")
        return out
    }
}

/** Full-range (pc / yuvj*) kaynak kontrolü. */
fun MediaInfo.isFullRange(): Boolean = MediaEngine.isFullRange(this)
