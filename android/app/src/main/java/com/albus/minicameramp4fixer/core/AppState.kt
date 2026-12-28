package com.albus.minicameramp4fixer.core

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.albus.minicameramp4fixer.R
import com.albus.minicameramp4fixer.service.ConversionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class ItemStatus { PENDING, RUNNING, DONE, SKIPPED, ERROR, CANCELLED }
enum class LogLevel { INFO, WARN, ERROR }

/** Kuyruk sıralama ölçütleri. */
enum class QueueSort { ADDED, NAME_ASC, NAME_DESC, DATE_ASC, DATE_DESC, SIZE_DESC }

data class LogEntry(val id: Long, val timeMs: Long, val level: LogLevel, val message: String)
data class UiMessage(@StringRes val resId: Int, val args: List<Any> = emptyList())

data class QueueItem(
    val id: Long,
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long = 0L,
    val durationMs: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val videoCodec: String = "",
    val pixFmt: String = "",
    val colorRange: String = "",
    val colorSpace: String = "",
    val fps: Double = 0.0,
    val hasAudio: Boolean = false,
    val audioCodec: String = "",
    val channels: Int = 0,
    val sampleRate: Int = 0,
    val embeddedDateText: String? = null,
    val fileDate: LocalDateTime? = null,
    val tags: Map<String, String> = emptyMap(),
    val rotateOverride: Int? = null,
    val status: ItemStatus = ItemStatus.PENDING,
    val progress: Float = 0f,
    val speedText: String = "",
    val etaText: String = "",
    val outputName: String? = null,
    val outputUri: Uri? = null,
    val outputFilePath: String? = null,
    val outputSizeBytes: Long = 0L,
    val verified: Boolean = false,
    val verifyNote: String? = null,
    val sourceDeleted: Boolean = false,
    val errorMessage: String? = null,
    val thumbnail: ImageBitmap? = null,
    val probed: Boolean = false,
    val outputInfo: MediaInfo? = null,
    /** Son sonuç yalnızca hızlı teste ait; video henüz tam dönüştürülmedi. */
    val isTestResult: Boolean = false,
    /** Hızlı testten önce tam dönüştürülmüştü; test sonucu ne olursa olsun yeniden dönüştürülmez. */
    val convertedBefore: Boolean = false
) {
    val isFinished: Boolean
        get() = convertedBefore ||
            ((status == ItemStatus.DONE || status == ItemStatus.SKIPPED) && !isTestResult)

    val needsConversion: Boolean get() = !isFinished && status != ItemStatus.RUNNING

    val shortVideoCodec: String get() = MetadataHelper.shortCodecName(videoCodec)
    val shortAudioCodec: String get() = MetadataHelper.shortCodecName(audioCodec)
    fun outputRef(): OutputRef? {
        val uri = outputUri ?: return null
        return OutputRef(uri, outputFilePath, outputSizeBytes)
    }
}

data class ConversionSummary(
    val success: Int,
    val skipped: Int,
    val failed: Int,
    val cancelled: Int,
    val sourceBytes: Long,
    val outputBytes: Long,
    val elapsedMs: Long,
    val outputRefs: List<OutputRef>
)

/** Tek süreçli uygulama durumu: kuyruk, ayarlar, günlük, motor durumu. Tüm state yazımları [onMain] üzerinden yapılır. */
object AppState {
    const val TAB_QUEUE = 0
    const val TAB_SETTINGS = 1
    const val TAB_LOG = 2
    const val DEFAULT_TEST_SECONDS = 5

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.IO)
    /** Kurtarma kayıtları sırayla yazılır; eski bir görüntü yenisinin üstüne geçmesin. */
    private val persistScope = CoroutineScope(Dispatchers.IO.limitedParallelism(1))
    @Volatile private var appContext: Context? = null
    private val nextId = AtomicLong(1L)
    private var nextLogId = 1L

    val queue = mutableStateListOf<QueueItem>()
    val logs = mutableStateListOf<LogEntry>()

    var settingsState by mutableStateOf(ConversionSettings())
        private set
    var isRunning by mutableStateOf(false)
    var cancelRequested by mutableStateOf(false)
    var summary by mutableStateOf<ConversionSummary?>(null)
    var snackbar by mutableStateOf<UiMessage?>(null)
    var scanning by mutableStateOf(false)
    var engineAvailable by mutableStateOf(false)
    var engineVersion by mutableStateOf<String?>(null)
    var cacheBytes by mutableStateOf(0L)
    var activeIndex by mutableStateOf(0)
    var activeCount by mutableStateOf(0)
    var totalProgress by mutableStateOf(0f)

    // Canlı ilerleme (uygulama yeniden açıldığında UI bu singleton durumuna bağlanır)
    var activeFileName by mutableStateOf("")
    var activePercent by mutableStateOf(0)
    var activeSpeedText by mutableStateOf("")
    var activeEtaText by mutableStateOf("")

    /** Bildirimden gelindiyse açılacak sekme (Parça 2 UI tüketir). */
    var requestedTab by mutableStateOf<Int?>(null)

    var sortMode by mutableStateOf(QueueSort.ADDED)

    /** Hızlı test (5 sn) dönüştürme ayarları; ConversionService yalnızca bu öğeyi işler. */
    @Volatile var quickTestItemId: Long? = null
    @Volatile var quickTestSeconds: Int = DEFAULT_TEST_SECONDS

    private val logTimeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

    fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    fun context(): Context? = appContext

    /** Önceki oturumdan kalan, henüz geri yüklenmemiş videolar (uygulama açılışında bir kez okunur). */
    var recoverable by mutableStateOf<List<QueueRecovery.SavedEntry>>(emptyList())
        private set
    private var recoveryLoaded = false

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        settingsState = SettingsStore.load(ctx)
        if (!recoveryLoaded) {
            recoveryLoaded = true
            recoverable = (CameraImport.recoverInterrupted(ctx) + QueueRecovery.load(ctx)).distinctBy { it.uri }
        }
        val runner = FfmpegRunnerProvider.get(ctx)
        engineAvailable = runner.isAvailable()
        engineVersion = runner.version()
        if (!isRunning) StorageHelper.cleanupCache(ctx)
        cacheBytes = StorageHelper.cacheSizeBytes(ctx)
    }

    fun updateSettings(context: Context, transform: (ConversionSettings) -> ConversionSettings) {
        val current = settingsState
        val raw = transform(current)
        // Eski UI "skipExisting" anahtarını değiştirdiyse conflictPolicy'ye yansıt (geriye dönük uyum).
        val migrated = if (raw.skipExisting != current.skipExisting && raw.conflictPolicy == current.conflictPolicy) {
            raw.copy(
                conflictPolicy = if (raw.skipExisting) ConversionSettings.CONFLICT_SKIP
                else ConversionSettings.CONFLICT_RENAME
            )
        } else {
            raw
        }
        val cpuOnly = MediaEngine.isCpuOnly(migrated.mode)
        val policy = ConversionSettings.normalizeConflictPolicy(migrated.conflictPolicy)
        val updated = migrated.copy(
            useGpu = migrated.gpuUserPref && !cpuOnly,
            defaultRotate = SettingsStore.normalizeRotate(migrated.defaultRotate),
            dateSource = ConversionSettings.normalizeDateSource(migrated.dateSource),
            conflictPolicy = policy,
            skipExisting = policy == ConversionSettings.CONFLICT_SKIP,
            dateOffsetHours = ConversionSettings.normalizeOffsetHours(migrated.dateOffsetHours)
        )
        settingsState = updated
        SettingsStore.save(context, updated)
    }

    /** Özel çıktı klasörünü seçer (kalıcı okuma+yazma izni alınır) ve ayarlara işler. */
    fun setOutputTree(context: Context, uri: Uri) {
        val ctx = context.applicationContext
        val label = SettingsStore.saveOutputTree(ctx, uri)
        updateSettings(ctx) { it.copy(outputTreeUri = uri.toString(), outputTreeLabel = label) }
        showMessage(UiMessage(R.string.msg_output_folder_selected, listOf(label ?: uri.toString())))
    }

    /** Özel çıktı klasörünü kaldırır; varsayılan Movies/MiniKameraMP4 kullanılır. */
    fun clearOutputTree(context: Context) {
        val ctx = context.applicationContext
        SettingsStore.clearOutputTree(ctx)
        updateSettings(ctx) { it.copy(outputTreeUri = null, outputTreeLabel = null) }
        showMessage(UiMessage(R.string.msg_output_folder_cleared))
    }

    /** Özel çıktı klasörü seçiliyse izni hâlâ geçerli mi? (seçili değilse true) */
    fun hasValidOutputTree(context: Context): Boolean {
        val uri = settingsState.outputTreeUri ?: return true
        return StorageHelper.hasValidOutputTreePermission(context, uri)
    }

    fun resetSettings(context: Context) {
        val defaults = ConversionSettings()
        settingsState = defaults
        SettingsStore.save(context, defaults)
    }

    fun refreshCacheSize(context: Context) {
        scope.launch {
            val size = StorageHelper.cacheSizeBytes(context)
            onMain { cacheBytes = size }
        }
    }

    fun clearCache(context: Context) {
        if (isRunning) return
        scope.launch {
            StorageHelper.cleanupCache(context)
            val size = StorageHelper.cacheSizeBytes(context)
            onMain { cacheBytes = size }
        }
    }

    fun showMessage(message: UiMessage) {
        onMain { snackbar = message }
    }

    fun consumeMessage() {
        snackbar = null
    }

    fun appendLog(level: LogLevel, message: String) {
        onMain {
            logs += LogEntry(nextLogId++, System.currentTimeMillis(), level, message)
            if (logs.size > 800) logs.removeAt(0)
        }
    }

    fun clearLogs() {
        logs.clear()
    }

    fun logsAsText(): String = logs.joinToString("\n") { entry ->
        "${entry.timeText()} [${entry.level.name}] ${entry.message}"
    }

    private fun LogEntry.timeText(): String =
        java.time.Instant.ofEpochMilli(timeMs).atZone(ZoneId.systemDefault())
            .toLocalTime().format(logTimeFormatter)

    fun updateItem(id: Long, transform: (QueueItem) -> QueueItem) {
        onMain {
            val index = queue.indexOfFirst { it.id == id }
            if (index >= 0) queue[index] = transform(queue[index])
        }
    }

    /** Geçerli ayarlara göre (tarih kaynağı + saat dilimi + elle tarih + kaydırma) önizleme tarihi. */
    fun resolvedDateFor(item: QueueItem, settings: ConversionSettings = settingsState): ResolvedDate? {
        val zone = ConversionSettings.zoneIdFor(settings.timezone)
        val embedded = MetadataHelper.parseEmbeddedDate(item.embeddedDateText, zone)
        return MetadataHelper.resolveDateForSettings(settings, embedded, item.fileDate, zone)
    }

    fun effectiveRotateFor(item: QueueItem, settings: ConversionSettings = settingsState): Int =
        SettingsStore.normalizeRotate(item.rotateOverride ?: settings.defaultRotate)

    fun hasWork(): Boolean = queue.any { it.needsConversion }

    fun addFromUris(context: Context, uris: List<Uri>) {
        if (uris.isEmpty() || isRunning) return
        val ctx = context.applicationContext
        val includeExtra = settingsState.includeExtraExts
        scope.launch {
            val found = StorageHelper.resolvePickedVideos(ctx, uris, includeExtra)
            if (found.isEmpty()) {
                showMessage(UiMessage(R.string.msg_no_videos_selected))
            } else {
                // Kuyruk kurtarma için kalıcı okuma izni almayı dene (seçici izin verdiyse)
                found.forEach { f -> StorageHelper.takePersistableRead(ctx, f.uri) }
                addFound(ctx, found)
            }
        }
    }

    fun addFromTree(context: Context, treeUri: Uri) {
        if (isRunning) return
        val ctx = context.applicationContext
        // Kaynak klasör seçimi kalıcı READ izniyle saklanır
        val label = SettingsStore.saveSourceTree(ctx, treeUri)
        updateSettings(ctx) { it.copy(lastSourceTreeUri = treeUri.toString(), lastSourceTreeLabel = label) }
        val settings = settingsState
        onMain { scanning = true }
        scope.launch {
            val found = StorageHelper.scanTree(ctx, treeUri, settings.includeExtraExts, settings.scanSubfolders)
            if (found.isEmpty()) {
                showMessage(UiMessage(R.string.msg_no_videos_in_folder, listOf(StorageHelper.extensionsLabel(settings.includeExtraExts))))
            } else {
                addFound(ctx, found)
            }
            onMain { scanning = false }
        }
    }

    /** Kameradan kopyalanan videoları kuyruğa ekler. */
    fun addImported(context: Context, videos: List<FoundVideo>) = addFound(context.applicationContext, videos)

    private fun addFound(context: Context, found: List<FoundVideo>) = onMain {
        // Kuyrukta bekleyen video ikinci kez eklenmez; bitmiş olan yeniden eklenebilir.
        val known = queue.filterNot { it.isFinished }.map { StorageHelper.sourceKey(it.uri) }.toMutableSet()
        val items = found.filter { known.add(StorageHelper.sourceKey(it.uri)) }.map { f ->
            QueueItem(
                id = nextId.getAndIncrement(),
                uri = f.uri,
                displayName = f.displayName,
                sizeBytes = f.sizeBytes,
                lastModifiedMs = f.lastModifiedMs,
                fileDate = StorageHelper.localDateTimeFromMillis(f.lastModifiedMs)
            )
        }
        if (items.isEmpty()) {
            showMessage(UiMessage(R.string.msg_already_queued))
            return@onMain
        }
        queue.addAll(items)
        recoverable = recoverable.filter { StorageHelper.sourceKey(it.uri) !in known }
        persistQueue(context)
        showMessage(UiMessage(R.string.msg_added_count, listOf(items.size)))
        items.forEach { item -> scope.launch { probeItem(context, item) } }
    }

    /** Bekleyen kuyruğu (kalıcı izinli URI'ler) kurtarma için SharedPreferences'a yazar. */
    fun persistQueue(context: Context) {
        val ctx = context.applicationContext
        // Kuyruk değişiklikleri de onMain ile sıraya girer; görüntü onlardan sonra alınır.
        onMain {
            val snapshot = queue.toList()
            persistScope.launch { QueueRecovery.save(ctx, snapshot) }
        }
    }

    private fun probeItem(context: Context, item: QueueItem) {
        val info = DeviceMediaProbe.probe(context, item.uri, null, item.displayName)
        val embeddedText = MetadataHelper.findEmbeddedDateText(info.formatTags)
        val thumb = loadThumbnail(context, item.uri)
        updateItem(item.id) { current ->
            current.copy(
                durationMs = if (info.durationMs > 0) info.durationMs else current.durationMs,
                width = info.width,
                height = info.height,
                videoCodec = info.videoCodec,
                pixFmt = info.pixFmt,
                colorRange = info.colorRange,
                colorSpace = info.colorSpace,
                fps = info.fps,
                hasAudio = info.hasAudio,
                audioCodec = info.audioCodec,
                channels = info.channels,
                sampleRate = info.sampleRate,
                sizeBytes = if (current.sizeBytes > 0) current.sizeBytes else info.sizeBytes,
                embeddedDateText = embeddedText,
                tags = info.formatTags,
                thumbnail = thumb ?: current.thumbnail,
                probed = true
            )
        }
    }

    private fun loadThumbnail(context: Context, uri: Uri): ImageBitmap? {
        val key = uri.toString()
        ThumbnailCache.get(key)?.let { return it.asImageBitmap() }
        val retriever = MediaMetadataRetriever()
        val bitmap: Bitmap? = try {
            retriever.setDataSource(context, uri)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 270)
                    ?: retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } else {
                retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
        } catch (_: Throwable) {
            null
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
                // yoksay
            }
        }
        if (bitmap != null) ThumbnailCache.put(key, bitmap)
        return bitmap?.asImageBitmap()
    }

    fun removeItem(id: Long) {
        if (isRunning) return
        onMain { queue.removeAll { it.id == id } }
        appContext?.let { persistQueue(it) }
    }

    fun clearQueue() {
        if (isRunning) return
        onMain {
            queue.clear()
            recoverable = emptyList()
        }
        appContext?.let { persistQueue(it) }
    }

    fun setRotateOverride(id: Long, rotate: Int?) {
        if (isRunning) return
        updateItem(id) { it.copy(rotateOverride = rotate?.let { r -> SettingsStore.normalizeRotate(r) }) }
        appContext?.let { persistQueue(it) }
    }

    // ------------------------------------------------------------------
    // Kuyruk sıralama
    // ------------------------------------------------------------------

    fun sortedItems(items: List<QueueItem> = queue.toList(), sort: QueueSort = sortMode): List<QueueItem> =
        when (sort) {
            QueueSort.ADDED -> items.sortedBy { it.id }
            QueueSort.NAME_ASC -> items.sortedWith(Comparator<QueueItem> { a, b ->
                a.displayName.compareTo(b.displayName, ignoreCase = true)
            })
            QueueSort.NAME_DESC -> items.sortedWith(Comparator<QueueItem> { a, b ->
                b.displayName.compareTo(a.displayName, ignoreCase = true)
            })
            QueueSort.DATE_ASC -> items.sortedBy { if (it.lastModifiedMs > 0L) it.lastModifiedMs else Long.MAX_VALUE }
            QueueSort.DATE_DESC -> items.sortedByDescending { if (it.lastModifiedMs > 0L) it.lastModifiedMs else Long.MIN_VALUE }
            QueueSort.SIZE_DESC -> items.sortedByDescending { it.sizeBytes }
        }

    /** Kuyruğu verilen ölçüte göre yeniden sıralar (çalışırken sadece tercih saklanır). */
    fun applySort(sort: QueueSort) {
        sortMode = sort
        if (isRunning) return
        val ordered = sortedItems(queue.toList(), sort)
        onMain {
            queue.clear()
            queue.addAll(ordered)
        }
        appContext?.let { persistQueue(it) }
    }

    // ------------------------------------------------------------------
    // Hatalıları tekrar dene + hata raporu
    // ------------------------------------------------------------------

    fun failedCount(): Int = queue.count { it.status == ItemStatus.ERROR }

    /** Hatalı öğeleri yeniden bekleyen duruma alır; kaç öğenin döndüğünü verir (main thread). */
    fun retryFailed(): Int {
        if (isRunning) return 0
        var count = 0
        for (i in queue.indices) {
            if (queue[i].status == ItemStatus.ERROR) {
                queue[i] = queue[i].copy(
                    status = ItemStatus.PENDING,
                    progress = 0f,
                    speedText = "",
                    etaText = "",
                    errorMessage = null,
                    verifyNote = null,
                    verified = false,
                    sourceDeleted = false,
                    convertedBefore = false
                )
                count++
            }
        }
        return count
    }

    /** Hatalı öğelerin hata detaylarını tek metin olarak üretir (boşsa ""). */
    fun formatErrorReport(context: Context): String {
        val failed = queue.filter { it.status == ItemStatus.ERROR }
        if (failed.isEmpty()) return ""
        val lines = mutableListOf<String>()
        lines += context.getString(R.string.report_title, failed.size)
        failed.forEachIndexed { index, item ->
            val reason = item.errorMessage ?: context.getString(R.string.value_unknown)
            lines += context.getString(R.string.report_line_format, index + 1, item.displayName, reason)
            item.verifyNote?.takeIf { it.isNotBlank() }?.let { note ->
                lines += context.getString(R.string.report_note_format, note)
            }
        }
        return lines.joinToString("\n")
    }

    // ------------------------------------------------------------------
    // Kuyruk kurtarma (kalıcı izinli bekleyen URI'ler)
    // ------------------------------------------------------------------

    /** Kayıtlı bekleyen kuyruğu geri yükler; eklenen öğe sayısını döner. */
    fun restoreRecoveredQueue(context: Context): Int {
        if (isRunning) return 0
        val ctx = context.applicationContext
        val entries = recoverable
        if (entries.isEmpty()) return 0
        recoverable = emptyList()
        val items = entries.map { e ->
            QueueItem(
                id = nextId.getAndIncrement(),
                uri = e.uri,
                displayName = e.displayName,
                sizeBytes = e.sizeBytes,
                lastModifiedMs = e.lastModifiedMs,
                fileDate = StorageHelper.localDateTimeFromMillis(e.lastModifiedMs),
                rotateOverride = e.rotateOverride?.let { SettingsStore.normalizeRotate(it) }
            )
        }
        onMain { queue.addAll(items) }
        items.forEach { item ->
            scope.launch {
                if (item.lastModifiedMs <= 0L) restoreFileDate(ctx, item)
                probeItem(ctx, item)
            }
        }
        persistQueue(ctx)
        return items.size
    }

    /** Eski sürümün kayıtlarında dosya tarihi yoktu; kaynaktan yeniden okunur. */
    private fun restoreFileDate(context: Context, item: QueueItem) {
        val modified = StorageHelper.queryLastModified(context, item.uri)
        if (modified <= 0L) return
        updateItem(item.id) {
            it.copy(lastModifiedMs = modified, fileDate = StorageHelper.localDateTimeFromMillis(modified))
        }
    }

    // ------------------------------------------------------------------
    // Canlı ilerleme + sekme isteği (bildirimden Kuyruk sekmesine)
    // ------------------------------------------------------------------

    fun setActiveFile(name: String) {
        onMain {
            activeFileName = name
            if (name.isBlank()) {
                activePercent = 0
                activeSpeedText = ""
                activeEtaText = ""
            }
        }
    }

    fun setActiveProgress(percent: Int, speedText: String, etaText: String) {
        onMain {
            activePercent = percent.coerceIn(0, 100)
            activeSpeedText = speedText
            activeEtaText = etaText
        }
    }

    fun requestTab(tab: Int) {
        onMain { requestedTab = tab }
    }

    fun consumeRequestedTab(): Int? {
        val tab = requestedTab
        requestedTab = null
        return tab
    }

    /**
     * Dönüştürmeyi başlatır. Motor yoksa false döner (arayüz açıklayıcı diyalog gösterir).
     * Boş alan kontrolü burada yapılır, uyarı günlüğe ve snackbar'a düşer.
     */
    fun startConversion(context: Context): Boolean {
        if (isRunning || CameraImport.isBusy) return false
        val ctx = context.applicationContext
        val runner = FfmpegRunnerProvider.get(ctx)
        engineAvailable = runner.isAvailable()
        if (!engineAvailable) return false
        val indices = queue.indices.filter { queue[it].needsConversion }
        if (indices.isEmpty()) return false
        indices.forEach { i ->
            val item = queue[i]
            queue[i] = item.copy(
                status = ItemStatus.PENDING, progress = 0f, speedText = "", etaText = "",
                errorMessage = null, verifyNote = null, verified = false, sourceDeleted = false,
                isTestResult = false
            )
        }
        quickTestItemId = null
        quickTestSeconds = DEFAULT_TEST_SECONDS
        summary = null
        cancelRequested = false
        totalProgress = 0f
        activeIndex = 0
        activeCount = indices.size
        isRunning = true

        val pendingBytes = queue.filter { it.status == ItemStatus.PENDING }.sumOf { it.sizeBytes }
        // Kayıpsız çıktı kaynağın yaklaşık 6 katıdır
        val outputFactor = if (settingsState.mode == ConversionSettings.MODE_LOSSLESS) 6L else 1L
        val space = StorageHelper.checkFreeSpace(ctx, pendingBytes, settingsState.outputTreeUri, outputFactor)
        if (!space.ok) {
            if (space.fat32Risk) {
                appendLog(LogLevel.WARN, ctx.getString(R.string.msg_fat32_warning))
                showMessage(UiMessage(R.string.msg_fat32_warning))
            }
            if (space.cacheAvailableBytes < space.cacheNeededBytes) {
                val needed = android.text.format.Formatter.formatShortFileSize(ctx, space.cacheNeededBytes)
                val available = android.text.format.Formatter.formatShortFileSize(ctx, space.cacheAvailableBytes)
                appendLog(LogLevel.WARN, ctx.getString(R.string.msg_low_space, needed, available))
                showMessage(UiMessage(R.string.msg_low_space, listOf(needed, available)))
            } else if (space.outputAvailableBytes >= 0L && space.outputAvailableBytes < space.outputNeededBytes) {
                val needed = android.text.format.Formatter.formatShortFileSize(ctx, space.outputNeededBytes)
                val available = android.text.format.Formatter.formatShortFileSize(ctx, space.outputAvailableBytes)
                appendLog(LogLevel.WARN, ctx.getString(R.string.msg_output_space_low, needed, available))
                showMessage(UiMessage(R.string.msg_output_space_low, listOf(needed, available)))
            }
        }

        val intent = Intent(ctx, ConversionService::class.java).apply { action = ConversionService.ACTION_START }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(intent)
            else ctx.startService(intent)
            true
        } catch (_: Exception) {
            onMain { isRunning = false }
            false
        }
    }

    /**
     * Tek video için hızlı test dönüştürmesi başlatır (yalnızca ilk [seconds] saniye, -t N).
     * Çıktı adı <ad>_test.mp4 olur. FFmpeg motoru yoksa (Stub mod) net bir mesaj döner ve false verir.
     */
    fun startQuickTest(context: Context, itemId: Long, seconds: Int = DEFAULT_TEST_SECONDS): Boolean {
        if (isRunning) return false
        val ctx = context.applicationContext
        val runner = FfmpegRunnerProvider.get(ctx)
        engineAvailable = runner.isAvailable()
        engineVersion = runner.version()
        if (!engineAvailable) {
            appendLog(LogLevel.WARN, ctx.getString(R.string.msg_test_engine_missing))
            showMessage(UiMessage(R.string.msg_test_engine_missing))
            return false
        }
        val idx = queue.indexOfFirst { it.id == itemId }
        if (idx < 0) return false
        queue[idx] = queue[idx].copy(
            status = ItemStatus.PENDING,
            progress = 0f,
            speedText = "",
            etaText = "",
            errorMessage = null,
            verifyNote = null,
            verified = false,
            sourceDeleted = false,
            isTestResult = true,
            convertedBefore = queue[idx].isFinished
        )
        quickTestItemId = itemId
        quickTestSeconds = seconds.coerceIn(1, 60)
        summary = null
        cancelRequested = false
        totalProgress = 0f
        activeIndex = 0
        activeCount = 1
        isRunning = true
        val intent = Intent(ctx, ConversionService::class.java).apply { action = ConversionService.ACTION_START }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(intent)
            else ctx.startService(intent)
            showMessage(UiMessage(R.string.msg_quick_test_started, listOf(quickTestSeconds)))
            true
        } catch (_: Exception) {
            onMain { isRunning = false }
            quickTestItemId = null
            false
        }
    }

    fun cancelConversion(context: Context) {
        cancelRequested = true
        FfmpegRunnerProvider.get(context.applicationContext).cancel()
        try {
            val intent = Intent(context.applicationContext, ConversionService::class.java).apply {
                action = ConversionService.ACTION_CANCEL
            }
            context.applicationContext.startService(intent)
        } catch (_: Exception) {
            // servis zaten durmuş olabilir
        }
    }
}
