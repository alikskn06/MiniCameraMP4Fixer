package com.albus.minicameramp4fixer.core

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import com.albus.minicameramp4fixer.R
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

data class FoundVideo(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val mimeType: String
)

data class OutputRef(
    val uri: Uri,
    val filePath: String?,
    val sizeBytes: Long
)

data class SpaceCheck(
    val ok: Boolean,
    val neededBytes: Long,
    val availableBytes: Long,
    val cacheNeededBytes: Long = neededBytes,
    val cacheAvailableBytes: Long = availableBytes,
    val outputNeededBytes: Long = 0L,
    val outputAvailableBytes: Long = -1L,
    val fat32Risk: Boolean = false
)

/** Çıktı yayınlama hata türleri (kullanıcıya net mesaj için). */
enum class PublishError { TREE_PERMISSION_LOST, SD_CARD_UNAVAILABLE, FAT32_LIMIT, WRITE_FAILED }

sealed class PublishOutcome {
    data class Success(val ref: OutputRef) : PublishOutcome()
    data class Failure(val error: PublishError, val detail: String? = null) : PublishOutcome()

    companion object {
        @androidx.annotation.StringRes
        fun errorRes(error: PublishError): Int = when (error) {
            PublishError.TREE_PERMISSION_LOST -> R.string.err_output_tree_permission
            PublishError.SD_CARD_UNAVAILABLE -> R.string.err_sd_card_unavailable
            PublishError.FAT32_LIMIT -> R.string.err_fat32_limit
            PublishError.WRITE_FAILED -> R.string.err_output_publish
        }
    }
}

/**
 * Depolama yardımcıları:
 *  - SAF (OpenDocument / OpenDocumentTree) DocumentsContract cursor ile hızlı tarama
 *  - API 29+: MediaStore Movies/MiniKameraMP4 (IS_PENDING akışı)
 *  - API 26-28: doğrudan dosya + MediaScannerConnection
 *  - FileProvider ile paylaşım, çıktı klasörünü açma, önbellek temizleme
 */
object StorageHelper {
    private const val TAG = "StorageHelper"
    const val OUTPUT_SUBDIR = "MiniKameraMP4"
    const val OUTPUT_RELATIVE_PATH = "Movies/$OUTPUT_SUBDIR"
    const val OUTPUT_RELATIVE_PATH_SLASH = "Movies/$OUTPUT_SUBDIR/"
    const val MP4_SUFFIX = "_duzeltilmis.mp4"
    const val FILE_PROVIDER_AUTHORITY_SUFFIX = ".fileprovider"

    /** Hızlı test çıktıları için ad eki (<ad>_test.mp4). */
    const val TEST_SUFFIX = "_test"
    private const val STAGED_SUFFIX = "_yeni"

    /** SAF kopyalama tamponu (64 KB). */
    const val COPY_BUFFER_BYTES = 64 * 1024

    /** FAT32 tek dosya sınırı (4 GB). */
    const val FAT32_MAX_FILE_BYTES = 4L * 1024L * 1024L * 1024L

    private const val MAX_RENAME_ATTEMPTS = 9999

    private val DEFAULT_EXTENSIONS = listOf("avi")
    private val EXTRA_EXTENSIONS = listOf(
        "mov", "mkv", "wmv", "mpg", "mpeg", "3gp", "flv", "mts", "m2ts", "dv", "mp4", "m4v", "ts", "webm"
    )

    fun allowedExtensions(includeExtraExts: Boolean): List<String> =
        if (includeExtraExts) DEFAULT_EXTENSIONS + EXTRA_EXTENSIONS else DEFAULT_EXTENSIONS

    fun extensionsLabel(includeExtraExts: Boolean): String =
        allowedExtensions(includeExtraExts).joinToString(", ") { ".$it" }

    fun fileProviderAuthority(context: Context): String = context.packageName + FILE_PROVIDER_AUTHORITY_SUFFIX

    private fun extensionOf(name: String): String =
        name.substringAfterLast('.', "").lowercase(Locale.US)

    private fun isAllowedName(name: String, mime: String, includeExtraExts: Boolean): Boolean {
        val ext = extensionOf(name)
        if (ext.isNotEmpty()) return ext in allowedExtensions(includeExtraExts)
        return mime.startsWith("video/", ignoreCase = true)
    }

    /** Aynı dosya, dosya seçiciden de klasör taramasından da gelse aynı anahtarı verir. */
    fun sourceKey(uri: Uri): String = try {
        "${uri.authority}|${DocumentsContract.getDocumentId(uri)}"
    } catch (_: Exception) {
        uri.toString()
    }

    /** OpenDocument / ACTION_SEND ile gelen URI'leri çözer; uygun olmayanları atlar. */
    fun resolvePickedVideos(context: Context, uris: List<Uri>, includeExtraExts: Boolean): List<FoundVideo> {
        val result = mutableListOf<FoundVideo>()
        val resolver = context.contentResolver
        for (uri in uris) {
            var name: String? = null
            var size = 0L
            var mime = resolver.getType(uri) ?: ""
            try {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (nameIndex >= 0 && !cursor.isNull(nameIndex)) name = cursor.getString(nameIndex)
                            if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
                        }
                    }
            } catch (_: Exception) {
                // içerik sağlayıcı sorgulanamadı
            }
            val displayName: String = name
                ?: (uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "video")
            if (mime.isBlank()) mime = "video/*"
            if (!isAllowedName(displayName, mime, includeExtraExts)) continue
            val modified = queryLastModified(context, uri)
            result += FoundVideo(uri, displayName, maxOf(size, 0L), modified, mime)
        }
        return result
    }

    fun queryLastModified(context: Context, uri: Uri): Long {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else 0L
            } ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    /**
     * SAF klasör ağacını DocumentsContract cursor ile tarar (DocumentFile kullanmaz).
     * Alt klasörler scanSubfolders açıksa gezilir; 0 sonuçta boş liste döner.
     */
    fun scanTree(
        context: Context,
        treeUri: Uri,
        includeExtraExts: Boolean,
        scanSubfolders: Boolean
    ): List<FoundVideo> {
        val result = mutableListOf<FoundVideo>()
        val resolver = context.contentResolver
        val rootDocId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Exception) {
            return result
        }
        val queue = ArrayDeque<String>()
        queue.add(rootDocId)
        var visited = 0
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        while (queue.isNotEmpty() && visited < 5000) {
            val parentId = queue.removeFirst()
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
            try {
                resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    while (cursor.moveToNext()) {
                        visited++
                        val docId = cursor.getString(0) ?: continue
                        val name = cursor.getString(1) ?: continue
                        val mime = cursor.getString(2) ?: ""
                        val size = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                        val modified = if (cursor.isNull(4)) 0L else cursor.getLong(4)
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            if (scanSubfolders) queue.add(docId)
                        } else if (isAllowedName(name, mime, includeExtraExts)) {
                            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                            result += FoundVideo(docUri, name, size, modified, mime)
                        }
                    }
                }
            } catch (_: Exception) {
                // bu klasör atlanır
            }
        }
        return result
    }

    /** İçerik URI'sini çalışma dosyasına kopyalar (FFmpeg dosya yolu ister). */
    fun copyUriToFile(context: Context, uri: Uri, dest: File): Boolean {
        return try {
            dest.parentFile?.mkdirs()
            val input = context.contentResolver.openInputStream(uri) ?: return false
            input.use { src ->
                dest.outputStream().use { out -> src.copyTo(out) }
            }
            dest.length() > 0
        } catch (_: Exception) {
            try {
                if (dest.exists()) dest.delete()
            } catch (_: Exception) {
                // yoksay
            }
            false
        }
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_").trim().ifEmpty { "video" }

    /**
     * Çıktı dosya adı:
     *  - original: <ad>.mp4; kaynak zaten .mp4 ise <ad>_duzeltilmis.mp4
     *  - date_prefix: yyyy-MM-dd_HHmmss_<ad>.mp4
     */
    fun outputNameFor(sourceName: String, namingScheme: String, resolved: ResolvedDate?): String {
        val base = sanitize(sourceName.substringBeforeLast('.', sourceName))
        if (namingScheme == ConversionSettings.NAMING_DATE_PREFIX && resolved != null) {
            val stamp = resolved.local.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmmss", Locale.US))
            return "${stamp}_$base.mp4"
        }
        return if (extensionOf(sourceName) == "mp4") "$base$MP4_SUFFIX" else "$base.mp4"
    }

    fun legacyOutputDir(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), OUTPUT_SUBDIR)

    fun legacyOutputFile(displayName: String): File = File(legacyOutputDir(), displayName)

    /** "Çıktı varsa atla" kontrolü (MediaStore veya dosya sistemi). */
    fun outputExists(context: Context, displayName: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return findMediaStoreOutputs(context, displayName).isNotEmpty()
        }
        return legacyOutputFile(displayName).exists()
    }

    private fun findMediaStoreOutputs(context: Context, displayName: String): List<Uri> {
        val out = mutableListOf<Uri>()
        try {
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val selection = "${MediaStore.Video.Media.DISPLAY_NAME}=? AND ${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
            val args = arrayOf(displayName, "${OUTPUT_RELATIVE_PATH}%")
            context.contentResolver.query(
                collection, arrayOf(MediaStore.Video.Media._ID), selection, args, null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    out += ContentUris.withAppendedId(collection, cursor.getLong(0))
                }
            }
        } catch (_: Exception) {
            // sorgulanamadı
        }
        return out
    }

    // ------------------------------------------------------------------
    // Çakışan dosya adları (_1, _2, _3 ...)
    // ------------------------------------------------------------------

    /** Uzantıdan önce ek ekler: "MOVI0069.mp4" + "_1" -> "MOVI0069_1.mp4". */
    fun suffixedName(name: String, suffix: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) + suffix + name.substring(dot) else name + suffix
    }

    /** Sıra numaralı aday: index 0 -> ad, 1 -> ad_1, 2 -> ad_2 ... */
    fun renameCandidate(name: String, index: Int): String =
        if (index <= 0) name else suffixedName(name, "_$index")

    /**
     * Çakışma politikasına göre hedef çıktı adını çözer:
     *  - rename (varsayılan): MOVI0069.mp4 doluysa MOVI0069_1.mp4, _2, _3 ...
     *  - skip: ad doluysa null döner (öğe atlanır)
     *  - overwrite: ad aynen döner
     * [reserved] aynı kuyruk içinde farklı klasörlerden gelen aynı adların çakışmasını önler.
     */
    fun resolveOutputName(
        context: Context,
        preferredName: String,
        policy: String,
        outputTreeUri: String?,
        reserved: MutableSet<String>
    ): String? {
        val normalized = ConversionSettings.normalizeConflictPolicy(policy)
        if (normalized != ConversionSettings.CONFLICT_RENAME) {
            // Bu kuyrukta üretilen bir adı başka bir kaynak (a.avi / a.mov) ezmez, onun
            // yüzünden atlanmaz da: sıradaki numaralı ad kullanılır.
            val name = firstUnreservedName(preferredName, reserved)
            val skip = normalized == ConversionSettings.CONFLICT_SKIP &&
                outputExistsIn(context, name, outputTreeUri)
            if (skip) return null
            reserved.add(name.lowercase(Locale.US))
            return name
        }
        var index = 0
        while (index < MAX_RENAME_ATTEMPTS) {
            val candidate = renameCandidate(preferredName, index)
            val key = candidate.lowercase(Locale.US)
            if (key !in reserved && !outputExistsIn(context, candidate, outputTreeUri)) {
                reserved.add(key)
                return candidate
            }
            index++
        }
        return null
    }

    fun firstUnreservedName(preferredName: String, reserved: Set<String>): String =
        generateSequence(0) { it + 1 }
            .map { renameCandidate(preferredName, it) }
            .first { it.lowercase(Locale.US) !in reserved }

    /** Özel klasör seçiliyse orada, değilse varsayılan çıktı klasöründe var mı? */
    fun outputExistsIn(context: Context, displayName: String, outputTreeUri: String?): Boolean {
        if (!outputTreeUri.isNullOrBlank()) {
            val uri = try {
                Uri.parse(outputTreeUri)
            } catch (_: Exception) {
                return false
            }
            return findTreeChildren(context, uri, displayName).isNotEmpty()
        }
        return outputExists(context, displayName)
    }

    /**
     * Çıktıyı kalıcı konuma yayınlar:
     * API 29+: MediaStore (IS_PENDING=1 -> kopyala -> DATE_TAKEN/DATE_MODIFIED/DATE_ADDED -> IS_PENDING=0)
     * API 26-28: Movies/MiniKameraMP4 altına dosya + MediaScannerConnection.scanFile
     */
    fun publishOutput(
        context: Context,
        tempFile: File,
        displayName: String,
        dateMs: Long?,
        outputTreeUri: String? = null,
        overwrite: Boolean = false
    ): OutputRef? = (publishOutputDetailed(context, tempFile, displayName, dateMs, outputTreeUri, overwrite) as? PublishOutcome.Success)?.ref

    /** Ayrıntılı yayınlama: özel klasör / SD kart hatalarını net döndürür. */
    fun publishOutputDetailed(
        context: Context,
        tempFile: File,
        displayName: String,
        dateMs: Long?,
        outputTreeUri: String? = null,
        overwrite: Boolean = false
    ): PublishOutcome {
        if (!outputTreeUri.isNullOrBlank()) {
            return publishToTree(context, tempFile, displayName, dateMs, outputTreeUri, overwrite)
        }
        val ref = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            publishModern(context, tempFile, displayName, dateMs, overwrite)
        } else {
            publishLegacy(context, tempFile, displayName, dateMs)
        }
        return if (ref != null) PublishOutcome.Success(ref) else PublishOutcome.Failure(PublishError.WRITE_FAILED)
    }

    private fun publishModern(
        context: Context,
        tempFile: File,
        displayName: String,
        dateMs: Long?,
        overwrite: Boolean
    ): OutputRef? {
        val resolver = context.contentResolver
        // Eski çıktı yalnızca yenisi eksiksiz yazıldıktan sonra silinir (aşağıda).
        val replaced = if (overwrite) findMediaStoreOutputs(context, displayName) else emptyList()
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, OUTPUT_RELATIVE_PATH_SLASH)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = try {
            resolver.insert(collection, values)
        } catch (_: Exception) {
            null
        } ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                tempFile.inputStream().use { input -> input.copyTo(out) }
            } ?: throw IOException("Output stream unavailable")
            val update = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
                val stamp = dateMs ?: System.currentTimeMillis()
                put(MediaStore.Video.Media.DATE_TAKEN, stamp)
                put(MediaStore.Video.Media.DATE_MODIFIED, stamp / 1000)
                put(MediaStore.Video.Media.DATE_ADDED, stamp / 1000)
            }
            resolver.update(uri, update, null, null)
            // Yeni çıktı artık kalıcı: eskisi silinir ve boşalan ad yenisine verilir.
            if (replaced.isNotEmpty()) replaceMediaStoreOutputs(resolver, replaced, uri, displayName)
            OutputRef(uri, null, tempFile.length())
        } catch (_: Exception) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
                // yoksay
            }
            null
        }
    }

    private fun replaceMediaStoreOutputs(
        resolver: ContentResolver,
        replaced: List<Uri>,
        newUri: Uri,
        displayName: String
    ) {
        try {
            replaced.forEach { resolver.delete(it, null, null) }
            val rename = ContentValues().apply { put(MediaStore.Video.Media.DISPLAY_NAME, displayName) }
            resolver.update(newUri, rename, null, null)
        } catch (_: Exception) {
            // Silinemez / adlandırılamazsa yeni çıktı sistemin verdiği adla kalır.
        }
    }

    // ------------------------------------------------------------------
    // SAF ağaç (klasör) yardımcıları + kalıcı izinler
    // ------------------------------------------------------------------

    fun treeDocumentId(treeUri: Uri): String? = try {
        DocumentsContract.getTreeDocumentId(treeUri)
    } catch (_: Exception) {
        null
    }

    fun treeVolumeId(treeUri: Uri): String = treeDocumentId(treeUri)?.substringBefore(':', "") ?: ""

    fun treeRelativePath(treeUri: Uri): String = treeDocumentId(treeUri)?.substringAfter(':', "") ?: ""

    fun isPrimaryTree(treeUri: Uri): Boolean {
        val vol = treeVolumeId(treeUri)
        return vol.isEmpty() || vol.equals("primary", ignoreCase = true)
    }

    /** Kullanıcıya gösterilecek klasör etiketi: "Dahili depolama/Movies" veya "SD kart (XXXX-XXXX)/Klasor". */
    fun treeDisplayLabel(context: Context, treeUri: Uri): String? {
        val docId = treeDocumentId(treeUri) ?: return null
        val vol = docId.substringBefore(':', "")
        val path = docId.substringAfter(':', "").trim('/')
        val base = if (vol.isEmpty() || vol.equals("primary", ignoreCase = true)) {
            context.getString(R.string.storage_internal_label)
        } else {
            context.getString(R.string.storage_sd_label_format, vol)
        }
        return if (path.isEmpty()) base else "$base/$path"
    }

    /** Herhangi bir URI (tek dosya veya ağaç) için kalıcı okuma izni almayı dener. */
    fun takePersistableRead(context: Context, uri: Uri) {
        try {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
            // sağlayıcı kalıcı izin vermiyorsa oturumluk izinle devam edilir
        }
    }

    /** Ağaç URI için kalıcı okuma + yazma izni almayı dener (yazma yoksa okumaya düşer). */
    fun takePersistableReadWrite(context: Context, uri: Uri) {
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Exception) {
            takePersistableRead(context, uri)
        }
    }

    fun releasePersistable(context: Context, uri: Uri) {
        try {
            context.contentResolver.releasePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Exception) {
            try {
                context.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
                // yoksay
            }
        }
    }

    private fun hasPersistedPermission(context: Context, uriString: String?, requireWrite: Boolean): Boolean {
        if (uriString.isNullOrBlank()) return false
        val target = try {
            Uri.parse(uriString)
        } catch (_: Exception) {
            return false
        }
        val perms = try {
            context.contentResolver.persistedUriPermissions
        } catch (_: Exception) {
            return false
        }
        return perms.any { p ->
            p.uri == target && p.isReadPermission && (!requireWrite || p.isWritePermission)
        }
    }

    /** Özel çıktı klasörünün kalıcı yazma izni hâlâ geçerli mi? (uri null ise ayarlardaki URI kullanılır) */
    fun hasValidOutputTreePermission(context: Context, treeUri: String? = null): Boolean {
        val uri = treeUri ?: SettingsStore.outputTreeUri(context) ?: return false
        return hasPersistedPermission(context, uri, requireWrite = true)
    }

    /** Kaynak klasörün kalıcı okuma izni hâlâ geçerli mi? */
    fun hasValidSourceTreePermission(context: Context, treeUri: String? = null): Boolean {
        val uri = treeUri ?: SettingsStore.sourceTreeUri(context) ?: return false
        return hasPersistedPermission(context, uri, requireWrite = false)
    }

    /** SD kart gibi çıkarılabilir bir birimin bağlı olup olmadığını kontrol eder. */
    fun isTreeVolumeAvailable(context: Context, treeUri: Uri): Boolean {
        val vol = treeVolumeId(treeUri)
        if (vol.isEmpty() || vol.equals("primary", ignoreCase = true)) return true
        return try {
            val manager = context.getSystemService(StorageManager::class.java) ?: return true
            val volume = manager.storageVolumes.firstOrNull {
                it.uuid.equals(vol, ignoreCase = true)
            } ?: return false
            volume.state == Environment.MEDIA_MOUNTED || volume.state == Environment.MEDIA_MOUNTED_READ_ONLY
        } catch (_: Exception) {
            true
        }
    }

    private fun findTreeChildren(context: Context, treeUri: Uri, displayName: String): List<Uri> {
        val rootDocId = treeDocumentId(treeUri) ?: return emptyList()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootDocId)
        val out = mutableListOf<Uri>()
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME
        )
        try {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val docId = if (cursor.isNull(0)) null else cursor.getString(0)
                    val name = if (cursor.isNull(1)) null else cursor.getString(1)
                    if (docId != null && name != null && name.equals(displayName, ignoreCase = true)) {
                        out += DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    }
                }
            }
        } catch (_: Exception) {
            // klasör sorgulanamadı
        }
        return out
    }

    private fun deleteTreeChild(context: Context, treeUri: Uri, displayName: String): Boolean {
        val targets = findTreeChildren(context, treeUri, displayName)
        var ok = targets.isNotEmpty()
        targets.forEach { docUri ->
            try {
                if (!DocumentsContract.deleteDocument(context.contentResolver, docUri)) ok = false
            } catch (_: Exception) {
                ok = false
            }
        }
        return ok
    }

    /**
     * Özel çıktı klasörünü kullanmadan önce doğrular.
     * null = sorun yok; aksi halde kullanıcıya gösterilecek hata türü.
     */
    fun validateOutputTree(context: Context, treeUri: String?): PublishError? {
        if (treeUri.isNullOrBlank()) return null
        val uri = try {
            Uri.parse(treeUri)
        } catch (_: Exception) {
            return PublishError.TREE_PERMISSION_LOST
        }
        if (treeDocumentId(uri) == null) return PublishError.TREE_PERMISSION_LOST
        if (!hasPersistedPermission(context, treeUri, requireWrite = true)) return PublishError.TREE_PERMISSION_LOST
        if (!isTreeVolumeAvailable(context, uri)) return PublishError.SD_CARD_UNAVAILABLE
        return null
    }

    /** Özel çıktı klasörünün gerçek dosya yoluna çözümü (mümkünse). */
    fun resolveRealPath(treeUri: Uri, displayName: String): String? {
        val vol = treeVolumeId(treeUri)
        val rel = treeRelativePath(treeUri).trim('/')
        val root: File? = if (vol.isEmpty() || vol.equals("primary", ignoreCase = true)) {
            Environment.getExternalStorageDirectory()
        } else {
            File("/storage/$vol")
        }
        val dir = if (rel.isEmpty()) root else root?.let { File(it, rel) }
        val file = dir?.let { File(it, displayName) }
        return if (file != null && file.exists()) file.absolutePath else null
    }

    /** Özel çıktı klasörünün bulunduğu birimde kalan boş alan (-1 = bilinmiyor). */
    fun availableBytesForTree(treeUri: Uri): Long {
        val vol = treeVolumeId(treeUri)
        val root = if (vol.isEmpty() || vol.equals("primary", ignoreCase = true)) {
            Environment.getExternalStorageDirectory()
        } else {
            File("/storage/$vol")
        }
        return try {
            if (!root.exists()) -1L else StatFs(root.absolutePath).availableBytes
        } catch (_: Exception) {
            -1L
        }
    }

    /** Kaynak URI'yi siler (yalnızca SAF silme izni varsa başarılı olur). */
    fun deleteSourceUri(context: Context, uri: Uri): Boolean {
        return try {
            context.contentResolver.delete(uri, null, null) > 0
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Özel çıktı klasörüne 64 KB tamponla akış halinde kopyalar.
     * Gerçek dosya yoluna çözülüyorsa lastModified + MediaScannerConnection.scanFile çağrılır.
     */
    private fun publishToTree(
        context: Context,
        tempFile: File,
        displayName: String,
        dateMs: Long?,
        treeUriString: String,
        overwrite: Boolean
    ): PublishOutcome {
        val treeUri = try {
            Uri.parse(treeUriString)
        } catch (_: Exception) {
            return PublishOutcome.Failure(PublishError.TREE_PERMISSION_LOST)
        }
        val rootDocId = treeDocumentId(treeUri)
            ?: return PublishOutcome.Failure(PublishError.TREE_PERMISSION_LOST)
        if (!hasPersistedPermission(context, treeUriString, requireWrite = true)) {
            return PublishOutcome.Failure(PublishError.TREE_PERMISSION_LOST)
        }
        if (!isTreeVolumeAvailable(context, treeUri)) {
            return PublishOutcome.Failure(PublishError.SD_CARD_UNAVAILABLE)
        }
        if (!isPrimaryTree(treeUri) && tempFile.length() > FAT32_MAX_FILE_BYTES) {
            return PublishOutcome.Failure(PublishError.FAT32_LIMIT)
        }
        val resolver = context.contentResolver
        return try {
            // Üzerine yazarken önce geçici adla yazılır; eski çıktı ancak kopya bitince silinir.
            val staged = overwrite && findTreeChildren(context, treeUri, displayName).isNotEmpty()
            val writeName = if (staged) suffixedName(displayName, STAGED_SUFFIX) else displayName
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
            var docUri = DocumentsContract.createDocument(resolver, parentUri, "video/mp4", writeName)
                ?: return PublishOutcome.Failure(PublishError.WRITE_FAILED)
            var copied = false
            try {
                val out = resolver.openOutputStream(docUri, "w") ?: throw IOException("Output stream unavailable")
                out.use { os ->
                    tempFile.inputStream().use { input ->
                        val buf = ByteArray(COPY_BUFFER_BYTES)
                        while (true) {
                            val read = input.read(buf)
                            if (read < 0) break
                            os.write(buf, 0, read)
                        }
                    }
                }
                copied = true
            } finally {
                if (!copied) {
                    try {
                        DocumentsContract.deleteDocument(resolver, docUri)
                    } catch (_: Exception) {
                        // yoksay
                    }
                }
            }
            var finalName = displayName
            if (staged) {
                val renamed = if (deleteTreeChild(context, treeUri, displayName)) {
                    try {
                        DocumentsContract.renameDocument(resolver, docUri, displayName)
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                }
                // Yeniden adlandırılamazsa yeni çıktı geçici adıyla kalır; veri kaybolmaz.
                if (renamed != null) docUri = renamed else finalName = writeName
            }
            val realPath = resolveRealPath(treeUri, finalName)
            if (realPath != null) {
                try {
                    if (dateMs != null && dateMs > 0) File(realPath).setLastModified(dateMs)
                } catch (_: Exception) {
                    // yoksay
                }
                MediaScannerConnection.scanFile(context, arrayOf(realPath), arrayOf("video/mp4"), null)
            }
            PublishOutcome.Success(OutputRef(docUri, realPath, tempFile.length()))
        } catch (e: SecurityException) {
            PublishOutcome.Failure(PublishError.TREE_PERMISSION_LOST, e.message)
        } catch (e: Exception) {
            if (!isTreeVolumeAvailable(context, treeUri)) {
                PublishOutcome.Failure(PublishError.SD_CARD_UNAVAILABLE, e.message)
            } else {
                PublishOutcome.Failure(PublishError.WRITE_FAILED, e.message)
            }
        }
    }

    private fun publishLegacy(context: Context, tempFile: File, displayName: String, dateMs: Long?): OutputRef? {
        return try {
            val dir = legacyOutputDir()
            if (!dir.exists() && !dir.mkdirs()) return null
            val target = File(dir, displayName)
            val staged = File(dir, ".yeni_$displayName")
            try {
                tempFile.inputStream().use { input ->
                    staged.outputStream().use { out -> input.copyTo(out) }
                }
                // Aynı klasörde renameTo eski çıktının yerine tek adımda geçer.
                if (!staged.renameTo(target)) return null
            } finally {
                staged.delete()
            }
            if (dateMs != null && dateMs > 0) target.setLastModified(dateMs)
            MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf("video/mp4"), null)
            OutputRef(Uri.fromFile(target), target.absolutePath, target.length())
        } catch (_: Exception) {
            null
        }
    }

    /** Paylaşım için güvenli URI: MediaStore URI'si veya FileProvider URI'si. */
    fun shareableUri(context: Context, ref: OutputRef): Uri? {
        val path = ref.filePath
        if (path != null) {
            return try {
                FileProvider.getUriForFile(context, fileProviderAuthority(context), File(path))
            } catch (_: Exception) {
                ref.uri
            }
        }
        return ref.uri
    }

    /** Tek veya çoklu video paylaşımı (Google Fotoğraflar'a doğrudan gönderilebilir). */
    fun shareOutputs(context: Context, refs: List<OutputRef>): Boolean {
        val uris = refs.mapNotNull { shareableUri(context, it) }
        if (uris.isEmpty()) return false
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, uris[0])
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "video/mp4"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            }
        }
        val clip = ClipData.newUri(context.contentResolver, "videos", uris[0])
        for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
        intent.clipData = clip
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            val chooser = Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Çıktı klasörünü sistem dosya yöneticisinde açar (özel klasör seçiliyse o klasör).
     * Kademeli zincir: özel ağaç URI -> varsayılan Movies/MiniKameraMP4 -> dosya yöneticisi
     * paketleri -> MediaStore videolar. Hiçbiri açılmazsa klasör yolu Toast ile gösterilir.
     */
    fun openOutputFolder(context: Context, outputTreeUri: String? = null): Boolean {
        val tree = outputTreeUri ?: SettingsStore.outputTreeUri(context)
        val folderLabel = outputFolderLabel(context, tree)
        // 1) Özel çıktı klasörü (SAF ağaç URI)
        if (!tree.isNullOrBlank()) {
            val customUri = try {
                val parsed = Uri.parse(tree)
                treeDocumentId(parsed)?.let { DocumentsContract.buildDocumentUriUsingTree(parsed, it) }
            } catch (e: Exception) {
                Log.w(TAG, "Özel çıktı klasörü URI çözülemedi: ${e.message}")
                null
            }
            if (customUri != null && launchFolderIntent(context, customUri)) return true
        }
        // 2) Varsayılan Movies/MiniKameraMP4 (önce genel, sonra dosya yöneticisi paketleri)
        val defaultUri = DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:${Environment.DIRECTORY_MOVIES}/$OUTPUT_SUBDIR"
        )
        if (launchFolderIntent(context, defaultUri)) return true
        for (pkg in FOLDER_VIEWER_PACKAGES) {
            if (launchFolderIntent(context, defaultUri, pkg)) return true
        }
        // 3) MediaStore videoları aç + klasör yolunu Toast ile göster
        if (launchFolderIntent(context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)) {
            Toast.makeText(
                context,
                context.getString(R.string.msg_output_folder_path, folderLabel),
                Toast.LENGTH_LONG
            ).show()
            return true
        }
        // 4) Hiçbiri açılmadı: yolu doğrudan Toast ile göster (snackbar arkasında kalmasın)
        Toast.makeText(
            context,
            context.getString(R.string.msg_output_folder_path, folderLabel),
            Toast.LENGTH_LONG
        ).show()
        return false
    }

    /** Klasör görüntüleyici paketleri (AOSP ve Google dosya yöneticileri). */
    private val FOLDER_VIEWER_PACKAGES = listOf(
        "com.google.android.documentsui",
        "com.android.documentsui"
    )

    /** ACTION_VIEW + MIME_TYPE_DIR niyeti başlatır; paket verilirse o pakete yönlendirir. */
    private fun launchFolderIntent(context: Context, folderUri: Uri, packageName: String? = null): Boolean {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(folderUri, DocumentsContract.Document.MIME_TYPE_DIR)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!packageName.isNullOrBlank()) setPackage(packageName)
        }
        return try {
            context.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            false
        } catch (e: Exception) {
            Log.w(TAG, "Klasör açma niyeti başarısız (${packageName ?: "genel"}): ${e.message}")
            false
        }
    }

    /** Kullanıcıya gösterilecek çıktı klasörü etiketi (Toast mesajları için). */
    private fun outputFolderLabel(context: Context, treeUri: String?): String {
        if (!treeUri.isNullOrBlank()) {
            val parsed = try {
                Uri.parse(treeUri)
            } catch (_: Exception) {
                null
            }
            if (parsed != null) treeDisplayLabel(context, parsed)?.let { return it }
        }
        val storageLabel = context.getString(R.string.storage_internal_label)
        return "$storageLabel/${Environment.DIRECTORY_MOVIES}/$OUTPUT_SUBDIR"
    }


    /** Tek çıktı videosunu oynatıcıda açar. */
    fun openVideo(context: Context, ref: OutputRef): Boolean {
        val uri = shareableUri(context, ref) ?: return false
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun isOwnCacheFile(file: File): Boolean {
        val name = file.name
        return name.startsWith("mkf_") || name.endsWith(".tmp.mp4")
    }

    /** Sahipsiz geçici dosyaları temizler (açılışta çağrılır); temizlenen baytı döner. */
    fun cleanupCache(context: Context): Long {
        var freed = 0L
        val dir = context.cacheDir
        dir.listFiles()?.forEach { file ->
            if (isOwnCacheFile(file)) {
                freed += if (file.isDirectory) file.walkBottomUp().sumOf { it.length() } else file.length()
                try {
                    file.deleteRecursively()
                } catch (_: Exception) {
                    // yoksay
                }
            }
        }
        return freed
    }

    /** Geçici önbellek kullanımı (MB gösterimi için). */
    fun cacheSizeBytes(context: Context): Long {
        val dir = context.cacheDir
        return try {
            dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        } catch (_: Exception) {
            0L
        }
    }

    /**
     * Dönüşüm öncesi tahmini boş alan kontrolü:
     *  - önbellek: girdi kopyası + geçici çıktı için %20 pay + 50 MB
     *  - özel çıktı klasörü seçiliyse o birimin boş alanı (bilinebiliyorsa) + FAT32 4 GB uyarısı
     */
    fun checkFreeSpace(
        context: Context,
        totalInputBytes: Long,
        outputTreeUri: String? = null,
        outputFactor: Long = 1L
    ): SpaceCheck {
        val cacheNeeded = (totalInputBytes * (0.2 + outputFactor)).toLong() + 50L * 1024L * 1024L
        val cacheAvailable = try {
            context.cacheDir.usableSpace
        } catch (_: Exception) {
            0L
        }
        val outputNeeded = totalInputBytes * outputFactor
        var outputAvailable = -1L
        var fat32Risk = false
        if (!outputTreeUri.isNullOrBlank()) {
            val uri = try {
                Uri.parse(outputTreeUri)
            } catch (_: Exception) {
                null
            }
            if (uri != null) {
                outputAvailable = availableBytesForTree(uri)
                fat32Risk = !isPrimaryTree(uri) && outputNeeded > FAT32_MAX_FILE_BYTES
            }
        }
        val cacheOk = cacheAvailable >= cacheNeeded
        val outputOk = outputAvailable < 0L || outputAvailable >= outputNeeded
        return SpaceCheck(
            ok = cacheOk && outputOk && !fat32Risk,
            neededBytes = cacheNeeded,
            availableBytes = cacheAvailable,
            cacheNeededBytes = cacheNeeded,
            cacheAvailableBytes = cacheAvailable,
            outputNeededBytes = outputNeeded,
            outputAvailableBytes = outputAvailable,
            fat32Risk = fat32Risk
        )
    }

    /** Dosya son değiştirme zamanını yerel LocalDateTime'a çevirir. */
    fun localDateTimeFromMillis(ms: Long): LocalDateTime? {
        if (ms <= 0L) return null
        return try {
            LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(ms), java.time.ZoneId.systemDefault())
        } catch (_: Exception) {
            null
        }
    }
}
