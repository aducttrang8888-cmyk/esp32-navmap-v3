package com.esp32.navmapv3

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.Executors

class TileCacheManager(private val onTileLoaded: (() -> Unit)? = null) {
    private val cache = object : LruCache<String, Bitmap>(72) {}
    private val inFlight = Collections.synchronizedSet(HashSet<String>())
    private val executor = Executors.newFixedThreadPool(4)

    @Volatile
    var loadedCount: Int = 0
        private set

    fun getTile(z: Int, x: Int, y: Int, darkStyle: Boolean): Bitmap? {
        val maxTile = 1 shl z
        if (y < 0 || y >= maxTile) return null
        val wrappedX = ((x % maxTile) + maxTile) % maxTile
        val prefix = if (darkStyle) "d" else "l"
        val key = "$prefix/$z/$wrappedX/$y"

        cache.get(key)?.let { if (!it.isRecycled) return it }

        if (inFlight.add(key)) {
            executor.execute {
                try {
                    val sub = arrayOf("a", "b", "c")[(wrappedX + y) % 3]
                    val primaryUrl = if (darkStyle) {
                        "https://$sub.basemaps.cartocdn.com/dark_all/$z/$wrappedX/$y.png"
                    } else {
                        "https://$sub.basemaps.cartocdn.com/rastertiles/voyager/$z/$wrappedX/$y.png"
                    }
                    val bmp = downloadBitmap(primaryUrl)
                        ?: downloadBitmap("https://tile.openstreetmap.org/$z/$wrappedX/$y.png")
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
                connectTimeout = 5500
                readTimeout = 5500
                setRequestProperty("User-Agent", "ESP32NavMapV3/3.0 (DIY-Embedded-Student)")
            }
            if (conn.responseCode != 200) return null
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
