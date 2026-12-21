package com.albus.minicameramp4fixer.core

import android.content.Context
import android.util.Log
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.Packages
import com.arthenica.ffmpegkit.ReturnCode
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** FFprobe/FFmpeg çıktısından çıkarılan medya bilgisi. */
data class MediaInfo(
    val durationMs: Long = 0,
    val fps: Double = 0.0,
    val videoCodec: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val pixFmt: String = "",
    val colorRange: String = "",
    val colorSpace: String = "",
    val videoBitrate: Long = 0,
    val hasAudio: Boolean = false,
    val audioCodec: String = "",
    val channels: Int = 0,
    val sampleRate: Int = 0,
    val sizeBytes: Long = 0,
    val rotationTag: Int = 0,
    val videoTags: Map<String, String> = emptyMap(),
    val formatTags: Map<String, String> = emptyMap()
)

data class RunResult(
    val success: Boolean,
    val cancelled: Boolean,
    val errorMessage: String? = null
)

/**
 * FFmpeg motoru soyutlaması.
 * Gerçek uygulama, GPL FFmpeg AAR'ı `android/app/libs/` içinde olduğunda [FfmpegKitRunner] ile sağlanır.
 */
interface FfmpegRunner {
    fun isAvailable(): Boolean
    fun version(): String?
    fun probe(path: String): MediaInfo?
    fun run(
        args: List<String>,
        durationMs: Long,
        onProgress: (percent: Float, timeMs: Long, speed: Double) -> Unit,
        onLog: (String) -> Unit,
        isCancelled: () -> Boolean
    ): RunResult
    fun cancel()
}

/**
 * libs/ klasöründe FFmpeg AAR yokken kullanılan güvenli yedek.
 * Uygulama çökmez; arayüz "FFmpeg Bağlı Değil" rozetini gösterir ve dönüştürme başlatılmaz.
 */
class StubFfmpegRunner : FfmpegRunner {
    override fun isAvailable(): Boolean = false
    override fun version(): String? = null
    override fun probe(path: String): MediaInfo? = null
    override fun run(
        args: List<String>,
        durationMs: Long,
        onProgress: (percent: Float, timeMs: Long, speed: Double) -> Unit,
        onLog: (String) -> Unit,
        isCancelled: () -> Boolean
    ): RunResult = RunResult(success = false, cancelled = false, errorMessage = "FFmpeg engine not available")
    override fun cancel() = Unit
}

object FfmpegRunnerProvider {
    private const val TAG = "FfmpegRunnerProvider"

    @Volatile
    private var cached: FfmpegRunner? = null

    fun get(context: Context): FfmpegRunner {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val created = createRunner(context.applicationContext)
            cached = created
            return created
        }
    }

    /**
     * GPL FFmpegKit AAR'ı (`android/app/libs/` içindeki `.aar`) hazırsa gerçek motoru ([FfmpegKitRunner]) döndürür.
     * AAR yoksa, cihaz ABI'si desteklenmiyorsa (AAR yalnızca arm64-v8a + x86_64 içerir) veya yerel
     * kütüphaneler yüklenemezse uygulama çökmeden [StubFfmpegRunner] ile devam eder.
     */
    private fun createRunner(appContext: Context): FfmpegRunner = try {
        // Sınıf yükleme + statik başlatma (NativeLoader) burada tetiklenir.
        Class.forName("com.arthenica.ffmpegkit.FFmpegKit")
        FfmpegKitRunner(appContext)
    } catch (t: Throwable) {
        Log.w(
            TAG,
            "FFmpegKit AAR yüklenemedi (${t.javaClass.simpleName}: ${t.message}); StubFfmpegRunner kullanılıyor."
        )
        StubFfmpegRunner()
    }
}

/**
 * Gerçek GPL FFmpeg motoru (`android/app/libs/ffmpeg-kit-full-gpl-*.aar` → `com.arthenica.ffmpegkit`).
 *
 * - Komutlar ASLA tek string komut olarak değil, `executeWithArguments(String[])` ile çalıştırılır;
 *   böylece boşluklu / Türkçe karakterli yollar bozulmaz.
 * - İlerleme `Statistics` callback'inden (`time` ms, `speed`) hesaplanır.
 * - İptal, aktif `sessionId` üzerinden `FFmpegKit.cancel(sessionId)` ile yapılır.
 */
class FfmpegKitRunner @Suppress("UNUSED_PARAMETER") constructor(
    context: Context
) : FfmpegRunner {

    @Volatile
    private var available: Boolean? = null

    @Volatile
    private var unavailable: String? = null

    private val activeSessionId = AtomicLong(0L)

    override fun isAvailable(): Boolean {
        available?.let { return it }
        synchronized(this) {
            available?.let { return it }
            val ok = try {
                val version = FFmpegKitConfig.getFFmpegVersion()
                val libs: List<String> = Packages.getExternalLibraries() ?: emptyList()
                val hasX264 = libs.any { it.equals("x264", ignoreCase = true) }
                when {
                    version.isNullOrBlank() -> {
                        unavailable = "FFmpeg kütüphanesi yüklenemedi (sürüm bilgisi boş)."
                        false
                    }
                    !hasX264 -> {
                        unavailable = "FFmpeg derlemesinde libx264 yok (paket: ${Packages.getPackageName()}). " +
                            "GPL 'full-gpl' AAR gerekli."
                        false
                    }
                    else -> true
                }
            } catch (e: UnsatisfiedLinkError) {
                unavailable = "FFmpeg yerel kütüphaneleri yüklenemedi (${e.message ?: "desteklenmeyen ABI"})."
                false
            } catch (e: NoClassDefFoundError) {
                unavailable = "FFmpegKit sınıfı bulunamadı (${e.message ?: "AAR eksik"})."
                false
            } catch (t: Throwable) {
                unavailable = "FFmpeg motoru başlatılamadı: ${t.javaClass.simpleName}: ${t.message ?: ""}"
                false
            }
            if (!ok) Log.e(TAG, unavailable ?: "FFmpeg motoru kullanılamıyor")
            available = ok
            return ok
        }
    }

    /** Motor kullanılamıyorsa nedenini döndürür (günlük / hata ayıklama için). */
    fun unavailableReason(): String? = unavailable

    override fun version(): String? = try {
        if (isAvailable()) FFmpegKitConfig.getFFmpegVersion() else null
    } catch (t: Throwable) {
        null
    }

    override fun probe(path: String): MediaInfo? {
        if (!isAvailable()) return null
        return try {
            // Tek string komut değil: argüman dizisi (boşluklu / Türkçe yollar güvenli).
            val session = FFprobeKit.executeWithArguments(
                arrayOf("-v", "quiet", "-print_format", "json", "-show_format", "-show_streams", path)
            )
            val output = session.output
            if (output.isNullOrBlank()) return null
            parseProbeJson(output)
        } catch (t: Throwable) {
            Log.w(TAG, "FFprobe hatası (${t.javaClass.simpleName}): ${t.message}")
            null
        }
    }

    private fun tagsOf(obj: JSONObject?): Map<String, String> {
        val map = mutableMapOf<String, String>()
        obj?.let {
            val keys = it.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                map[key.lowercase()] = it.optString(key)
            }
        }
        return map
    }

    private fun parseProbeJson(output: String): MediaInfo? {
        val start = output.indexOf('{')
        val end = output.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            val root = JSONObject(output.substring(start, end + 1))
            val streams = root.optJSONArray("streams") ?: return null
            val format = root.optJSONObject("format")
            var info = MediaInfo(
                durationMs = ((format?.optString("duration")?.toDoubleOrNull() ?: 0.0) * 1000.0).toLong(),
                sizeBytes = format?.optString("size")?.toLongOrNull() ?: 0L,
                formatTags = tagsOf(format?.optJSONObject("tags"))
            )
            for (i in 0 until streams.length()) {
                val stream = streams.optJSONObject(i) ?: continue
                when (stream.optString("codec_type")) {
                    "video" -> if (info.videoCodec.isEmpty()) {
                        val rate = stream.optString("avg_frame_rate").ifBlank { stream.optString("r_frame_rate") }
                        val parts = rate.split("/")
                        val fps = if (parts.size == 2) {
                            val num = parts[0].toDoubleOrNull() ?: 0.0
                            val den = parts[1].toDoubleOrNull() ?: 1.0
                            if (den > 0.0) num / den else 0.0
                        } else {
                            rate.toDoubleOrNull() ?: 0.0
                        }
                        val videoTags = tagsOf(stream.optJSONObject("tags"))
                        val rotate = stream.optString("rotate").toIntOrNull()
                            ?: videoTags["rotate"]?.toIntOrNull() ?: 0
                        info = info.copy(
                            videoCodec = stream.optString("codec_name"),
                            width = stream.optInt("width"),
                            height = stream.optInt("height"),
                            pixFmt = stream.optString("pix_fmt"),
                            colorRange = stream.optString("color_range"),
                            colorSpace = stream.optString("color_space"),
                            fps = fps,
                            videoBitrate = stream.optString("bit_rate").toLongOrNull() ?: 0L,
                            rotationTag = rotate,
                            videoTags = videoTags
                        )
                    }
                    "audio" -> if (!info.hasAudio) {
                        info = info.copy(
                            hasAudio = true,
                            audioCodec = stream.optString("codec_name"),
                            channels = stream.optInt("channels"),
                            sampleRate = stream.optString("sample_rate").toIntOrNull() ?: 0
                        )
                    }
                }
            }
            info
        } catch (_: Throwable) {
            null
        }
    }

    override fun run(
        args: List<String>,
        durationMs: Long,
        onProgress: (percent: Float, timeMs: Long, speed: Double) -> Unit,
        onLog: (String) -> Unit,
        isCancelled: () -> Boolean
    ): RunResult {
        if (!isAvailable()) {
            val reason = unavailable?.let { " ($it)" } ?: ""
            return RunResult(false, cancelled = false, errorMessage = "FFmpeg engine not available$reason")
        }
        if (args.isEmpty()) {
            return RunResult(false, cancelled = false, errorMessage = "FFmpeg argümanları boş")
        }

        val latch = CountDownLatch(1)
        val cancelFlag = AtomicBoolean(false)
        val tailLogs = ArrayDeque<String>()
        val completedSession = AtomicReference<FFmpegSession?>(null)

        val session = try {
            // Tek string komut değil: argüman dizisi (boşluklu / Türkçe yollar güvenli).
            FFmpegKit.executeWithArgumentsAsync(
                args.toTypedArray(),
                { done ->
                    completedSession.set(done)
                    latch.countDown()
                },
                { log ->
                    val message = log.message
                    if (!message.isNullOrBlank()) {
                        synchronized(tailLogs) {
                            if (tailLogs.size >= TAIL_LOG_LINES) tailLogs.removeFirst()
                            tailLogs.addLast(message)
                        }
                        onLog(message)
                    }
                },
                { statistics ->
                    if (isCancelled()) {
                        cancelFlag.set(true)
                        cancelSession(statistics.sessionId)
                    }
                    val timeMs = statistics.time.toLong()
                    val rawSpeed = statistics.speed
                    val speed = if (rawSpeed.isNaN() || rawSpeed <= 0.0) 0.0 else rawSpeed
                    val percent = if (durationMs > 0L) {
                        ((timeMs.toFloat() / durationMs.toFloat()) * 100f).coerceIn(0f, 100f)
                    } else {
                        0f
                    }
                    onProgress(percent, timeMs, speed)
                }
            )
        } catch (t: Throwable) {
            return RunResult(false, false, "FFmpeg başlatılamadı: ${t.javaClass.simpleName}: ${t.message ?: ""}")
        }

        activeSessionId.set(session.sessionId)
        try {
            while (!latch.await(250, TimeUnit.MILLISECONDS)) {
                if (isCancelled()) {
                    cancelFlag.set(true)
                    cancelSession(session.sessionId)
                }
            }
        } catch (_: InterruptedException) {
            cancelFlag.set(true)
            cancelSession(session.sessionId)
            Thread.currentThread().interrupt()
        }

        val finished = completedSession.get() ?: session
        val returnCode = finished.returnCode
        val success = ReturnCode.isSuccess(returnCode)
        val cancelled = cancelFlag.get() || ReturnCode.isCancel(returnCode) || isCancelled()
        val errorMessage = if (success) {
            null
        } else {
            val lastLog = synchronized(tailLogs) { tailLogs.lastOrNull { it.isNotBlank() } }
            val stack = finished.failStackTrace?.lineSequence()?.firstOrNull { it.isNotBlank() }
            val detail = lastLog ?: stack ?: "FFmpeg hata kodu ile sonlandı ($returnCode)."
            detail.trim().take(400)
        }

        activeSessionId.compareAndSet(session.sessionId, 0L)
        try {
            // Oturum geçmişi (log/istatistik) bellekte birikmesin.
            FFmpegKitConfig.clearSessions()
        } catch (_: Throwable) {
            // temizlenemezse yoksay
        }
        return RunResult(success = success, cancelled = cancelled, errorMessage = errorMessage)
    }

    override fun cancel() {
        val id = activeSessionId.get()
        if (id > 0L) cancelSession(id) else cancelSession(0L)
    }

    private fun cancelSession(sessionId: Long) {
        try {
            if (sessionId > 0L) FFmpegKit.cancel(sessionId) else FFmpegKit.cancel()
        } catch (t: Throwable) {
            Log.w(TAG, "FFmpeg iptal edilemedi: ${t.message}")
        }
    }

    private companion object {
        const val TAG = "FfmpegKitRunner"
        const val TAIL_LOG_LINES = 8
    }
}

