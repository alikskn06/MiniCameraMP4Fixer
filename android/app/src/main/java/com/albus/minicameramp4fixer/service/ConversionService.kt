package com.albus.minicameramp4fixer.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.RingtoneManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.text.format.Formatter
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import com.albus.minicameramp4fixer.MainActivity
import com.albus.minicameramp4fixer.R
import com.albus.minicameramp4fixer.core.AppState
import com.albus.minicameramp4fixer.core.AudioRepair
import com.albus.minicameramp4fixer.core.BuildPlan
import com.albus.minicameramp4fixer.core.ConversionSettings
import com.albus.minicameramp4fixer.core.ConversionSummary
import com.albus.minicameramp4fixer.core.DeviceMediaProbe
import com.albus.minicameramp4fixer.core.FfmpegRunner
import com.albus.minicameramp4fixer.core.FfmpegRunnerProvider
import com.albus.minicameramp4fixer.core.ItemStatus
import com.albus.minicameramp4fixer.core.LocaleHelper
import com.albus.minicameramp4fixer.core.LogLevel
import com.albus.minicameramp4fixer.core.MediaEngine
import com.albus.minicameramp4fixer.core.MediaInfo
import com.albus.minicameramp4fixer.core.MetadataHelper
import com.albus.minicameramp4fixer.core.KnockRepair
import com.albus.minicameramp4fixer.core.NoiseProfile
import com.albus.minicameramp4fixer.core.OutputRef
import com.albus.minicameramp4fixer.core.PublishOutcome
import com.albus.minicameramp4fixer.core.QueueItem
import com.albus.minicameramp4fixer.core.RunResult
import com.albus.minicameramp4fixer.core.SettingsStore
import com.albus.minicameramp4fixer.core.StorageHelper
import com.albus.minicameramp4fixer.core.UiMessage
import com.albus.minicameramp4fixer.core.VerifyIssue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Arka plan dönüştürme servisi:
 * foregroundServiceType="dataSync", PARTIAL_WAKE_LOCK, MediaCodec fallback ve iptal yönetimi.
 */
class ConversionService : Service() {

    companion object {
        const val ACTION_START = "com.albus.minicameramp4fixer.action.START"
        const val ACTION_CANCEL = "com.albus.minicameramp4fixer.action.CANCEL"

        /** Bildirime tıklanınca MainActivity'yi Kuyruk sekmesiyle açmak için aksiyon. */
        const val ACTION_OPEN_QUEUE = "com.albus.minicameramp4fixer.action.OPEN_QUEUE"
        const val EXTRA_OPEN_TAB = "open_tab"

        private const val CHANNEL_ID = "conversion_channel"
        private const val NOTIFICATION_ID = 1001
        private const val NOTIFICATION_TIMEOUT_ID = 1002
        private const val WAKELOCK_TIMEOUT_MS = 6L * 60L * 60L * 1000L
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var workJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var currentFileLabel: String = ""
    @Volatile private var currentPercent: Int = 0
    @Volatile private var currentSpeedText: String = ""
    @Volatile private var currentEtaText: String = ""
    @Volatile private var currentPosition: Int = 0
    @Volatile private var currentTotal: Int = 0
    @Volatile private var lastNotifyAt: Long = 0L

    private val localizedContext: Context get() = LocaleHelper.wrapContext(this)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AppState.init(applicationContext)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                AppState.cancelRequested = true
                FfmpegRunnerProvider.get(applicationContext).cancel()
                if (workJob?.isActive != true) stopSelf()
            }
            ACTION_START -> startWorkIfNeeded()
        }
        return START_NOT_STICKY
    }

    /**
     * Android 15+ (API 35): dataSync foreground servis süre sınırına ulaşınca sistem çağırır.
     * İşlem güvenli durdurulur, yarım .tmp.mp4 dosyaları silinir, kullanıcıya bildirim yazılır.
     */
    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    override fun onTimeout(startId: Int, fgsType: Int) {
        val ctx = localizedContext
        AppState.appendLog(LogLevel.WARN, ctx.getString(R.string.log_fgs_timeout))
        AppState.cancelRequested = true
        try {
            FfmpegRunnerProvider.get(applicationContext).cancel()
        } catch (_: Exception) {
            // yoksay
        }
        workJob?.cancel()
        workJob = null
        val runningIds = AppState.queue.filter { it.status == ItemStatus.RUNNING }.map { it.id }
        AppState.onMain {
            val timeoutText = ctx.getString(R.string.err_fgs_timeout)
            runningIds.forEach { id ->
                AppState.updateItem(id) {
                    it.copy(
                        status = ItemStatus.CANCELLED,
                        progress = 0f,
                        speedText = "",
                        etaText = "",
                        errorMessage = timeoutText
                    )
                }
            }
            AppState.isRunning = false
            AppState.cancelRequested = false
            AppState.quickTestItemId = null
            AppState.quickTestSeconds = AppState.DEFAULT_TEST_SECONDS
            AppState.activeFileName = ""
            AppState.activePercent = 0
            AppState.activeSpeedText = ""
            AppState.activeEtaText = ""
            releaseWakeLock()
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
        }
        // Yarım kalan geçici (.tmp.mp4) dosyalarını temizle
        try {
            StorageHelper.cleanupCache(applicationContext)
        } catch (_: Exception) {
            // yoksay
        }
        AppState.persistQueue(applicationContext)
        notifyTimeout(ctx)
        stopSelf(startId)
    }

    private fun notifyTimeout(ctx: Context) {
        try {
            val notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(ctx.getString(R.string.notif_timeout_title))
                .setContentText(ctx.getString(R.string.notif_timeout_text))
                .setStyle(NotificationCompat.BigTextStyle().bigText(ctx.getString(R.string.notif_timeout_text)))
                .setAutoCancel(true)
                .setContentIntent(buildContentIntent())
                .build()
            val manager = getSystemService(NotificationManager::class.java)
            manager?.notify(NOTIFICATION_TIMEOUT_ID, notification)
        } catch (_: Exception) {
            // bildirim izni yoksa sessizce geç
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val ctx = localizedContext
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    ctx.getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = ctx.getString(R.string.notif_channel_desc)
                    setShowBadge(false)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /** Bildirime tıklanınca MainActivity'yi Kuyruk sekmesiyle açar. */
    private fun buildContentIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            action = ACTION_OPEN_QUEUE
            putExtra(EXTRA_OPEN_TAB, AppState.TAB_QUEUE)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            this,
            1,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildNotification(title: String, text: String, percent: Int): Notification {
        val ctx = localizedContext
        val cancelIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ConversionService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setSilent(true)
            .setProgress(100, percent.coerceIn(0, 100), percent <= 0)
            .setContentIntent(buildContentIntent())
            .addAction(0, ctx.getString(R.string.notif_cancel), cancelIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun updateNotification(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotifyAt < 500L) return
        lastNotifyAt = now
        val ctx = localizedContext
        val idx = currentPosition.coerceAtLeast(1)
        val total = currentTotal.coerceAtLeast(1)
        val title = ctx.getString(R.string.notif_title_format, idx, total)
        val speed = currentSpeedText
        val eta = currentEtaText
        val text = when {
            currentFileLabel.isBlank() -> ctx.getString(R.string.notif_preparing)
            speed.isNotBlank() && eta.isNotBlank() && eta != ctx.getString(R.string.value_unknown) ->
                ctx.getString(R.string.notif_text_progress_format, currentFileLabel, currentPercent, speed, eta)
            else -> ctx.getString(R.string.notif_text_format, currentFileLabel, currentPercent)
        }
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager?.notify(NOTIFICATION_ID, buildNotification(title, text, currentPercent))
        } catch (_: Exception) {
            // bildirim izni yoksa sessizce devam et
        }
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MiniCameraMP4Fixer:conversion")
            lock.setReferenceCounted(false)
            lock.acquire(WAKELOCK_TIMEOUT_MS)
            wakeLock = lock
        } catch (_: Exception) {
            wakeLock = null
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
            // yoksay
        } finally {
            wakeLock = null
        }
    }

    private fun startWorkIfNeeded() {
        if (workJob?.isActive == true) return
        val ctx = localizedContext
        startForegroundCompat(
            buildNotification(
                ctx.getString(R.string.app_name),
                ctx.getString(R.string.notif_preparing),
                0
            )
        )
        workJob = serviceScope.launch {
            try {
                runQueue()
            } catch (_: kotlinx.coroutines.CancellationException) {
                // sistem zaman aşımı veya iptal ile sonlandırıldı
            } catch (t: Throwable) {
                AppState.appendLog(LogLevel.ERROR, t.message ?: t.javaClass.simpleName)
            } finally {
                AppState.onMain {
                    releaseWakeLock()
                    stopForeground(Service.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private fun runQueue() {
        val ctx = applicationContext
        val logCtx = localizedContext
        val settings = AppState.settingsState
        val runner = FfmpegRunnerProvider.get(ctx)
        if (!runner.isAvailable()) {
            AppState.onMain { AppState.isRunning = false }
            return
        }
        acquireWakeLock()
        val startedAt = System.currentTimeMillis()
        // Hızlı test modu: yalnızca tek öğe, ilk N saniye
        val testItemId = AppState.quickTestItemId
        val testSeconds = AppState.quickTestSeconds
        val allPending = AppState.queue.filter { it.status == ItemStatus.PENDING }
        val pending = if (testItemId != null) allPending.filter { it.id == testItemId } else allPending
        currentTotal = pending.size
        AppState.onMain { AppState.activeCount = pending.size }
        if (!settings.outputTreeUri.isNullOrBlank()) {
            AppState.appendLog(LogLevel.INFO, logCtx.getString(R.string.log_sd_date_taken_note))
        }
        // Aynı kuyrukta farklı klasörlerden gelen aynı adların çakışmasını önlemek için rezerve adlar
        val reservedNames = HashSet<String>()
        var success = 0
        var skipped = 0
        var failed = 0
        var cancelled = 0
        var sourceBytes = 0L
        var outputBytes = 0L
        val outputRefs = mutableListOf<OutputRef>()
        var cancelledByUser = false
        try {
            var position = 0
            for (snapshot in pending) {
                if (AppState.cancelRequested) {
                    cancelledByUser = true
                    break
                }
                position++
                currentPosition = position
                AppState.onMain { AppState.activeIndex = position }
                val item = AppState.queue.firstOrNull { it.id == snapshot.id } ?: snapshot
                currentFileLabel = item.displayName
                currentPercent = 0
                currentSpeedText = ""
                currentEtaText = ""
                AppState.setActiveFile(item.displayName)
                updateNotification(force = true)
                AppState.updateItem(item.id) {
                    it.copy(status = ItemStatus.RUNNING, progress = 0f, speedText = "", etaText = "", errorMessage = null)
                }
                AppState.appendLog(LogLevel.INFO, logCtx.getString(R.string.log_start_item, item.displayName))
                val isTestItem = testItemId != null && item.id == testItemId
                val outcome = processItem(
                    ctx, logCtx, runner, settings, item, reservedNames,
                    if (isTestItem) testSeconds else null
                )
                when (outcome.status) {
                    ItemStatus.DONE -> {
                        success++
                        sourceBytes += item.sizeBytes // yalnız bitenler: karşılaştırma anlamlı kalsın
                        outputBytes += outcome.outputSize
                        outcome.outputRef?.let { outputRefs += it }
                    }
                    ItemStatus.SKIPPED -> skipped++
                    ItemStatus.CANCELLED -> {
                        cancelled++
                        cancelledByUser = true
                        AppState.onMain { AppState.cancelRequested = true }
                    }
                    else -> failed++
                }
                val doneCount = success + skipped + failed + cancelled
                val ratio = if (pending.isNotEmpty()) doneCount.toFloat() / pending.size.toFloat() else 1f
                AppState.onMain { AppState.totalProgress = ratio }
                if (outcome.status == ItemStatus.CANCELLED) break
            }
        } finally {
            val elapsed = System.currentTimeMillis() - startedAt
            val summary = ConversionSummary(success, skipped, failed, cancelled, sourceBytes, outputBytes, elapsed, outputRefs)
            AppState.onMain {
                AppState.summary = summary
                AppState.isRunning = false
                AppState.cancelRequested = false
                AppState.totalProgress = 1f
                AppState.quickTestItemId = null
                AppState.quickTestSeconds = AppState.DEFAULT_TEST_SECONDS
                AppState.activeFileName = ""
                AppState.activePercent = 0
                AppState.activeSpeedText = ""
                AppState.activeEtaText = ""
                // Kuyruk kurtarma kaydını güncelle (tamamlananlar kayıttan düşer)
                AppState.persistQueue(ctx)
            }
            AppState.appendLog(
                LogLevel.INFO,
                logCtx.getString(R.string.log_summary, success, skipped, failed, cancelled)
            )
            releaseWakeLock()
            if (!cancelledByUser) runAfterAction(ctx, settings)
        }
    }

    private fun mergeInfo(probeInfo: MediaInfo?, local: MediaInfo): MediaInfo {
        if (probeInfo == null) return local
        return MediaInfo(
            durationMs = if (probeInfo.durationMs > 0) probeInfo.durationMs else local.durationMs,
            fps = if (probeInfo.fps > 0.0) probeInfo.fps else local.fps,
            videoCodec = probeInfo.videoCodec.ifBlank { local.videoCodec },
            width = if (probeInfo.width > 0) probeInfo.width else local.width,
            height = if (probeInfo.height > 0) probeInfo.height else local.height,
            pixFmt = probeInfo.pixFmt.ifBlank { local.pixFmt },
            colorRange = probeInfo.colorRange.ifBlank { local.colorRange },
            colorSpace = probeInfo.colorSpace.ifBlank { local.colorSpace },
            videoBitrate = if (probeInfo.videoBitrate > 0) probeInfo.videoBitrate else local.videoBitrate,
            hasAudio = probeInfo.hasAudio || local.hasAudio,
            audioCodec = probeInfo.audioCodec.ifBlank { local.audioCodec },
            channels = if (probeInfo.channels > 0) probeInfo.channels else local.channels,
            sampleRate = if (probeInfo.sampleRate > 0) probeInfo.sampleRate else local.sampleRate,
            sizeBytes = if (probeInfo.sizeBytes > 0) probeInfo.sizeBytes else local.sizeBytes,
            rotationTag = if (probeInfo.rotationTag != 0) probeInfo.rotationTag else local.rotationTag,
            videoTags = probeInfo.videoTags.ifEmpty { local.videoTags },
            formatTags = local.formatTags + probeInfo.formatTags
        )
    }

    private data class ItemOutcome(
        val status: ItemStatus,
        val outputSize: Long = 0L,
        val outputRef: OutputRef? = null
    )

    private fun processItem(
        ctx: Context,
        logCtx: Context,
        runner: FfmpegRunner,
        settings: ConversionSettings,
        item: QueueItem,
        reservedNames: MutableSet<String>,
        maxDurationSec: Int?
    ): ItemOutcome {
        val stamp = System.nanoTime()
        val inTemp = File(ctx.cacheDir, "mkf_in_${item.id}_$stamp.${sourceExt(item.displayName)}")
        val outTemp = File(ctx.cacheDir, "mkf_out_${item.id}_$stamp.tmp.mp4")
        val knockGain = File(ctx.cacheDir, "mkf_knock_${item.id}_$stamp.wav")
        try {
            // Özel çıktı klasörü seçiliyse izin / SD kart kontrolü (çökmeden net hata)
            val treeError = StorageHelper.validateOutputTree(ctx, settings.outputTreeUri)
            if (treeError != null) {
                return failItem(logCtx, item, logCtx.getString(PublishOutcome.errorRes(treeError)))
            }
            if (!StorageHelper.copyUriToFile(ctx, item.uri, inTemp)) {
                return failItem(logCtx, item, logCtx.getString(R.string.err_input_read))
            }
            val inputPath = inTemp.absolutePath

            // Kaynak analizi: FFprobe varsa o, yoksa cihaz okuyucusu (MediaMetadataRetriever/Extractor/RIFF)
            val localInfo = DeviceMediaProbe.probe(ctx, item.uri, inputPath, item.displayName)
            val probeInfo = runner.probe(inputPath)
            if (probeInfo == null) {
                AppState.appendLog(LogLevel.INFO, logCtx.getString(R.string.log_probe_fallback))
            }
            val source = mergeInfo(probeInfo, localInfo)
            if (source.videoCodec.isBlank() && source.width <= 0) {
                return failItem(logCtx, item, logCtx.getString(R.string.err_no_video_stream))
            }
            AppState.updateItem(item.id) {
                it.copy(
                    durationMs = if (source.durationMs > 0) source.durationMs else it.durationMs,
                    width = if (source.width > 0) source.width else it.width,
                    height = if (source.height > 0) source.height else it.height,
                    videoCodec = source.videoCodec,
                    pixFmt = source.pixFmt,
                    colorRange = source.colorRange,
                    colorSpace = source.colorSpace,
                    fps = source.fps,
                    hasAudio = source.hasAudio,
                    audioCodec = source.audioCodec,
                    channels = source.channels,
                    sampleRate = source.sampleRate,
                    sizeBytes = if (source.sizeBytes > 0) source.sizeBytes else it.sizeBytes,
                    tags = source.formatTags
                )
            }

            // Tarih + çıktı adı (elle tarih + saat kaydırma dahil)
            val zone = ConversionSettings.zoneIdFor(settings.timezone)
            val embeddedText = MetadataHelper.findEmbeddedDateText(source.formatTags) ?: item.embeddedDateText
            val embeddedDate = MetadataHelper.parseEmbeddedDate(embeddedText, zone)
            val resolved = MetadataHelper.resolveDateForSettings(settings, embeddedDate, item.fileDate, zone)
            if (resolved == null) {
                AppState.appendLog(LogLevel.INFO, logCtx.getString(R.string.log_metadata_date_missing))
            }
            val preferredName = StorageHelper.outputNameFor(item.displayName, settings.namingScheme, resolved)
            val isTestRun = maxDurationSec != null
            val baseName = if (isTestRun) StorageHelper.suffixedName(preferredName, StorageHelper.TEST_SUFFIX) else preferredName
            if (isTestRun) {
                AppState.appendLog(LogLevel.INFO, logCtx.getString(R.string.log_test_started, maxDurationSec ?: 0, item.displayName))
            }
            // Çakışma politikası: rename (_1, _2, _3...) / skip / overwrite
            val outputName = StorageHelper.resolveOutputName(
                ctx, baseName, settings.conflictPolicy, settings.outputTreeUri, reservedNames
            )
            if (outputName == null) {
                AppState.appendLog(LogLevel.INFO, logCtx.getString(R.string.log_skip_existing, baseName))
                AppState.updateItem(item.id) { it.copy(status = ItemStatus.SKIPPED, outputName = baseName, progress = 1f) }
                return ItemOutcome(ItemStatus.SKIPPED)
            }
            if (settings.conflictPolicy == ConversionSettings.CONFLICT_RENAME && outputName != baseName) {
                AppState.appendLog(LogLevel.INFO, logCtx.getString(R.string.log_conflict_renamed, baseName, outputName))
            }
            if (settings.conflictPolicy == ConversionSettings.CONFLICT_OVERWRITE &&
                StorageHelper.outputExistsIn(ctx, outputName, settings.outputTreeUri)
            ) {
                AppState.appendLog(LogLevel.WARN, logCtx.getString(R.string.log_overwrite, outputName))
            }

            val effectiveRotate = SettingsStore.normalizeRotate(item.rotateOverride ?: settings.defaultRotate)
            val gpuAvailable = MediaEngine.hardwareAvcAvailable()
            if (!MediaEngine.isCpuOnly(settings.mode) && settings.gpuUserPref && !gpuAvailable) {
                AppState.appendLog(LogLevel.WARN, logCtx.getString(R.string.log_gpu_unavailable))
            }
            val metadata = MetadataHelper.buildMetadataTags(settings, resolved, source.formatTags)
            val scan = scanAudio(ctx, logCtx, runner, settings, source, inputPath, knockGain)
            if (AppState.cancelRequested || scan.cancelled) return cancelItem(logCtx, item)
            val noise = scan.profile
            val gainPath = if (knockGain.exists()) knockGain.absolutePath else ""
            var plan = MediaEngine.buildArgs(
                settings, source, inputPath, outTemp.absolutePath, effectiveRotate, metadata, gpuAvailable, false,
                maxDurationSec, noise, gainPath
            )
            if (plan.copyVideo) AppState.appendLog(LogLevel.INFO, logCtx.getString(R.string.log_copy_video))
            if (plan.usedMediacodec) AppState.appendLog(LogLevel.INFO, logCtx.getString(R.string.log_gpu_selected))

            // Çalıştır; MediaCodec hata verirse iptal edilmediyse 1 kez libx264 (CPU) ile yeniden dene
            val expectedDateTag = metadata.containsKey("creation_time")
            var runResult = executeFfmpeg(ctx, logCtx, runner, plan, source, item)
            if (!runResult.success && !runResult.cancelled && plan.usedMediacodec && !AppState.cancelRequested) {
                if (outTemp.exists()) outTemp.delete()
                AppState.appendLog(LogLevel.WARN, logCtx.getString(R.string.log_hw_fallback))
                plan = MediaEngine.buildArgs(
                    settings, source, inputPath, outTemp.absolutePath, effectiveRotate, metadata, gpuAvailable, true,
                    maxDurationSec, noise, gainPath
                )
                runResult = executeFfmpeg(ctx, logCtx, runner, plan, source, item)
            }
            if (AppState.cancelRequested || runResult.cancelled) {
                if (outTemp.exists()) outTemp.delete()
                return cancelItem(logCtx, item)
            }
            if (!runResult.success || !outTemp.exists() || outTemp.length() <= 0L) {
                if (outTemp.exists()) outTemp.delete()
                return failItem(logCtx, item, runResult.errorMessage ?: logCtx.getString(R.string.err_ffmpeg_failed))
            }

            // FFprobe doğrulaması
            var verified = false
            var verifyNote: String? = null
            var outInfo: MediaInfo? = null
            if (settings.verifyOutput) {
                val outProbe = runner.probe(outTemp.absolutePath)
                outInfo = outProbe
                if (outProbe == null) {
                    verifyNote = logCtx.getString(R.string.log_probe_fallback)
                } else {
                    val issues = MetadataHelper.verifyOutput(plan, source, outProbe, outTemp.length(), expectedDateTag)
                    if (issues.isEmpty()) {
                        verified = true
                        AppState.appendLog(LogLevel.INFO, logCtx.getString(R.string.log_verify_ok))
                    } else {
                        verifyNote = issues.joinToString("; ") { issueText(logCtx, it) }
                        AppState.appendLog(LogLevel.WARN, logCtx.getString(R.string.log_verify_warn, verifyNote))
                    }
                }
            }

            // Kalıcı çıktıya yayınla (özel klasör / MediaStore / legacy dosya)
            val dateMs = resolved?.let { it.local.atZone(zone).toInstant().toEpochMilli() }
            val publishOutcome = StorageHelper.publishOutputDetailed(
                context = ctx,
                tempFile = outTemp,
                displayName = outputName,
                dateMs = dateMs,
                outputTreeUri = settings.outputTreeUri,
                overwrite = settings.conflictPolicy == ConversionSettings.CONFLICT_OVERWRITE
            )
            val outRef = when (publishOutcome) {
                is PublishOutcome.Success -> publishOutcome.ref
                is PublishOutcome.Failure ->
                    return failItem(logCtx, item, logCtx.getString(PublishOutcome.errorRes(publishOutcome.error)))
            }

            // Orijinali silme: YALNIZCA doğrulama %100 başarılıysa ve SAF silme izni varsa.
            // Hızlı test çıktısı yalnızca ilk saniyeleri içerir; orijinal ASLA silinmez.
            var sourceDeleted = false
            if (settings.deleteOriginalAfterVerify && !isTestRun) {
                if (settings.verifyOutput && verified) {
                    if (StorageHelper.deleteSourceUri(ctx, item.uri)) {
                        sourceDeleted = true
                        AppState.appendLog(LogLevel.INFO, logCtx.getString(R.string.log_original_deleted, item.displayName))
                    } else {
                        AppState.appendLog(LogLevel.WARN, logCtx.getString(R.string.log_original_delete_failed, item.displayName))
                    }
                } else {
                    AppState.appendLog(LogLevel.WARN, logCtx.getString(R.string.log_original_keep_unverified, item.displayName))
                }
            }

            AppState.updateItem(item.id) {
                it.copy(
                    status = ItemStatus.DONE,
                    progress = 1f,
                    outputName = outputName,
                    outputUri = outRef.uri,
                    outputFilePath = outRef.filePath,
                    outputSizeBytes = outRef.sizeBytes,
                    verified = verified,
                    verifyNote = verifyNote,
                    sourceDeleted = sourceDeleted,
                    outputInfo = outInfo,
                    speedText = "",
                    etaText = ""
                )
            }
            AppState.appendLog(
                LogLevel.INFO,
                logCtx.getString(
                    R.string.log_done_item,
                    item.displayName,
                    outputName,
                    Formatter.formatShortFileSize(ctx, outRef.sizeBytes)
                )
            )
            if (isTestRun) {
                AppState.appendLog(LogLevel.INFO, logCtx.getString(R.string.log_quick_test_done, outputName))
            }
            return ItemOutcome(ItemStatus.DONE, outRef.sizeBytes, outRef)
        } catch (t: Throwable) {
            try {
                if (outTemp.exists()) outTemp.delete()
            } catch (_: Throwable) {
                // yoksay
            }
            return failItem(logCtx, item, t.message ?: t.javaClass.simpleName)
        } finally {
            try {
                inTemp.delete()
                knockGain.delete()
            } catch (_: Throwable) {
                // yoksay
            }
            try {
                if (outTemp.exists()) outTemp.delete()
            } catch (_: Throwable) {
                // yoksay
            }
            currentFileLabel = ""
            currentSpeedText = ""
            currentEtaText = ""
        }
    }

    private fun cancelItem(logCtx: Context, item: QueueItem): ItemOutcome {
        AppState.updateItem(item.id) { it.copy(status = ItemStatus.CANCELLED) }
        AppState.appendLog(LogLevel.WARN, logCtx.getString(R.string.log_cancelled))
        return ItemOutcome(ItemStatus.CANCELLED)
    }

    private class NoiseScan(val profile: NoiseProfile? = null, val cancelled: Boolean = false)

    /**
     * Ses düzeltme açıksa kaynağın gürültü tabanını ve takırtılarını ölçer. Takırtı varsa kısma
     * eğrisi [knockGain] dosyasına yazılır; ölçülemezse profil boştur (dönüştürme sürer).
     */
    private fun scanAudio(
        ctx: Context,
        logCtx: Context,
        runner: FfmpegRunner,
        settings: ConversionSettings,
        source: MediaInfo,
        inputPath: String,
        knockGain: File
    ): NoiseScan {
        if (settings.audioLevel == AudioRepair.LEVEL_OFF || !source.hasAudio) return NoiseScan()
        val report = File(ctx.cacheDir, "mkf_noise_${System.nanoTime()}.txt")
        val pcm = File(ctx.cacheDir, "mkf_knock_${System.nanoTime()}.pcm")
        var noise: NoiseProfile? = null
        var knockCount = 0
        fun scan(args: List<String>) = runner.run(
            args = args,
            durationMs = 0L,
            onProgress = { _, _, _ -> },
            onLog = { },
            isCancelled = { AppState.cancelRequested }
        )
        try {
            if (scan(AudioRepair.noiseScanArgs(inputPath, report.absolutePath)).cancelled) {
                return NoiseScan(cancelled = true)
            }
            if (report.exists()) noise = AudioRepair.parseNoiseReport(report.readText())
            if (scan(KnockRepair.scanArgs(inputPath, pcm.absolutePath)).cancelled) {
                return NoiseScan(cancelled = true)
            }
            if (pcm.exists()) {
                val levels = KnockRepair.frameLevels(pcm)
                val knocks = KnockRepair.findKnocks(levels)
                if (knocks.isNotEmpty()) KnockRepair.writeGain(knockGain, knocks, levels.size)
                knockCount = knocks.size
            }
        } catch (_: Exception) {
            knockGain.delete() // yarım eğri kullanılmasın; dönüştürme takırtı temizlemesiz sürer
        } finally {
            report.delete()
            pcm.delete()
        }
        val level = logCtx.getString(
            if (settings.audioLevel == AudioRepair.LEVEL_STRONG) R.string.audio_level_strong
            else R.string.audio_level_light
        )
        AppState.appendLog(
            LogLevel.INFO,
            noise?.let { logCtx.getString(R.string.log_audio_level, level, it.floorDb.roundToInt()) }
                ?: logCtx.getString(R.string.log_audio_level_unmeasured, level)
        )
        if (knockCount > 0) AppState.appendLog(LogLevel.INFO, logCtx.getString(R.string.log_knocks_removed, knockCount))
        return NoiseScan(noise)
    }

    private fun executeFfmpeg(
        ctx: Context,
        logCtx: Context,
        runner: FfmpegRunner,
        plan: BuildPlan,
        source: MediaInfo,
        item: QueueItem
    ): RunResult {
        val progressDurationMs = plan.maxDurationSec?.let { sec ->
            val limit = sec.toLong() * 1000L
            if (source.durationMs > 0L) minOf(source.durationMs, limit) else limit
        } ?: source.durationMs
        return runner.run(
            args = plan.args,
            durationMs = progressDurationMs,
            onProgress = { percent, timeMs, speed ->
                val pct = percent.toInt().coerceIn(0, 100)
                currentPercent = pct
                val speedText = if (speed > 0.05) String.format(Locale.US, "%.1fx", speed) else ""
                val etaMs = if (speed > 0.05 && timeMs > 0 && progressDurationMs > timeMs) {
                    ((progressDurationMs - timeMs) / speed).toLong()
                } else {
                    -1L
                }
                val etaText = if (etaMs > 0) MetadataHelper.formatDuration(etaMs) else ctx.getString(R.string.value_unknown)
                currentSpeedText = speedText
                currentEtaText = etaText
                AppState.setActiveProgress(pct, speedText, etaText)
                AppState.updateItem(item.id) {
                    it.copy(progress = percent / 100f, speedText = speedText, etaText = etaText)
                }
                updateNotification()
            },
            onLog = { line ->
                if (line.isNotBlank()) AppState.appendLog(LogLevel.INFO, line.trim())
            },
            isCancelled = { AppState.cancelRequested }
        )
    }

    private fun issueText(ctx: Context, issue: VerifyIssue): String = when (issue) {
        VerifyIssue.NoVideo -> ctx.getString(R.string.verify_no_video)
        VerifyIssue.NoAudio -> ctx.getString(R.string.verify_no_audio)
        VerifyIssue.EmptySize -> ctx.getString(R.string.verify_empty_size)
        is VerifyIssue.Duration -> ctx.getString(
            R.string.verify_duration,
            MetadataHelper.formatDuration(issue.sourceMs),
            MetadataHelper.formatDuration(issue.outputMs)
        )
        is VerifyIssue.Codec -> ctx.getString(R.string.verify_codec, issue.expected, issue.found)
        is VerifyIssue.PixFmt -> ctx.getString(R.string.verify_pixfmt, issue.expected, issue.found)
        is VerifyIssue.ColorRange -> ctx.getString(R.string.verify_range, issue.expected, issue.found)
        is VerifyIssue.SampleRate -> ctx.getString(R.string.verify_samplerate, issue.expected, issue.found)
        VerifyIssue.DateMissing -> ctx.getString(R.string.verify_date)
    }

    private fun failItem(logCtx: Context, item: QueueItem, message: String): ItemOutcome {
        AppState.updateItem(item.id) {
            it.copy(
                status = ItemStatus.ERROR,
                errorMessage = message,
                progress = 0f,
                speedText = "",
                etaText = ""
            )
        }
        AppState.appendLog(LogLevel.ERROR, logCtx.getString(R.string.log_error_item, item.displayName, message))
        return ItemOutcome(ItemStatus.ERROR)
    }

    private fun runAfterAction(ctx: Context, settings: ConversionSettings) {
        when (settings.afterAction) {
            ConversionSettings.AFTER_SOUND -> {
                try {
                    val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                    RingtoneManager.getRingtone(applicationContext, uri)?.play()
                } catch (_: Exception) {
                    // yoksay
                }
            }
            ConversionSettings.AFTER_OPEN_FOLDER -> {
                if (!StorageHelper.openOutputFolder(applicationContext)) {
                    AppState.showMessage(UiMessage(R.string.msg_open_folder_failed))
                }
            }
        }
    }

    private fun sourceExt(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return if (ext.isNotEmpty() && ext.length <= 5 && ext.all { it.isLetterOrDigit() }) ext else "bin"
    }
}
