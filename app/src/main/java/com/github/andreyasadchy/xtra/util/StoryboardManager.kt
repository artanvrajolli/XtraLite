package com.github.andreyasadchy.xtra.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.github.andreyasadchy.xtra.util.NetworkUtils.executeAsync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

data class StoryboardSpec(
    val width: Int,
    val height: Int,
    val count: Int,
    val rows: Int,
    val cols: Int,
    val intervalSeconds: Double,
    val imageUrls: List<String>,
)

data class StoryboardTile(
    val imageUrl: String,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
)

class StoryboardManager {

    private val sheetCache = object : LruCache<String, Bitmap>(6) {}
    @Volatile
    private var loadedUrl: String? = null
    @Volatile
    private var currentSpec: StoryboardSpec? = null

    suspend fun load(animatedPreviewUrl: String?, okHttpClient: OkHttpClient) {
        if (animatedPreviewUrl.isNullOrBlank() || animatedPreviewUrl == loadedUrl) return
        loadedUrl = animatedPreviewUrl
        currentSpec = withContext(Dispatchers.IO) {
            val infoUrl = deriveInfoJsonUrl(animatedPreviewUrl)
            val baseDir = animatedPreviewUrl.substringBeforeLast('/') + "/"
            val parsed = if (infoUrl != null) {
                try {
                    okHttpClient.newCall(Request.Builder().url(infoUrl).build()).executeAsync().use { resp ->
                        if (resp.isSuccessful) {
                            parseStoryboardSpecs(resp.body.string(), baseDir)
                        } else null
                    }
                } catch (_: Exception) {
                    null
                }
            } else null
            parsed ?: fallbackStripSpec(animatedPreviewUrl)
        }
    }

    suspend fun getFrame(positionMs: Long, durationMs: Long, okHttpClient: OkHttpClient): Bitmap? {
        val spec = currentSpec ?: return null
        val tile = tileForPosition(spec, positionMs, durationMs) ?: return null
        val sheet = sheetCache.get(tile.imageUrl) ?: withContext(Dispatchers.IO) {
            try {
                okHttpClient.newCall(Request.Builder().url(tile.imageUrl).build()).executeAsync().use { resp ->
                    if (resp.isSuccessful) {
                        val bytes = resp.body.bytes()
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { bmp ->
                            sheetCache.put(tile.imageUrl, bmp)
                        }
                    } else null
                }
            } catch (_: Exception) {
                null
            }
        } ?: return null

        val safeWidth = if (spec.width > 0) spec.width else (sheet.width / spec.cols.coerceAtLeast(1))
        val safeHeight = if (spec.height > 0) spec.height else (sheet.height / spec.rows.coerceAtLeast(1))
        val col = if (spec.width > 0) tile.x / spec.width else tile.x
        val row = if (spec.height > 0) tile.y / spec.height else tile.y
        val x = (col * safeWidth).coerceIn(0, (sheet.width - 1).coerceAtLeast(0))
        val y = (row * safeHeight).coerceIn(0, (sheet.height - 1).coerceAtLeast(0))
        val w = safeWidth.coerceAtMost(sheet.width - x)
        val h = safeHeight.coerceAtMost(sheet.height - y)
        if (w <= 0 || h <= 0) return null
        return try {
            Bitmap.createBitmap(sheet, x, y, w, h)
        } catch (_: Exception) {
            null
        }
    }

    fun clear() {
        loadedUrl = null
        currentSpec = null
        sheetCache.evictAll()
    }

    companion object {
        private val STRIP_SUFFIX_REGEX = Regex("-strip-\\d+\\.(?:jpg|jpeg|webp|png)$", RegexOption.IGNORE_CASE)

        fun deriveInfoJsonUrl(animatedPreviewUrl: String): String? {
            if (!STRIP_SUFFIX_REGEX.containsMatchIn(animatedPreviewUrl)) return null
            return STRIP_SUFFIX_REGEX.replace(animatedPreviewUrl, "-info.json")
        }

        fun fallbackStripSpec(animatedPreviewUrl: String): StoryboardSpec {
            // Twitch's -strip-0.jpg is a 1x10 vertical strip spanning the full VOD duration.
            return StoryboardSpec(
                width = 0,
                height = 0,
                count = 10,
                rows = 10,
                cols = 1,
                intervalSeconds = 0.0,
                imageUrls = listOf(animatedPreviewUrl),
            )
        }

        fun parseStoryboardSpecs(jsonText: String, baseDir: String): StoryboardSpec? {
            return try {
                val arr = Json.parseToJsonElement(jsonText).jsonArray
                if (arr.isEmpty()) return null
                var chosen = arr[0].jsonObject
                for (element in arr) {
                    val obj = element.jsonObject
                    val quality = obj["quality"]?.jsonPrimitive?.content
                    if (quality.equals("low", ignoreCase = true)) {
                        chosen = obj
                        break
                    }
                }
                val imagesArr = chosen["images"]?.jsonArray ?: return null
                val images = imagesArr.mapNotNull { elem ->
                    elem.jsonPrimitive.content.takeIf { it.isNotBlank() }?.let { name ->
                        if (name.startsWith("http")) name else baseDir + name
                    }
                }
                if (images.isEmpty()) return null
                val rows = chosen["rows"]?.jsonPrimitive?.intOrNull ?: 0
                val cols = chosen["cols"]?.jsonPrimitive?.intOrNull ?: 0
                val count = chosen["count"]?.jsonPrimitive?.intOrNull ?: 0
                val interval = chosen["interval"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                if (rows <= 0 || cols <= 0 || count <= 0) return null
                StoryboardSpec(
                    width = chosen["width"]?.jsonPrimitive?.intOrNull ?: 0,
                    height = chosen["height"]?.jsonPrimitive?.intOrNull ?: 0,
                    count = count,
                    rows = rows,
                    cols = cols,
                    intervalSeconds = interval,
                    imageUrls = images,
                )
            } catch (_: Exception) {
                null
            }
        }

        fun tileForPosition(spec: StoryboardSpec, positionMs: Long, durationMs: Long): StoryboardTile? {
            if (spec.count <= 0 || spec.rows <= 0 || spec.cols <= 0 || spec.imageUrls.isEmpty()) return null
            val frameIndex = if (spec.intervalSeconds > 0.0) {
                ((positionMs.coerceAtLeast(0L) / 1000.0) / spec.intervalSeconds).toInt()
            } else if (durationMs > 0L) {
                ((positionMs.coerceAtLeast(0L).toDouble() / durationMs.toDouble()) * spec.count).toInt()
            } else {
                0
            }.coerceIn(0, spec.count - 1)
            val perSheet = spec.rows * spec.cols
            val sheetIndex = (frameIndex / perSheet).coerceIn(0, spec.imageUrls.lastIndex)
            val indexInSheet = frameIndex % perSheet
            val row = indexInSheet / spec.cols
            val col = indexInSheet % spec.cols
            val x = if (spec.width > 0) col * spec.width else col
            val y = if (spec.height > 0) row * spec.height else row
            return StoryboardTile(
                imageUrl = spec.imageUrls[sheetIndex],
                x = x,
                y = y,
                width = spec.width,
                height = spec.height,
            )
        }
    }
}
