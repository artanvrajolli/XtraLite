package com.github.andreyasadchy.xtra.util

import android.content.ContentResolver
import android.content.Context
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import androidx.core.content.edit
import androidx.core.net.toUri
import com.github.andreyasadchy.xtra.XtraApp
import com.github.andreyasadchy.xtra.model.VideoPosition
import com.github.andreyasadchy.xtra.model.ui.Game
import com.github.andreyasadchy.xtra.model.ui.OfflineVideo
import com.github.andreyasadchy.xtra.repository.OfflineVideosRepository
import com.github.andreyasadchy.xtra.util.m3u8.PlaylistUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Calendar
import kotlin.time.Instant

object PassiveFeatures {

    private const val LEGACY_CHANNEL_SPEEDS_PREFS = "channel_speeds"
    const val CHANNEL_SPEED_PREFIX = "channel_speed_"
    const val WATCHED_THRESHOLD_RATIO = 0.90
    const val COMPLETED_THRESHOLD_RATIO = 0.95
    const val RESUME_REWIND_MIN_PAUSE_MS = 5_000L

    /** Returns true if [nowMinutes] (0..1439) falls inside the [startMinutes]..[endMinutes] quiet window. */
    fun isInQuietHours(nowMinutes: Int, startMinutes: Int, endMinutes: Int): Boolean {
        val now = ((nowMinutes % 1440) + 1440) % 1440
        val start = ((startMinutes % 1440) + 1440) % 1440
        val end = ((endMinutes % 1440) + 1440) % 1440
        if (start == end) return false
        return if (start < end) {
            now in start until end
        } else {
            now >= start || now < end
        }
    }

    fun isCurrentlyInQuietHours(context: Context): Boolean {
        val prefs = context.prefs()
        if (!prefs.getBoolean(C.LIVE_NOTIFICATIONS_QUIET_HOURS, false)) return false
        val cal = Calendar.getInstance()
        val nowMinutes = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val start = prefs.getInt(C.LIVE_NOTIFICATIONS_QUIET_START, 23 * 60)
        val end = prefs.getInt(C.LIVE_NOTIFICATIONS_QUIET_END, 7 * 60)
        return isInQuietHours(nowMinutes, start, end)
    }

    /** Returns a volume multiplier in [0f, 1f] for the sleep timer fade-out window. */
    fun sleepTimerFadeScale(timeLeftMs: Long, fadeDurationMs: Long): Float {
        if (fadeDurationMs <= 0L || timeLeftMs >= fadeDurationMs) return 1f
        if (timeLeftMs <= 0L) return 0f
        return (timeLeftMs.toFloat() / fadeDurationMs.toFloat()).coerceIn(0f, 1f)
    }

    /** Computes the position after subtracting the auto-resume rewind buffer. */
    fun applyResumeRewind(positionMs: Long, rewindSeconds: Int): Long {
        if (positionMs <= 0L || rewindSeconds <= 0) return positionMs.coerceAtLeast(0L)
        return (positionMs - rewindSeconds * 1000L).coerceAtLeast(0L)
    }

    /** Returns true when a VOD with [durationSeconds] has been watched to at least 90%. */
    fun isVideoWatched(positionMs: Long?, durationSeconds: Int?): Boolean {
        if (positionMs == null || durationSeconds == null || durationSeconds <= 0) return false
        return positionMs >= (durationSeconds * 1000L * WATCHED_THRESHOLD_RATIO).toLong()
    }

    /** Returns true when a video with [durationMs] has been watched to at least 95%. */
    fun isVideoCompleted(positionMs: Long?, durationMs: Long?): Boolean {
        if (positionMs == null || durationMs == null || durationMs <= 0L) return false
        return positionMs >= (durationMs * COMPLETED_THRESHOLD_RATIO).toLong()
    }

    /** Computes remaining playback time in milliseconds, adjusted for [speed]. */
    fun remainingDurationMs(positionMs: Long, durationMs: Long, speed: Float): Long {
        if (durationMs <= 0L) return 0L
        val rawRemaining = (durationMs - positionMs).coerceAtLeast(0L)
        val safeSpeed = speed.takeIf { it > 0.05f } ?: 1f
        return (rawRemaining / safeSpeed).toLong()
    }

    /** Formats [minutesFromMidnight] (0..1439) as HH:mm or h:mm AM/PM according to [is24Hour]. */
    fun formatMinutesOfDay(minutesFromMidnight: Int, is24Hour: Boolean): String {
        val clamped = ((minutesFromMidnight % 1440) + 1440) % 1440
        val hour = clamped / 60
        val minute = clamped % 60
        return if (is24Hour) {
            "%02d:%02d".format(hour, minute)
        } else {
            val amPm = if (hour < 12) "AM" else "PM"
            val hour12 = when {
                hour == 0 -> 12
                hour > 12 -> hour - 12
                else -> hour
            }
            "%d:%02d %s".format(hour12, minute, amPm)
        }
    }

    fun channelSpeedPrefKey(channelKey: String): String {
        return "$CHANNEL_SPEED_PREFIX${channelKey.lowercase()}"
    }

    fun getChannelSpeed(context: Context, channelKey: String?): Float {
        val prefs = context.prefs()
        val fallback = prefs.getFloat(C.PLAYER_SPEED, 1f)
        if (!prefs.getBoolean(C.PLAYER_REMEMBER_CHANNEL_SPEED, true) || channelKey.isNullOrBlank()) {
            return fallback
        }
        val key = channelSpeedPrefKey(channelKey)
        if (prefs.contains(key)) {
            return prefs.getFloat(key, fallback)
        }
        // Transparent one-time migration from legacy separate SharedPreferences file so backups include speeds.
        val legacyPrefs = context.getSharedPreferences(LEGACY_CHANNEL_SPEEDS_PREFS, Context.MODE_PRIVATE)
        val normalized = channelKey.lowercase()
        return if (legacyPrefs.contains(normalized)) {
            val speed = legacyPrefs.getFloat(normalized, fallback)
            prefs.edit { putFloat(key, speed) }
            legacyPrefs.edit { remove(normalized) }
            speed
        } else {
            fallback
        }
    }

    fun saveChannelSpeed(context: Context, channelKey: String?, speed: Float) {
        val prefs = context.prefs()
        if (prefs.getBoolean(C.PLAYER_REMEMBER_CHANNEL_SPEED, true) && !channelKey.isNullOrBlank()) {
            prefs.edit {
                putFloat(channelSpeedPrefKey(channelKey), speed)
            }
        } else {
            prefs.edit { putFloat(C.PLAYER_SPEED, speed) }
        }
    }

    suspend fun setVideoWatched(context: Context, videoId: String?, durationSeconds: Int?, watched: Boolean) {
        val id = videoId?.toLongOrNull() ?: return
        val repo = (context.applicationContext as XtraApp).xtraModule.playerRepository
        if (watched) {
            val durMs = (durationSeconds?.takeIf { it > 0 }?.times(1000L)) ?: return
            repo.saveVideoPosition(VideoPosition(id, durMs))
        } else {
            repo.deleteVideoPosition(id)
        }
    }

    suspend fun setOfflineVideoWatched(context: Context, offlineVideoId: Int, durationMs: Long?, watched: Boolean) {
        val repo = (context.applicationContext as XtraApp).xtraModule.offlineVideosRepository
        if (watched) {
            val durMs = durationMs?.takeIf { it > 0L } ?: return
            repo.updatePosition(offlineVideoId, durMs)
        } else {
            repo.deletePosition(offlineVideoId)
        }
    }

    /**
     * Checks an HLS media playlist text for active Twitch stitched-ad markers at the live edge,
     * mirroring ExoPlayerService.checkPlaylist for the MediaPlayer fallback engine.
     */
    fun hasTwitchAdMarkers(mediaPlaylistText: String): Boolean {
        if (mediaPlaylistText.isBlank()) return false
        var lastExtInfTitle: String? = null
        var lastProgramDateTimeMs: Long? = null
        val adRanges = mutableListOf<Pair<Long, Long>>()

        mediaPlaylistText.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            when {
                line.startsWith("#EXTINF:") -> {
                    val afterComma = line.substringAfter(',', "").trim()
                    lastExtInfTitle = afterComma.substringBefore('|').trim()
                }
                line.startsWith("#EXT-X-PROGRAM-DATE-TIME:") -> {
                    val iso = line.substringAfter("#EXT-X-PROGRAM-DATE-TIME:").trim()
                    Instant.parseOrNull(iso)?.toEpochMilliseconds()?.let { lastProgramDateTimeMs = it }
                }
                line.startsWith("#EXT-X-DATERANGE:") -> {
                    val isAdRange = line.contains("ID=\"stitched-ad-") ||
                            line.contains("CLASS=\"twitch-stitched-ad\"") ||
                            line.contains("X-TV-TWITCH-AD-")
                    if (isAdRange) {
                        val startIso = Regex("START-DATE=\"([^\"]+)\"").find(line)?.groupValues?.get(1)
                        val startMs = startIso?.let { Instant.parseOrNull(it)?.toEpochMilliseconds() }
                        if (startMs != null) {
                            val endIso = Regex("END-DATE=\"([^\"]+)\"").find(line)?.groupValues?.get(1)
                            val endMs = endIso?.let { Instant.parseOrNull(it)?.toEpochMilliseconds() }
                                ?: Regex("(?:PLANNED-)?DURATION=([0-9.]+)").find(line)?.groupValues?.get(1)?.toDoubleOrNull()?.let {
                                    startMs + (it * 1000.0).toLong()
                                }
                            if (endMs != null) {
                                adRanges.add(startMs to endMs)
                            }
                        }
                    }
                }
            }
        }

        if (lastExtInfTitle == "Amazon" || lastExtInfTitle == "Adform" || lastExtInfTitle == "DCM") {
            return true
        }
        val pdt = lastProgramDateTimeMs ?: return false
        return adRanges.any { (start, end) -> pdt in start..<end }
    }

    /** Deletes an offline video's media files (when [keepFiles] is false) and its database row. */
    suspend fun deleteOfflineVideo(
        context: Context,
        offlineVideosRepository: OfflineVideosRepository,
        video: OfflineVideo,
        keepFiles: Boolean = false,
        onProgress: ((progress: Int, maxProgress: Int) -> Unit)? = null,
    ) = withContext(Dispatchers.IO) {
        val videoUrl = video.url
        if (videoUrl != null && !keepFiles) {
            if (videoUrl.toUri().scheme == ContentResolver.SCHEME_CONTENT) {
                if (videoUrl.endsWith(".m3u8")) {
                    val videoDirectoryUri = videoUrl.substringBeforeLast("%2F")
                    val playlist = try {
                        context.contentResolver.openInputStream(videoUrl.toUri())?.use {
                            PlaylistUtils.parseMediaPlaylist(it)
                        }
                    } catch (_: Exception) {
                        null
                    }
                    val tracksToDelete = playlist?.segments?.toMutableSet() ?: mutableSetOf()
                    val playlists = offlineVideosRepository.getPlaylists().mapNotNull { item ->
                        item.url?.takeIf {
                            it.toUri().scheme == ContentResolver.SCHEME_CONTENT
                                && it.substringBeforeLast("%2F") == videoDirectoryUri
                                && it != videoUrl
                        }
                    }
                    playlists.forEach { uri ->
                        try {
                            val p = context.contentResolver.openInputStream(uri.toUri())?.use {
                                PlaylistUtils.parseMediaPlaylist(it)
                            }
                            if (p != null) {
                                tracksToDelete.removeAll(p.segments.toSet())
                            }
                        } catch (_: Exception) {
                        }
                    }
                    val max = tracksToDelete.size
                    onProgress?.invoke(0, max)
                    var done = 0
                    tracksToDelete.forEach {
                        try {
                            DocumentsContract.deleteDocument(context.contentResolver, it.uri.toUri())
                        } catch (_: Exception) {
                        }
                        done += 1
                        onProgress?.invoke(done, max)
                    }
                    try {
                        DocumentsContract.deleteDocument(context.contentResolver, videoUrl.toUri())
                    } catch (_: Exception) {
                    }
                    if (playlists.isEmpty()) {
                        try {
                            DocumentsContract.deleteDocument(context.contentResolver, videoDirectoryUri.toUri())
                        } catch (_: Exception) {
                        }
                    }
                } else {
                    try {
                        DocumentsContract.deleteDocument(context.contentResolver, videoUrl.toUri())
                    } catch (_: Exception) {
                    }
                }
                video.chatUrl?.let {
                    try {
                        DocumentsContract.deleteDocument(context.contentResolver, it.toUri())
                    } catch (_: Exception) {
                    }
                }
            } else {
                val playlistFile = File(videoUrl)
                if (playlistFile.exists()) {
                    if (videoUrl.endsWith(".m3u8")) {
                        val directory = playlistFile.parentFile
                        if (directory != null) {
                            val playlists = directory.listFiles { it.extension == "m3u8" && it != playlistFile }
                            if (playlists != null) {
                                val playlist = try {
                                    PlaylistUtils.parseMediaPlaylist(playlistFile.inputStream())
                                } catch (_: Exception) {
                                    null
                                }
                                val tracksToDelete = playlist?.segments?.toMutableSet() ?: mutableSetOf()
                                playlists.forEach { file ->
                                    try {
                                        val p = PlaylistUtils.parseMediaPlaylist(file.inputStream())
                                        tracksToDelete.removeAll(p.segments.toSet())
                                    } catch (_: Exception) {
                                    }
                                }
                                val max = tracksToDelete.size
                                onProgress?.invoke(0, max)
                                var done = 0
                                tracksToDelete.forEach {
                                    File(it.uri).delete()
                                    done += 1
                                    onProgress?.invoke(done, max)
                                }
                                playlistFile.delete()
                                if (playlists.isEmpty()) {
                                    directory.deleteRecursively()
                                }
                            }
                        }
                    } else {
                        playlistFile.delete()
                    }
                }
                video.chatUrl?.let { File(it).delete() }
            }
        }
        offlineVideosRepository.delete(video)
    }

    /** Returns true if a download with [downloadDateMs] is older than [maxAgeDays] days at [nowMs]. */
    fun isDownloadExpired(downloadDateMs: Long?, maxAgeDays: Int, nowMs: Long): Boolean {
        if (downloadDateMs == null || maxAgeDays <= 0) return false
        return nowMs - downloadDateMs >= maxAgeDays * 86_400_000L
    }

    /**
     * Splits a 0..200% volume setting into player gain (0f..1f) and LoudnessEnhancer gain in millibels (0..1500 mB).
     */
    fun splitVolumeAndBoost(percent: Int): Pair<Float, Int> {
        val clamped = percent.coerceIn(0, 200)
        return if (clamped <= 100) {
            (clamped / 100f) to 0
        } else {
            1f to ((clamped - 100) * 15)
        }
    }

    /** Returns the active chapter at [positionMs], or null if [chapters] is empty. */
    fun findChapterAtPosition(chapters: List<Game>?, positionMs: Long): Game? {
        if (chapters.isNullOrEmpty()) return null
        val sorted = chapters.filter { it.vodPosition != null }.sortedBy { it.vodPosition }
        return sorted.lastOrNull { (it.vodPosition?.toLong() ?: 0L) <= positionMs } ?: sorted.firstOrNull()
    }

    data class StorageSummary(
        val downloadCount: Int,
        val usedBytes: Long,
        val freeBytes: Long,
    )

    suspend fun computeDownloadStorageSummary(
        context: Context,
        offlineVideosRepository: OfflineVideosRepository,
    ): StorageSummary = withContext(Dispatchers.IO) {
        val videos = offlineVideosRepository.getDownloadedList()
        val seenDirs = mutableSetOf<String>()
        var totalUsed = 0L
        videos.forEach { video ->
            val url = video.url
            var size = 0L
            if (!url.isNullOrBlank() && url.toUri().scheme != ContentResolver.SCHEME_CONTENT) {
                val file = File(url)
                if (file.exists()) {
                    if (url.endsWith(".m3u8")) {
                        val dir = file.parentFile
                        if (dir != null && seenDirs.add(dir.absolutePath)) {
                            size = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                        }
                    } else {
                        size = file.length()
                    }
                }
            }
            if (size <= 0L && video.bytes > 0L) {
                size = video.bytes
            }
            totalUsed += size
        }
        val freeBytes = try {
            val dir = context.getExternalFilesDir(".downloads") ?: Environment.getDataDirectory()
            StatFs(dir.absolutePath).availableBytes
        } catch (_: Exception) {
            0L
        }
        StorageSummary(videos.size, totalUsed, freeBytes)
    }
}
