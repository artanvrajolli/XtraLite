package com.github.andreyasadchy.xtra.ui.main

import android.app.ActivityOptions
import android.app.PictureInPictureParams
import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.ext.SdkExtensions
import android.provider.Settings
import android.text.format.Formatter
import android.util.Log
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.content.res.use
import androidx.core.net.toUri
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.FragmentTransaction
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withStarted
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.navigation.NavController
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.ui.NavigationUI
import androidx.navigation.ui.setupWithNavController
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.github.andreyasadchy.xtra.R
import com.github.andreyasadchy.xtra.XtraApp
import com.github.andreyasadchy.xtra.databinding.ActivityMainBinding
import com.github.andreyasadchy.xtra.databinding.DialogUpdateDownloadBinding
import com.github.andreyasadchy.xtra.model.PlaybackState
import com.github.andreyasadchy.xtra.model.ui.Clip
import com.github.andreyasadchy.xtra.model.ui.OfflineVideo
import com.github.andreyasadchy.xtra.model.ui.Stream
import com.github.andreyasadchy.xtra.model.ui.Video
import com.github.andreyasadchy.xtra.ui.channel.ChannelPagerFragmentDirections
import com.github.andreyasadchy.xtra.ui.common.IntegrityDialog
import com.github.andreyasadchy.xtra.ui.common.Scrollable
import com.github.andreyasadchy.xtra.ui.download.DownloadCleanupWorker
import com.github.andreyasadchy.xtra.ui.download.StreamDownloadService
import com.github.andreyasadchy.xtra.ui.download.VideoDownloadService
import com.github.andreyasadchy.xtra.ui.game.GameMediaFragmentDirections
import com.github.andreyasadchy.xtra.ui.game.GamePagerFragmentDirections
import com.github.andreyasadchy.xtra.ui.games.GamesFragmentDirections
import com.github.andreyasadchy.xtra.ui.main.MainViewModel.Companion.MainViewModelFactory
import com.github.andreyasadchy.xtra.ui.player.BasePlaybackService
import com.github.andreyasadchy.xtra.ui.player.ExoPlayerFragment
import com.github.andreyasadchy.xtra.ui.player.MediaPlayerFragment
import com.github.andreyasadchy.xtra.ui.player.PlayerFragment
import com.github.andreyasadchy.xtra.ui.saved.SavedMediaFragment
import com.github.andreyasadchy.xtra.ui.saved.SavedPagerFragment
import com.github.andreyasadchy.xtra.ui.saved.downloads.DownloadsFragment
import com.github.andreyasadchy.xtra.ui.team.TeamFragmentDirections
import com.github.andreyasadchy.xtra.ui.top.TopStreamsFragmentDirections
import com.github.andreyasadchy.xtra.util.BrowseChrome
import com.github.andreyasadchy.xtra.util.BrowseInsets
import com.github.andreyasadchy.xtra.util.C
import com.github.andreyasadchy.xtra.util.CastManager
import com.github.andreyasadchy.xtra.util.PassiveFeatures
import com.github.andreyasadchy.xtra.util.ReleaseUpdate
import com.github.andreyasadchy.xtra.util.TwitchApiHelper
import com.github.andreyasadchy.xtra.util.applyTheme
import com.github.andreyasadchy.xtra.util.getAlertDialogBuilder
import com.github.andreyasadchy.xtra.util.prefs
import com.github.andreyasadchy.xtra.util.tokenPrefs
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.media.ImageHints
import com.google.android.gms.cast.framework.media.ImagePicker
import com.google.android.gms.cast.framework.media.uicontroller.UIMediaController
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.material.color.MaterialColors
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.chromium.net.CronetProvider
import java.util.Timer
import java.util.concurrent.TimeUnit
import kotlin.concurrent.schedule

class MainActivity : AppCompatActivity() {

    private var castUiController: UIMediaController? = null

    companion object {
        const val KEY_VIDEO = "video"

        const val INTENT_INSTALL_UPDATE = "com.github.andreyasadchy.xtra.INSTALL_UPDATE"
        const val INTENT_LIVE_NOTIFICATION = "com.github.andreyasadchy.xtra.LIVE_NOTIFICATION"
        const val INTENT_OPEN_DOWNLOADS_TAB = "com.github.andreyasadchy.xtra.OPEN_DOWNLOADS_TAB"
        const val INTENT_OPEN_DOWNLOADED_VIDEO = "com.github.andreyasadchy.xtra.OPEN_DOWNLOADED_VIDEO"
        const val INTENT_OPEN_PLAYER = "com.github.andreyasadchy.xtra.OPEN_PLAYER"
        const val INTENT_START_AUDIO_ONLY = "com.github.andreyasadchy.xtra.START_AUDIO_ONLY"
        const val INTENT_PLAY_PAUSE_PLAYER = "com.github.andreyasadchy.xtra.PLAY_PAUSE_PLAYER"
        const val INTENT_WIDGET_STREAM = "com.github.andreyasadchy.xtra.WIDGET_STREAM"

        const val EXTRA_WIDGET_STREAM_ID = "widget_stream_id"
        const val EXTRA_WIDGET_CHANNEL_ID = "widget_channel_id"
        const val EXTRA_WIDGET_CHANNEL_LOGIN = "widget_channel_login"
        const val EXTRA_WIDGET_CHANNEL_NAME = "widget_channel_name"
        const val EXTRA_WIDGET_CHANNEL_IMAGE = "widget_channel_image"
        const val EXTRA_WIDGET_GAME_ID = "widget_game_id"
        const val EXTRA_WIDGET_GAME_SLUG = "widget_game_slug"
        const val EXTRA_WIDGET_GAME_NAME = "widget_game_name"
        const val EXTRA_WIDGET_TITLE = "widget_title"
        const val EXTRA_WIDGET_CREATED_AT = "widget_created_at"
        const val EXTRA_WIDGET_VIEWER_COUNT = "widget_viewer_count"
    }

    private lateinit var binding: ActivityMainBinding
    private val viewModel: MainViewModel by viewModels { MainViewModelFactory }
    private lateinit var navController: NavController
    var playerFragment: Fragment? = null
        private set
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var pipActionReceiver: BroadcastReceiver? = null
    private lateinit var prefs: SharedPreferences
    var settingsResultLauncher: ActivityResultLauncher<Intent>? = null
    var loginResultLauncher: ActivityResultLauncher<Intent>? = null
    var logoutResultLauncher: ActivityResultLauncher<Intent>? = null
    private var updateDownloadDialogBinding: DialogUpdateDownloadBinding? = null
    private var updateDownloadDialog: AlertDialog? = null

    private val updatePermissionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
            startAvailableUpdate()
        }
    }

    //Lifecycle methods

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = prefs()
        migrateSettings()
        DownloadCleanupWorker.schedule(applicationContext)
        val maxDownloadDays = prefs.getString(C.DOWNLOAD_AUTO_DELETE_DAYS, "0")?.toIntOrNull() ?: 0
        if (maxDownloadDays > 0) {
            lifecycleScope.launch(Dispatchers.IO) {
                DownloadCleanupWorker.cleanupExpiredDownloads(applicationContext)
            }
        }
        if (tokenPrefs().getLong(C.UPDATE_LAST_CHECKED, 0) <= 0L) {
            tokenPrefs().edit {
                putLong(C.UPDATE_LAST_CHECKED, System.currentTimeMillis())
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.integrity.collect {
                    if (prefs.getBoolean(C.USE_WEBVIEW_INTEGRITY, true)) {
                        getNewIntegrityToken(null, supportFragmentManager)
                    }
                }
            }
        }
        applyTheme()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        val ignoreCutouts = prefs.getBoolean(C.UI_DRAW_BEHIND_CUTOUTS, false)
        BrowseInsets.install(binding.navHostFragment, ignoreCutouts)
        supportFragmentManager.registerFragmentLifecycleCallbacks(object : FragmentManager.FragmentLifecycleCallbacks() {
            override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, savedInstanceState: Bundle?) {
                BrowseChrome.update(v)
            }
        }, true)
        BrowseChrome.update(binding.root)
        binding.updateButton.setOnClickListener { startAvailableUpdate() }
        setUpCast()
        setNavBarColor(resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            val insets = if (ignoreCutouts) {
                windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            } else {
                windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.displayCutout())
            }
            binding.navHostFragment.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                leftMargin = insets.left
                rightMargin = insets.right
            }
            binding.navBarContainer.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                leftMargin = insets.left
                rightMargin = insets.right
            }
            binding.updateButton.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                marginEnd = insets.right + (16 * resources.displayMetrics.density).toInt()
            }
            windowInsets
        }
        settingsResultLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                recreate()
            }
        }
        loginResultLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                restartActivity()
            }
        }
        logoutResultLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            restartActivity()
        }

        var initialized = savedInstanceState != null
        initNavigation()
        val connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        if (!initialized) {
            val networkCapabilities = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
            val isNetworkAvailable = networkCapabilities != null
                    && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (!isNetworkAvailable) {
                initialized = true
                Toast.makeText(this, R.string.no_connection, Toast.LENGTH_SHORT).show()
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.checkNetworkStatus.collectLatest {
                    if (it) {
                        val connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
                        val networkCapabilities = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
                        val isNetworkAvailable = networkCapabilities != null
                                && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                                && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        if (viewModel.isNetworkAvailable.value != isNetworkAvailable) {
                            viewModel.isNetworkAvailable.value = isNetworkAvailable
                            if (initialized) {
                                Toast.makeText(this@MainActivity, if (isNetworkAvailable) R.string.connection_restored else R.string.no_connection, Toast.LENGTH_SHORT).show()
                            } else {
                                initialized = true
                            }
                            if (isNetworkAvailable) {
                                if (!TwitchApiHelper.checkedValidation && prefs.getBoolean(C.VALIDATE_TOKENS, true)) {
                                    viewModel.validate(
                                        prefs.getString(C.NETWORK_LIBRARY, C.OKHTTP),
                                        TwitchApiHelper.getGQLHeaders(this@MainActivity, true),
                                        prefs.getString(C.GQL_CLIENT_ID_WEB, "kimne78kx3ncx6brgo4mv6wki5h1ko"),
                                        tokenPrefs().getString(C.GQL_TOKEN_WEB, null)?.takeIf { it.isNotBlank() }?.let { TwitchApiHelper.addTokenPrefixGQL(it) },
                                        TwitchApiHelper.getHelixHeaders(this@MainActivity),
                                        this@MainActivity.tokenPrefs().getString(C.USER_ID, null),
                                        this@MainActivity.tokenPrefs().getString(C.USERNAME, null),
                                        this@MainActivity
                                    )
                                }
                                if (!viewModel.checkedUpdates && prefs.getBoolean(C.UPDATE_CHECK_ENABLED, true)) {
                                    viewModel.checkUpdates(
                                        prefs.getString(C.NETWORK_LIBRARY, C.OKHTTP),
                                        prefs.getString(C.UPDATE_URL, null) ?: ReleaseUpdate.RELEASE_URL
                                    )
                                }
                            }
                        }
                        viewModel.checkNetworkStatus.value = false
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.checkCellularStatus.collectLatest {
                    if (it) {
                        val connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
                        val networkCapabilities = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
                        val cellular = networkCapabilities != null && networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                        if (!cellular) {
                            if (prefs.getBoolean(C.DOWNLOAD_WIFI_ONLY, false)) {
                                val downloads = viewModel.getWaitingDownloads()
                                if (downloads.isNotEmpty()) {
                                    downloads.forEach {
                                        val intent = if (it.live) {
                                            Intent(this@MainActivity, StreamDownloadService::class.java).apply {
                                                action = StreamDownloadService.INTENT_START
                                                putExtra(StreamDownloadService.KEY_VIDEO_ID, it.id)
                                            }
                                        } else {
                                            Intent(this@MainActivity, VideoDownloadService::class.java).apply {
                                                action = VideoDownloadService.INTENT_START
                                                putExtra(VideoDownloadService.KEY_VIDEO_ID, it.id)
                                            }
                                        }
                                        startService(intent)
                                    }
                                    val currentFragment = supportFragmentManager.findFragmentById(R.id.navHostFragment)?.childFragmentManager?.fragments?.getOrNull(0)
                                    if (currentFragment is SavedPagerFragment || currentFragment is SavedMediaFragment) {
                                        val fragment = currentFragment.childFragmentManager.fragments.find { it is DownloadsFragment }
                                        if (downloads.any { it.live }) {
                                            (fragment as? DownloadsFragment)?.bindStreamDownloadService(true)
                                        }
                                        if (downloads.any { !it.live }) {
                                            (fragment as? DownloadsFragment)?.bindVideoDownloadService(true)
                                        }
                                    }
                                }
                            }
                        }
                        viewModel.checkCellularStatus.value = false
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.startDownloadService.collect {
                    val videoId = it.first
                    val live = it.second
                    if (live) {
                        val intent = Intent(this@MainActivity, StreamDownloadService::class.java).apply {
                            action = StreamDownloadService.INTENT_START
                            putExtra(StreamDownloadService.KEY_VIDEO_ID, videoId)
                        }
                        startService(intent)
                    } else {
                        val intent = Intent(this@MainActivity, VideoDownloadService::class.java).apply {
                            action = VideoDownloadService.INTENT_START
                            putExtra(VideoDownloadService.KEY_VIDEO_ID, videoId)
                        }
                        startService(intent)
                    }
                    val currentFragment = supportFragmentManager.findFragmentById(R.id.navHostFragment)?.childFragmentManager?.fragments?.getOrNull(0)
                    if (currentFragment is SavedPagerFragment || currentFragment is SavedMediaFragment) {
                        val fragment = currentFragment.childFragmentManager.fragments.find { it is DownloadsFragment }
                        if (live) {
                            (fragment as? DownloadsFragment)?.bindStreamDownloadService(true)
                        } else {
                            (fragment as? DownloadsFragment)?.bindVideoDownloadService(true)
                        }
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.updateUrl.collectLatest { url ->
                    binding.updateButton.isVisible = url != null && !viewModel.isPlayerOpened
                    binding.updateButton.contentDescription = getString(R.string.update_to_version, viewModel.updateVersion)
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.updateProgress.collectLatest {
                    updateDownloadDialogBinding?.let { binding ->
                        val size = viewModel.updateSize?.takeIf { it > 0 }
                        if (size != null) {
                            binding.textView.text = getString(
                                R.string.downloading_update_progress,
                                Formatter.formatFileSize(this@MainActivity, it.toLong()),
                                Formatter.formatFileSize(this@MainActivity, size),
                            )
                            binding.progressBar.progress = (((it.toFloat() / size) * 100)).toInt()
                        }
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.updateDownloading.collectLatest { downloading ->
                    binding.updateButton.isEnabled = !downloading
                    if (downloading) showUpdateDownloadDialog() else updateDownloadDialog?.dismiss()
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.updateError.collectLatest { failed ->
                    if (failed) {
                        Toast.makeText(this@MainActivity, R.string.update_failed, Toast.LENGTH_LONG).show()
                        viewModel.updateError.value = false
                    }
                }
            }
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                lifecycleScope.launch {
                    viewModel.checkNetworkStatus.value = true
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                lifecycleScope.launch {
                    viewModel.checkCellularStatus.value = true
                }
            }

            override fun onLost(network: Network) {
                lifecycleScope.launch {
                    viewModel.checkNetworkStatus.value = true
                }
            }
        }
        connectivityManager.registerNetworkCallback(
            NetworkRequest.Builder().apply {
                addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            }.build(),
            callback
        )
        networkCallback = callback
        val pipReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    INTENT_START_AUDIO_ONLY -> {
                        (playerFragment as? PlayerFragment)?.startAudioOnly()
                        moveTaskToBack(false)
                    }
                    INTENT_PLAY_PAUSE_PLAYER -> {
                        (playerFragment as? PlayerFragment)?.playPause()
                    }
                }
            }
        }
        ContextCompat.registerReceiver(
            this,
            pipReceiver,
            IntentFilter().apply {
                addAction(INTENT_START_AUDIO_ONLY)
                addAction(INTENT_PLAY_PAUSE_PLAYER)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        pipActionReceiver = pipReceiver
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.playbackStates.collectLatest { states ->
                    val savedState = states.firstOrNull()
                    if (savedState != null) {
                        (playerFragment as? PlayerFragment)?.close()
                        val fragment = when (prefs.getString(C.PLAYER, C.EXOPLAYER)) {
                            C.MEDIA_PLAYER -> MediaPlayerFragment()
                            else -> ExoPlayerFragment()
                        }.apply {
                            if (savedState.type == BasePlaybackService.OFFLINE_VIDEO) {
                                arguments = Bundle().apply {
                                    putBoolean(PlayerFragment.KEY_OFFLINE, true)
                                }
                            }
                        }
                        startPlayer(fragment)
                    }
                }
            }
        }
        restorePlayerFragment()
        handleIntent(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.video.collectLatest { pair ->
                    val video = pair?.first
                    val offset = pair?.second
                    if (video != null) {
                        if (!video.id.isNullOrBlank()) {
                            (playerFragment as? PlayerFragment)?.also {
                                it.minimize()
                                it.close()
                                closePlayer()
                            }
                            startVideo(video, offset, offset != null)
                        }
                        viewModel.video.value = null
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.clip.collectLatest { clip ->
                    if (clip != null) {
                        if (!clip.id.isNullOrBlank()) {
                            startClip(clip)
                        }
                        viewModel.clip.value = null
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.user.collectLatest { user ->
                    if (user != null) {
                        if (!user.id.isNullOrBlank() || !user.login.isNullOrBlank()) {
                            (playerFragment as? PlayerFragment)?.minimize()
                            navController.navigate(
                                ChannelPagerFragmentDirections.actionGlobalChannelPagerFragment(
                                    channelId = user.id,
                                    channelLogin = user.login,
                                    channelName = user.name,
                                    channelImage = user.profileImage,
                                )
                            )
                        }
                        viewModel.user.value = null
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.game.collectLatest { pair ->
                    if (pair != null) {
                        val game = pair.first
                        val tag = pair.second
                        if (game != null) {
                            (playerFragment as? PlayerFragment)?.minimize()
                            navController.navigate(
                                if (prefs.getBoolean(C.UI_GAME_PAGER, true)) {
                                    GamePagerFragmentDirections.actionGlobalGamePagerFragment(
                                        gameId = game.id,
                                        gameSlug = game.slug,
                                        gameName = game.name,
                                        boxArt = game.boxArt,
                                        tags = tag?.let { arrayOf(it) },
                                    )
                                } else {
                                    GameMediaFragmentDirections.actionGlobalGameMediaFragment(
                                        gameId = game.id,
                                        gameSlug = game.slug,
                                        gameName = game.name,
                                        boxArt = game.boxArt,
                                        tags = tag?.let { arrayOf(it) },
                                    )
                                }
                            )
                        }
                        viewModel.game.value = null
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.tag.collectLatest { tag ->
                    if (tag != null) {
                        (playerFragment as? PlayerFragment)?.minimize()
                        navController.navigate(
                            GamesFragmentDirections.actionGlobalGamesFragment(
                                tags = arrayOf(tag)
                            )
                        )
                        viewModel.tag.value = null
                    }
                }
            }
        }
        if (prefs.getBoolean(C.ENABLE_INTEGRITY, false) && TwitchApiHelper.isIntegrityTokenExpired(this)) {
            getNewIntegrityToken(null, supportFragmentManager)
        }
        if (prefs.getBoolean(C.LIVE_NOTIFICATIONS_ENABLED, false)) {
            WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                "live_notifications",
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<LiveNotificationWorker>(15, TimeUnit.MINUTES)
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.CONNECTED)
                            .build()
                    )
                    .build()
            )
        }
    }

    private fun setNavBarColor(isPortrait: Boolean) {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                window.isNavigationBarContrastEnforced = !isPortrait || !binding.navBarContainer.isVisible
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> {
                @Suppress("DEPRECATION")
                window.navigationBarColor = if (isPortrait && binding.navBarContainer.isVisible) {
                    Color.TRANSPARENT
                } else {
                    val isLightTheme = obtainStyledAttributes(intArrayOf(androidx.appcompat.R.attr.isLightTheme)).use {
                        it.getBoolean(0, false)
                    }
                    ContextCompat.getColor(this, if (!isLightTheme) R.color.darkScrim else R.color.lightScrim)
                }
            }
            else -> {
                val isLightTheme = obtainStyledAttributes(intArrayOf(androidx.appcompat.R.attr.isLightTheme)).use {
                    it.getBoolean(0, false)
                }
                @Suppress("DEPRECATION")
                if (!isLightTheme) {
                    window.navigationBarColor = if (isPortrait && binding.navBarContainer.isVisible) {
                        Color.TRANSPARENT
                    } else {
                        ContextCompat.getColor(this, R.color.darkScrim)
                    }
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        BrowseChrome.update(binding.root)
        setNavBarColor(newConfig.orientation == Configuration.ORIENTATION_PORTRAIT)
    }

    override fun onResume() {
        super.onResume()
        restorePlayerFragment()
    }

    override fun onStart() {
        super.onStart()
        CastManager.setHandoffListener { showCastHandoff(it) }
    }

    override fun onStop() {
        super.onStop()
        CastManager.setHandoffListener(null)
    }

    /** Offers to continue on this device what was playing on the TV when casting stopped. */
    private fun showCastHandoff(handoff: CastManager.Handoff) {
        val title = handoff.string("title") ?: handoff.string("channelName") ?: return
        Snackbar.make(binding.root, getString(R.string.cast_continue_here, title), 10_000).apply {
            if (binding.navBarContainer.isVisible) {
                anchorView = binding.navBarContainer
            }
            setAction(R.string.cast_play_here) {
                when (handoff.type) {
                    CastManager.TYPE_STREAM -> startStream(Stream(
                        channelId = handoff.string("channelId"),
                        channelLogin = handoff.string("channelLogin"),
                        channelName = handoff.string("channelName"),
                        title = handoff.string("title"),
                        thumbnailURL = handoff.string("thumbnail"),
                    ))
                    CastManager.TYPE_VIDEO -> startVideo(Video(
                        id = handoff.string("videoId"),
                        channelId = handoff.string("channelId"),
                        channelLogin = handoff.string("channelLogin"),
                        channelName = handoff.string("channelName"),
                        title = handoff.string("title"),
                        thumbnailURL = handoff.string("thumbnail"),
                    ), handoff.positionMs, true)
                    CastManager.TYPE_CLIP -> startClip(Clip(
                        id = handoff.string("clipId"),
                        channelId = handoff.string("channelId"),
                        channelLogin = handoff.string("channelLogin"),
                        channelName = handoff.string("channelName"),
                        title = handoff.string("title"),
                        thumbnailURL = handoff.string("thumbnail"),
                    ))
                }
            }
        }.show()
    }

    private fun castMedia(resolve: suspend () -> CastManager.CastMedia?) {
        Toast.makeText(this, R.string.cast_sending, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val media = resolve()
            if (media != null) {
                CastManager.load(this@MainActivity, media)
            } else {
                Toast.makeText(this@MainActivity, R.string.cast_video_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun setUpCast() {
        // casting is optional: never let a Cast SDK problem stop the app from starting
        try {
            if (GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(this) == ConnectionResult.SUCCESS) {
                CastContext.getSharedInstance(this, ContextCompat.getMainExecutor(this)).addOnSuccessListener { castContext ->
                    if (!isDestroyed) {
                        try {
                            CastManager.init(this, castContext)
                            bindCastMiniController()
                        } catch (e: Exception) {
                            Log.e("MainActivity", "Cast setup failed", e)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("MainActivity", "Cast setup failed", e)
        }
    }

    /** "Now casting" bar above the navigation bar; the Cast SDK shows it only while something is cast. */
    private fun bindCastMiniController() {
        val bar = binding.castMiniController
        val density = resources.displayMetrics.density
        castUiController = UIMediaController(this).apply {
            bindViewVisibilityToMediaSession(bar.root, View.GONE)
            bindTextViewToMetadataOfCurrentItem(bar.castMiniTitle, MediaMetadata.KEY_TITLE)
            bindTextViewToMetadataOfCurrentItem(bar.castMiniSubtitle, MediaMetadata.KEY_SUBTITLE)
            bindImageViewToImageOfCurrentItem(bar.castMiniImage, ImageHints(ImagePicker.IMAGE_TYPE_MINI_CONTROLLER_THUMBNAIL, (64 * density).toInt(), (36 * density).toInt()), 0)
            val play = ContextCompat.getDrawable(this@MainActivity, R.drawable.baseline_play_arrow_black_48)!!
            val pause = ContextCompat.getDrawable(this@MainActivity, R.drawable.baseline_pause_black_48)!!
            bindImageViewToPlayPauseToggle(bar.castMiniPlayPause, play, pause, pause, null, false)
            bindProgressBar(bar.castMiniProgress)
            bindViewToLaunchExpandedController(bar.root)
        }
    }

    private fun startAvailableUpdate() {
        val url = viewModel.updateUrl.value ?: return
        if (viewModel.updateDownloading.value) return
        if (prefs.getBoolean(C.UPDATE_USE_BROWSER, false)) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, R.string.no_browser_found, Toast.LENGTH_LONG).show()
            }
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            try {
                updatePermissionLauncher.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:$packageName".toUri()))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, R.string.update_install_permission, Toast.LENGTH_LONG).show()
            }
            return
        }
        viewModel.downloadUpdate(prefs.getString(C.NETWORK_LIBRARY, C.OKHTTP), url)
    }

    private fun showUpdateDownloadDialog() {
        if (updateDownloadDialog != null) return
        val downloadBinding = DialogUpdateDownloadBinding.inflate(layoutInflater)
        updateDownloadDialogBinding = downloadBinding
        val size = viewModel.updateSize?.takeIf { it > 0 }
        downloadBinding.textView.text = if (size != null) {
            getString(R.string.downloading_update_progress,
                Formatter.formatFileSize(this, viewModel.updateProgress.value.toLong()),
                Formatter.formatFileSize(this, size))
        } else getString(R.string.downloading_update)
        downloadBinding.progressBar.isIndeterminate = size == null
        if (size != null) downloadBinding.progressBar.progress = (viewModel.updateProgress.value * 100L / size).toInt()
        updateDownloadDialog = getAlertDialogBuilder()
            .setTitle(getString(R.string.update_to_version, viewModel.updateVersion))
            .setView(downloadBinding.root)
            .setNegativeButton(android.R.string.cancel) { _, _ -> viewModel.updateJob?.cancel() }
            .setOnCancelListener { viewModel.updateJob?.cancel() }
            .setOnDismissListener {
                updateDownloadDialogBinding = null
                updateDownloadDialog = null
            }
            .show().apply { setCanceledOnTouchOutside(false) }
    }

    override fun onDestroy() {
        updateDownloadDialog?.dismiss()
        castUiController?.dispose()
        castUiController = null
        networkCallback?.let {
            val connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivityManager.unregisterNetworkCallback(it)
        }
        pipActionReceiver?.let { unregisterReceiver(it) }
        if (isFinishing) {
            (playerFragment as? PlayerFragment)?.close()
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun restartActivity() {
        finish()
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            },
            ActivityOptions.makeCustomAnimation(this, 0, 0).toBundle()
        )
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) &&
            prefs.getBoolean(C.PLAYER_PICTURE_IN_PICTURE, true) &&
            (playerFragment as? PlayerFragment)?.canEnterPictureInPicture() == true
        ) {
            try {
                enterPictureInPictureMode(PictureInPictureParams.Builder().build())
            } catch (e: IllegalStateException) {
                //device doesn't support PIP
            }
        }
    }

    private fun handleIntent(intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_VIEW -> {
                val url = intent.data?.toString()
                if (url != null) {
                    when {
                        url.contains("twitch.tv/videos/") -> {
                            val id = url.substringAfter("twitch.tv/videos/").takeIf { it.isNotBlank() }?.let { it.substringBefore("?", it.substringBefore("/")) }
                            val offset = url.substringAfter("?t=", "").takeIf { it.isNotBlank() }?.let { TwitchApiHelper.getDuration(it).toLong() * 1000 }
                            if (!id.isNullOrBlank()) {
                                viewModel.loadVideo(
                                    id,
                                    offset,
                                    prefs.getString(C.NETWORK_LIBRARY, C.OKHTTP),
                                    TwitchApiHelper.getGQLHeaders(this),
                                    TwitchApiHelper.getHelixHeaders(this),
                                    prefs.getBoolean(C.ENABLE_INTEGRITY, false),
                                )
                            }
                        }
                        url.contains("/clip/") -> {
                            val id = url.substringAfter("/clip/").takeIf { it.isNotBlank() }?.let { it.substringBefore("?", it.substringBefore("/")) }
                            if (!id.isNullOrBlank()) {
                                viewModel.loadClip(
                                    id,
                                    prefs.getString(C.NETWORK_LIBRARY, C.OKHTTP),
                                    TwitchApiHelper.getGQLHeaders(this),
                                    TwitchApiHelper.getHelixHeaders(this),
                                    prefs.getBoolean(C.ENABLE_INTEGRITY, false),
                                )
                            }
                        }
                        url.contains("clips.twitch.tv/") -> {
                            val id = url.substringAfter("clips.twitch.tv/").takeIf { it.isNotBlank() }?.let { it.substringBefore("?", it.substringBefore("/")) }
                            if (!id.isNullOrBlank()) {
                                viewModel.loadClip(
                                    id,
                                    prefs.getString(C.NETWORK_LIBRARY, C.OKHTTP),
                                    TwitchApiHelper.getHelixHeaders(this),
                                    TwitchApiHelper.getGQLHeaders(this),
                                    prefs.getBoolean(C.ENABLE_INTEGRITY, false),
                                )
                            }
                        }
                        url.contains("twitch.tv/directory/category/") -> {
                            val slug = url.substringAfter("twitch.tv/directory/category/").takeIf { it.isNotBlank() }?.let { it.substringBefore("?", it.substringBefore("/")) }
                            val tag = url.substringAfter("?tl=", "").takeIf { it.isNotBlank() }?.substringBefore("&")
                            if (!slug.isNullOrBlank()) {
                                viewModel.loadGame(
                                    gameSlug = slug,
                                    tag = tag?.let { Uri.decode(it) },
                                    networkLibrary = prefs.getString(C.NETWORK_LIBRARY, C.OKHTTP),
                                    gqlHeaders = TwitchApiHelper.getGQLHeaders(this),
                                    helixHeaders = TwitchApiHelper.getHelixHeaders(this),
                                    enableIntegrity = prefs.getBoolean(C.ENABLE_INTEGRITY, false),
                                )
                            }
                        }
                        url.contains("twitch.tv/directory/game/") -> {
                            val name = url.substringAfter("twitch.tv/directory/game/").takeIf { it.isNotBlank() }?.let { it.substringBefore("?", it.substringBefore("/")) }
                            val tag = url.substringAfter("?tl=", "").takeIf { it.isNotBlank() }?.substringBefore("&")
                            if (!name.isNullOrBlank()) {
                                viewModel.loadGame(
                                    gameName = Uri.decode(name),
                                    tag = tag?.let { Uri.decode(it) },
                                    networkLibrary = prefs.getString(C.NETWORK_LIBRARY, C.OKHTTP),
                                    gqlHeaders = TwitchApiHelper.getGQLHeaders(this),
                                    helixHeaders = TwitchApiHelper.getHelixHeaders(this),
                                    enableIntegrity = prefs.getBoolean(C.ENABLE_INTEGRITY, false),
                                )
                            }
                        }
                        url.contains("twitch.tv/directory/all/tags/") -> {
                            val tag = url.substringAfter("twitch.tv/directory/all/tags/").takeIf { it.isNotBlank() }?.let { it.substringBefore("?", it.substringBefore("/")) }
                            if (!tag.isNullOrBlank()) {
                                (playerFragment as? PlayerFragment)?.minimize()
                                navController.navigate(
                                    TopStreamsFragmentDirections.actionGlobalTopFragment(
                                        tags = arrayOf(Uri.decode(tag))
                                    )
                                )
                            }
                        }
                        url.contains("twitch.tv/directory/all") -> {
                            (playerFragment as? PlayerFragment)?.minimize()
                            navController.navigate(
                                TopStreamsFragmentDirections.actionGlobalTopFragment()
                            )
                        }
                        url.contains("twitch.tv/directory/tags/") -> {
                            val tagId = url.substringAfter("twitch.tv/directory/tags/").takeIf { it.isNotBlank() }?.let { it.substringBefore("?", it.substringBefore("/")) }
                            if (!tagId.isNullOrBlank()) {
                                viewModel.loadTag(
                                    tagId,
                                    prefs.getString(C.NETWORK_LIBRARY, C.OKHTTP),
                                    TwitchApiHelper.getGQLHeaders(this),
                                    prefs.getBoolean(C.ENABLE_INTEGRITY, false),
                                )
                            }
                        }
                        url.contains("twitch.tv/directory") -> {
                            (playerFragment as? PlayerFragment)?.minimize()
                            navController.navigate(
                                GamesFragmentDirections.actionGlobalGamesFragment()
                            )
                        }
                        url.contains("twitch.tv/team/") -> {
                            val teamName = url.substringAfter("twitch.tv/team/").takeIf { it.isNotBlank() }?.let { it.substringBefore("?", it.substringBefore("/")) }
                            if (!teamName.isNullOrBlank()) {
                                (playerFragment as? PlayerFragment)?.minimize()
                                navController.navigate(
                                    TeamFragmentDirections.actionGlobalTeamFragment(
                                        teamName = Uri.decode(teamName)
                                    )
                                )
                            }
                        }
                        else -> {
                            val login = url.substringAfter("twitch.tv/").takeIf { it.isNotBlank() }?.let { it.substringBefore("?", it.substringBefore("/")) }
                            if (!login.isNullOrBlank()) {
                                viewModel.loadUser(
                                    login,
                                    prefs.getString(C.NETWORK_LIBRARY, C.OKHTTP),
                                    TwitchApiHelper.getGQLHeaders(this),
                                    TwitchApiHelper.getHelixHeaders(this),
                                    prefs.getBoolean(C.ENABLE_INTEGRITY, false),
                                )
                            }
                        }
                    }
                }
            }
            INTENT_INSTALL_UPDATE -> {
                val extras = intent.extras
                if (extras?.getInt(PackageInstaller.EXTRA_STATUS) == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        extras.getParcelable(Intent.EXTRA_INTENT, Intent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        extras.getParcelable(Intent.EXTRA_INTENT)
                    }?.let {
                        tokenPrefs().edit {
                            putLong(C.UPDATE_LAST_CHECKED, System.currentTimeMillis())
                        }
                        startActivity(it)
                    }
                } else if (extras?.getInt(PackageInstaller.EXTRA_STATUS) != PackageInstaller.STATUS_SUCCESS) {
                    Toast.makeText(this, R.string.update_failed, Toast.LENGTH_LONG).show()
                }
            }
            INTENT_LIVE_NOTIFICATION -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(KEY_VIDEO, Stream::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(KEY_VIDEO)
                }?.let {
                    startStream(it)
                }
            }
            INTENT_OPEN_DOWNLOADS_TAB -> {
                binding.navBar.selectedItemId = if (prefs.getBoolean(C.UI_SAVED_PAGER, true)) {
                    R.id.savedPagerFragment
                } else {
                    R.id.savedMediaFragment
                }
            }
            INTENT_OPEN_DOWNLOADED_VIDEO -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(KEY_VIDEO, OfflineVideo::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(KEY_VIDEO)
                }?.let {
                    startOfflineVideo(it)
                }
            }
            INTENT_OPEN_PLAYER -> {
                if (playerFragment != null) {
                    (playerFragment as? PlayerFragment)?.maximize()
                } else {
                    if (prefs.getString(C.PLAYER, C.EXOPLAYER) != C.MEDIA_PLAYER) {
                        viewModel.getPlaybackStates()
                    }
                }
            }
            INTENT_WIDGET_STREAM -> {
                val channelLogin = intent.getStringExtra(EXTRA_WIDGET_CHANNEL_LOGIN)
                val channelId = intent.getStringExtra(EXTRA_WIDGET_CHANNEL_ID)
                if (!channelLogin.isNullOrBlank() || !channelId.isNullOrBlank()) {
                    startStream(
                        Stream(
                            id = intent.getStringExtra(EXTRA_WIDGET_STREAM_ID),
                            channelId = channelId,
                            channelLogin = channelLogin,
                            channelName = intent.getStringExtra(EXTRA_WIDGET_CHANNEL_NAME),
                            channelImageURL = intent.getStringExtra(EXTRA_WIDGET_CHANNEL_IMAGE),
                            gameId = intent.getStringExtra(EXTRA_WIDGET_GAME_ID),
                            gameSlug = intent.getStringExtra(EXTRA_WIDGET_GAME_SLUG),
                            gameName = intent.getStringExtra(EXTRA_WIDGET_GAME_NAME),
                            title = intent.getStringExtra(EXTRA_WIDGET_TITLE),
                            createdAt = intent.getStringExtra(EXTRA_WIDGET_CREATED_AT),
                            viewerCount = intent.getIntExtra(EXTRA_WIDGET_VIEWER_COUNT, -1).takeIf { it >= 0 },
                        )
                    )
                }
            }
        }
    }

    fun getNewIntegrityToken(callback: String?, fragmentManager: FragmentManager) {
        if (!viewModel.loadingIntegrityToken) {
            if (prefs.getBoolean(C.USE_WEBVIEW_INTEGRITY, true)) {
                viewModel.loadingIntegrityToken = true
                IntegrityDialog.newInstance(callback).show(fragmentManager, null)
            }
        }
    }

    fun integrityTokenLoaded() {
        viewModel.loadingIntegrityToken = false
    }

//Navigation listeners

    fun startStream(stream: Stream) {
        if (CastManager.isConnected()) {
            // while casting, send it to the TV instead of playing it here
            val channelLogin = stream.channelLogin ?: return
            castMedia {
                CastManager.getStreamUrl(this, channelLogin)?.let {
                    CastManager.CastMedia(it, CastManager.TYPE_STREAM, stream.title, stream.channelName, stream.thumbnail, channelId = stream.channelId, channelLogin = stream.channelLogin)
                }
            }
            return
        }
        (playerFragment as? ExoPlayerFragment)?.close(deleteStates = false)
        viewModel.savePlaybackState(PlaybackState(
            type = BasePlaybackService.STREAM,
            streamId = stream.id,
            channelId = stream.channelId,
            channelLogin = stream.channelLogin,
            channelName = stream.channelName,
            channelImage = stream.channelImage,
            gameId = stream.gameId,
            gameSlug = stream.gameSlug,
            gameName = stream.gameName,
            title = stream.title,
            thumbnail = stream.thumbnail,
            createdAt = stream.createdAt,
            viewerCount = stream.viewerCount,
        ))
        val fragment = when (prefs.getString(C.PLAYER, C.EXOPLAYER)) {
            C.MEDIA_PLAYER -> MediaPlayerFragment()
            else -> ExoPlayerFragment()
        }
        startPlayer(fragment)
    }

    fun startVideo(video: Video, offset: Long?, ignoreSavedPosition: Boolean = false, qualities: String? = null) {
        if (CastManager.isConnected() && !video.id.isNullOrBlank()) {
            val videoId = video.id
            castMedia {
                CastManager.getVideoUrl(this, videoId)?.let {
                    val position = offset ?: if (!ignoreSavedPosition && prefs.getBoolean(C.PLAYER_USE_VIDEO_POSITIONS, true)) {
                        videoId.toLongOrNull()?.let { id -> (application as XtraApp).xtraModule.playerRepository.getVideoPosition(id)?.position }
                    } else null
                    CastManager.CastMedia(it, CastManager.TYPE_VIDEO, video.title, video.channelName, video.thumbnail, position, video.channelId, video.channelLogin, videoId = videoId)
                }
            }
            return
        }
        (playerFragment as? ExoPlayerFragment)?.close(deleteStates = false)
        viewModel.savePlaybackState(PlaybackState(
            type = BasePlaybackService.VIDEO,
            videoId = video.id,
            channelId = video.channelId,
            channelLogin = video.channelLogin,
            channelName = video.channelName,
            channelImage = video.channelImage,
            gameId = video.gameId,
            gameSlug = video.gameSlug,
            gameName = video.gameName,
            title = video.title,
            thumbnail = video.thumbnail,
            createdAt = video.createdAt,
            durationSeconds = video.durationSeconds,
            videoType = video.type,
            videoAnimatedPreviewURL = video.animatedPreviewURL,
            position = offset,
            qualities = qualities,
        ))
        if (ignoreSavedPosition && prefs.getBoolean(C.PLAYER_USE_VIDEO_POSITIONS, true)) {
            video.id?.toLongOrNull()?.let { id ->
                viewModel.saveVideoPosition(id, offset ?: 0)
            }
        }
        val fragment = when (prefs.getString(C.PLAYER, C.EXOPLAYER)) {
            C.MEDIA_PLAYER -> MediaPlayerFragment()
            else -> ExoPlayerFragment()
        }
        startPlayer(fragment)
    }

    fun startClip(clip: Clip) {
        if (CastManager.isConnected() && !clip.id.isNullOrBlank()) {
            val clipId = clip.id
            castMedia {
                CastManager.getClipUrl(this, clipId)?.let {
                    CastManager.CastMedia(it, CastManager.TYPE_CLIP, clip.title, clip.channelName, clip.thumbnail, channelId = clip.channelId, channelLogin = clip.channelLogin, clipId = clipId)
                }
            }
            return
        }
        (playerFragment as? ExoPlayerFragment)?.close(deleteStates = false)
        viewModel.savePlaybackState(PlaybackState(
            type = BasePlaybackService.CLIP,
            videoId = clip.videoId,
            clipId = clip.id,
            channelId = clip.channelId,
            channelLogin = clip.channelLogin,
            channelName = clip.channelName,
            channelImage = clip.channelImage,
            gameId = clip.gameId,
            gameSlug = clip.gameSlug,
            gameName = clip.gameName,
            title = clip.title,
            thumbnail = clip.thumbnail,
            createdAt = clip.createdAt,
            durationSeconds = clip.durationSeconds,
            videoOffsetSeconds = clip.videoOffsetSeconds,
            videoCreatedAt = clip.videoCreatedAt,
            videoAnimatedPreviewURL = clip.videoAnimatedPreviewURL,
        ))
        val fragment = when (prefs.getString(C.PLAYER, C.EXOPLAYER)) {
            C.MEDIA_PLAYER -> MediaPlayerFragment()
            else -> ExoPlayerFragment()
        }
        startPlayer(fragment)
    }

    fun startOfflineVideo(video: OfflineVideo, offset: Long? = null) {
        if (CastManager.isConnected()) {
            // downloads are files on this device and can't be sent to the TV
            Toast.makeText(this, R.string.cast_download_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        (playerFragment as? ExoPlayerFragment)?.close(deleteStates = false)
        viewModel.savePlaybackState(PlaybackState(
            type = BasePlaybackService.OFFLINE_VIDEO,
            offlineVideoId = video.id,
            channelId = video.channelId,
            channelLogin = video.channelLogin,
            channelName = video.channelName,
            channelImage = video.channelLogo,
            gameId = video.gameId,
            gameSlug = video.gameSlug,
            gameName = video.gameName,
            title = video.name,
            createdAt = video.uploadDate?.toString(),
            videoCreatedAt = video.videoCreatedAt,
        ))
        if (offset != null && prefs.getBoolean(C.PLAYER_USE_VIDEO_POSITIONS, true)) {
            viewModel.saveOfflineVideoPosition(video.id, offset)
        }
        val fragment = when (prefs.getString(C.PLAYER, C.EXOPLAYER)) {
            C.MEDIA_PLAYER -> MediaPlayerFragment()
            else -> ExoPlayerFragment()
        }.apply {
            arguments = Bundle().apply {
                putBoolean(PlayerFragment.KEY_OFFLINE, true)
            }
        }
        startPlayer(fragment)
    }

//Player methods

    private fun startPlayer(fragment: Fragment) {
        binding.updateButton.isVisible = false
        playerFragment = fragment
        supportFragmentManager.beginTransaction()
            .replace(R.id.playerContainer, fragment).commit()
        viewModel.isPlayerOpened = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) &&
            prefs.getBoolean(C.PLAYER_PICTURE_IN_PICTURE, true)
        ) {
            setPictureInPictureParams(PictureInPictureParams.Builder().setAutoEnterEnabled(true).build())
        }
    }

    fun closePlayer() {
        supportFragmentManager.beginTransaction()
            .setTransition(FragmentTransaction.TRANSIT_FRAGMENT_FADE)
            .remove(supportFragmentManager.findFragmentById(R.id.playerContainer)!!)
            .commit()
        playerFragment = null
        viewModel.isPlayerOpened = false
        binding.updateButton.isVisible = viewModel.updateUrl.value != null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            setPictureInPictureParams(PictureInPictureParams.Builder().setAutoEnterEnabled(false).build())
        }
        viewModel.sleepTimer?.cancel()
        viewModel.sleepTimerEndTime = 0L
    }

    private fun restorePlayerFragment() {
        if (playerFragment == null) {
            playerFragment = supportFragmentManager.findFragmentById(R.id.playerContainer) as? PlayerFragment
            if (playerFragment == null) {
                if (prefs.getString(C.PLAYER, C.EXOPLAYER) != C.MEDIA_PLAYER) {
                    viewModel.getPlaybackStates()
                }
            }
        } else {
            if (viewModel.isPlayerOpened && (playerFragment as? PlayerFragment)?.secondViewIsHidden() == true && prefs.getBoolean(C.PLAYER_PICTURE_IN_PICTURE, true)) {
                (playerFragment as? PlayerFragment)?.maximize()
            }
        }
    }

    fun setSleepTimer(duration: Long) {
        viewModel.sleepTimer?.cancel()
        viewModel.sleepTimerEndTime = 0L
        if (duration > 0L) {
            viewModel.sleepTimer = Timer().apply {
                schedule(duration) {
                    lifecycleScope.launch {
                        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                            (playerFragment as? PlayerFragment)?.also {
                                it.minimize()
                                it.close()
                                closePlayer()
                            }
                            if (prefs.getBoolean(C.SLEEP_TIMER_LOCK, false)) {
                                if ((getSystemService(POWER_SERVICE) as PowerManager).isInteractive) {
                                    try {
                                        (getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager).lockNow()
                                    } catch (e: SecurityException) {

                                    }
                                }
                            }
                        } else {
                            withStarted {
                                (playerFragment as? PlayerFragment)?.also {
                                    it.minimize()
                                    it.close()
                                    closePlayer()
                                }
                            }
                        }
                    }
                }
            }
            viewModel.sleepTimerEndTime = System.currentTimeMillis() + duration
        }
    }

    fun getSleepTimerTimeLeft(): Long {
        return viewModel.sleepTimerEndTime - System.currentTimeMillis()
    }

    fun downloadStream(filesDir: String, id: String?, title: String?, createdAt: String?, channelId: String?, channelLogin: String?, channelName: String?, channelImage: String?, thumbnail: String?, gameId: String?, gameSlug: String?, gameName: String?, downloadPath: String, quality: String, wifiOnly: Boolean) {
        viewModel.downloadStream(prefs.getString(C.NETWORK_LIBRARY, C.OKHTTP), filesDir, id, title, createdAt, channelId, channelLogin, channelName, channelImage, thumbnail, gameId, gameSlug, gameName, downloadPath, quality, wifiOnly)
    }

    fun downloadVideo(filesDir: String, id: String?, title: String?, createdAt: String?, type: String?, channelId: String?, channelLogin: String?, channelName: String?, channelImage: String?, thumbnail: String?, gameId: String?, gameSlug: String?, gameName: String?, url: String, downloadPath: String, quality: String, from: Long, to: Long, playlistToFile: Boolean, wifiOnly: Boolean) {
        viewModel.downloadVideo(prefs.getString(C.NETWORK_LIBRARY, C.OKHTTP), filesDir, id, title, createdAt, type, channelId, channelLogin, channelName, channelImage, thumbnail, gameId, gameSlug, gameName, url, downloadPath, quality, from, to, playlistToFile, wifiOnly)
    }

    fun downloadClip(filesDir: String, clipId: String?, title: String?, createdAt: String?, durationSeconds: Int?, videoId: String?, videoOffsetSeconds: Int?, videoCreatedAt: String?, channelId: String?, channelLogin: String?, channelName: String?, channelImage: String?, thumbnail: String?, gameId: String?, gameSlug: String?, gameName: String?, url: String, downloadPath: String, quality: String, wifiOnly: Boolean) {
        viewModel.downloadClip(prefs.getString(C.NETWORK_LIBRARY, C.OKHTTP), filesDir, clipId, title, createdAt, durationSeconds, videoId, videoOffsetSeconds, videoCreatedAt, channelId, channelLogin, channelName, channelImage, thumbnail, gameId, gameSlug, gameName, url, downloadPath, quality, wifiOnly)
    }

    fun popFragment() {
        navController.navigateUp()
    }

    private fun initNavigation() {
        navController = (supportFragmentManager.findFragmentById(R.id.navHostFragment) as NavHostFragment).navController
        val tabList = prefs.getString(C.UI_NAVIGATION_TAB_LIST, null).let { tabPref ->
            val defaultTabs = C.DEFAULT_NAVIGATION_TAB_LIST.split(',')
            if (tabPref != null) {
                val list = tabPref.split(',').filter { item ->
                    defaultTabs.find { it.first() == item.first() } != null
                }.toMutableList()
                defaultTabs.forEachIndexed { index, item ->
                    if (list.find { it.first() == item.first() } == null) {
                        list.add(index, item)
                    }
                }
                list
            } else defaultTabs
        }
        navController.setGraph(navController.navInflater.inflate(R.navigation.nav_graph).also {
            val startOnFollowed = prefs.getString(C.UI_START_ON_FOLLOWED, "1")?.toIntOrNull() ?: 1
            val isLoggedIn = !TwitchApiHelper.getGQLHeaders(this, true)[C.HEADER_TOKEN].isNullOrBlank() ||
                    !TwitchApiHelper.getHelixHeaders(this)[C.HEADER_TOKEN].isNullOrBlank()
            val defaultItem = tabList.find { it.split(':')[1] != "0" }?.split(':')[0] ?: "1"
            when {
                (isLoggedIn && startOnFollowed < 2) || (!isLoggedIn && startOnFollowed == 0) || defaultItem == "2" -> {
                    if (prefs.getBoolean(C.UI_FOLLOW_PAGER, true)) {
                        it.setStartDestination(R.id.followPagerFragment)
                    } else {
                        it.setStartDestination(R.id.followMediaFragment)
                    }
                }
                defaultItem == "0" -> it.setStartDestination(R.id.rootGamesFragment)
                defaultItem == "3" -> {
                    if (prefs.getBoolean(C.UI_SAVED_PAGER, true)) {
                        it.setStartDestination(R.id.savedPagerFragment)
                    } else {
                        it.setStartDestination(R.id.savedMediaFragment)
                    }
                }
            }
        }, null)
        binding.navBar.apply {
            if (!prefs.getBoolean(C.UI_THEME_BOTTOM_NAV_COLOR, true) && prefs.getBoolean(C.UI_THEME_MATERIAL3, true)) {
                setBackgroundColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurface))
            }
            if (tabList.any { it.split(':')[2] != "0" }) {
                tabList.forEach {
                    val split = it.split(':')
                    val key = split[0]
                    val enabled = split[2] != "0"
                    if (enabled) {
                        when (key) {
                            "0" -> menu.add(Menu.NONE, R.id.rootGamesFragment, Menu.NONE, R.string.games).setIcon(R.drawable.ic_games_black_24dp)
                            "1" -> menu.add(Menu.NONE, R.id.rootTopFragment, Menu.NONE, R.string.popular).setIcon(R.drawable.ic_trending_up_black_24dp)
                            "2" -> {
                                if (prefs.getBoolean(C.UI_FOLLOW_PAGER, true)) {
                                    menu.add(Menu.NONE, R.id.followPagerFragment, Menu.NONE, R.string.following).setIcon(R.drawable.ic_favorite_black_24dp)
                                } else {
                                    menu.add(Menu.NONE, R.id.followMediaFragment, Menu.NONE, R.string.following).setIcon(R.drawable.ic_favorite_black_24dp)
                                }
                            }
                            "3" -> {
                                if (prefs.getBoolean(C.UI_SAVED_PAGER, true)) {
                                    menu.add(Menu.NONE, R.id.savedPagerFragment, Menu.NONE, R.string.saved).setIcon(R.drawable.ic_file_download_black_24dp)
                                } else {
                                    menu.add(Menu.NONE, R.id.savedMediaFragment, Menu.NONE, R.string.saved).setIcon(R.drawable.ic_file_download_black_24dp)
                                }
                            }
                        }
                    }
                }
            } else {
                binding.navBarContainer.visibility = View.GONE
            }
            setupWithNavController(navController)
            setOnItemSelectedListener {
                NavigationUI.onNavDestinationSelected(it, navController)
                return@setOnItemSelectedListener true
            }
            setOnItemReselectedListener {
                if (!navController.popBackStack(it.itemId, false)) {
                    val currentFragment = supportFragmentManager.findFragmentById(R.id.navHostFragment)?.childFragmentManager?.fragments?.getOrNull(0)
                    if (currentFragment is Scrollable) {
                        currentFragment.scrollToTop()
                    }
                }
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun migrateSettings() {
        if (prefs.getString(C.UPDATE_URL, null)?.contains("repos/crackededed/", ignoreCase = true) == true) {
            prefs.edit { putString(C.UPDATE_URL, ReleaseUpdate.RELEASE_URL) }
        }
        val version = prefs.getInt(C.SETTINGS_VERSION, 0).let {
            if (it == 0 && !prefs.getBoolean(C.FIRST_LAUNCH2, true)) {
                when {
                    !prefs.getBoolean(C.FIRST_LAUNCH9, true) -> 8
                    !prefs.getBoolean(C.FIRST_LAUNCH8, true) -> 7
                    !prefs.getBoolean(C.FIRST_LAUNCH7, true) -> 6
                    !prefs.getBoolean(C.FIRST_LAUNCH6, true) -> 5
                    !prefs.getBoolean(C.FIRST_LAUNCH5, true) -> 4
                    !prefs.getBoolean(C.FIRST_LAUNCH3, true) -> 3
                    !prefs.getBoolean(C.FIRST_LAUNCH1, true) -> 2
                    else -> 1
                }
            } else {
                it
            }
        }
        if (version < 1) {
            prefs.edit {
                if (resources.getBoolean(R.bool.isTablet)) {
                    putString(C.PORTRAIT_COLUMN_COUNT, "2")
                    putString(C.LANDSCAPE_COLUMN_COUNT, "3")
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    putString(C.THEME, "4")
                }
            }
        }
        if (version < 3) {
            val langPref = prefs.getString(C.UI_LANGUAGE, "")
            if (!langPref.isNullOrBlank() && langPref != "auto") {
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(langPref))
            }
        }
        if (version < 4) {
            prefs.edit {
                if (prefs().getString(C.GQL_CLIENT_ID2, "kd1unb4b3q4t58fwlpcbzcbnm76a8fp") == "kd1unb4b3q4t58fwlpcbzcbnm76a8fp" && prefs().getString(C.GQL_TOKEN2, null).isNullOrBlank()) {
                    putString(C.GQL_CLIENT_ID2, "ue6666qo983tsx6so1t0vnawi233wa")
                    putString(C.GQL_REDIRECT2, "https://www.twitch.tv/settings/connections")
                }
                putInt(C.SETTINGS_VERSION, 4)
            }
        }
        if (version < 5) {
            prefs.edit {
                if (prefs.getString(C.PLAYER_PROXY, "1")?.toIntOrNull() == 0) {
                    putBoolean(C.PLAYER_STREAM_PROXY, true)
                }
                putInt(C.SETTINGS_VERSION, 5)
            }
        }
        if (version < 6) {
            prefs.edit {
                when {
                    MediaCodecSelector.DEFAULT.getDecoderInfos(MimeTypes.VIDEO_H265, false, false).none { it.hardwareAccelerated } -> {
                        putString(C.TOKEN_SUPPORTED_CODECS, "h264")
                    }
                    MediaCodecSelector.DEFAULT.getDecoderInfos(MimeTypes.VIDEO_AV1, false, false).none { it.hardwareAccelerated } -> {
                        putString(C.TOKEN_SUPPORTED_CODECS, "h265,h264")
                    }
                }
                putInt(C.SETTINGS_VERSION, 6)
            }
        }
        if (version < 7) {
            prefs.edit {
                if (prefs.getString(C.UI_CUTOUT_MODE, "0") == "1") {
                    putBoolean(C.UI_DRAW_BEHIND_CUTOUTS, true)
                }
                putInt(C.SETTINGS_VERSION, 7)
            }
        }
        if (version < 8) {
            tokenPrefs().edit {
                putString(C.USER_ID, prefs.getString(C.USER_ID, null))
                putString(C.USERNAME, prefs.getString(C.USERNAME, null))
                putString(C.TOKEN, prefs.getString(C.TOKEN, null))
                putString(C.GQL_TOKEN2, prefs.getString(C.GQL_TOKEN2, null))
                putString(C.GQL_HEADERS, prefs.getString(C.GQL_HEADERS, null))
                putLong(C.INTEGRITY_EXPIRATION, prefs.getLong(C.INTEGRITY_EXPIRATION, 0))
            }
            prefs.edit {
                remove(C.USER_ID)
                remove(C.USERNAME)
                remove(C.TOKEN)
                remove(C.GQL_TOKEN)
                remove(C.GQL_TOKEN2)
                remove(C.GQL_HEADERS)
                remove(C.INTEGRITY_EXPIRATION)
                putInt(C.SETTINGS_VERSION, 8)
            }
        }
        if (version < 9) {
            prefs.edit {
                putInt(C.SETTINGS_VERSION, 9)
            }
        }
        if (version < 10) {
            viewModel.deleteOldImages()
            prefs.edit {
                prefs.getString(C.PLAYER_BACKGROUND_PLAYBACK, "0")?.let {
                    if (it == "1") {
                        putBoolean(C.PLAYER_PICTURE_IN_PICTURE, false)
                    } else if (it == "2") {
                        putBoolean(C.PLAYER_PICTURE_IN_PICTURE, false)
                        putBoolean(C.PLAYER_BACKGROUND_AUDIO, false)
                    }
                }
                putInt(C.SETTINGS_VERSION, 10)
            }
        }
        if (version < 11) {
            prefs.edit {
                val tabs = prefs.getStringSet(C.UI_NAVIGATION_TABS, null)?.toSortedSet()
                val defaultPage = prefs.getString(C.UI_DEFAULT_PAGE, null)
                if (tabs != null || defaultPage != null) {
                    val set = tabs ?: setOf("0", "1", "2", "3")
                    val default = defaultPage ?: "1"
                    val list = "0:${if (default == "0") "1" else "0"}:${if (set.contains("0")) "1" else "0"}," +
                            "1:${if (default == "1") "1" else "0"}:${if (set.contains("1")) "1" else "0"}," +
                            "2:${if (default == "2") "1" else "0"}:${if (set.contains("2")) "1" else "0"}," +
                            "3:${if (default == "3") "1" else "0"}:${if (set.contains("3")) "1" else "0"}"
                    putString(C.UI_NAVIGATION_TAB_LIST, list)
                }
                val defaultFollowPage = prefs.getString(C.UI_FOLLOW_DEFAULT_PAGE, null)
                if (defaultFollowPage != null) {
                    val list = "0:${if (defaultFollowPage == "3") "1" else "0"}:1," +
                            "1:${if (defaultFollowPage == "0") "1" else "0"}:1," +
                            "2:${if (defaultFollowPage == "1") "1" else "0"}:1," +
                            "3:${if (defaultFollowPage == "2") "1" else "0"}:1"
                    putString(C.UI_FOLLOWING_TABS, list)
                }
                val defaultSavedPage = prefs.getString(C.UI_SAVED_DEFAULT_PAGE, null)
                if (defaultSavedPage != null) {
                    val list = "0:${if (defaultSavedPage == "0") "1" else "0"}:1," +
                            "1:${if (defaultSavedPage == "1") "1" else "0"}:1"
                    putString(C.UI_SAVED_TABS, list)
                }
                putInt(C.SETTINGS_VERSION, 11)
            }
        }
        if (version < 12) {
            prefs.edit {
                if (!prefs.getBoolean("ui_theme_rounded_corners", true)) {
                    putString(C.UI_THEME_ROUNDED_CORNERS, "2")
                }
                putInt(C.SETTINGS_VERSION, 12)
            }
        }
        if (version < 13) {
            prefs.edit {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 7) {
                    putString(C.NETWORK_LIBRARY, C.HTTP_ENGINE)
                } else {
                    if (CronetProvider.getAllProviders(this@MainActivity).any { it.isEnabled }) {
                        putString(C.NETWORK_LIBRARY, C.CRONET)
                    }
                }
                prefs.getString("playerRewind", null)?.toLongOrNull()?.let {
                    putString(C.PLAYER_REWIND, (it / 1000).toString())
                }
                prefs.getString("playerForward", null)?.toLongOrNull()?.let {
                    putString(C.PLAYER_FORWARD, (it / 1000).toString())
                }
                putInt(C.SETTINGS_VERSION, 13)
            }
        }
        if (version < 14) {
            viewModel.updateProxies(prefs.getString(C.PLAYER_PROXY_URL, null))
            prefs.edit {
                putInt(C.SETTINGS_VERSION, 14)
            }
        }
        if (version < 15) {
            val oldProxy = prefs.getString(C.PLAYER_PROXY_URL, null)
            if (!oldProxy.isNullOrBlank() && oldProxy.toUri().host == "api.ttv.lol") {
                viewModel.deleteOldProxy()
            }
            prefs.edit {
                putInt(C.SETTINGS_VERSION, 15)
            }
        }
        if (version < 16) {
            viewModel.updateStreamProxies(
                prefs.getString(C.PROXY_HOST, null),
                prefs.getString(C.PROXY_PORT, null)?.toIntOrNull(),
                prefs.getString(C.PROXY_USER, null),
                prefs.getString(C.PROXY_PASSWORD, null),
                prefs.getBoolean(C.PROXY_PLAYBACK_ACCESS_TOKEN, false),
                prefs.getBoolean(C.PROXY_MULTIVARIANT_PLAYLIST, false),
                prefs.getBoolean(C.PROXY_MEDIA_PLAYLIST, true),
            )
            prefs.edit {
                putInt(C.SETTINGS_VERSION, 16)
            }
        }
        if (version < 17) {
            viewModel.setDefaultVideoSwapItems()
            prefs.edit {
                putInt(C.SETTINGS_VERSION, 17)
            }
        }
    }
}
