package com.albus.minicameramp4fixer.core

import android.graphics.Bitmap
import android.util.LruCache

/**
 * Bellek sınırlı küçük resim önbelleği (android.util.LruCache).
 * Boyut, bitmap'lerin gerçek bayt cinsinden boyutuna göre hesaplanır.
 */
object ThumbnailCache {
    private const val MAX_BYTES = 16 * 1024 * 1024

    private val cache = object : LruCache<String, Bitmap>(MAX_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount.coerceAtLeast(1)
    }

    fun get(key: String): Bitmap? = cache.get(key)

    fun put(key: String, bitmap: Bitmap) {
        if (bitmap.byteCount in 1..(MAX_BYTES / 4)) cache.put(key, bitmap)
    }

    fun remove(key: String) {
        cache.remove(key)
    }

    fun evictAll() {
        cache.evictAll()
    }
}