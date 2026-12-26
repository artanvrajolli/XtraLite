package com.github.andreyasadchy.xtra.ui.player

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.LoudnessEnhancer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.text.format.Formatter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TrafficStats
import android.net.http.HttpEngine
import android.net.http.ProxyOptions
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import android.view.KeyEvent
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import com.github.andreyasadchy.xtra.R
import com.github.andreyasadchy.xtra.XtraApp
import com.github.andreyasadchy.xtra.model.VideoPosition
import com.github.andreyasadchy.xtra.model.VideoQuality
import com.github.andreyasadchy.xtra.model.ui.CustomProxy
import com.github.andreyasadchy.xtra.model.ui.StreamProxy
import com.github.andreyasadchy.xtra.model.ui.Video
import com.github.andreyasadchy.xtra.ui.main.MainActivity
import com.github.andreyasadchy.xtra.util.C
import com.github.andreyasadchy.xtra.util.MediaButtonReceiver
import com.github.andreyasadchy.xtra.util.NetworkUtils
import com.github.andreyasadchy.xtra.util.NetworkUtils.executeAsync
import com.github.andreyasadchy.xtra.util.PassiveFeatures
import com.github.andreyasadchy.xtra.util.TwitchApiHelper
import com.github.andreyasadchy.xtra.util.prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import okhttp3.Credentials
import okhttp3.Request
import org.chromium.net.CronetEngine
import org.chromium.net.CronetProvider
import org.chromium.net.QuicOptions
import org.json.JSONArray
import org.json.JSONException
import java.io.FileInputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.Timer
import kotlin.concurrent.schedule
import kotlin.concurrent.scheduleAtFixedRate
import kotlin.time.Duration.Companion.milliseconds

class MediaPlayerService : BasePlaybackService() {

    var player: MediaPlayer? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var session: MediaSession? = null
    private var notificationManager: NotificationManager? = null
    private var artworkUri: String? = null
    private var cachedBitmap: Bitmap? = null
    private var bitmapLoadJob: Job? = null
    private var showStreamNotificationSeekbar = true

    private var dynamicsProcessing: DynamicsProcessing? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var currentVolumePercent = 100
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var pausedByHeadsetDisconnectAtMs = 0L
    private var sleepTimer: Timer? = null
    private var sleepTimerEndTime = 0L
    private var sleepTimerFadeJob: Job? = null
    private var sleepTimerFadeMultiplier = 1f
    private var lastSavedPosition: Long? = null
    private var savePositionTimer: Timer? = null
    private var stopServiceTimer: Timer? = null
    private var pausedAtElapsedMs = 0L
    private var lastIsCellular: Boolean? = null
    private var networkSwitchCallback: ConnectivityManager.NetworkCallback? = null
    private var batteryReceiver: BroadcastReceiver? = null
    private var lowBatteryPausedTriggered = false
    private var pendingDeleteOfflineVideoId: Int? = null
    private var completionHandled = false
    var streamStatus = StreamStatus.NORMAL
        private set
    private var bufferingPillJob: Job? = null
    private var offlineReconnectJob: Job? = null
    private var adAudioActive = false
    var adAudioModeActive: String? = null
        private set
    private var adPollJob: Job? = null
    private var dataUsageJob: Job? = null
    private var sessionBytes = 0L
    private var lastTrafficUidBytes = -1L

    var seekPosition: Long? = null
    var startPlayer = true
    private var customProxyList: List<CustomProxy>? = null
    private var streamProxyList: List<StreamProxy>? = null
    private var backupQualities: List<String>? = null
    private var created = false

    interface PlayerListener {
        fun onPrepared(player: MediaPlayer)
        fun onSeekComplete(player: MediaPlayer)
        fun onCompletion(player: MediaPlayer)
        fun onInfo(player: MediaPlayer, what: Int, extra: Int)
        fun onVideoSizeChanged(player: MediaPlayer, width: Int, height: Int)
        fun onError(player: MediaPlayer, what: Int, extra: Int)
        fun onIsPlayingChanged()
    }

    var playerListener: PlayerListener? = null

    interface Listener {
        fun started()
        fun loaded()
        fun changePlayerMode()
        fun toast(resId: Int, duration: Int)
        fun toast(text: CharSequence, duration: Int)
        fun updateVideoInfo()
        fun changeSurfaceVisibility(visible: Boolean) {}
        fun onQualityChanged() {}
        fun onStreamStatusChanged(status: StreamStatus) {}
        fun onAdAudioStateChanged(mode: String?) {}
    }

    var serviceListener: Listener? = null

    override fun onCreate() {
        super.onCreate()
        xtraModule = (application as XtraApp).xtraModule
    }

    private fun create(restorePauseState: Boolean) {
        if (!created) {
            created = true
            currentVolumePercent = prefs().getInt(C.PLAYER_VOLUME, 100).coerceIn(0, 200)
            showStreamNotificationSeekbar = prefs().getBoolean(C.PLAYER_SHOW_STREAM_NOTIFICATION_SEEKBAR, true)
            val rewindMs = (prefs().getString(C.PLAYER_REWIND, "10")?.toLongOrNull() ?: 10) * 1000
            val fastForwardMs = (prefs().getString(C.PLAYER_FORWARD, "10")?.toLongOrNull() ?: 10) * 1000
            val sessionCallback = object : MediaSession.Callback() {
                override fun onPrepare() {
                    player?.prepareAsync()
                }

                override fun onPlay() {
                    player?.let { player ->
                        if (player.isPlaying) {
                            player.pause()
                        } else {
                            applyResumeRewindIfNeeded()
                            player.start()
                        }
                        updatePlayingState()
                        playerListener?.onIsPlayingChanged()
                    }
                }

                override fun onPause() {
                    player?.let { player ->
                        player.pause()
                        updatePlayingState()
                        playerListener?.onIsPlayingChanged()
                    }
                }

                override fun onSkipToNext() {
                    player?.let { player ->
                        val position = player.currentPosition + fastForwardMs
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            player.seekTo(position, MediaPlayer.SEEK_CLOSEST)
                        } else {
                            player.seekTo(position.toInt())
                        }
                    }
                }

                override fun onSkipToPrevious() {
                    player?.let { player ->
                        val position = player.currentPosition - rewindMs
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            player.seekTo(position, MediaPlayer.SEEK_CLOSEST)
                        } else {
                            player.seekTo(position.toInt())
                        }
                    }
                }

                override fun onFastForward() {
                    player?.let { player ->
                        val position = player.currentPosition + fastForwardMs
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            player.seekTo(position, MediaPlayer.SEEK_CLOSEST)
                        } else {
                            player.seekTo(position.toInt())
                        }
                    }
                }

                override fun onRewind() {
                    player?.let { player ->
                        val position = player.currentPosition - rewindMs
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            player.seekTo(position, MediaPlayer.SEEK_CLOSEST)
                        } else {
                            player.seekTo(position.toInt())
                        }
                    }
                }

                override fun onStop() {
                    player?.let { player ->
                        player.stop()
                        updatePlayingState()
                        playerListener?.onIsPlayingChanged()
                    }
                }

                override fun onSeekTo(pos: Long) {
                    player?.let { player ->
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            player.seekTo(pos, MediaPlayer.SEEK_CLOSEST)
                        } else {
                            player.seekTo(pos.toInt())
                        }
                    }
                }

                override fun onSetPlaybackSpeed(speed: Float) {
                    player?.let { player ->
                        val params = PlaybackParams()
                        params.speed = speed
                        player.playbackParams = params
                    }
                    if (type != STREAM) {
                        PassiveFeatures.saveChannelSpeed(this@MediaPlayerService, currentChannelSpeedKey(), speed)
                    }
                }

                override fun onCustomAction(action: String, extras: Bundle?) {
                    player?.let { player ->
                        when (action) {
                            INTENT_REWIND -> {
                                val position = player.currentPosition - rewindMs
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    player.seekTo(position, MediaPlayer.SEEK_CLOSEST)
                                } else {
                                    player.seekTo(position.toInt())
                                }
                            }
                            INTENT_FAST_FORWARD -> {
                                val position = player.currentPosition + fastForwardMs
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    player.seekTo(position, MediaPlayer.SEEK_CLOSEST)
                                } else {
                                    player.seekTo(position.toInt())
                                }
                            }
                        }
                    }
                }

                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val eventHandled = super.onMediaButtonEvent(mediaButtonIntent)
                    return if (eventHandled) {
                        true
                    } else {
                        if (mediaButtonIntent.action == Intent.ACTION_MEDIA_BUTTON) {
                            val keyEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                            } else {
                                @Suppress("DEPRECATION")
                                mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                            }
                            if (keyEvent != null && keyEvent.action == KeyEvent.ACTION_DOWN) {
                                when (keyEvent.keyCode) {
                                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                                        player?.let { player ->
                                            val position = player.currentPosition - rewindMs
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                                player.seekTo(position, MediaPlayer.SEEK_CLOSEST)
                                            } else {
                                                player.seekTo(position.toInt())
                                            }
                                        }
                                        true
                                    }
                                    KeyEvent.KEYCODE_MEDIA_NEXT -> {
                                        player?.let { player ->
                                            val position = player.currentPosition + fastForwardMs
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                                player.seekTo(position, MediaPlayer.SEEK_CLOSEST)
                                            } else {
                                                player.seekTo(position.toInt())
                                            }
                                        }
                                        true
                                    }
                                    else -> false
                                }
                            } else false
                        } else false
                    }
                }
            }
            val player = MediaPlayer().apply {
                setWakeMode(this@MediaPlayerService, PowerManager.PARTIAL_WAKE_LOCK)
            }
            this.player = player
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            player.setOnPreparedListener { player ->
                seekPosition?.let {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        player?.seekTo(it, MediaPlayer.SEEK_CLOSEST)
                    } else {
                        player?.seekTo(it.toInt())
                    }
                    seekPosition = null
                }
                if (startPlayer) {
                    player.start()
                } else {
                    startPlayer = true
                }
                bufferingPillJob?.cancel()
                bufferingPillJob = null
                offlineReconnectJob?.cancel()
                offlineReconnectJob = null
                if (streamStatus != StreamStatus.NORMAL) {
                    updateStreamStatus(StreamStatus.NORMAL)
                }
                applyEffectiveVolume()
                updateMetadata()
                updatePlayingState()
                playerListener?.onPrepared(player)
            }
            player.setOnSeekCompleteListener { player ->
                updatePlaybackState()
                updateNotification()
                playerListener?.onSeekComplete(player)
            }
            player.setOnCompletionListener { player ->
                val pos = player.currentPosition.toLong()
                val dur = player.duration.takeIf { it > 0 }?.toLong() ?: (durationSeconds?.times(1000L) ?: 0L)
                checkCompletionCleanup(pos, dur, ended = true)
                updatePlaybackState()
                updateNotification()
                playerListener?.onCompletion(player)
            }
            player.setOnInfoListener { player, what, extra ->
                when (what) {
                    MediaPlayer.MEDIA_INFO_BUFFERING_START -> {
                        updatePlaybackState()
                        updateNotification()
                        if (type == STREAM && streamStatus == StreamStatus.NORMAL && prefs().getBoolean(C.PLAYER_STREAM_STATUS_PILL, true)) {
                            bufferingPillJob?.cancel()
                            bufferingPillJob = lifecycleScope.launch {
                                delay(2000.milliseconds)
                                if (streamStatus == StreamStatus.NORMAL) {
                                    updateStreamStatus(StreamStatus.BUFFERING)
                                }
                            }
                        }
                    }
                    MediaPlayer.MEDIA_INFO_BUFFERING_END -> {
                        bufferingPillJob?.cancel()
                        bufferingPillJob = null
                        if (streamStatus == StreamStatus.BUFFERING) {
                            updateStreamStatus(StreamStatus.NORMAL)
                        }
                        updatePlaybackState()
                        updateNotification()
                    }
                }
                playerListener?.onInfo(player, what, extra)
                return@setOnInfoListener true
            }
            player.setOnVideoSizeChangedListener { player, width, height ->
                playerListener?.onVideoSizeChanged(player, width, height)
            }
            player.setOnErrorListener { player, what, extra ->
                if (type == STREAM && prefs().getBoolean(C.PLAYER_STREAM_STATUS_PILL, true) && streamStatus == StreamStatus.NORMAL) {
                    updateStreamStatus(StreamStatus.RECONNECTING)
                }
                updatePlaybackState(true)
                updateNotification()
                playerListener?.onError(player, what, extra)
                return@setOnErrorListener true
            }
            val wifiManager = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            wifiLock = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "MediaPlayer:WifiLock")
            } else {
                @Suppress("DEPRECATION")
                wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MediaPlayer:WifiLock")
            }
            wifiLock?.acquire()
            val session = MediaSession(this, "MediaPlayerService")
            this.session = session
            session.setCallback(sessionCallback)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    session.setMediaButtonBroadcastReceiver(ComponentName(this, MediaButtonReceiver::class.java))
                } catch (e: IllegalArgumentException) {
                    // https://github.com/androidx/media/issues/1730
                }
            } else {
                @Suppress("DEPRECATION")
                session.setMediaButtonReceiver(
                    PendingIntent.getBroadcast(this, 0, Intent(Intent.ACTION_MEDIA_BUTTON).setClass(this, MediaButtonReceiver::class.java), PendingIntent.FLAG_MUTABLE)
                )
            }
            session.isActive = true
            notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val channelId = getString(R.string.notification_playback_channel_id)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && notificationManager?.getNotificationChannel(channelId) == null) {
                notificationManager?.createNotificationChannel(
                    NotificationChannel(
                        channelId,
                        ContextCompat.getString(this, R.string.notification_playback_channel_title),
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                            setShowBadge(false)
                        }
                    }
                )
            }
            registerPassiveMonitors()
            start(restorePauseState)
        }
    }

    private fun start(restorePauseState: Boolean) {
        lifecycleScope.launch {
            restorePlaybackState()
            when (type) {
                STREAM -> {
                    started = true
                    serviceListener?.started()
                    if (qualities.isNullOrEmpty()) {
                        useCustomProxy = prefs().getBoolean(C.PLAYER_USE_CUSTOM_PROXY, true)
                        if (!useCustomProxy) {
                            useStreamProxy = prefs().getBoolean(C.PLAYER_USE_STREAM_PROXY, false)
                        }
                    }
                    if (useCustomProxy) {
                        customProxyList = xtraModule.playerRepository.getCustomProxies().filter {
                            it.enabled && !it.url.isNullOrBlank()
                        }.sortedBy { it.position }
                    }
                    if (useStreamProxy) {
                        streamProxyList = xtraModule.playerRepository.getStreamProxies().filter {
                            it.enabled && !it.host.isNullOrBlank() && it.port != null
                                    && (it.proxyPlaybackAccessToken || it.proxyMultivariantPlaylist || it.proxyMediaPlaylist)
                        }.sortedBy { it.position }
                    }
                    loadStream(restorePauseState)
                }
                VIDEO -> {
                    started = true
                    serviceListener?.started()
                    if (videoId != null) {
                        loadVideo(restorePauseState)
                        if (title == null) {
                            updateVideoInfo()
                        }
                    } else {
                        qualities?.let { list ->
                            qualities = list
                                .sortedByDescending { it.bitrate }
                                .sortedByDescending { it.frameRate }
                                .sortedByDescending { it.resolution }
                                .toMutableList().apply {
                                    find { it.name.equals("source", true) }?.let { source ->
                                        remove(source)
                                        add(0, VideoQuality(VideoQuality.SOURCE_QUALITY, source.resolution, source.frameRate, source.bitrate, source.codecs, source.url))
                                    }
                                    val audio = find { it.name?.startsWith("audio", true) == true }
                                    audio?.let { remove(it) }
                                    add(VideoQuality(VideoQuality.AUDIO_ONLY_QUALITY, audio?.resolution, audio?.frameRate, audio?.bitrate, audio?.codecs, audio?.url))
                                }
                            setDefaultQuality()
                            serviceListener?.changePlayerMode()
                            val url = quality?.url
                            if (url != null) {
                                player?.let { player ->
                                    serviceListener?.changeSurfaceVisibility(quality?.name != VideoQuality.AUDIO_ONLY_QUALITY)
                                    player.reset()
                                    player.setDataSource(url)
                                    applyEffectiveVolume()
                                    val params = PlaybackParams()
                                    params.speed = resolvePlaybackSpeed()
                                    player.playbackParams = params
                                    seekPosition = savedPosition ?: 0
                                    startPlayer = !restorePauseState || !paused
                                    player.prepareAsync()
                                    loaded = true
                                    serviceListener?.loaded()
                                }
                            }
                        }
                    }
                }
                CLIP -> {
                    started = true
                    serviceListener?.started()
                    loadClip(restorePauseState)
                }
                OFFLINE_VIDEO -> {
                    offlineVideoId?.let { id ->
                        val video = xtraModule.offlineVideosRepository.getById(id)
                        if (video != null) {
                            val storedWatchPos = if (prefs().getBoolean(C.PLAYER_USE_VIDEO_POSITIONS, true)) {
                                video.lastWatchPosition
                            } else {
                                null
                            }
                            val rewindSeconds = prefs().getString(C.PLAYER_RESUME_REWIND, "3")?.toIntOrNull() ?: 3
                            val playbackPosition = if (storedWatchPos != null && storedWatchPos > 0L) {
                                PassiveFeatures.applyResumeRewind(storedWatchPos, rewindSeconds)
                            } else {
                                savedPosition ?: 0L
                            }
                            chatUrl = video.chatUrl
                            started = true
                            serviceListener?.started()
                            if (qualities.isNullOrEmpty()) {
                                qualities = listOf(
                                    VideoQuality(VideoQuality.SOURCE_QUALITY, url = video.url),
                                    VideoQuality(VideoQuality.AUDIO_ONLY_QUALITY),
                                )
                                setDefaultQuality()
                            }
                            serviceListener?.changePlayerMode()
                            val url = quality?.url ?: qualities?.firstOrNull()?.url
                            if (url != null) {
                                player?.let { player ->
                                    serviceListener?.changeSurfaceVisibility(quality?.name != VideoQuality.AUDIO_ONLY_QUALITY)
                                    player.reset()
                                    player.setDataSource(this@MediaPlayerService, url.toUri())
                                    applyEffectiveVolume()
                                    val params = PlaybackParams()
                                    params.speed = resolvePlaybackSpeed()
                                    player.playbackParams = params
                                    seekPosition = playbackPosition
                                    player.prepareAsync()
                                    loaded = true
                                    serviceListener?.loaded()
                                }
                            }
                        }
                    }
                }
                else -> stopSelf()
            }
        }
    }

    private suspend fun loadStream(restorePauseState: Boolean = false, restart: Boolean = false) {
        channelLogin?.let { channelLogin ->
            var streamProxy = if (useStreamProxy) {
                streamProxyList?.getOrNull(currentStreamProxy).also {
                    if (it == null) {
                        useStreamProxy = false
                    }
                }
            } else null
            if (restart || qualities.isNullOrEmpty()) {
                val proxyUrl = if (useCustomProxy) {
                    customProxyList?.getOrNull(currentCustomProxy)?.let { proxy ->
                        TwitchApiHelper.getCustomProxyUrl(proxy, channelLogin, prefs().getString(C.TOKEN_SUPPORTED_CODECS, "av1,h265,h264"))
                    }
                } else null
                if (proxyUrl != null) {
                    playlistUrl = proxyUrl
                } else {
                    useCustomProxy = false
                    val url = if (streamProxy?.proxyPlaybackAccessToken == true) {
                        var url: String?
                        while (true) {
                            val result = getStreamPlaylistUrl(channelLogin, streamProxy)
                            if (result != null) {
                                url = result
                                break
                            } else {
                                currentStreamProxy += 1
                                streamProxy = streamProxyList?.getOrNull(currentStreamProxy)
                                if (streamProxy == null) {
                                    useStreamProxy = false
                                    url = getStreamPlaylistUrl(channelLogin, null)
                                    break
                                } else {
                                    if (!streamProxy.proxyPlaybackAccessToken) {
                                        url = getStreamPlaylistUrl(channelLogin, null)
                                        break
                                    }
                                }
                            }
                        }
                        url
                    } else {
                        getStreamPlaylistUrl(channelLogin, null)
                    }
                    playlistUrl = url
                }
            }
            val url = playlistUrl
            if (url != null) {
                player?.let { player ->
                    val networkLibrary = prefs().getString(C.NETWORK_LIBRARY, "OkHttp")
                    val proxyHost = streamProxy?.host
                    val proxyPort = streamProxy?.port
                    val proxyUser = streamProxy?.username
                    val proxyPassword = streamProxy?.password
                    val proxyMultivariantPlaylist = streamProxy?.proxyMultivariantPlaylist == true && !proxyHost.isNullOrBlank() && proxyPort != null
                    val response = try {
                        when {
                            networkLibrary == C.HTTP_ENGINE && xtraModule.httpEngine.value != null -> @SuppressLint("NewApi") {
                                val httpEngine = if (proxyMultivariantPlaylist) {
                                    val proxyHeaders = if (!proxyUser.isNullOrBlank() && !proxyPassword.isNullOrBlank()) {
                                        listOf(android.util.Pair("Proxy-Authorization", Base64.encodeToString("$proxyUser:$proxyPassword".toByteArray(), Base64.NO_WRAP)))
                                    } else emptyList()
                                    val builder = HttpEngine.Builder(application)
                                    try {
                                        builder.setProxyOptions(ProxyOptions.fromProxyList(
                                            listOf(
                                                android.net.http.Proxy.createHttpProxy(
                                                    android.net.http.Proxy.SCHEME_HTTP,
                                                    proxyHost,
                                                    proxyPort,
                                                    xtraModule.cronetExecutor.value,
                                                    object : android.net.http.Proxy.HttpConnectCallback {
                                                        override fun onBeforeRequest(request: android.net.http.Proxy.HttpConnectCallback.Request) {
                                                            request.proceed(proxyHeaders)
                                                        }

                                                        override fun onResponseReceived(responseHeaders: List<android.util.Pair<String?, String?>?>, statusCode: Int): Int {
                                                            return android.net.http.Proxy.HttpConnectCallback.RESPONSE_ACTION_PROCEED
                                                        }
                                                    }
                                                )
                                            ),
                                            ProxyOptions.ALL_PROXIES_FAILED_BEHAVIOR_DISALLOW_DIRECT
                                        ))
                                    } catch (e: NoClassDefFoundError) {
                                        null
                                    }?.build()
                                } else {
                                    xtraModule.httpEngine.value!!
                                }
                                if (httpEngine != null) {
                                    val response = suspendCancellableCoroutine { continuation ->
                                        val timeout = NetworkUtils.HttpEngineTimeout()
                                        val request = httpEngine.newUrlRequestBuilder(
                                            url,
                                            xtraModule.cronetExecutor.value,
                                            NetworkUtils.ByteArrayUrlCallback(continuation, timeout)
                                        ).build()
                                        timeout.start(request, continuation)
                                        request.start()
                                        continuation.invokeOnCancellation {
                                            request.cancel()
                                            timeout.stop()
                                        }
                                    }
                                    if (response.info.httpStatusCode in 200..299) {
                                        response.body.decodeToString() to null
                                    } else {
                                        null to response.info.httpStatusCode
                                    }
                                } else {
                                    xtraModule.okHttpClient.value.newBuilder().apply {
                                        proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(proxyHost, proxyPort!!)))
                                        if (!proxyUser.isNullOrBlank() && !proxyPassword.isNullOrBlank()) {
                                            proxyAuthenticator { _, response ->
                                                response.request.newBuilder().header("Proxy-Authorization", Credentials.basic(proxyUser, proxyPassword)).build()
                                            }
                                        }
                                    }.build().newCall(Request.Builder().url(url).build()).executeAsync().use { response ->
                                        if (response.isSuccessful) {
                                            response.body.string() to null
                                        } else {
                                            null to response.code
                                        }
                                    }
                                }
                            }
                            networkLibrary == C.CRONET && xtraModule.cronetEngine.value != null -> {
                                val cronetEngine = if (proxyMultivariantPlaylist) {
                                    if (CronetProvider.getAllProviders(application).any { it.isEnabled }) {
                                        val proxyHeaders = if (!proxyUser.isNullOrBlank() && !proxyPassword.isNullOrBlank()) {
                                            mapOf("Proxy-Authorization" to Base64.encodeToString("$proxyUser:$proxyPassword".toByteArray(), Base64.NO_WRAP)).entries.toList()
                                        } else emptyList()
                                        val builder = CronetEngine.Builder(application).apply {
                                            val userAgent = "Cronet/" + defaultUserAgent.substringAfter("Cronet/", "").substringBefore(')')
                                            setUserAgent(userAgent)
                                            @QuicOptions.Experimental
                                            setQuicOptions(QuicOptions.builder().setHandshakeUserAgent(userAgent).build())
                                        }
                                        try {
                                            @org.chromium.net.ProxyOptions.Experimental
                                            builder.setProxyOptions(org.chromium.net.ProxyOptions(
                                                listOf(
                                                    org.chromium.net.Proxy(
                                                        org.chromium.net.Proxy.HTTP,
                                                        proxyHost,
                                                        proxyPort,
                                                        xtraModule.cronetExecutor.value,
                                                        object : org.chromium.net.Proxy.Callback() {
                                                            override fun onBeforeTunnelRequest(request: Request) {
                                                                request.proceed(proxyHeaders)
                                                            }

                                                            override fun onTunnelHeadersReceived(responseHeaders: List<Map.Entry<String?, String?>?>, statusCode: Int): Boolean {
                                                                return true
                                                            }
                                                        }
                                                    )
                                                )
                                            ))
                                        } catch (e: UnsupportedOperationException) {
                                            null
                                        }?.build()
                                    } else null
                                } else {
                                    xtraModule.cronetEngine.value!!
                                }
                                if (cronetEngine != null) {
                                    val response = suspendCancellableCoroutine { continuation ->
                                        val timeout = NetworkUtils.CronetTimeout()
                                        val request = cronetEngine.newUrlRequestBuilder(
                                            url,
                                            NetworkUtils.ByteArrayCronetCallback(continuation, timeout),
                                            xtraModule.cronetExecutor.value
                                        ).build()
                                        timeout.start(request, continuation)
                                        request.start()
                                        continuation.invokeOnCancellation {
                                            request.cancel()
                                            timeout.stop()
                                        }
                                    }
                                    if (response.info.httpStatusCode in 200..299) {
                                        response.body.decodeToString() to null
                                    } else {
                                        null to response.info.httpStatusCode
                                    }
                                } else {
                                    xtraModule.okHttpClient.value.newBuilder().apply {
                                        proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(proxyHost, proxyPort!!)))
                                        if (!proxyUser.isNullOrBlank() && !proxyPassword.isNullOrBlank()) {
                                            proxyAuthenticator { _, response ->
                                                response.request.newBuilder().header("Proxy-Authorization", Credentials.basic(proxyUser, proxyPassword)).build()
                                            }
                                        }
                                    }.build().newCall(Request.Builder().url(url).build()).executeAsync().use { response ->
                                        if (response.isSuccessful) {
                                            response.body.string() to null
                                        } else {
                                            null to response.code
                                        }
                                    }
                                }
                            }
                            else -> {
                                val okHttpClient = if (proxyMultivariantPlaylist) {
                                    xtraModule.okHttpClient.value.newBuilder().apply {
                                        proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(proxyHost, proxyPort)))
                                        if (!proxyUser.isNullOrBlank() && !proxyPassword.isNullOrBlank()) {
                                            proxyAuthenticator { _, response ->
                                                response.request.newBuilder().header("Proxy-Authorization", Credentials.basic(proxyUser, proxyPassword)).build()
                                            }
                                        }
                                    }.build()
                                } else {
                                    xtraModule.okHttpClient.value
                                }
                                okHttpClient.newCall(Request.Builder().url(url).build()).executeAsync().use { response ->
                                    if (response.isSuccessful) {
                                        response.body.string() to null
                                    } else {
                                        null to response.code
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        null
                    }
                    val playlist = response?.first
                    val responseCode = response?.second
                    if (responseCode != null) {
                        val connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
                        val networkCapabilities = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
                        val isNetworkAvailable = networkCapabilities != null
                                && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                                && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        if (isNetworkAvailable) {
                            when {
                                responseCode == 404 -> {
                                    if (prefs().getBoolean(C.PLAYER_STREAM_STATUS_PILL, true)) {
                                        updateStreamStatus(StreamStatus.OFFLINE)
                                        startOfflineReconnectLoop()
                                    } else {
                                        serviceListener?.toast(R.string.stream_ended, Toast.LENGTH_LONG)
                                    }
                                }
                                useCustomProxy && responseCode >= 400 -> {
                                    val host = customProxyList?.getOrNull(currentCustomProxy)?.url?.let {
                                        it.toUri().host ?: "https://$it".toUri().host
                                    }
                                    currentCustomProxy += 1
                                    if (host != null) {
                                        serviceListener?.toast(getString(R.string.proxy_error, host), Toast.LENGTH_LONG)
                                    }
                                    updateStreamStatus(StreamStatus.RECONNECTING)
                                    lifecycleScope.launch {
                                        delay(1500.milliseconds)
                                        restartPlayer()
                                    }
                                }
                                useStreamProxy && responseCode >= 400 -> {
                                    val host = streamProxyList?.getOrNull(currentStreamProxy)?.host
                                    currentStreamProxy += 1
                                    if (host != null) {
                                        serviceListener?.toast(getString(R.string.proxy_error, host), Toast.LENGTH_LONG)
                                    }
                                    updateStreamStatus(StreamStatus.RECONNECTING)
                                    lifecycleScope.launch {
                                        delay(1500.milliseconds)
                                        restartPlayer()
                                    }
                                }
                                else -> {
                                    if (prefs().getBoolean(C.PLAYER_STREAM_STATUS_PILL, true)) {
                                        updateStreamStatus(StreamStatus.RECONNECTING)
                                    } else {
                                        serviceListener?.toast(R.string.player_error, Toast.LENGTH_SHORT)
                                    }
                                    lifecycleScope.launch {
                                        delay(1500.milliseconds)
                                        restartPlayer()
                                    }
                                }
                            }
                        }
                    }
                    if (!playlist.isNullOrBlank()) {
                        val stableVariantIds = Regex("STABLE-VARIANT-ID=\"(.+?)\"").findAll(playlist).mapNotNull { it.groups[1]?.value }.toList().ifEmpty {
                            Regex("NAME=\"(.+?)\"").findAll(playlist).mapNotNull { it.groups[1]?.value }.toList()
                        }
                        val resolutions = Regex("RESOLUTION=(\\d+x\\d+)").findAll(playlist).mapNotNull { it.groups[1]?.value }.toList()
                        val frameRates = Regex("FRAME-RATE=([\\d.]+)\\b").findAll(playlist).mapNotNull { it.groups[1]?.value?.toFloatOrNull() }.toList()
                        val bitrates = Regex("BANDWIDTH=(\\d+)\\b").findAll(playlist).mapNotNull { it.groups[1]?.value?.toIntOrNull() }.toList()
                        val codecs = Regex("CODECS=\"(.+?)\"").findAll(playlist).mapNotNull { it.groups[1]?.value }.toList()
                        val urls = Regex("https://.*\\.m3u8").findAll(playlist).map(MatchResult::value).toList()
                        val list = stableVariantIds.mapIndexedNotNull { index, variantId ->
                            urls.getOrNull(index)?.let { url ->
                                if (!variantId.endsWith("-portrait")) {
                                    VideoQuality(variantId, resolutions.getOrNull(index)?.substringAfter('x')?.toIntOrNull(), frameRates.getOrNull(index), bitrates.getOrNull(index), codecs.getOrNull(index), url)
                                } else null
                            }
                        }
                        qualities = list
                            .sortedByDescending { it.bitrate }
                            .sortedByDescending { it.frameRate }
                            .sortedByDescending { it.resolution }
                            .toMutableList().apply {
                                find { it.name.equals("source", true) }?.let { source ->
                                    remove(source)
                                    add(0, VideoQuality(VideoQuality.SOURCE_QUALITY, source.resolution, source.frameRate, source.bitrate, source.codecs, source.url))
                                }
                                val audio = find { it.name?.startsWith("audio", true) == true }
                                audio?.let { remove(it) }
                                add(VideoQuality(VideoQuality.AUDIO_ONLY_QUALITY, audio?.resolution, audio?.frameRate, audio?.bitrate, audio?.codecs, audio?.url))
                            }
                        setDefaultQuality()
                        serviceListener?.changePlayerMode()
                        quality?.url?.let { url ->
                            serviceListener?.changeSurfaceVisibility(quality?.name != VideoQuality.AUDIO_ONLY_QUALITY)
                            player.reset()
                            player.setDataSource(url)
                            applyEffectiveVolume()
                            val params = PlaybackParams()
                            params.speed = prefs().getFloat(C.PLAYER_SPEED, 1f)
                            player.playbackParams = params
                            seekPosition = savedPosition ?: 0
                            startPlayer = !restorePauseState || !paused
                            player.prepareAsync()
                            loaded = true
                            serviceListener?.loaded()
                        }
                    }
                }
            }
        }
    }

    private suspend fun getStreamPlaylistUrl(channelLogin: String, streamProxy: StreamProxy?): String? {
        return try {
            xtraModule.playerRepository.loadStreamPlaylistUrl(
                context = this,
                networkLibrary = prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP),
                gqlHeaders = TwitchApiHelper.getGQLHeaders(this, prefs().getBoolean(C.TOKEN_INCLUDE_TOKEN_STREAM, true)),
                channelLogin = channelLogin,
                platform = prefs().getString(C.TOKEN_PLATFORM, "web"),
                playerType = prefs().getString(C.TOKEN_PLAYER_TYPE, "site"),
                supportedCodecs = prefs().getString(C.TOKEN_SUPPORTED_CODECS, "av1,h265,h264"),
                proxyPlaybackAccessToken = streamProxy != null,
                proxyHost = streamProxy?.host,
                proxyPort = streamProxy?.port,
                proxyUser = streamProxy?.username,
                proxyPassword = streamProxy?.password,
                proxyTimeout = prefs().getString(C.PROXY_TIMEOUT, "3000")?.toIntOrNull() ?: 3000,
                enableIntegrity = prefs().getBoolean(C.ENABLE_INTEGRITY, false) && streamProxy == null
            )
        } catch (e: Exception) {
            if (e.message == C.FAILED_INTEGRITY_CHECK) {
                integrity.emit("refreshStream")
            }
            null
        }
    }

    private suspend fun loadVideo(restorePauseState: Boolean = false) {
        videoId?.let { videoId ->
            val storedWatchPos = if (prefs().getBoolean(C.PLAYER_USE_VIDEO_POSITIONS, true)) {
                videoId.toLongOrNull()?.let { xtraModule.playerRepository.getVideoPosition(it)?.position }
            } else {
                null
            }
            val rewindSeconds = prefs().getString(C.PLAYER_RESUME_REWIND, "3")?.toIntOrNull() ?: 3
            val playbackPosition = if (storedWatchPos != null && storedWatchPos > 0L) {
                PassiveFeatures.applyResumeRewind(storedWatchPos, rewindSeconds)
            } else {
                savedPosition ?: 0L
            }
            if (qualities.isNullOrEmpty()) {
                val result = try {
                    xtraModule.playerRepository.loadVideoPlaylistUrl(
                        networkLibrary = prefs().getString(C.NETWORK_LIBRARY, "OkHttp"),
                        gqlHeaders = TwitchApiHelper.getGQLHeaders(this@MediaPlayerService, prefs().getBoolean(C.TOKEN_INCLUDE_TOKEN_VIDEO, true)),
                        videoId = videoId,
                        supportedCodecs = prefs().getString(C.TOKEN_SUPPORTED_CODECS, "av1,h265,h264"),
                        enableIntegrity = prefs().getBoolean(C.ENABLE_INTEGRITY, false),
                    )
                } catch (e: Exception) {
                    if (e.message == C.FAILED_INTEGRITY_CHECK) {
                        integrity.emit("refreshVideo")
                    }
                    null
                }
                if (result != null) {
                    playlistUrl = result.first
                    backupQualities = result.second
                }
            }
            val url = if (skipAccessToken) {
                quality?.url
            } else {
                playlistUrl
            }
            if (url != null) {
                player?.let { player ->
                    val networkLibrary = prefs().getString(C.NETWORK_LIBRARY, "OkHttp")
                    val response = try {
                        when {
                            networkLibrary == C.HTTP_ENGINE && xtraModule.httpEngine.value != null -> @SuppressLint("NewApi") {
                                val response = suspendCancellableCoroutine { continuation ->
                                    val timeout = NetworkUtils.HttpEngineTimeout()
                                    val request = xtraModule.httpEngine.value!!.newUrlRequestBuilder(
                                        url,
                                        xtraModule.cronetExecutor.value,
                                        NetworkUtils.ByteArrayUrlCallback(continuation, timeout)
                                    ).build()
                                    timeout.start(request, continuation)
                                    request.start()
                                    continuation.invokeOnCancellation {
                                        request.cancel()
                                        timeout.stop()
                                    }
                                }
                                if (response.info.httpStatusCode in 200..299) {
                                    response.body.decodeToString() to null
                                } else {
                                    null to response.info.httpStatusCode
                                }
                            }
                            networkLibrary == C.CRONET && xtraModule.cronetEngine.value != null -> {
                                val response = suspendCancellableCoroutine { continuation ->
                                    val timeout = NetworkUtils.CronetTimeout()
                                    val request = xtraModule.cronetEngine.value!!.newUrlRequestBuilder(
                                        url,
                                        NetworkUtils.ByteArrayCronetCallback(continuation, timeout),
                                        xtraModule.cronetExecutor.value
                                    ).build()
                                    timeout.start(request, continuation)
                                    request.start()
                                    continuation.invokeOnCancellation {
                                        request.cancel()
                                        timeout.stop()
                                    }
                                }
                                if (response.info.httpStatusCode in 200..299) {
                                    response.body.decodeToString() to null
                                } else {
                                    null to response.info.httpStatusCode
                                }
                            }
                            else -> {
                                xtraModule.okHttpClient.value.newCall(Request.Builder().url(url).build()).executeAsync().use { response ->
                                    if (response.isSuccessful) {
                                        response.body.string() to null
                                    } else {
                                        null to response.code
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        null
                    }
                    val playlist = response?.first
                    val responseCode = response?.second
                    if (responseCode != null) {
                        val connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
                        val networkCapabilities = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
                        val isNetworkAvailable = networkCapabilities != null
                                && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                                && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        if (isNetworkAvailable) {
                            when {
                                !skipAccessToken && responseCode != 0 && videoAnimatedPreviewURL != null -> {
                                    skipAccessToken = true
                                    videoAnimatedPreviewURL?.let { preview ->
                                        val backupQualities = backupQualities
                                        val list = (backupQualities ?: TwitchApiHelper.defaultQualityList).map { quality ->
                                            val split = quality.split("p")
                                            val resolution = split.getOrNull(0)?.takeWhile { it.isDigit() }?.toIntOrNull()
                                            val frameRate = split.getOrNull(1)?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 30
                                            val url = preview
                                                .replace("storyboards", quality)
                                                .replaceAfterLast(
                                                    "/",
                                                    if (videoType?.lowercase() == "highlight") {
                                                        "highlight-${preview.substringAfterLast("/").substringBefore("-")}.m3u8"
                                                    } else {
                                                        "index-dvr.m3u8"
                                                    }
                                                )
                                            val name = if (quality == "chunked") {
                                                "source"
                                            } else {
                                                quality
                                            }
                                            VideoQuality(name, resolution, frameRate.toFloat(), url = url)
                                        }
                                        qualities = list
                                            .sortedByDescending { it.bitrate }
                                            .sortedByDescending { it.frameRate }
                                            .sortedByDescending { it.resolution }
                                            .toMutableList().apply {
                                                find { it.name.equals("source", true) }?.let { source ->
                                                    remove(source)
                                                    add(0, VideoQuality(VideoQuality.SOURCE_QUALITY, source.resolution, source.frameRate, source.bitrate, source.codecs, source.url))
                                                }
                                                val audio = find { it.name?.startsWith("audio", true) == true }
                                                audio?.let { remove(it) }
                                                add(VideoQuality(VideoQuality.AUDIO_ONLY_QUALITY, audio?.resolution, audio?.frameRate, audio?.bitrate, audio?.codecs, audio?.url))
                                            }
                                        if (backupQualities != null) {
                                            setDefaultQuality()
                                        } else {
                                            quality = qualities?.firstOrNull()
                                        }
                                        serviceListener?.changePlayerMode()
                                        val url = quality?.url
                                        if (url != null) {
                                            val playbackPosition = player.currentPosition.toLong()
                                            serviceListener?.changeSurfaceVisibility(quality?.name != VideoQuality.AUDIO_ONLY_QUALITY)
                                            player.reset()
                                            player.setDataSource(url)
                                            applyEffectiveVolume()
                                            val params = PlaybackParams()
                                            params.speed = resolvePlaybackSpeed()
                                            player.playbackParams = params
                                            seekPosition = playbackPosition
                                            player.prepareAsync()
                                            loaded = true
                                            serviceListener?.loaded()
                                        }
                                    }
                                }
                                responseCode == 403 -> {
                                    serviceListener?.toast(R.string.video_subscribers_only, Toast.LENGTH_LONG)
                                }
                                else -> {
                                    serviceListener?.toast(R.string.player_error, Toast.LENGTH_SHORT)
                                    lifecycleScope.launch {
                                        delay(1500.milliseconds)
                                        player.prepare()
                                    }
                                }
                            }
                        }
                    }
                    if (!playlist.isNullOrBlank()) {
                        val stableVariantIds = Regex("STABLE-VARIANT-ID=\"(.+?)\"").findAll(playlist).mapNotNull { it.groups[1]?.value }.toList()
                        val resolutions = Regex("RESOLUTION=(\\d+x\\d+)").findAll(playlist).mapNotNull { it.groups[1]?.value }.toList()
                        val frameRates = Regex("FRAME-RATE=([\\d.]+)\\b").findAll(playlist).mapNotNull { it.groups[1]?.value?.toFloatOrNull() }.toList()
                        val bitrates = Regex("BANDWIDTH=(\\d+)\\b").findAll(playlist).mapNotNull { it.groups[1]?.value?.toIntOrNull() }.toList()
                        val codecs = Regex("CODECS=\"(.+?)\"").findAll(playlist).mapNotNull { it.groups[1]?.value }.toList()
                        val urls = Regex("https://.*\\.m3u8").findAll(playlist).map(MatchResult::value).toList()
                        val list = stableVariantIds.mapIndexedNotNull { index, variantId ->
                            urls.getOrNull(index)?.let { url ->
                                if (!variantId.endsWith("-portrait")) {
                                    VideoQuality(variantId, resolutions.getOrNull(index)?.substringAfter('x')?.toIntOrNull(), frameRates.getOrNull(index), bitrates.getOrNull(index), codecs.getOrNull(index), url)
                                } else null
                            }
                        }.toMutableList()
                        playlist.lines().filter { it.startsWith("#EXT-X-SESSION-DATA") }.let { lines ->
                            if (lines.isNotEmpty()) {
                                val url = urls.firstOrNull()?.takeIf { it.contains("/index-") }
                                val variantId = stableVariantIds.firstOrNull()
                                if (url != null && variantId != null) {
                                    lines.forEach { line ->
                                        val id = Regex("DATA-ID=\"(.+?)\"").find(line)?.groups?.get(1)?.value
                                        if (id == "com.amazon.ivs.unavailable-media") {
                                            val value = Regex("VALUE=\"(.+?)\"").find(line)?.groups?.get(1)?.value
                                            if (value != null) {
                                                val bytes = try {
                                                    Base64.decode(value, Base64.DEFAULT)
                                                } catch (e: IllegalArgumentException) {
                                                    null
                                                }
                                                if (bytes != null) {
                                                    val string = String(bytes)
                                                    val array = try {
                                                        JSONArray(string)
                                                    } catch (e: JSONException) {
                                                        null
                                                    }
                                                    if (array != null) {
                                                        for (i in 0 until array.length()) {
                                                            val obj = array.optJSONObject(i)
                                                            if (obj != null) {
                                                                var skip = false
                                                                val filterReasons = obj.optJSONArray("FILTER_REASONS")
                                                                if (filterReasons != null) {
                                                                    for (filterIndex in 0 until filterReasons.length()) {
                                                                        val filter = filterReasons.optString(filterIndex)
                                                                        if (filter == "FR_CODEC_NOT_REQUESTED"
                                                                            || filter == "FR_DUALFORMAT_INCOMPATIBLE" // portrait
                                                                        ) {
                                                                            skip = true
                                                                            break
                                                                        }
                                                                    }
                                                                }
                                                                if (!skip) {
                                                                    val newVariantId = obj.optString("STABLE-VARIANT-ID")
                                                                    val resolution = obj.optString("RESOLUTION")
                                                                    val frameRate = obj.optString("FRAME-RATE").toFloatOrNull()
                                                                    val bitrate = obj.optInt("BANDWIDTH")
                                                                    val codec = obj.optString("CODECS")
                                                                    if (!newVariantId.isNullOrBlank() && !newVariantId.endsWith("-portrait")) {
                                                                        list.add(
                                                                            VideoQuality(
                                                                                name = newVariantId,
                                                                                resolution = resolution.takeIf { !it.isNullOrBlank() }?.substringAfter('x')?.toIntOrNull(),
                                                                                frameRate = frameRate.takeIf { it != null && it > 0 },
                                                                                bitrate = bitrate.takeIf { it > 0 },
                                                                                codecs = codec.takeIf { !it.isNullOrBlank() },
                                                                                url = url.replace(
                                                                                    "$variantId/index-",
                                                                                    if (list.find { it.url?.contains("chunked/index-") == true } == null && newVariantId != "audio_only") {
                                                                                        "chunked/index-"
                                                                                    } else {
                                                                                        "$newVariantId/index-"
                                                                                    }
                                                                                )
                                                                            )
                                                                        )
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        qualities = list
                            .sortedByDescending { it.bitrate }
                            .sortedByDescending { it.frameRate }
                            .sortedByDescending { it.resolution }
                            .toMutableList().apply {
                                find { it.name.equals("source", true) }?.let { source ->
                                    remove(source)
                                    add(0, VideoQuality(VideoQuality.SOURCE_QUALITY, source.resolution, source.frameRate, source.bitrate, source.codecs, source.url))
                                }
                                val audio = find { it.name?.startsWith("audio", true) == true }
                                audio?.let { remove(it) }
                                add(VideoQuality(VideoQuality.AUDIO_ONLY_QUALITY, audio?.resolution, audio?.frameRate, audio?.bitrate, audio?.codecs, audio?.url))
                            }
                        setDefaultQuality()
                        serviceListener?.changePlayerMode()
                        quality?.url?.let { url ->
                            serviceListener?.changeSurfaceVisibility(quality?.name != VideoQuality.AUDIO_ONLY_QUALITY)
                            player.reset()
                            player.setDataSource(url)
                            applyEffectiveVolume()
                            val params = PlaybackParams()
                            params.speed = resolvePlaybackSpeed()
                            player.playbackParams = params
                            seekPosition = playbackPosition
                            startPlayer = !restorePauseState || !paused
                            player.prepareAsync()
                            loaded = true
                            serviceListener?.loaded()
                        }
                    }
                }
            }
        }
    }

    private suspend fun updateVideoInfo() {
        val video = try {
            val response = xtraModule.graphQLRepository.loadQueryVideo(
                networkLibrary = prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP),
                headers = TwitchApiHelper.getGQLHeaders(this),
                id = videoId
            )
            if (prefs().getBoolean(C.ENABLE_INTEGRITY, false)) {
                response.errors?.find { it.message == C.FAILED_INTEGRITY_CHECK }?.let {
                    integrity.emit("refresh")
                    return
                }
            }
            response.data!!.let { item ->
                item.video?.let {
                    Video(
                        id = videoId,
                        channelId = it.owner?.id,
                        channelLogin = it.owner?.login,
                        channelName = it.owner?.displayName,
                        channelImageURL = it.owner?.profileImageURL,
                        gameId = it.game?.id,
                        gameSlug = it.game?.slug,
                        gameName = it.game?.displayName,
                        title = it.title,
                        thumbnailURL = it.previewThumbnailURL,
                        createdAt = it.createdAt?.toString(),
                        durationSeconds = it.lengthSeconds,
                        type = it.broadcastType?.toString(),
                        animatedPreviewURL = it.animatedPreviewURL,
                    )
                }
            }
        } catch (e: Exception) {
            val helixHeaders = TwitchApiHelper.getHelixHeaders(this)
            if (!helixHeaders[C.HEADER_TOKEN].isNullOrBlank()) {
                try {
                    xtraModule.helixRepository.getVideos(
                        networkLibrary = prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP),
                        headers = helixHeaders,
                        ids = videoId?.let { listOf(it) }
                    ).data.firstOrNull()?.let {
                        Video(
                            id = it.id,
                            channelId = it.channelId,
                            channelLogin = it.channelLogin,
                            channelName = it.channelName,
                            title = it.title,
                            thumbnailURL = it.thumbnailURL,
                            createdAt = it.createdAt,
                            viewCount = it.viewCount,
                            durationSeconds = it.duration?.let { duration -> TwitchApiHelper.getDuration(duration) },
                        )
                    }
                } catch (e: Exception) {
                    null
                }
            } else null
        }
        if (video != null) {
            channelId = video.channelId
            channelLogin = video.channelLogin
            channelName = video.channelName
            channelImage = video.channelImage
            gameId = video.gameId
            gameSlug = video.gameSlug
            gameName = video.gameName
            title = video.title
            thumbnail = video.thumbnail
            createdAt = video.createdAt
            durationSeconds = video.durationSeconds
            videoType = video.type
            videoAnimatedPreviewURL = video.animatedPreviewURL
            updateMetadata()
            updateNotification()
            serviceListener?.updateVideoInfo()
        }
    }

    private suspend fun loadClip(restorePauseState: Boolean = false) {
        clipId?.let { clipId ->
            val networkLibrary = prefs().getString(C.NETWORK_LIBRARY, "OkHttp")
            if (qualities.isNullOrEmpty()) {
                val list = try {
                    xtraModule.playerRepository.loadClipQualities(
                        networkLibrary = networkLibrary,
                        gqlHeaders = TwitchApiHelper.getGQLHeaders(this@MediaPlayerService),
                        clipId = clipId,
                        supportedCodecs = prefs().getString(C.TOKEN_SUPPORTED_CODECS, "av1,h265,h264"),
                        enableIntegrity = prefs().getBoolean(C.ENABLE_INTEGRITY, false)
                    )
                } catch (e: Exception) {
                    if (e.message == C.FAILED_INTEGRITY_CHECK) {
                        integrity.emit("refreshClip")
                    }
                    null
                }
                if (list != null) {
                    val supportedCodecs = prefs().getString(C.TOKEN_SUPPORTED_CODECS, "av1,h265,h264")?.split(',') ?: emptyList()
                    val filtered = list.filterNot {
                        it.codecs?.substringBefore('.').let { codec ->
                            (codec == "av01" && !supportedCodecs.contains("av1")) || ((codec == "hev1" || codec == "hvc1") && !supportedCodecs.contains("h265"))
                        }
                    }
                    qualities = filtered
                        .sortedByDescending { it.bitrate }
                        .sortedByDescending { it.frameRate }
                        .sortedByDescending { it.resolution }
                        .toMutableList().apply {
                            add(VideoQuality(VideoQuality.AUDIO_ONLY_QUALITY))
                        }
                    setDefaultQuality()
                }
            }
            serviceListener?.changePlayerMode()
            val url = quality?.url ?: qualities?.firstOrNull()?.url
            if (url != null) {
                player?.let { player ->
                    serviceListener?.changeSurfaceVisibility(quality?.name != VideoQuality.AUDIO_ONLY_QUALITY)
                    player.reset()
                    player.setDataSource(url)
                    applyEffectiveVolume()
                    val params = PlaybackParams()
                    params.speed = resolvePlaybackSpeed()
                    player.playbackParams = params
                    seekPosition = savedPosition ?: 0
                    startPlayer = !restorePauseState || !paused
                    player.prepareAsync()
                    loaded = true
                    serviceListener?.loaded()
                }
            }
        }
    }

    fun retry(item: String) {
        when (item) {
            "refreshStream" -> {
                lifecycleScope.launch {
                    loadStream()
                }
            }
            "refreshVideo" -> {
                lifecycleScope.launch {
                    loadVideo()
                }
            }
            "refreshClip" -> {
                lifecycleScope.launch {
                    loadClip()
                }
            }
        }
    }

    fun changeQuality(selectedQuality: VideoQuality?) {
        previousQuality = quality
        quality = selectedQuality
        quality?.let { quality ->
            player?.let { player ->
                when (quality.name) {
                    VideoQuality.AUDIO_ONLY_QUALITY -> {
                        serviceListener?.changeSurfaceVisibility(false)
                        quality.url?.let {
                            val position = player.currentPosition.toLong()
                            player.reset()
                            if (offlineVideoId != null) {
                                player.setDataSource(this, it.toUri())
                            } else {
                                player.setDataSource(it)
                            }
                            seekPosition = position
                            player.prepareAsync()
                        }
                    }
                    else -> {
                        quality.url?.let {
                            val position = player.currentPosition.toLong()
                            player.reset()
                            if (offlineVideoId != null) {
                                player.setDataSource(this, it.toUri())
                            } else {
                                player.setDataSource(it)
                            }
                            seekPosition = position
                            player.prepareAsync()
                        }
                        serviceListener?.changeSurfaceVisibility(true)
                    }
                }
                val connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
                val networkCapabilities = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
                val cellular = networkCapabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
                if ((!cellular && prefs().getString(C.PLAYER_DEFAULT_QUALITY, "saved") == "saved") || (cellular && prefs().getString(C.PLAYER_DEFAULT_CELLULAR_QUALITY, "480") == "saved")) {
                    prefs().edit { putString(C.PLAYER_QUALITY, quality.name) }
                }
            }
        }
    }

    fun restartPlayer() {
        lifecycleScope.launch {
            stopAdPolling()
            loadStream(restart = true)
        }
    }

    fun startAudioOnly() {
        player?.let { player ->
            if (quality?.name != VideoQuality.AUDIO_ONLY_QUALITY) {
                restoreQuality = true
                previousQuality = quality
                quality = qualities?.find { it.name == VideoQuality.AUDIO_ONLY_QUALITY }
                quality?.let { quality ->
                    if (prefs().getBoolean(C.PLAYER_DISABLE_BACKGROUND_VIDEO, true)) {
                        serviceListener?.changeSurfaceVisibility(false)
                    }
                    if (prefs().getBoolean(C.PLAYER_USE_BACKGROUND_AUDIO_TRACK, true)) {
                        quality.url?.let { url ->
                            val position = player.currentPosition.toLong()
                            player.reset()
                            if (offlineVideoId != null) {
                                player.setDataSource(this, url.toUri())
                            } else {
                                player.setDataSource(url)
                            }
                            seekPosition = position
                            player.prepareAsync()
                        }
                    }
                }
            }
        }
    }

    fun stop(isInPIPMode: Boolean) {
        player?.let { player ->
            val isInteractive = (getSystemService(POWER_SERVICE) as PowerManager).isInteractive
            if ((!isInPIPMode && isInteractive && prefs().getBoolean(C.PLAYER_BACKGROUND_AUDIO, true))
                || (!isInPIPMode && !isInteractive && prefs().getBoolean(C.PLAYER_BACKGROUND_AUDIO_LOCKED, true))
                || (isInPIPMode && isInteractive && prefs().getBoolean(C.PLAYER_BACKGROUND_AUDIO_PIP_CLOSED, false))
                || (isInPIPMode && !isInteractive && prefs().getBoolean(C.PLAYER_BACKGROUND_AUDIO_PIP_LOCKED, true))) {
                if (player.isPlaying && quality?.name != VideoQuality.AUDIO_ONLY_QUALITY) {
                    restoreQuality = true
                    previousQuality = quality
                    quality = qualities?.find { it.name == VideoQuality.AUDIO_ONLY_QUALITY }
                    quality?.let { quality ->
                        if (prefs().getBoolean(C.PLAYER_DISABLE_BACKGROUND_VIDEO, true)) {
                            serviceListener?.changeSurfaceVisibility(false)
                        }
                        if (prefs().getBoolean(C.PLAYER_USE_BACKGROUND_AUDIO_TRACK, true)) {
                            quality.url?.let { url ->
                                val position = player.currentPosition.toLong()
                                player.reset()
                                if (offlineVideoId != null) {
                                    player.setDataSource(this, url.toUri())
                                } else {
                                    player.setDataSource(url)
                                }
                                seekPosition = position
                                player.prepareAsync()
                            }
                        }
                    }
                }
            } else {
                player.pause()
            }
        }
    }

    private fun updatePlaybackState(error: Boolean = false) {
        player?.let { player ->
            val showSeekbar = showStreamNotificationSeekbar || error || player.duration != -1
            session?.setPlaybackState(
                PlaybackState.Builder().apply {
                    setState(
                        if (!player.isPlaying) {
                            PlaybackState.STATE_PAUSED
                        } else {
                            PlaybackState.STATE_PLAYING
                        },
                        if (showSeekbar) {
                            player.currentPosition.toLong()
                        } else {
                            -1
                        },
                        if (player.isPlaying && showSeekbar) {
                            player.playbackParams.speed
                        } else {
                            0f
                        }
                    )
                    setActions(
                        (PlaybackState.ACTION_STOP
                                or PlaybackState.ACTION_PAUSE
                                or PlaybackState.ACTION_PLAY
                                or PlaybackState.ACTION_REWIND
                                or PlaybackState.ACTION_FAST_FORWARD
                                or PlaybackState.ACTION_SET_RATING
                                or PlaybackState.ACTION_PLAY_PAUSE
                                or PlaybackState.ACTION_PREPARE).let {
                            if (showSeekbar) {
                                it or PlaybackState.ACTION_SEEK_TO
                            } else {
                                it
                            }.let {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    it or PlaybackState.ACTION_SET_PLAYBACK_SPEED
                                } else {
                                    it
                                }
                            }
                        }
                    )
                    addCustomAction(INTENT_REWIND, ContextCompat.getString(this@MediaPlayerService, R.string.rewind), androidx.media3.session.R.drawable.media3_icon_rewind)
                    addCustomAction(INTENT_FAST_FORWARD, ContextCompat.getString(this@MediaPlayerService, R.string.forward), androidx.media3.session.R.drawable.media3_icon_fast_forward)
                }.build()
            )
        }
    }

    private fun updateMetadata() {
        val url = channelImage
        val bitmap = if (!url.isNullOrBlank()) {
            if (url == artworkUri && cachedBitmap != null) {
                cachedBitmap
            } else {
                val networkLibrary = prefs().getString(C.NETWORK_LIBRARY, "OkHttp")
                artworkUri = url
                bitmapLoadJob?.cancel()
                bitmapLoadJob = lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        val scheme = url.toUri().scheme
                        val response = if (scheme == "https" || scheme == "http") {
                            when {
                                networkLibrary == C.HTTP_ENGINE && xtraModule.httpEngine.value != null -> @SuppressLint("NewApi") {
                                    val response = suspendCancellableCoroutine { continuation ->
                                        val timeout = NetworkUtils.HttpEngineTimeout()
                                        val request = xtraModule.httpEngine.value!!.newUrlRequestBuilder(
                                            url,
                                            xtraModule.cronetExecutor.value,
                                            NetworkUtils.ByteArrayUrlCallback(continuation, timeout)
                                        ).build()
                                        timeout.start(request, continuation)
                                        request.start()
                                        continuation.invokeOnCancellation {
                                            request.cancel()
                                            timeout.stop()
                                        }
                                    }
                                    if (response.info.httpStatusCode in 200..299) {
                                        response.body
                                    } else null
                                }
                                networkLibrary == C.CRONET && xtraModule.cronetEngine.value != null -> {
                                    val response = suspendCancellableCoroutine { continuation ->
                                        val timeout = NetworkUtils.CronetTimeout()
                                        val request = xtraModule.cronetEngine.value!!.newUrlRequestBuilder(
                                            url,
                                            NetworkUtils.ByteArrayCronetCallback(continuation, timeout),
                                            xtraModule.cronetExecutor.value
                                        ).build()
                                        timeout.start(request, continuation)
                                        request.start()
                                        continuation.invokeOnCancellation {
                                            request.cancel()
                                            timeout.stop()
                                        }
                                    }
                                    if (response.info.httpStatusCode in 200..299) {
                                        response.body
                                    } else null
                                }
                                else -> {
                                    xtraModule.okHttpClient.value.newCall(Request.Builder().url(url).build()).executeAsync().use { response ->
                                        if (response.isSuccessful) {
                                            response.body.bytes()
                                        } else null
                                    }
                                }
                            }
                        } else {
                            FileInputStream(url).use {
                                it.readBytes()
                            }
                        }
                        if (response != null) {
                            val bitmap = BitmapFactory.decodeByteArray(response, 0, response.size)
                            if (bitmap != null) {
                                cachedBitmap = bitmap
                                withContext(Dispatchers.Main) {
                                    setMetadata(bitmap)
                                }
                            }
                        }
                    } catch (e: Exception) {

                    }
                }
                null
            }
        } else null
        setMetadata(bitmap)
    }

    private fun setMetadata(bitmap: Bitmap?) {
        player?.let { player ->
            session?.setMetadata(
                MediaMetadata.Builder().apply {
                    putText(MediaMetadata.METADATA_KEY_TITLE, title)
                    putText(MediaMetadata.METADATA_KEY_ARTIST, channelName)
                    if (bitmap != null) {
                        putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, bitmap)
                        putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, bitmap)
                    }
                    putLong(MediaMetadata.METADATA_KEY_DURATION, player.duration.toLong())
                }.build()
            )
        }
    }

    private fun updateNotification() {
        val url = channelImage
        val bitmap = if (!url.isNullOrBlank()) {
            if (url == artworkUri && cachedBitmap != null) {
                cachedBitmap
            } else {
                val networkLibrary = prefs().getString(C.NETWORK_LIBRARY, "OkHttp")
                artworkUri = url
                bitmapLoadJob?.cancel()
                bitmapLoadJob = lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        val scheme = url.toUri().scheme
                        val response = if (scheme == "https" || scheme == "http") {
                            when {
                                networkLibrary == C.HTTP_ENGINE && xtraModule.httpEngine.value != null -> @SuppressLint("NewApi") {
                                    val response = suspendCancellableCoroutine { continuation ->
                                        val timeout = NetworkUtils.HttpEngineTimeout()
                                        val request = xtraModule.httpEngine.value!!.newUrlRequestBuilder(
                                            url,
                                            xtraModule.cronetExecutor.value,
                                            NetworkUtils.ByteArrayUrlCallback(continuation, timeout)
                                        ).build()
                                        timeout.start(request, continuation)
                                        request.start()
                                        continuation.invokeOnCancellation {
                                            request.cancel()
                                            timeout.stop()
                                        }
                                    }
                                    if (response.info.httpStatusCode in 200..299) {
                                        response.body
                                    } else null
                                }
                                networkLibrary == C.CRONET && xtraModule.cronetEngine.value != null -> {
                                    val response = suspendCancellableCoroutine { continuation ->
                                        val timeout = NetworkUtils.CronetTimeout()
                                        val request = xtraModule.cronetEngine.value!!.newUrlRequestBuilder(
                                            url,
                                            NetworkUtils.ByteArrayCronetCallback(continuation, timeout),
                                            xtraModule.cronetExecutor.value
                                        ).build()
                                        timeout.start(request, continuation)
                                        request.start()
                                        continuation.invokeOnCancellation {
                                            request.cancel()
                                            timeout.stop()
                                        }
                                    }
                                    if (response.info.httpStatusCode in 200..299) {
                                        response.body
                                    } else null
                                }
                                else -> {
                                    xtraModule.okHttpClient.value.newCall(Request.Builder().url(url).build()).executeAsync().use { response ->
                                        if (response.isSuccessful) {
                                            response.body.bytes()
                                        } else null
                                    }
                                }
                            }
                        } else {
                            FileInputStream(url).use {
                                it.readBytes()
                            }
                        }
                        if (response != null) {
                            val bitmap = BitmapFactory.decodeByteArray(response, 0, response.size)
                            if (bitmap != null) {
                                cachedBitmap = bitmap
                                withContext(Dispatchers.Main) {
                                    sendNotification(bitmap)
                                }
                            }
                        }
                    } catch (e: Exception) {

                    }
                }
                null
            }
        } else null
        sendNotification(bitmap)
    }

    private fun sendNotification(bitmap: Bitmap?) {
        player?.let { player ->
            val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, getString(R.string.notification_playback_channel_id))
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }.apply {
                setContentTitle(title)
                setContentText(channelName)
                setSmallIcon(R.drawable.notification_icon)
                if (bitmap != null) {
                    setLargeIcon(bitmap)
                }
                setGroup(GROUP_KEY)
                setVisibility(Notification.VISIBILITY_PUBLIC)
                setOngoing(false)
                setOnlyAlertOnce(true)
                if (player.isPlaying && player.playbackParams.speed == 1f) {
                    setWhen(System.currentTimeMillis() - player.currentPosition)
                    setShowWhen(true)
                    setUsesChronometer(true)
                }
                setStyle(
                    Notification.MediaStyle()
                        .setMediaSession(session?.sessionToken)
                        .setShowActionsInCompactView(0, 1, 2)
                )
                setContentIntent(
                    PendingIntent.getActivity(
                        this@MediaPlayerService,
                        REQUEST_CODE_RESUME,
                        Intent(this@MediaPlayerService, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP
                            action = MainActivity.INTENT_OPEN_PLAYER
                        },
                        PendingIntent.FLAG_IMMUTABLE
                    )
                )
                addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this@MediaPlayerService, androidx.media3.session.R.drawable.media3_icon_rewind),
                        ContextCompat.getString(this@MediaPlayerService, R.string.rewind),
                        PendingIntent.getService(
                            this@MediaPlayerService,
                            REQUEST_CODE_REWIND,
                            Intent(this@MediaPlayerService, MediaPlayerService::class.java).apply {
                                action = INTENT_REWIND
                            },
                            PendingIntent.FLAG_IMMUTABLE
                        )
                    ).build()
                )
                if (!player.isPlaying) {
                    addAction(
                        Notification.Action.Builder(
                            Icon.createWithResource(this@MediaPlayerService, androidx.media3.session.R.drawable.media3_icon_play),
                            ContextCompat.getString(this@MediaPlayerService, R.string.resume),
                            PendingIntent.getService(
                                this@MediaPlayerService,
                                REQUEST_CODE_PLAY_PAUSE,
                                Intent(this@MediaPlayerService, MediaPlayerService::class.java).apply {
                                    action = INTENT_PLAY_PAUSE
                                },
                                PendingIntent.FLAG_IMMUTABLE
                            )
                        ).build()
                    )
                } else {
                    addAction(
                        Notification.Action.Builder(
                            Icon.createWithResource(this@MediaPlayerService, androidx.media3.session.R.drawable.media3_icon_pause),
                            ContextCompat.getString(this@MediaPlayerService, R.string.pause),
                            PendingIntent.getService(
                                this@MediaPlayerService,
                                REQUEST_CODE_PLAY_PAUSE,
                                Intent(this@MediaPlayerService, MediaPlayerService::class.java).apply {
                                    action = INTENT_PLAY_PAUSE
                                },
                                PendingIntent.FLAG_IMMUTABLE
                            )
                        ).build()
                    )
                }
                addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this@MediaPlayerService, androidx.media3.session.R.drawable.media3_icon_fast_forward),
                        ContextCompat.getString(this@MediaPlayerService, R.string.forward),
                        PendingIntent.getService(
                            this@MediaPlayerService,
                            REQUEST_CODE_FAST_FORWARD,
                            Intent(this@MediaPlayerService, MediaPlayerService::class.java).apply {
                                action = INTENT_FAST_FORWARD
                            },
                            PendingIntent.FLAG_IMMUTABLE
                        )
                    ).build()
                )
            }.build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }
    }

    private fun updateLoudnessEnhancer(gainMb: Int) {
        val sessionId = player?.audioSessionId ?: return
        if (sessionId == 0) return
        try {
            if (gainMb > 0) {
                if (loudnessEnhancer == null) {
                    loudnessEnhancer = LoudnessEnhancer(sessionId)
                }
                loudnessEnhancer?.setTargetGain(gainMb)
                loudnessEnhancer?.enabled = true
            } else {
                loudnessEnhancer?.enabled = false
            }
        } catch (_: Exception) {
        }
    }

    private fun applyEffectiveVolume() {
        val (base, boostMb) = PassiveFeatures.splitVolumeAndBoost(currentVolumePercent)
        val adScale = when {
            adAudioActive && adAudioModeActive == "mute" -> 0f
            adAudioActive && adAudioModeActive == "dim" -> 0.2f
            else -> 1f
        }
        val effective = base * sleepTimerFadeMultiplier * adScale
        player?.setVolume(effective, effective)
        updateLoudnessEnhancer(if (sleepTimerFadeMultiplier >= 0.99f && adScale >= 0.99f) boostMb else 0)
    }

    fun getCurrentVolume(): Float = currentVolumePercent / 100f

    fun changeVolume(volume: Float) {
        currentVolumePercent = (volume * 100f).roundToInt().coerceIn(0, 200)
        applyEffectiveVolume()
    }

    fun getPlaybackStatsText(): String {
        val p = player ?: return ""
        val lines = mutableListOf<String>()
        val qualityLabel = quality?.name ?: ""
        val w = try { p.videoWidth } catch (_: Exception) { 0 }
        val h = try { p.videoHeight } catch (_: Exception) { 0 }
        if (w > 0 && h > 0) {
            lines.add("Video: ${w}x${h}${if (qualityLabel.isNotBlank()) " ($qualityLabel)" else ""}")
        } else if (qualityLabel.isNotBlank()) {
            lines.add("Mode: $qualityLabel")
        }
        val bitrate = quality?.bitrate?.takeIf { it > 0 }
        if (bitrate != null) {
            val mbps = bitrate / 1_000_000.0
            lines.add("Bitrate: ${if (mbps >= 1.0) "%.2f Mbps".format(mbps) else "${bitrate / 1000} kbps"}")
        }
        val speed = try { p.playbackParams.speed } catch (_: Exception) { 1f }
        val boostText = if (currentVolumePercent > 100) " · Boost: +${currentVolumePercent - 100}%" else ""
        lines.add("Engine: MediaPlayer · Speed: %.2fx%s".format(speed, boostText))
        val bytes = getSessionDataUsageBytes()
        if (bytes > 0L) {
            lines.add("Data: ${Formatter.formatShortFileSize(this, bytes)}")
        }
        return lines.joinToString("\n")
    }

    private fun isHeadsetDevice(device: AudioDeviceInfo): Boolean {
        val type = device.type
        if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        ) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && type == AudioDeviceInfo.TYPE_HEARING_AID) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)) return true
        return false
    }

    fun setSleepTimerFadeScale(scale: Float) {
        sleepTimerFadeMultiplier = scale.coerceIn(0f, 1f)
        applyEffectiveVolume()
    }

    private fun updateStreamStatus(status: StreamStatus) {
        streamStatus = status
        serviceListener?.onStreamStatusChanged(status)
    }

    private fun startOfflineReconnectLoop() {
        if (offlineReconnectJob?.isActive == true) return
        val login = channelLogin ?: return
        offlineReconnectJob = lifecycleScope.launch {
            val deadline = SystemClock.elapsedRealtime() + 30 * 60_000L
            while (isActive && SystemClock.elapsedRealtime() < deadline) {
                delay(15_000L)
                val isLive = try {
                    val networkLibrary = prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP)
                    val gqlHeaders = TwitchApiHelper.getGQLHeaders(this@MediaPlayerService)
                    val resp = xtraModule.graphQLRepository.loadViewerCount(networkLibrary, gqlHeaders, login)
                    resp.data?.user?.stream?.id != null
                } catch (_: Exception) {
                    false
                }
                if (isLive) {
                    updateStreamStatus(StreamStatus.RECONNECTING)
                    restartPlayer()
                    break
                }
            }
            offlineReconnectJob = null
        }
    }

    private fun startAdPollingIfNeeded() {
        if (type != STREAM) return
        val mode = prefs().getString(C.PLAYER_AD_AUDIO_MODE, "mute") ?: "mute"
        if (mode == "off") {
            stopAdPolling()
            return
        }
        val mediaPlaylistUrl = quality?.url?.takeIf { it.startsWith("http") } ?: return
        if (adPollJob?.isActive == true) return
        adPollJob = lifecycleScope.launch {
            while (isActive) {
                val activeMode = prefs().getString(C.PLAYER_AD_AUDIO_MODE, "mute") ?: "mute"
                if (activeMode == "off") {
                    stopAdPolling()
                    break
                }
                val isAd = try {
                    withContext(Dispatchers.IO) {
                        xtraModule.okHttpClient.value.newCall(Request.Builder().url(mediaPlaylistUrl).build()).executeAsync().use { response ->
                            if (response.isSuccessful) {
                                PassiveFeatures.hasTwitchAdMarkers(response.body.string())
                            } else false
                        }
                    }
                } catch (_: Exception) {
                    false
                }
                if (isAd != adAudioActive || (isAd && adAudioModeActive != activeMode)) {
                    adAudioActive = isAd
                    adAudioModeActive = if (isAd) activeMode else null
                    applyEffectiveVolume()
                    serviceListener?.onAdAudioStateChanged(adAudioModeActive)
                }
                delay(6_000L)
            }
        }
    }

    private fun stopAdPolling() {
        adPollJob?.cancel()
        adPollJob = null
        if (adAudioActive || adAudioModeActive != null) {
            adAudioActive = false
            adAudioModeActive = null
            applyEffectiveVolume()
            serviceListener?.onAdAudioStateChanged(null)
        }
    }

    private fun sampleDataUsage(playing: Boolean) {
        if (type == OFFLINE_VIDEO) {
            lastTrafficUidBytes = -1L
            return
        }
        val current = TrafficStats.getUidRxBytes(Process.myUid())
        if (current == TrafficStats.UNSUPPORTED.toLong() || current < 0L) return
        if (playing) {
            val prev = lastTrafficUidBytes
            if (prev >= 0L && current > prev) {
                sessionBytes += (current - prev)
            }
            lastTrafficUidBytes = current
        } else {
            lastTrafficUidBytes = -1L
        }
    }

    fun getSessionDataUsageBytes(): Long {
        if (player?.isPlaying == true) {
            sampleDataUsage(true)
        }
        return sessionBytes
    }

    fun applyResumeRewindIfNeeded() {
        if ((type == VIDEO || type == OFFLINE_VIDEO) && pausedAtElapsedMs > 0L) {
            val pausedDuration = SystemClock.elapsedRealtime() - pausedAtElapsedMs
            pausedAtElapsedMs = 0L
            if (pausedDuration >= PassiveFeatures.RESUME_REWIND_MIN_PAUSE_MS) {
                val rewindSeconds = prefs().getString(C.PLAYER_RESUME_REWIND, "3")?.toIntOrNull() ?: 3
                if (rewindSeconds > 0) {
                    player?.let { p ->
                        if (p.currentPosition > 0) {
                            val target = PassiveFeatures.applyResumeRewind(p.currentPosition.toLong(), rewindSeconds)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                p.seekTo(target, MediaPlayer.SEEK_CLOSEST)
                            } else {
                                p.seekTo(target.toInt())
                            }
                        }
                    }
                }
            }
        }
    }

    private fun registerPassiveMonitors() {
        lastIsCellular = isCurrentlyCellular()
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                handleNetworkTransportChange(networkCapabilities)
            }

            override fun onAvailable(network: Network) {
                cm.getNetworkCapabilities(network)?.let { handleNetworkTransportChange(it) }
            }
        }
        try {
            cm.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                cb
            )
            networkSwitchCallback = cb
        } catch (_: Exception) {
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent == null) return
                val threshold = prefs().getString(C.PLAYER_LOW_BATTERY_PAUSE, "15")?.toIntOrNull() ?: 0
                if (threshold <= 0) {
                    lowBatteryPausedTriggered = false
                    return
                }
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level < 0 || scale <= 0) return
                val percent = (level * 100f / scale).roundToInt().coerceIn(0, 100)
                val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
                val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                val charging = plugged != 0 || status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
                if (charging || percent > threshold) {
                    lowBatteryPausedTriggered = false
                } else if (!lowBatteryPausedTriggered && player?.isPlaying == true) {
                    lowBatteryPausedTriggered = true
                    player?.pause()
                    updatePlayingState()
                    playerListener?.onIsPlayingChanged()
                    serviceListener?.toast(getString(R.string.paused_low_battery, percent), Toast.LENGTH_LONG)
                }
            }
        }
        try {
            ContextCompat.registerReceiver(
                this,
                receiver,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            batteryReceiver = receiver
        } catch (_: Exception) {
        }

        val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        val deviceCallback = object : AudioDeviceCallback() {
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                if (removedDevices.any { isHeadsetDevice(it) } && player?.isPlaying == true) {
                    if (prefs().getBoolean(C.PLAYER_HANDLE_AUDIO_BECOMING_NOISY, true)) {
                        pausedByHeadsetDisconnectAtMs = SystemClock.elapsedRealtime()
                        player?.pause()
                        updatePlayingState()
                        playerListener?.onIsPlayingChanged()
                    }
                }
            }

            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                if (addedDevices.any { isHeadsetDevice(it) } &&
                    prefs().getBoolean(C.PLAYER_HEADSET_AUTO_RESUME, true) &&
                    pausedByHeadsetDisconnectAtMs > 0L
                ) {
                    val elapsed = SystemClock.elapsedRealtime() - pausedByHeadsetDisconnectAtMs
                    pausedByHeadsetDisconnectAtMs = 0L
                    if (elapsed <= 30 * 60_000L && player?.isPlaying == false) {
                        applyResumeRewindIfNeeded()
                        player?.start()
                        updatePlayingState()
                        playerListener?.onIsPlayingChanged()
                    }
                }
            }
        }
        try {
            audioManager.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
            audioDeviceCallback = deviceCallback
        } catch (_: Exception) {
        }
    }

    private fun handleNetworkTransportChange(capabilities: NetworkCapabilities) {
        val isCellular = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val previous = lastIsCellular
        lastIsCellular = isCellular
        if (previous == null || previous == isCellular) return
        if (!prefs().getBoolean(C.PLAYER_AUTO_SWITCH_QUALITY_NETWORK, true)) return
        Handler(Looper.getMainLooper()).post {
            if (!loaded || qualities.isNullOrEmpty() || type == OFFLINE_VIDEO || restoreQuality) return@post
            val target = resolveDefaultQuality(isCellular) ?: return@post
            if (target.name != quality?.name || target.url != quality?.url) {
                changeQuality(target)
                serviceListener?.changePlayerMode()
                serviceListener?.onQualityChanged()
                val label = when (target.name) {
                    VideoQuality.AUTO_QUALITY -> getString(R.string.auto)
                    VideoQuality.SOURCE_QUALITY -> getString(R.string.source)
                    VideoQuality.AUDIO_ONLY_QUALITY -> getString(R.string.audio_only)
                    else -> target.name ?: ""
                }
                val resId = if (isCellular) R.string.switched_quality_mobile else R.string.switched_quality_wifi
                serviceListener?.toast(getString(resId, label), Toast.LENGTH_SHORT)
            }
        }
    }

    private fun checkCompletionCleanup(positionMs: Long, durationMs: Long, ended: Boolean) {
        val completed = ended || PassiveFeatures.isVideoCompleted(positionMs, durationMs)
        if (!completed) return
        when (type) {
            VIDEO -> {
                if (!completionHandled && prefs().getString(C.UI_BOOKMARK_WATCHED_ACTION, "dim") == "remove") {
                    val id = videoId
                    if (!id.isNullOrBlank()) {
                        completionHandled = true
                        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                            xtraModule.bookmarksRepository.getByVideoId(id)?.let { bookmark ->
                                xtraModule.bookmarksRepository.delete(bookmark)
                            }
                        }
                    }
                }
            }
            OFFLINE_VIDEO -> {
                if (prefs().getBoolean(C.DOWNLOAD_AUTO_DELETE_WATCHED, false)) {
                    val id = offlineVideoId ?: return
                    if (ended && !completionHandled) {
                        completionHandled = true
                        pendingDeleteOfflineVideoId = null
                        player?.stop()
                        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                            xtraModule.offlineVideosRepository.getById(id)?.let { video ->
                                PassiveFeatures.deleteOfflineVideo(applicationContext, xtraModule.offlineVideosRepository, video, keepFiles = false)
                            }
                        }
                        serviceListener?.toast(R.string.download_auto_deleted, Toast.LENGTH_SHORT)
                    } else if (!completionHandled) {
                        pendingDeleteOfflineVideoId = id
                    }
                }
            }
        }
    }

    fun setSleepTimer(duration: Long): Long {
        val endTime = sleepTimerEndTime
        sleepTimer?.cancel()
        sleepTimerFadeJob?.cancel()
        sleepTimerFadeJob = null
        sleepTimerEndTime = 0L
        if (duration <= 0L) {
            setSleepTimerFadeScale(1f)
        } else {
            sleepTimer = Timer().apply {
                schedule(duration) {
                    Handler(Looper.getMainLooper()).post {
                        savePosition()
                        player?.pause()
                        updatePlayingState()
                        playerListener?.onIsPlayingChanged()
                        stopSelf()
                    }
                }
            }
            sleepTimerEndTime = System.currentTimeMillis() + duration
            val fadeSeconds = prefs().getString(C.SLEEP_TIMER_FADE_OUT, "15")?.toIntOrNull() ?: 15
            if (fadeSeconds > 0) {
                val fadeMs = fadeSeconds * 1000L
                val end = sleepTimerEndTime
                sleepTimerFadeJob = lifecycleScope.launch {
                    val waitMs = (duration - fadeMs).coerceAtLeast(0L)
                    if (waitMs > 0L) delay(waitMs)
                    while (isActive) {
                        val remaining = end - System.currentTimeMillis()
                        setSleepTimerFadeScale(PassiveFeatures.sleepTimerFadeScale(remaining, fadeMs))
                        if (remaining <= 0L) break
                        delay(200L)
                    }
                }
            } else {
                setSleepTimerFadeScale(1f)
            }
        }
        return endTime
    }

    fun setStopServiceTimer(start: Boolean) {
        if (start) {
            if (stopServiceTimer == null && player?.isPlaying == false) {
                stopServiceTimer = Timer().apply {
                    schedule(600000) {
                        Handler(Looper.getMainLooper()).post {
                            stopSelf()
                        }
                    }
                }
            }
        } else {
            stopServiceTimer?.cancel()
            stopServiceTimer = null
        }
    }

    fun toggleDynamicsProcessing(): Boolean {
        if (dynamicsProcessing?.enabled == true) {
            dynamicsProcessing?.enabled = false
        } else {
            if (dynamicsProcessing == null) {
                player?.audioSessionId?.let { reinitializeDynamicsProcessing(it) }
            } else {
                dynamicsProcessing?.enabled = true
            }
        }
        val enabled = dynamicsProcessing?.enabled == true
        prefs().edit { putBoolean(C.PLAYER_AUDIO_COMPRESSOR, enabled) }
        return enabled
    }

    private fun reinitializeDynamicsProcessing(audioSessionId: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            dynamicsProcessing = DynamicsProcessing(0, audioSessionId, null).apply {
                for (channelIdx in 0 until channelCount) {
                    for (bandIdx in 0 until getMbcByChannelIndex(channelIdx).bandCount) {
                        setMbcBandByChannelIndex(
                            channelIdx,
                            bandIdx,
                            getMbcBandByChannelIndex(channelIdx, bandIdx).apply {
                                attackTime = 0f
                                releaseTime = 0.25f
                                ratio = 1.6f
                                threshold = -50f
                                kneeWidth = 40f
                                preGain = 0f
                                postGain = 10f
                            }
                        )
                    }
                }
                enabled = true
            }
        }
    }

    private fun savePosition() {
        player?.let { player ->
            if (player.duration != -1) {
                if (prefs().getBoolean(C.PLAYER_USE_VIDEO_POSITIONS, true)) {
                    when (type) {
                        VIDEO -> {
                            videoId?.toLongOrNull()?.let {
                                runBlocking {
                                    xtraModule.playerRepository.saveVideoPosition(VideoPosition(it, player.currentPosition.toLong()))
                                }
                            }
                        }
                        OFFLINE_VIDEO -> {
                            offlineVideoId?.let {
                                runBlocking {
                                    xtraModule.offlineVideosRepository.updatePosition(it, player.currentPosition.toLong())
                                }
                            }
                        }
                    }
                }
                val dur = player.duration.takeIf { it > 0 }?.toLong() ?: (durationSeconds?.times(1000L) ?: 0L)
                checkCompletionCleanup(player.currentPosition.toLong(), dur, ended = false)
                runBlocking {
                    xtraModule.playerRepository.deletePlaybackStates()
                }
            }
        }
    }

    fun updatePlayingState() {
        updatePlaybackState()
        updateNotification()
        player?.let { player ->
            if (player.isPlaying) {
                pausedAtElapsedMs = 0L
                sampleDataUsage(true)
                if (type != OFFLINE_VIDEO && dataUsageJob?.isActive != true) {
                    dataUsageJob = lifecycleScope.launch {
                        while (isActive) {
                            delay(2_000L)
                            if (this@MediaPlayerService.player?.isPlaying == true) {
                                sampleDataUsage(true)
                            } else {
                                break
                            }
                        }
                    }
                }
                if (type == STREAM) {
                    startAdPollingIfNeeded()
                }
                if (savePositionTimer == null && type != STREAM) {
                    savePositionTimer = Timer().apply {
                        scheduleAtFixedRate(30000, 30000) {
                            Handler(Looper.getMainLooper()).post {
                                updateSavedPosition()
                            }
                        }
                    }
                }
                stopServiceTimer?.cancel()
                stopServiceTimer = null
            } else {
                sampleDataUsage(false)
                dataUsageJob?.cancel()
                dataUsageJob = null
                stopAdPolling()
                offlineReconnectJob?.cancel()
                offlineReconnectJob = null
                if ((type == VIDEO || type == OFFLINE_VIDEO) && pausedAtElapsedMs == 0L) {
                    pausedAtElapsedMs = SystemClock.elapsedRealtime()
                }
                savePositionTimer?.cancel()
                savePositionTimer = null
                updateSavedPosition()
                if (stopServiceTimer == null && serviceListener == null) {
                    stopServiceTimer = Timer().apply {
                        schedule(600000) {
                            Handler(Looper.getMainLooper()).post {
                                stopSelf()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun updateSavedPosition() {
        player?.let { player ->
            if (player.duration != -1) {
                val currentPosition = player.currentPosition.toLong()
                val dur = player.duration.takeIf { it > 0 }?.toLong() ?: (durationSeconds?.times(1000L) ?: 0L)
                checkCompletionCleanup(currentPosition, dur, ended = false)
                val savedPosition = lastSavedPosition
                if (savedPosition == null || currentPosition - savedPosition !in 0..2000) {
                    lastSavedPosition = currentPosition
                    if (prefs().getBoolean(C.PLAYER_USE_VIDEO_POSITIONS, true)) {
                        when (type) {
                            VIDEO -> {
                                videoId?.toLongOrNull()?.let {
                                    runBlocking {
                                        xtraModule.playerRepository.saveVideoPosition(VideoPosition(it, currentPosition))
                                    }
                                }
                            }
                            OFFLINE_VIDEO -> {
                                offlineVideoId?.let {
                                    runBlocking {
                                        xtraModule.offlineVideosRepository.updatePosition(it, currentPosition)
                                    }
                                }
                            }
                        }
                    }
                    runBlocking {
                        savePlaybackState(currentPosition, !player.isPlaying)
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            INTENT_REWIND -> {
                player?.let { player ->
                    val rewindMs = (prefs().getString(C.PLAYER_REWIND, "10")?.toLongOrNull() ?: 10) * 1000
                    val position = player.currentPosition - rewindMs
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        player.seekTo(position, MediaPlayer.SEEK_CLOSEST)
                    } else {
                        player.seekTo(position.toInt())
                    }
                }
            }
            INTENT_PLAY_PAUSE -> {
                player?.let { player ->
                    if (player.isPlaying) {
                        player.pause()
                    } else {
                        applyResumeRewindIfNeeded()
                        player.start()
                    }
                    updatePlayingState()
                    playerListener?.onIsPlayingChanged()
                }
            }
            INTENT_FAST_FORWARD -> {
                player?.let { player ->
                    val fastForwardMs = (prefs().getString(C.PLAYER_FORWARD, "10")?.toLongOrNull() ?: 10) * 1000
                    val position = player.currentPosition + fastForwardMs
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        player.seekTo(position, MediaPlayer.SEEK_CLOSEST)
                    } else {
                        player.seekTo(position.toInt())
                    }
                }
            }
            INTENT_START -> create(restorePauseState = true)
            Intent.ACTION_MEDIA_BUTTON -> create(restorePauseState = false)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return ServiceBinder()
    }

    inner class ServiceBinder : Binder() {
        fun getService() = this@MediaPlayerService
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        savePosition()
        player?.pause()
        updatePlayingState()
        playerListener?.onIsPlayingChanged()
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        networkSwitchCallback?.let {
            try {
                (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it)
            } catch (_: Exception) {
            }
            networkSwitchCallback = null
        }
        batteryReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
            }
            batteryReceiver = null
        }
        audioDeviceCallback?.let {
            try {
                (getSystemService(AUDIO_SERVICE) as AudioManager).unregisterAudioDeviceCallback(it)
            } catch (_: Exception) {
            }
            audioDeviceCallback = null
        }
        loudnessEnhancer?.let {
            try {
                it.release()
            } catch (_: Exception) {
            }
            loudnessEnhancer = null
        }
        sleepTimer?.cancel()
        sleepTimerFadeJob?.cancel()
        bufferingPillJob?.cancel()
        offlineReconnectJob?.cancel()
        adPollJob?.cancel()
        dataUsageJob?.cancel()
        wifiLock?.release()
        player?.release()
        session?.release()
        bitmapLoadJob?.cancel()
        notificationManager?.cancel(NOTIFICATION_ID)
        val deleteId = pendingDeleteOfflineVideoId
        pendingDeleteOfflineVideoId = null
        if (deleteId != null && !completionHandled && prefs().getBoolean(C.DOWNLOAD_AUTO_DELETE_WATCHED, false)) {
            completionHandled = true
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                xtraModule.offlineVideosRepository.getById(deleteId)?.let { video ->
                    PassiveFeatures.deleteOfflineVideo(applicationContext, xtraModule.offlineVideosRepository, video, keepFiles = false)
                }
            }
        }
    }

    companion object {
        private const val NOTIFICATION_ID = 1001
        private const val GROUP_KEY = "com.github.andreyasadchy.xtra.PLAYBACK_NOTIFICATIONS"

        private const val REQUEST_CODE_RESUME = 0
        private const val REQUEST_CODE_REWIND = 1
        private const val REQUEST_CODE_PLAY_PAUSE = 2
        private const val REQUEST_CODE_FAST_FORWARD = 3

        private const val INTENT_REWIND = "com.github.andreyasadchy.xtra.REWIND"
        private const val INTENT_PLAY_PAUSE = "com.github.andreyasadchy.xtra.PLAY_PAUSE"
        private const val INTENT_FAST_FORWARD = "com.github.andreyasadchy.xtra.FAST_FORWARD"
        const val INTENT_START = "com.github.andreyasadchy.xtra.START_PLAYBACK_SERVICE"
    }
}