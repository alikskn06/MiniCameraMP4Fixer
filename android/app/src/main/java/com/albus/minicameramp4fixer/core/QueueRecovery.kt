package com.albus.minicameramp4fixer.core

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * Bekleyen kuyruğun kalıcı izinli URI'lerini SharedPreferences'ta hafif JSON olarak saklar.
 * Uygulama çökerse/kapatılırsa kuyruk "Kuyruğu Kurtar" ile geri yüklenebilir.
 * Yalnızca kalıcı okuma izni (`takePersistableUriPermission`) bulunan URI'ler saklanır.
 */
object QueueRecovery {
    private const val KEY_QUEUE_JSON = "recovered_queue_json"
    private const val FIELD_URI = "uri"
    private const val FIELD_NAME = "name"
    private const val FIELD_ROTATE = "rotate"
    private const val FIELD_SIZE = "size"
    private const val FIELD_MODIFIED = "modified"

    data class SavedEntry(
        val uri: Uri,
        val displayName: String,
        val rotateOverride: Int?,
        val sizeBytes: Long = 0L,
        val lastModifiedMs: Long = 0L
    )

    private fun prefs(context: Context) =
        context.getSharedPreferences(LocaleHelper.PREFS_NAME, Context.MODE_PRIVATE)

    fun save(context: Context, items: List<QueueItem>) {
        try {
            val arr = JSONArray()
            items.forEach { item ->
                if (!item.needsConversion) return@forEach
                if (!hasPersistedAccess(context, item.uri)) return@forEach
                val obj = JSONObject()
                obj.put(FIELD_URI, item.uri.toString())
                obj.put(FIELD_NAME, item.displayName)
                item.rotateOverride?.let { obj.put(FIELD_ROTATE, it) }
                obj.put(FIELD_SIZE, item.sizeBytes)
                obj.put(FIELD_MODIFIED, item.lastModifiedMs)
                arr.put(obj)
            }
            val e = prefs(context).edit()
            if (arr.length() == 0) e.remove(KEY_QUEUE_JSON) else e.putString(KEY_QUEUE_JSON, arr.toString())
            e.apply()
        } catch (_: Exception) {
            // yoksay: kurtarma kaydı kritik değil
        }
    }

    fun load(context: Context): List<SavedEntry> {
        val raw = try {
            prefs(context).getString(KEY_QUEUE_JSON, null)
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        val out = mutableListOf<SavedEntry>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val uriText = obj.optString(FIELD_URI, "")
                if (uriText.isBlank()) continue
                val name = obj.optString(FIELD_NAME, "").ifBlank { uriText.substringAfterLast('/') }
                val rotate = if (obj.has(FIELD_ROTATE)) obj.optInt(FIELD_ROTATE, 0) else null
                val uri = try {
                    Uri.parse(uriText)
                } catch (_: Exception) {
                    null
                } ?: continue
                out += SavedEntry(uri, name, rotate, obj.optLong(FIELD_SIZE, 0L), obj.optLong(FIELD_MODIFIED, 0L))
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return out
    }

    /** Uygulamanın kendi kopyaladığı video (Kameradan Aktar) izin gerektirmez. */
    private fun isOwnMedia(context: Context, uri: Uri): Boolean {
        if (uri.scheme == "file") return true
        if (uri.authority != MediaStore.AUTHORITY || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return try {
            context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME), null, null, null)
                ?.use { it.moveToFirst() && it.getString(0) == context.packageName } == true
        } catch (_: Exception) {
            false
        }
    }

    /** URI için kalıcı okuma izni var mı? (ağaç izni altındaki alt belgeler dahil) */
    private fun hasPersistedAccess(context: Context, uri: Uri): Boolean {
        if (isOwnMedia(context, uri)) return true
        val perms = try {
            context.contentResolver.persistedUriPermissions
        } catch (_: Exception) {
            return false
        }
        val text = uri.toString()
        for (p in perms) {
            if (!p.isReadPermission) continue
            if (p.uri == uri) return true
            val treeId = try {
                DocumentsContract.getTreeDocumentId(p.uri)
            } catch (_: Exception) {
                null
            } ?: continue
            if (text.contains("/tree/${Uri.encode(treeId)}")) return true
        }
        return false
    }
}