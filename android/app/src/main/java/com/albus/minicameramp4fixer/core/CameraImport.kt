package com.albus.minicameramp4fixer.core

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.albus.minicameramp4fixer.R
import com.albus.minicameramp4fixer.service.ImportService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale

/** Takılı harici depolama birimi (USB kamera, kart okuyucu, SD kart). */
data class CameraVolume(val id: String, val label: String, val readOnly: Boolean)

data class CameraFile(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val isPhoto: Boolean
)

data class CameraFolder(val treeUri: Uri, val label: String, val volumeId: String, val files: List<CameraFile>)

enum class ImportStep { VOLUMES, ACCESS, SCANNING, CONFIRM, OPTIONS, COPYING, VERIFYING, DELETING, DONE }

enum class ImportError { DISCONNECTED, NO_SPACE, UNREADABLE }

data class ImportResult(
    val copied: Int = 0,
    val alreadyThere: Int = 0,
    val failed: Int = 0,
    val deleted: Int = 0,
    val deleteRequested: Boolean = false,
    val cancelled: Boolean = false,
    val error: ImportError? = null,
    val bytes: Long = 0L,
    val volumeId: String = ""
)

data class ImportOptions(
    val deleteAfter: Boolean = false,
    /** Kopyalanan videolar (fotoğraflar değil) dönüşüm kuyruğuna girsin. */
    val queueVideos: Boolean = true,
    val convertAfter: Boolean = false,
    val ejectAfter: Boolean = false,
    /** Telefonda seçilen hedef klasör; null ise Movies ve Pictures altındaki [CameraImport.SUBDIR]. */
    val destTree: Uri? = null
)

/**
 * Kameradan telefona aktarım.
 *
 * Sıra değişmez: hepsini kopyala → hepsini geri okuyup SHA-256 ile karşılaştır → (istenirse) kameradan sil.
 * Tek bir dosya bile kopyalanamaz ya da doğrulanamazsa kameradan hiçbir şey silinmez.
 */
object CameraImport {
    const val SUBDIR = "MiniKameraOrijinal"
    private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
    /** Ayarlar uygulamasındaki tek birim sayfası (AOSP); yoksa genel depolama sayfası açılır. */
    private const val ACTION_VOLUME_PAGE = "android.provider.action.DOCUMENT_ROOT_SETTINGS"
    private const val KEY_TREE_PREFIX = "cameraTree_"
    private const val KEY_QUEUE = "cameraQueueVideos"
    private const val KEY_CONVERT = "cameraConvertAfter"
    private const val KEY_DEST = "cameraDestTree"
    private const val KEY_JOURNAL = "cameraImportJournal"
    private const val KEY_EJECT = "cameraEjectAfter"
    private const val BUFFER_BYTES = 1024 * 1024
    private const val SAMPLE_BYTES = 256 * 1024
    private const val SPACE_MARGIN_BYTES = 200L * 1024L * 1024L
    private val PHOTO_EXTENSIONS = setOf("jpg", "jpeg", "png")

    private val scope = CoroutineScope(Dispatchers.IO)

    var step by mutableStateOf(ImportStep.VOLUMES)
        private set
    var volumes by mutableStateOf<List<CameraVolume>>(emptyList())
        private set
    var selectedVolume by mutableStateOf<CameraVolume?>(null)
        private set
    var folder by mutableStateOf<CameraFolder?>(null)
        private set
    var options by mutableStateOf(ImportOptions())
        private set
    var result by mutableStateOf<ImportResult?>(null)
        private set
    var message by mutableStateOf<Int?>(null)
        private set
    var progress by mutableStateOf(0f)
        private set
    var progressFile by mutableStateOf("")
        private set
    var progressIndex by mutableStateOf(0)
        private set
    var progressCount by mutableStateOf(0)
        private set
    var speedBytes by mutableStateOf(0L)
        private set
    var etaSeconds by mutableStateOf(0L)
        private set
    /** Daha önce aktarım yapılmış kamera şu an takılı mı? (kuyruk ekranındaki şerit) */
    var knownCamera by mutableStateOf<CameraVolume?>(null)
        private set
    /** İş bitince çıkarma ekranı bir kez açılsın. */
    var ejectRequested by mutableStateOf(false)
        private set

    @Volatile var cancelRequested = false
        private set
    @Volatile var progressListener: (() -> Unit)? = null

    val isBusy: Boolean
        get() = step == ImportStep.COPYING || step == ImportStep.VERIFYING || step == ImportStep.DELETING

    private class CancelledException : IOException()

    private fun prefs(context: Context) =
        context.getSharedPreferences(LocaleHelper.PREFS_NAME, Context.MODE_PRIVATE)

    // ------------------------------------------------------------------
    // Birim ve klasör seçimi
    // ------------------------------------------------------------------

    fun listVolumes(context: Context): List<CameraVolume> = try {
        context.getSystemService(StorageManager::class.java).storageVolumes
            .filter { it.isRemovable && !it.uuid.isNullOrBlank() }
            .filter {
                it.state == Environment.MEDIA_MOUNTED || it.state == Environment.MEDIA_MOUNTED_READ_ONLY
            }
            .map {
                CameraVolume(
                    it.uuid!!, it.getDescription(context) ?: it.uuid!!,
                    it.state == Environment.MEDIA_MOUNTED_READ_ONLY
                )
            }
    } catch (_: Exception) {
        emptyList()
    }

    /** Takılı birimleri tazeler; ekran açıkken düzenli çağrılır. */
    fun refresh(context: Context) {
        val ctx = context.applicationContext
        scope.launch {
            val now = listVolumes(ctx)
            val known = now.firstOrNull { prefs(ctx).contains(KEY_TREE_PREFIX + it.id) }
            AppState.onMain {
                if (volumes != now) volumes = now
                if (knownCamera != known) knownCamera = known
                val volumeId = selectedVolume?.id ?: folder?.volumeId
                val gone = !volumeId.isNullOrEmpty() && isSystemVolume(folder) && now.none { it.id.equals(volumeId, true) }
                if (gone && step in setOf(ImportStep.ACCESS, ImportStep.CONFIRM, ImportStep.OPTIONS)) {
                    reset()
                    message = R.string.import_err_disconnected
                }
            }
        }
    }

    private fun isSystemVolume(folder: CameraFolder?): Boolean =
        folder == null || folder.treeUri.authority == EXTERNAL_STORAGE_AUTHORITY

    fun isConnected(volumeId: String): Boolean = volumes.any { it.id.equals(volumeId, true) }

    fun reset() {
        if (isBusy) return
        step = ImportStep.VOLUMES
        selectedVolume = null
        folder = null
        result = null
        message = null
        ejectRequested = false
    }

    /** Birim seçildi: daha önce izin verildiyse klasör doğrudan bulunur, yoksa erişim adımı gösterilir. */
    fun selectVolume(context: Context, volume: CameraVolume) {
        val ctx = context.applicationContext
        message = null
        selectedVolume = volume
        val saved = prefs(ctx).getString(KEY_TREE_PREFIX + volume.id, null)?.let(Uri::parse)
        val allowed = saved != null && ctx.contentResolver.persistedUriPermissions
            .any { it.uri == saved && it.isReadPermission }
        if (allowed) scan(ctx, saved!!) else step = ImportStep.ACCESS
    }

    /** Sistem klasör seçicisinin doğrudan DCIM'de açılması için başlangıç adresi. */
    fun initialFolderUri(): Uri? = selectedVolume?.let {
        DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, "${it.id}:DCIM")
    }

    fun onFolderPicked(context: Context, treeUri: Uri) {
        val ctx = context.applicationContext
        // Telefonun kendi klasörü kaynak olamaz: "kameradan sil" telefondaki videoları silerdi.
        if (treeUri.authority == EXTERNAL_STORAGE_AUTHORITY && StorageHelper.isPrimaryTree(treeUri)) {
            message = R.string.import_err_phone_folder
            return
        }
        StorageHelper.takePersistableReadWrite(ctx, treeUri)
        val volumeId = StorageHelper.treeVolumeId(treeUri)
        if (volumeId.isNotEmpty()) {
            prefs(ctx).edit().putString(KEY_TREE_PREFIX + volumeId, treeUri.toString()).apply()
        }
        scan(ctx, treeUri)
    }

    private fun scan(ctx: Context, treeUri: Uri) {
        step = ImportStep.SCANNING
        message = null
        scope.launch {
            val found = try {
                scanFolder(ctx, treeUri)
            } catch (_: Exception) {
                null
            }
            AppState.onMain {
                if (found == null) {
                    step = ImportStep.ACCESS
                    message = R.string.import_err_unreadable
                } else {
                    folder = found
                    step = ImportStep.CONFIRM
                }
            }
        }
    }

    private fun scanFolder(ctx: Context, treeUri: Uri): CameraFolder {
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        // Birimin kökü seçildiyse çekimler DCIM altındadır.
        val dcim = listChildren(ctx, treeUri, rootId)
            .firstOrNull { it.isFolder && it.name.equals("DCIM", ignoreCase = true) }
        val videoExtensions = StorageHelper.allowedExtensions(true).toSet()
        val files = mutableListOf<CameraFile>()
        val pending = ArrayDeque(listOf(dcim?.id ?: rootId))
        while (pending.isNotEmpty()) {
            for (child in listChildren(ctx, treeUri, pending.removeFirst())) {
                val ext = child.name.substringAfterLast('.', "").lowercase(Locale.US)
                val isPhoto = ext in PHOTO_EXTENSIONS
                when {
                    child.name.startsWith(".") -> Unit
                    child.isFolder -> pending.add(child.id)
                    isPhoto || ext in videoExtensions -> files += CameraFile(
                        DocumentsContract.buildDocumentUriUsingTree(treeUri, child.id),
                        child.name, child.size, child.modified, isPhoto
                    )
                }
            }
        }
        val label = (StorageHelper.treeDisplayLabel(ctx, treeUri) ?: treeUri.lastPathSegment.orEmpty()) +
            if (dcim != null) "/${dcim.name}" else ""
        return CameraFolder(
            treeUri, label, StorageHelper.treeVolumeId(treeUri), files.sortedBy { it.name.lowercase(Locale.US) }
        )
    }

    private class Child(val id: String, val name: String, val isFolder: Boolean, val size: Long, val modified: Long)

    /** Okunamayan klasör hata verir; sessizce atlansa eksik kopya "tamam" sanılırdı. */
    private fun listChildren(ctx: Context, treeUri: Uri, parentId: String): List<Child> {
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val out = mutableListOf<Child>()
        val cursor = ctx.contentResolver.query(
            DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId), columns, null, null, null
        ) ?: throw IOException("Folder query failed")
        cursor.use {
            while (it.moveToNext()) {
                out += Child(
                    it.getString(0) ?: continue, it.getString(1) ?: continue,
                    it.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR, it.getLong(3), it.getLong(4)
                )
            }
        }
        return out
    }

    fun confirmFolder(context: Context) {
        val p = prefs(context)
        options = ImportOptions(
            // Silme tercihi bilerek hatırlanmaz: her aktarımda kapalı başlar.
            deleteAfter = false,
            queueVideos = p.getBoolean(KEY_QUEUE, true),
            convertAfter = p.getBoolean(KEY_CONVERT, false),
            ejectAfter = p.getBoolean(KEY_EJECT, false),
            destTree = p.getString(KEY_DEST, null)
                ?.takeIf { StorageHelper.validateOutputTree(context, it) == null }?.let(Uri::parse)
                ?.takeUnless { isOnCamera(it) }
        )
        step = ImportStep.OPTIONS
    }

    fun updateOptions(context: Context, value: ImportOptions) {
        options = value
        prefs(context).edit().putBoolean(KEY_QUEUE, value.queueVideos).putBoolean(KEY_CONVERT, value.convertAfter)
            .putBoolean(KEY_EJECT, value.ejectAfter).putString(KEY_DEST, value.destTree?.toString()).apply()
    }

    private fun isOnCamera(tree: Uri): Boolean {
        val source = folder?.treeUri ?: return false
        return tree.authority == source.authority &&
            StorageHelper.treeVolumeId(tree).equals(StorageHelper.treeVolumeId(source), ignoreCase = true)
    }

    /** Telefondaki hedef klasör; kameranın kendisi hedef olamaz (silme kopyaları da götürürdü). */
    fun setDestination(context: Context, tree: Uri?) {
        message = null
        if (tree != null) {
            if (isOnCamera(tree)) {
                message = R.string.import_err_dest_camera
                return
            }
            StorageHelper.takePersistableReadWrite(context, tree)
            if (StorageHelper.validateOutputTree(context, tree.toString()) != null) {
                message = R.string.msg_output_folder_permission_denied
                return
            }
        }
        updateOptions(context, options.copy(destTree = tree))
    }

    fun destinationLabel(context: Context): String =
        options.destTree?.let { StorageHelper.treeDisplayLabel(context, it) }
            ?: if (folder?.files.orEmpty().any { it.isPhoto }) "Movies + Pictures/$SUBDIR" else "Movies/$SUBDIR"

    fun filesToCopy(): List<CameraFile> = folder?.files.orEmpty()

    fun canDelete(context: Context): Boolean {
        val source = folder ?: return false
        if (volumes.any { it.id.equals(source.volumeId, true) && it.readOnly }) return false
        return context.contentResolver.persistedUriPermissions.any { it.uri == source.treeUri && it.isWritePermission }
    }

    // ------------------------------------------------------------------
    // Aktarım (ImportService içinde çalışır)
    // ------------------------------------------------------------------

    fun start(context: Context) {
        if (isBusy || AppState.isRunning || filesToCopy().isEmpty()) return
        cancelRequested = false
        message = null
        result = null
        resetProgress(ImportStep.COPYING, filesToCopy().size)
        ContextCompat.startForegroundService(context, Intent(context, ImportService::class.java))
    }

    fun cancel() {
        cancelRequested = true
    }

    /** [hash]: kaynağın özeti; null ise karşılaştırılmayacak (yalnız kopyalama istenmiş, dosya zaten var). */
    private class Job(val source: CameraFile, val dest: Uri, val hash: String?, val existed: Boolean = false)

    /** Servisin iş parçacığında baştan sona çalışır; her durumda [ImportStep.DONE] ile biter. */
    fun run(ctx: Context) {
        val source = folder
        val chosen = options
        val files = filesToCopy()
        var outcome = ImportResult(deleteRequested = chosen.deleteAfter, volumeId = source?.volumeId.orEmpty())
        val copiedFiles = mutableListOf<FoundVideo>()
        val unchecked = mutableListOf<Job>()
        try {
            if (source == null) throw IOException("No folder")
            val dest = chosen.destTree
            val existing = existingCopies(ctx, dest)
            val total = files.sumOf { it.sizeBytes }
            // Zaten telefonda olanlar yer istemez.
            val needed = files.filter { f -> existing.none { it.size == f.sizeBytes } }.sumOf { it.sizeBytes }
            if (freeBytes(dest) < needed + SPACE_MARGIN_BYTES) {
                outcome = outcome.copy(error = ImportError.NO_SPACE)
                return
            }

            // 1) Kopyala
            val meter = Meter(ImportStep.COPYING, files.size, total)
            val jobs = mutableListOf<Job>()
            for ((index, file) in files.withIndex()) {
                meter.file(index, file.name)
                try {
                    var same = existing.firstOrNull { it.size == file.sizeBytes && sameSamples(ctx, file, it.uri) }
                    var sameHash: String? = null
                    if (same != null && chosen.deleteAfter) {
                        // Kameradan silinecekse eski kopya baştan sona aynı olmalı; değilse yeniden kopyalanır.
                        sameHash = hashOf(ctx, file.uri) { meter.add(0) }
                        if (sameHash == null || hashOf(ctx, same.uri) { meter.add(0) } != sameHash) same = null
                    }
                    if (same != null) {
                        jobs += Job(file, same.uri, sameHash, existed = true)
                        outcome = outcome.copy(alreadyThere = outcome.alreadyThere + 1)
                        meter.add(file.sizeBytes)
                    } else {
                        val (copy, hash) = if (dest != null) copyToTree(ctx, dest, file, meter) else copyFile(ctx, file, meter)
                        jobs += Job(file, copy, hash)
                        if (chosen.queueVideos && !file.isPhoto) finishedCopies.put(
                            JSONObject().put("uri", copy.toString()).put("name", file.name)
                                .put("size", file.sizeBytes).put("modified", file.lastModifiedMs)
                        )
                        writeJournal(ctx, null)
                        unchecked += jobs.last()
                    }
                } catch (e: CancelledException) {
                    throw e
                } catch (e: Exception) {
                    if (!stillConnected(ctx, source)) throw e
                    log(ctx, LogLevel.ERROR, R.string.import_log_failed, file.name, e.message.orEmpty())
                    outcome = outcome.copy(failed = outcome.failed + 1)
                }
            }

            // 2) Hepsi kopyalandıktan sonra telefondaki kopyaları geri oku ve karşılaştır.
            val toCheck = jobs.filter { it.hash != null }
            val checkMeter = Meter(ImportStep.VERIFYING, toCheck.size, toCheck.sumOf { it.source.sizeBytes })
            for ((index, job) in toCheck.withIndex()) {
                checkMeter.file(index, job.source.name)
                if (hashOf(ctx, job.dest, checkMeter::add) == job.hash) {
                    if (!job.existed) {
                        outcome = counted(outcome, job, copiedFiles)
                        unchecked -= job
                    }
                } else {
                    unchecked -= job
                    log(ctx, LogLevel.ERROR, R.string.import_log_mismatch, job.source.name)
                    outcome = outcome.copy(
                        failed = outcome.failed + 1,
                        alreadyThere = outcome.alreadyThere - if (job.existed) 1 else 0
                    )
                    // Bozuk olan bizim yeni kopyamızsa kaldırılır; önceden var olan dosyaya dokunulmaz.
                    if (!job.existed) deleteCopy(ctx, job.dest)
                }
            }

            // 3) Kameradan sil — yalnızca hepsi doğrulandıysa.
            if (chosen.deleteAfter && mayDelete(files.size, toCheck.size, outcome.failed, cancelRequested)) {
                val deleteMeter = Meter(ImportStep.DELETING, jobs.size, jobs.size.toLong())
                for ((index, job) in jobs.withIndex()) {
                    deleteMeter.file(index, job.source.name)
                    if (cancelRequested) throw CancelledException()
                    val deleted = try {
                        DocumentsContract.deleteDocument(ctx.contentResolver, job.source.uri)
                    } catch (_: Exception) {
                        if (!stillConnected(ctx, source)) throw IOException("Disconnected")
                        false
                    }
                    if (deleted) outcome = outcome.copy(deleted = outcome.deleted + 1)
                    else log(ctx, LogLevel.WARN, R.string.import_log_delete_failed, job.source.name)
                    deleteMeter.add(1)
                }
            }
        } catch (_: CancelledException) {
            outcome = outcome.copy(cancelled = true)
        } catch (e: Exception) {
            val connected = source != null && stillConnected(ctx, source)
            outcome = outcome.copy(error = if (connected) ImportError.UNREADABLE else ImportError.DISCONNECTED)
            AppState.appendLog(LogLevel.ERROR, e.message ?: e.javaClass.simpleName)
        } finally {
            // İptal / kopma: tamamı kopyalanmış dosyalar telefonda kalır ve kuyruğa girer (kamerada da duruyorlar).
            unchecked.forEach { outcome = counted(outcome, it, copiedFiles) }
            finish(ctx, outcome, copiedFiles, chosen)
        }
    }

    // ------------------------------------------------------------------
    // Yarıda kesilme günlüğü: kablo çekilince Android, birimi okuyan uygulamayı kapatır.
    // ------------------------------------------------------------------

    private var finishedCopies = JSONArray()

    private fun writeJournal(ctx: Context, partial: Uri?) {
        val journal = JSONObject().put("done", finishedCopies)
        if (partial != null) journal.put("partial", partial.toString())
        // commit: süreç her an öldürülebilir, kayıt diske inmeden devam edilmez.
        prefs(ctx).edit().putString(KEY_JOURNAL, journal.toString()).commit()
    }

    private fun clearJournal(ctx: Context) {
        finishedCopies = JSONArray()
        prefs(ctx).edit().remove(KEY_JOURNAL).commit()
    }

    /** Uygulama açılışında: yarım kopyayı siler, tamamlanmış videoları kurtarılabilir olarak döndürür. */
    fun recoverInterrupted(ctx: Context): List<QueueRecovery.SavedEntry> {
        if (isBusy) return emptyList()
        val raw = prefs(ctx).getString(KEY_JOURNAL, null) ?: return emptyList()
        clearJournal(ctx)
        return try {
            val journal = JSONObject(raw)
            journal.optString("partial").takeIf { it.isNotEmpty() }
                ?.let { uri -> scope.launch { deleteCopy(ctx, Uri.parse(uri)) } }
            AppState.showMessage(UiMessage(R.string.import_interrupted))
            val done = journal.getJSONArray("done")
            (0 until done.length()).map { done.getJSONObject(it) }.map {
                QueueRecovery.SavedEntry(
                    Uri.parse(it.getString("uri")), it.getString("name"), null, it.getLong("size"), it.getLong("modified")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun counted(outcome: ImportResult, job: Job, videos: MutableList<FoundVideo>): ImportResult {
        val file = job.source
        if (!file.isPhoto) videos += FoundVideo(job.dest, file.name, file.sizeBytes, file.lastModifiedMs, "video/*")
        return outcome.copy(copied = outcome.copied + 1, bytes = outcome.bytes + file.sizeBytes)
    }

    private fun finish(ctx: Context, outcome: ImportResult, videos: List<FoundVideo>, chosen: ImportOptions) {
        clearJournal(ctx)
        log(
            ctx, LogLevel.INFO, R.string.import_log_summary,
            outcome.copied, outcome.alreadyThere, outcome.failed, outcome.deleted
        )
        AppState.onMain {
            result = outcome
            step = ImportStep.DONE
            if (chosen.queueVideos && videos.isNotEmpty()) AppState.addImported(ctx, videos)
            val clean = outcome.error == null && !outcome.cancelled && outcome.failed == 0
            if (chosen.ejectAfter && clean) ejectRequested = true
            // "Orijinali sil" açıkken dönüştürme elle başlatılır: onay penceresi atlanmamalı.
            if (chosen.queueVideos && chosen.convertAfter && clean && videos.isNotEmpty() && AppState.engineAvailable &&
                !AppState.settingsState.deleteOriginalAfterVerify
            ) {
                AppState.startConversion(ctx)
            }
        }
    }

    /** Silme izni: seçilen her dosya karşılaştırılmış ve hiçbiri başarısız olmamış olmalı. */
    fun mayDelete(selected: Int, compared: Int, failed: Int, cancelled: Boolean): Boolean =
        !cancelled && failed == 0 && selected > 0 && compared == selected

    private fun stillConnected(ctx: Context, source: CameraFolder): Boolean {
        if (source.treeUri.authority == EXTERNAL_STORAGE_AUTHORITY &&
            listVolumes(ctx).none { it.id.equals(source.volumeId, true) }
        ) return false
        return try {
            listChildren(ctx, source.treeUri, DocumentsContract.getTreeDocumentId(source.treeUri))
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun freeBytes(dest: Uri?): Long = try {
        if (dest != null) StorageHelper.availableBytesForTree(dest).takeIf { it >= 0 } ?: Long.MAX_VALUE
        else StatFs(Environment.getExternalStorageDirectory().absolutePath).availableBytes
    } catch (_: Exception) {
        Long.MAX_VALUE
    }

    private class Existing(val uri: Uri, val size: Long)

    private fun directory(isPhoto: Boolean) =
        if (isPhoto) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_MOVIES

    private fun collection(isPhoto: Boolean): Uri =
        if (isPhoto) MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    /** Önceki aktarımlardan telefonda duran kopyalar. */
    private fun existingCopies(ctx: Context, dest: Uri?): List<Existing> {
        if (dest != null) {
            return listChildren(ctx, dest, DocumentsContract.getTreeDocumentId(dest)).filterNot { it.isFolder }
                .map { Existing(DocumentsContract.buildDocumentUriUsingTree(dest, it.id), it.size) }
        }
        val out = mutableListOf<Existing>()
        for (isPhoto in listOf(false, true)) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                legacyDir(isPhoto).listFiles()?.filter { it.isFile }
                    ?.forEach { out += Existing(Uri.fromFile(it), it.length()) }
                continue
            }
            val base = collection(isPhoto)
            ctx.contentResolver.query(
                base, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.SIZE),
                // Yarım kalmış (IS_PENDING) kayıt kopya sayılmaz: sistem onu sonradan siler.
                "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.IS_PENDING}=0", arrayOf("${directory(isPhoto)}/$SUBDIR/"), null
            )?.use {
                while (it.moveToNext()) out += Existing(ContentUris.withAppendedId(base, it.getLong(0)), it.getLong(1))
            }
        }
        return out
    }

    /** Aynı boyuttaki iki dosyanın başını ve sonunu karşılaştırır (hızlı "zaten var" kontrolü). */
    private fun sameSamples(ctx: Context, file: CameraFile, copy: Uri): Boolean = try {
        samples(ctx, file.uri, file.sizeBytes).contentEquals(samples(ctx, copy, file.sizeBytes))
    } catch (_: Exception) {
        false
    }

    private fun samples(ctx: Context, uri: Uri, size: Long): ByteArray {
        val fd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("Cannot open")
        return ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(SAMPLE_BYTES)
            for (position in listOf(0L, maxOf(0L, size - SAMPLE_BYTES))) {
                input.channel.position(position)
                val read = input.readNBytesCompat(buffer)
                digest.update(buffer, 0, read)
            }
            digest.digest()
        }
    }

    private fun InputStream.readNBytesCompat(buffer: ByteArray): Int {
        var filled = 0
        while (filled < buffer.size) {
            val read = read(buffer, filled, buffer.size - filled)
            if (read < 0) break
            filled += read
        }
        return filled
    }

    private fun legacyDir(isPhoto: Boolean) =
        File(Environment.getExternalStoragePublicDirectory(directory(isPhoto)), SUBDIR)

    private fun copyFile(ctx: Context, file: CameraFile, meter: Meter): Pair<Uri, String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return copyLegacy(ctx, file, meter)
        val resolver = ctx.contentResolver
        val ext = file.name.substringAfterLast('.', "").lowercase(Locale.US)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?.let { put(MediaStore.MediaColumns.MIME_TYPE, it) }
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${directory(file.isPhoto)}/$SUBDIR/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val dest = resolver.insert(collection(file.isPhoto), values) ?: throw IOException("Insert failed")
        writeJournal(ctx, dest)
        try {
            val fd = resolver.openFileDescriptor(dest, "w") ?: throw IOException("Cannot write")
            val hash = ParcelFileDescriptor.AutoCloseOutputStream(fd).use { out -> transfer(ctx, file, out, meter) }
            resolver.update(dest, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            restoreDate(ctx, dest, file.lastModifiedMs)
            return dest to hash
        } catch (e: Exception) {
            deleteCopy(ctx, dest)
            throw e
        }
    }

    /** Seçilen klasöre kopyalar; aynı ad varsa sistem "ad (1)" verir, eskisinin üstüne yazılmaz. */
    private fun copyToTree(ctx: Context, tree: Uri, file: CameraFile, meter: Meter): Pair<Uri, String> {
        val resolver = ctx.contentResolver
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val ext = file.name.substringAfterLast('.', "").lowercase(Locale.US)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        val dest = DocumentsContract.createDocument(resolver, parent, mime, file.name)
            ?: throw IOException("Create failed")
        writeJournal(ctx, dest)
        try {
            val fd = resolver.openFileDescriptor(dest, "w") ?: throw IOException("Cannot write")
            return dest to ParcelFileDescriptor.AutoCloseOutputStream(fd).use { transfer(ctx, file, it, meter) }
        } catch (e: Exception) {
            deleteCopy(ctx, dest)
            throw e
        }
    }

    private fun copyLegacy(ctx: Context, file: CameraFile, meter: Meter): Pair<Uri, String> {
        val dir = legacyDir(file.isPhoto).apply { mkdirs() }
        val dest = generateSequence(0) { it + 1 }
            .map { File(dir, StorageHelper.renameCandidate(file.name, it)) }.first { !it.exists() }
        writeJournal(ctx, Uri.fromFile(dest))
        try {
            val hash = FileOutputStream(dest).use { out -> transfer(ctx, file, out, meter) }
            if (file.lastModifiedMs > 0) dest.setLastModified(file.lastModifiedMs)
            MediaScannerConnection.scanFile(ctx, arrayOf(dest.absolutePath), null, null)
            return Uri.fromFile(dest) to hash
        } catch (e: Exception) {
            dest.delete()
            throw e
        }
    }

    /** Akışı kopyalar, diske yazıldığını garantiler ve kaynağın SHA-256 özetini döndürür. */
    private fun transfer(ctx: Context, file: CameraFile, out: FileOutputStream, meter: Meter): String {
        val input = ctx.contentResolver.openInputStream(file.uri) ?: throw IOException("Cannot read")
        val (count, hash) = input.use { copyHashed(it, out, meter::add) }
        out.fd.sync()
        if (count != file.sizeBytes) throw IOException("Short read: $count / ${file.sizeBytes}")
        return hash
    }

    /** [out] null ise yalnızca özet hesaplar. Okunan bayt sayısı ve SHA-256 döner. */
    fun copyHashed(input: InputStream, out: OutputStream?, onBytes: (Long) -> Unit): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_BYTES)
        var count = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            out?.write(buffer, 0, read)
            digest.update(buffer, 0, read)
            count += read
            onBytes(read.toLong())
        }
        return count to digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun hashOf(ctx: Context, uri: Uri, onBytes: (Long) -> Unit): String? = try {
        ctx.contentResolver.openInputStream(uri)?.use { copyHashed(it, null, onBytes).second }
    } catch (e: CancelledException) {
        throw e
    } catch (e: Exception) {
        if (folder?.let { !stillConnected(ctx, it) } == true) throw e
        null
    }

    /** Çekim tarihi dosya tarihinden okunabildiği için kopyada da korunur. */
    private fun restoreDate(ctx: Context, dest: Uri, modifiedMs: Long) {
        if (modifiedMs <= 0) return
        try {
            val path = ctx.contentResolver.query(dest, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: return
            if (File(path).setLastModified(modifiedMs)) {
                MediaScannerConnection.scanFile(ctx, arrayOf(path), null, null)
            }
        } catch (_: Exception) {
            // Tarih korunamazsa kuyruk yine kameradaki tarihi kullanır.
        }
    }

    private fun deleteCopy(ctx: Context, dest: Uri) {
        try {
            if (dest.scheme == "file") dest.path?.let { File(it).delete() }
            else if (dest.authority != MediaStore.AUTHORITY) DocumentsContract.deleteDocument(ctx.contentResolver, dest)
            else ctx.contentResolver.delete(dest, null, null)
        } catch (_: Exception) {
            // yoksay
        }
    }

    private fun log(ctx: Context, level: LogLevel, resId: Int, vararg args: Any) =
        AppState.appendLog(level, LocaleHelper.wrapContext(ctx).getString(resId, *args))

    // ------------------------------------------------------------------
    // İlerleme
    // ------------------------------------------------------------------

    private fun resetProgress(newStep: ImportStep, count: Int) {
        step = newStep
        progress = 0f
        progressIndex = 0
        progressCount = count
        progressFile = ""
        speedBytes = 0L
        etaSeconds = 0L
    }

    private class Meter(step: ImportStep, count: Int, private val total: Long) {
        private val startedAt = System.nanoTime()
        private var done = 0L
        private var lastShown = 0L

        init {
            AppState.onMain { resetProgress(step, count) }
        }

        fun file(index: Int, name: String) {
            AppState.onMain {
                progressIndex = index + 1
                progressFile = name
            }
            progressListener?.invoke()
        }

        fun add(bytes: Long) {
            if (cancelRequested) throw CancelledException()
            done += bytes
            val now = System.nanoTime()
            if (now - lastShown < 250_000_000L && done < total) return
            lastShown = now
            val speed = done * 1_000_000_000L / maxOf(1L, now - startedAt)
            val ratio = if (total > 0) (done.toDouble() / total).toFloat().coerceIn(0f, 1f) else 1f
            AppState.onMain {
                progress = ratio
                speedBytes = speed
                etaSeconds = if (speed > 0) (total - done).coerceAtLeast(0L) / speed else 0L
            }
            progressListener?.invoke()
        }
    }

    // ------------------------------------------------------------------
    // Güvenli çıkarma
    // ------------------------------------------------------------------

    /**
     * Android, birimi çıkarma yetkisini yalnızca sistem uygulamalarına verir. Bu yüzden önce kameranın
     * kendi sayfası, olmazsa genel depolama sayfası açılır; çıkarıldığı [refresh] ile algılanır.
     */
    fun openEject(context: Context): Boolean {
        ejectRequested = false
        val volumePage = result?.volumeId?.takeIf { it.isNotEmpty() }?.let {
            Intent(ACTION_VOLUME_PAGE).setDataAndType(
                DocumentsContract.buildRootUri(EXTERNAL_STORAGE_AUTHORITY, it), "vnd.android.document/root"
            )
        }
        val pages = listOfNotNull(
            volumePage, Intent(Settings.ACTION_MEMORY_CARD_SETTINGS), Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
        )
        for (page in pages) {
            try {
                context.startActivity(page.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return true
            } catch (_: Exception) {
                // sıradaki ekran denenir
            }
        }
        return false
    }
}
