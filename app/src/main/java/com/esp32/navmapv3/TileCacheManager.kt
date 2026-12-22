package com.esp32.navmapv3

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.Executors

class TileCacheManager(private val onTileLoaded: (() -> Unit)? = null) {
    private val cache = object : LruCache<String, Bitmap>(96) {}
    private val inFlight = Collections.synchronizedSet(HashSet<String>())
    private val executor = Executors.newFixedThreadPool(4)

    @Volatile
    var loadedCount: Int = 0
        private set

    fun getTile(z: Int, x: Int, y: Int, darkStyle: Boolean = false): Bitmap? {
        val maxTile = 1 shl z
        if (y < 0 || y >= maxTile) return null
        val wrappedX = ((x % maxTile) + maxTile) % maxTile
        val key = "$z/$wrappedX/$y"

        cache.get(key)?.let { if (!it.isRecycled) return it }

        if (inFlight.add(key)) {
            executor.execute {
                try {
                    val bmp =
                        downloadBitmap("https://tile.openstreetmap.org/$z/$wrappedX/$y.png")
                            ?: downloadBitmap("https://server.arcgisonline.com/ArcGIS/rest/services/World_Street_Map/MapServer/tile/$z/$y/$wrappedX")
                            ?: downloadBitmap("https://a.tile.openstreetmap.fr/osmfr/$z/$wrappedX/$y.png")
                    if (bmp != null) {
                        cache.put(key, bmp)
                        loadedCount++
                        onTileLoaded?.invoke()
                    }
                } catch (_: Exception) {
                } finally {
                    inFlight.remove(key)
                }
            }
        }
        return null
    }

    private fun downloadBitmap(urlStr: String): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("User-Agent", "ESP32NavMapV3/3.1 (Android; Contact: diy-navmap-student)")
                setRequestProperty("Accept", "image/png,image/jpeg,image/*")
            }
            if (conn.responseCode != 200) return null
            val contentType = conn.contentType.orEmpty().lowercase()
            if (contentType.isNotEmpty() && !contentType.startsWith("image/")) return null
            conn.inputStream.use { BitmapFactory.decodeStream(it) }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    fun shutdown() {
        executor.shutdownNow()
        cache.evictAll()
    }
}
