package com.github.andreyasadchy.xtra.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import com.github.andreyasadchy.xtra.R
import com.github.andreyasadchy.xtra.XtraApp
import com.github.andreyasadchy.xtra.model.ui.Stream
import com.github.andreyasadchy.xtra.ui.main.MainActivity
import com.github.andreyasadchy.xtra.util.C
import com.github.andreyasadchy.xtra.util.TwitchApiHelper
import com.github.andreyasadchy.xtra.util.prefs
import com.github.andreyasadchy.xtra.util.tokenPrefs
import kotlinx.coroutines.runBlocking

class LiveStreamsWidgetService : RemoteViewsService() {

    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory {
        val appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        return LiveStreamsRemoteViewsFactory(applicationContext, appWidgetId)
    }

    private class LiveStreamsRemoteViewsFactory(
        private val context: Context,
        private val appWidgetId: Int,
    ) : RemoteViewsFactory {

        private var streams: List<Stream> = emptyList()

        override fun onCreate() {}

        override fun onDataSetChanged() {
            val identityToken = Binder.clearCallingIdentity()
            try {
                val (loaded, hasAnySources) = runBlocking { loadFollowedLiveStreams() }
                streams = loaded
                if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                    try {
                        val headerViews = RemoteViews(context.packageName, R.layout.widget_live_streams)
                        headerViews.setTextViewText(R.id.widgetCount, if (loaded.isNotEmpty()) "${loaded.size}" else "")
                        headerViews.setTextViewText(
                            R.id.widgetEmpty,
                            context.getString(
                                if (hasAnySources) R.string.widget_live_streams_empty else R.string.widget_live_streams_signin
                            )
                        )
                        AppWidgetManager.getInstance(context).partiallyUpdateAppWidget(appWidgetId, headerViews)
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
                streams = emptyList()
            } finally {
                Binder.restoreCallingIdentity(identityToken)
            }
        }

        private suspend fun loadFollowedLiveStreams(): Pair<List<Stream>, Boolean> {
            val app = context.applicationContext as? XtraApp ?: return emptyList<Stream>() to false
            val module = app.xtraModule
            val networkLibrary = context.prefs().getString(C.NETWORK_LIBRARY, C.OKHTTP)
            val gqlHeaders = TwitchApiHelper.getGQLHeaders(context, true)
            val helixHeaders = TwitchApiHelper.getHelixHeaders(context)
            val gqlLoggedIn = !gqlHeaders[C.HEADER_TOKEN].isNullOrBlank()
            val helixLoggedIn = !helixHeaders[C.HEADER_TOKEN].isNullOrBlank()
            val userId = context.tokenPrefs().getString(C.USER_ID, null)

            val byChannel = LinkedHashMap<String, Stream>()
            fun addStream(stream: Stream) {
                val key = stream.channelId?.takeIf { it.isNotBlank() }
                    ?: stream.channelLogin?.lowercase()?.takeIf { it.isNotBlank() }
                    ?: return
                if (!byChannel.containsKey(key)) {
                    byChannel[key] = stream
                }
            }

            // 1. Local followed channels
            val localIds = try {
                module.localChannelFollowsRepository.getAll()
                    .mapNotNull { it.userId?.takeIf { id -> id.isNotBlank() } }
                    .distinct()
            } catch (_: Exception) {
                emptyList()
            }
            if (localIds.isNotEmpty()) {
                val localStreams = try {
                    localIds.chunked(100).flatMap { chunk ->
                        module.graphQLRepository.loadQueryUsersStream(networkLibrary, gqlHeaders, ids = chunk)
                            .data?.users.orEmpty()
                    }.mapNotNull { user ->
                        val s = user?.stream ?: return@mapNotNull null
                        if (s.viewersCount == null && s.id.isNullOrBlank()) return@mapNotNull null
                        Stream(
                            id = s.id,
                            channelId = user.id,
                            channelLogin = user.login,
                            channelName = user.displayName,
                            channelImageURL = user.profileImageURL,
                            gameId = s.game?.id,
                            gameSlug = s.game?.slug,
                            gameName = s.game?.displayName,
                            title = s.broadcaster?.broadcastSettings?.title,
                            thumbnailURL = s.previewImageURL,
                            createdAt = s.createdAt?.toString(),
                            viewerCount = s.viewersCount,
                        )
                    }
                } catch (_: Exception) {
                    if (helixLoggedIn) {
                        try {
                            localIds.chunked(100).flatMap { chunk ->
                                module.helixRepository.getStreams(networkLibrary, helixHeaders, ids = chunk).data
                            }.map { s ->
                                Stream(
                                    id = s.id,
                                    channelId = s.channelId,
                                    channelLogin = s.channelLogin,
                                    channelName = s.channelName,
                                    gameId = s.gameId,
                                    gameName = s.gameName,
                                    title = s.title,
                                    thumbnailURL = s.thumbnailURL,
                                    createdAt = s.startedAt,
                                    viewerCount = s.viewerCount,
                                )
                            }
                        } catch (_: Exception) {
                            emptyList()
                        }
                    } else {
                        emptyList()
                    }
                }
                localStreams.forEach(::addStream)
            }

            // 2. Logged-in Twitch account followed streams
            if (gqlLoggedIn) {
                try {
                    val response = module.graphQLRepository.loadQueryUserFollowedStreams(networkLibrary, gqlHeaders, 100, null)
                    val edges = response.data?.user?.followedLiveUsers?.edges.orEmpty()
                    edges.forEach { edge ->
                        val node = edge?.node ?: return@forEach
                        val s = node.stream ?: return@forEach
                        addStream(
                            Stream(
                                id = s.id,
                                channelId = node.id,
                                channelLogin = node.login,
                                channelName = node.displayName,
                                channelImageURL = node.profileImageURL,
                                gameId = s.game?.id,
                                gameSlug = s.game?.slug,
                                gameName = s.game?.displayName,
                                title = s.broadcaster?.broadcastSettings?.title,
                                thumbnailURL = s.previewImageURL,
                                createdAt = s.createdAt?.toString(),
                                viewerCount = s.viewersCount,
                            )
                        )
                    }
                } catch (_: Exception) {
                    if (helixLoggedIn && !userId.isNullOrBlank()) {
                        try {
                            module.helixRepository.getFollowedStreams(networkLibrary, helixHeaders, userId, 100, null)
                                .data.forEach { s ->
                                    addStream(
                                        Stream(
                                            id = s.id,
                                            channelId = s.channelId,
                                            channelLogin = s.channelLogin,
                                            channelName = s.channelName,
                                            gameId = s.gameId,
                                            gameName = s.gameName,
                                            title = s.title,
                                            thumbnailURL = s.thumbnailURL,
                                            createdAt = s.startedAt,
                                            viewerCount = s.viewerCount,
                                        )
                                    )
                                }
                        } catch (_: Exception) {
                        }
                    }
                }
            } else if (helixLoggedIn && !userId.isNullOrBlank()) {
                try {
                    module.helixRepository.getFollowedStreams(networkLibrary, helixHeaders, userId, 100, null)
                        .data.forEach { s ->
                            addStream(
                                Stream(
                                    id = s.id,
                                    channelId = s.channelId,
                                    channelLogin = s.channelLogin,
                                    channelName = s.channelName,
                                    gameId = s.gameId,
                                    gameName = s.gameName,
                                    title = s.title,
                                    thumbnailURL = s.thumbnailURL,
                                    createdAt = s.startedAt,
                                    viewerCount = s.viewerCount,
                                )
                            )
                        }
                } catch (_: Exception) {
                }
            }

            val hasAnySources = localIds.isNotEmpty() || gqlLoggedIn || helixLoggedIn
            return byChannel.values.sortedByDescending { it.viewerCount ?: 0 } to hasAnySources
        }

        override fun onDestroy() {
            streams = emptyList()
        }

        override fun getCount(): Int = streams.size

        override fun getViewAt(position: Int): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_live_stream_item)
            val stream = streams.getOrNull(position) ?: return views
            val name = stream.channelName?.takeIf { it.isNotBlank() } ?: stream.channelLogin ?: ""
            views.setTextViewText(R.id.widgetChannelName, name)

            val truncate = context.prefs().getBoolean(C.UI_TRUNCATE_VIEW_COUNT, true)
            val viewerText = stream.viewerCount?.let { TwitchApiHelper.formatCount(it, truncate) } ?: ""
            views.setTextViewText(R.id.widgetViewers, viewerText)

            val subtitle = listOfNotNull(
                stream.gameName?.takeIf { it.isNotBlank() },
                stream.title?.trim()?.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            views.setTextViewText(R.id.widgetSubtitle, subtitle)

            val fillInIntent = Intent().apply {
                putExtra(MainActivity.EXTRA_WIDGET_STREAM_ID, stream.id)
                putExtra(MainActivity.EXTRA_WIDGET_CHANNEL_ID, stream.channelId)
                putExtra(MainActivity.EXTRA_WIDGET_CHANNEL_LOGIN, stream.channelLogin)
                putExtra(MainActivity.EXTRA_WIDGET_CHANNEL_NAME, stream.channelName)
                putExtra(MainActivity.EXTRA_WIDGET_CHANNEL_IMAGE, stream.channelImageURL)
                putExtra(MainActivity.EXTRA_WIDGET_GAME_ID, stream.gameId)
                putExtra(MainActivity.EXTRA_WIDGET_GAME_SLUG, stream.gameSlug)
                putExtra(MainActivity.EXTRA_WIDGET_GAME_NAME, stream.gameName)
                putExtra(MainActivity.EXTRA_WIDGET_TITLE, stream.title)
                putExtra(MainActivity.EXTRA_WIDGET_CREATED_AT, stream.createdAt)
                putExtra(MainActivity.EXTRA_WIDGET_VIEWER_COUNT, stream.viewerCount ?: -1)
            }
            views.setOnClickFillInIntent(R.id.widgetItemRoot, fillInIntent)
            return views
        }

        override fun getLoadingView(): RemoteViews? = null

        override fun getViewTypeCount(): Int = 1

        override fun getItemId(position: Int): Long =
            streams.getOrNull(position)?.channelId?.hashCode()?.toLong() ?: position.toLong()

        override fun hasStableIds(): Boolean = true
    }
}
