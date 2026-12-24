package com.zimbabeats.media.service

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import com.zimbabeats.core.domain.repository.SearchRepository
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.zimbabeats.core.domain.repository.MusicRepository
import com.zimbabeats.core.domain.util.Resource
import com.zimbabeats.media.R
import com.zimbabeats.media.auto.AutoContentProvider
import com.zimbabeats.media.datasource.QueueStateHolder
import com.zimbabeats.media.notification.PlaybackNotificationManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.runBlocking
import org.koin.android.ext.android.inject

/**
 * Background playback service for ZimbaBeats with Android Auto support.
 * Handles media playback and content browsing for car infotainment systems.
 *
 * NOTE: Using single-track playback approach where MusicPlaybackManager
 * handles queue navigation. This service just plays whatever MediaItem
 * is set by the controller.
 */
@UnstableApi
class PlaybackService : MediaLibraryService() {

    companion object {
        private const val TAG = "PlaybackService"
    }

    private var mediaSession: MediaLibrarySession? = null
    private lateinit var player: ExoPlayer
    private lateinit var forwardingPlayer: ForwardingPlayer
    private lateinit var notificationManager: PlaybackNotificationManager
    private val autoContentProvider: AutoContentProvider by inject()
    private val musicRepository: MusicRepository by inject()
    private val searchRepository: SearchRepository by inject()
    private val serviceScope = CoroutineScope(Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        initializePlayer()
        initializeMediaSession()

        // Safely initialize notification manager only if mediaSession is available
        val session = mediaSession
        if (session != null) {
            notificationManager = PlaybackNotificationManager(this, session)

            // Configure notification with custom small icon
            val notificationProvider = DefaultMediaNotificationProvider.Builder(this)
                .setChannelId(PlaybackNotificationManager.CHANNEL_ID)
                .setChannelName(R.string.notification_channel_name)
                .setNotificationId(PlaybackNotificationManager.NOTIFICATION_ID)
                .build()
            notificationProvider.setSmallIcon(R.drawable.ic_notification)
            setMediaNotificationProvider(notificationProvider)
        }
    }

    private fun initializePlayer() {
        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA)
            .build()

        // Simple HTTP data source - streams are pre-resolved by MusicPlaybackManager
        // for the in-app playback path.
        val httpDataSourceFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
            .setDefaultRequestProperties(mapOf(
                "Accept" to "*/*",
                "Accept-Language" to "en-US,en;q=0.9",
                "Origin" to "https://www.youtube.com",
                "Referer" to "https://www.youtube.com/"
            ))
            .setConnectTimeoutMs(30000)
            .setReadTimeoutMs(30000)
            .setAllowCrossProtocolRedirects(true)

        // Resolve zimba://track/$videoId URIs (from Android Auto selections) to the
        // real HTTPS stream on demand and safely chunk long HTTP/HTTPS requests.
        val chunkLength = 10 * 512 * 1024L // 5 MiB chunking threshold
        val resolvingDataSourceFactory = ResolvingDataSource.Factory(httpDataSourceFactory) { dataSpec ->
            val specToUse = if (dataSpec.uri.scheme == AutoContentProvider.AUTO_URI_SCHEME) {
                val videoId = dataSpec.uri.lastPathSegment
                if (videoId.isNullOrEmpty()) {
                    Log.w(TAG, "Auto URI missing videoId: ${dataSpec.uri}")
                    dataSpec
                } else {
                    val resolved = runBlocking {
                        val result = musicRepository.getPlayerData(videoId)
                        (result as? Resource.Success)?.data?.streamUrl
                    }
                    if (resolved.isNullOrEmpty()) {
                        Log.w(TAG, "Failed to resolve stream for videoId=$videoId")
                        dataSpec
                    } else {
                        Log.d(TAG, "Resolved zimba:// for videoId=$videoId")
                        dataSpec.buildUpon().setUri(Uri.parse(resolved)).build()
                    }
                }
            } else {
                dataSpec
            }

            // Apply safe subrange chunking for HTTP/HTTPS requests to prevent 416 errors on audio files
            val scheme = specToUse.uri.scheme
            if (scheme == "http" || scheme == "https") {
                if (specToUse.length == C.LENGTH_UNSET.toLong() || specToUse.length > chunkLength) {
                    specToUse.subrange(0L, chunkLength)
                } else {
                    specToUse
                }
            } else {
                specToUse
            }
        }

        val mediaSourceFactory = DefaultMediaSourceFactory(resolvingDataSourceFactory)

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true) // Pause when headphones disconnected
            .setWakeMode(C.WAKE_MODE_LOCAL) // Keep device awake during playback
            .setSeekBackIncrementMs(10_000) // 10 seconds
            .setSeekForwardIncrementMs(10_000) // 10 seconds
            .build()

        // Create a ForwardingPlayer that reports next/previous availability from our queue
        // This allows the notification to show next/prev buttons even with single-track mode
        forwardingPlayer = object : ForwardingPlayer(player) {
            override fun getAvailableCommands(): Player.Commands {
                val commands = super.getAvailableCommands()
                val navigator = QueueStateHolder.navigator

                // Build new commands with next/prev based on our queue state
                return Player.Commands.Builder()
                    .addAll(commands)
                    .apply {
                        if (navigator?.hasNext() == true) {
                            add(Player.COMMAND_SEEK_TO_NEXT)
                            add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                        }
                        if (navigator?.hasPrevious() == true) {
                            add(Player.COMMAND_SEEK_TO_PREVIOUS)
                            add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                        }
                    }
                    .build()
            }

            override fun isCommandAvailable(command: Int): Boolean {
                val navigator = QueueStateHolder.navigator
                return when (command) {
                    Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM ->
                        navigator?.hasNext() == true || super.isCommandAvailable(command)
                    Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM ->
                        navigator?.hasPrevious() == true || super.isCommandAvailable(command)
                    else -> super.isCommandAvailable(command)
                }
            }

            override fun hasNextMediaItem(): Boolean {
                return QueueStateHolder.navigator?.hasNext() == true || super.hasNextMediaItem()
            }

            override fun hasPreviousMediaItem(): Boolean {
                return QueueStateHolder.navigator?.hasPrevious() == true || super.hasPreviousMediaItem()
            }

            override fun seekToNext() {
                val navigator = QueueStateHolder.navigator
                if (navigator?.hasNext() == true) {
                    Log.d(TAG, "ForwardingPlayer: seekToNext via QueueNavigator")
                    navigator.skipToNext()
                } else {
                    super.seekToNext()
                }
            }

            override fun seekToPrevious() {
                val navigator = QueueStateHolder.navigator
                // If position > 3 seconds, seek to start instead of previous track
                if (currentPosition > 3000) {
                    seekTo(0)
                    return
                }
                if (navigator?.hasPrevious() == true) {
                    Log.d(TAG, "ForwardingPlayer: seekToPrevious via QueueNavigator")
                    navigator.skipToPrevious()
                } else {
                    super.seekToPrevious()
                }
            }

            override fun seekToNextMediaItem() {
                seekToNext()
            }

            override fun seekToPreviousMediaItem() {
                seekToPrevious()
            }
        }

        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    notificationManager.showNotification()
                }
            }
        })

        Log.d(TAG, "Player initialized with ForwardingPlayer for queue navigation")
    }

    private fun initializeMediaSession() {
        // Create session activity intent (opens app when notification clicked)
        val sessionActivityIntent = packageManager?.getLaunchIntentForPackage(packageName)
        val sessionActivityPendingIntent = PendingIntent.getActivity(
            this,
            0,
            sessionActivityIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        // Use MediaLibrarySession for Android Auto content browsing
        mediaSession = MediaLibrarySession.Builder(this, forwardingPlayer, LibrarySessionCallback())
            .setSessionActivity(sessionActivityPendingIntent)
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Stop playback when app is swiped away from recent apps
        if (!player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        notificationManager.hideNotification()
        super.onDestroy()
    }

    /**
     * Callback for handling Android Auto and Voice Assistant requests.
     */
    private inner class LibrarySessionCallback : MediaLibrarySession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            Log.d(TAG, "Controller connecting: ${controller.packageName} (trusted=${controller.isTrusted})")
            return super.onConnect(session, controller)
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            Log.d(TAG, "onGetLibraryRoot called by ${browser.packageName}")

            val rootItem = MediaItem.Builder()
                .setMediaId(AutoContentProvider.ROOT_ID)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .setTitle("ZimbaBeats")
                        .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                        .build()
                )
                .build()

            return Futures.immediateFuture(LibraryResult.ofItem(rootItem, params))
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<Void>> {
            Log.d(TAG, "onSearch called with query: $query")
            // Notify the browser that we have search results. 
            // In a real app we might want to perform the search here to get a count,
            // but for simplicity we'll just say we found something.
            session.notifySearchResultChanged(browser, query, 5, params)
            return Futures.immediateFuture(LibraryResult.ofVoid(params))
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            Log.d(TAG, "onGetSearchResult called with query: $query, page: $page")
            return serviceScope.future {
                try {
                    val videoResult = searchRepository.searchVideos(query, maxResults = pageSize)
                    val musicResult = musicRepository.searchMusic(query)

                    val items = mutableListOf<MediaItem>()
                    
                    if (videoResult is Resource.Success) {
                        items.addAll(videoResult.data.videos.map { video ->
                            MediaItem.Builder()
                                .setMediaId(video.id)
                                .setMediaMetadata(MediaMetadata.Builder()
                                    .setTitle(video.title)
                                    .setArtist(video.channelName)
                                    .setArtworkUri(Uri.parse(video.thumbnailUrl))
                                    .setIsBrowsable(false)
                                    .setIsPlayable(true)
                                    .build())
                                .build()
                        })
                    }
                    
                    if (musicResult is Resource.Success) {
                        items.addAll(musicResult.data.filterIsInstance<com.zimbabeats.core.domain.model.music.MusicSearchResult.TrackResult>()
                            .map { it.track }
                            .map { track ->
                                MediaItem.Builder()
                                    .setMediaId(track.id)
                                    .setMediaMetadata(MediaMetadata.Builder()
                                        .setTitle(track.title)
                                        .setArtist(track.artistName)
                                        .setArtworkUri(Uri.parse(track.thumbnailUrl))
                                        .setIsBrowsable(false)
                                        .setIsPlayable(true)
                                        .build())
                                    .build()
                            })
                    }

                    LibraryResult.ofItemList(ImmutableList.copyOf(items), params)
                } catch (e: Exception) {
                    Log.e(TAG, "Error performing search in service", e)
                    LibraryResult.ofItemList(ImmutableList.of(), params)
                }
            }
        }


        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            Log.d(TAG, "onGetChildren called for parentId: $parentId")

            return serviceScope.future {
                try {
                    val items = when (parentId) {
                        AutoContentProvider.ROOT_ID -> autoContentProvider.getRootChildren()
                        AutoContentProvider.FAVORITES_ID -> autoContentProvider.getFavorites()
                        AutoContentProvider.RECENT_ID -> autoContentProvider.getRecent()
                        AutoContentProvider.PLAYLISTS_ID -> autoContentProvider.getPlaylists()
                        else -> {
                            // Check if it's a playlist ID (PLAYLIST_123)
                            if (parentId.startsWith(AutoContentProvider.PLAYLIST_PREFIX)) {
                                val playlistId = parentId
                                    .removePrefix(AutoContentProvider.PLAYLIST_PREFIX)
                                    .toLongOrNull()
                                if (playlistId != null) {
                                    autoContentProvider.getPlaylistTracks(playlistId)
                                } else {
                                    emptyList()
                                }
                            } else {
                                emptyList()
                            }
                        }
                    }
                    LibraryResult.ofItemList(ImmutableList.copyOf(items), params)
                } catch (e: Exception) {
                    Log.e(TAG, "Error getting children for $parentId", e)
                    LibraryResult.ofItemList(ImmutableList.of(), params)
                }
            }
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> {
            Log.d(TAG, "onGetItem called for mediaId: $mediaId")
            // A concrete item isn't required for browse + select to work on Auto
            // (onGetChildren already returned full items). Return NOT_SUPPORTED so
            // Auto falls back to the cached browse entry rather than retrying.
            return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_NOT_SUPPORTED))
        }

        /**
         * Called when a controller (Android Auto or the in-app MediaController)
         * sets the queue to a specific set of media items. For Auto-originated
         * selections we expand the single tapped track into the full sibling
         * list from its parent browse node so next/prev work in the car.
         *
         * In-app callers do not attach [AutoContentProvider.EXTRA_PARENT_ID],
         * so they fall through to the default behaviour unchanged.
         */
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val picked = mediaItems.getOrNull(startIndex.coerceAtLeast(0))
                ?: mediaItems.firstOrNull()
                
            // Check for voice search query in RequestMetadata
            val searchQuery = picked?.requestMetadata?.searchQuery
            if (!searchQuery.isNullOrBlank()) {
                Log.d(TAG, "onSetMediaItems: Voice search detected: $searchQuery")
                
                return serviceScope.future {
                    try {
                        val videoResult = searchRepository.searchVideos(searchQuery, maxResults = 5)
                        val musicResult = musicRepository.searchMusic(searchQuery)
                        
                        val items = mutableListOf<MediaItem>()
                        
                        // Prioritize music for "Play X" commands
                        if (musicResult is Resource.Success) {
                            items.addAll(musicResult.data.filterIsInstance<com.zimbabeats.core.domain.model.music.MusicSearchResult.TrackResult>()
                                .map { it.track }
                                .map { track ->
                                    MediaItem.Builder()
                                        .setMediaId(track.id)
                                        .setMediaMetadata(MediaMetadata.Builder()
                                            .setTitle(track.title)
                                            .setArtist(track.artistName)
                                            .setArtworkUri(Uri.parse(track.thumbnailUrl))
                                            .setIsBrowsable(false)
                                            .setIsPlayable(true)
                                            .build())
                                        .setUri(Uri.parse("${AutoContentProvider.AUTO_URI_SCHEME}://track/${track.id}"))
                                        .build()
                                })
                        }
                        
                        if (videoResult is Resource.Success && items.isEmpty()) {
                            items.addAll(videoResult.data.videos.map { video ->
                                MediaItem.Builder()
                                    .setMediaId(video.id)
                                    .setMediaMetadata(MediaMetadata.Builder()
                                        .setTitle(video.title)
                                        .setArtist(video.channelName)
                                        .setArtworkUri(Uri.parse(video.thumbnailUrl))
                                        .setIsBrowsable(false)
                                        .setIsPlayable(true)
                                        .build())
                                    .setUri(Uri.parse("${AutoContentProvider.AUTO_URI_SCHEME}://track/${video.id}"))
                                    .build()
                            })
                        }
                        
                        if (items.isNotEmpty()) {
                            Log.d(TAG, "Voice search found ${items.size} results. Starting playback.")
                            MediaSession.MediaItemsWithStartPosition(
                                ImmutableList.copyOf(items),
                                0,
                                0L
                            )
                        } else {
                            Log.w(TAG, "Voice search found no results for: $searchQuery")
                            // Fallback to forwarding to Activity if nothing found, 
                            // though we should ideally return something to the Assistant.
                            MediaSession.MediaItemsWithStartPosition(
                                ImmutableList.of(),
                                0,
                                0L
                            )
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error handling voice search in service", e)
                        MediaSession.MediaItemsWithStartPosition(
                            ImmutableList.of(),
                            0,
                            0L
                        )
                    }
                }
            }

            val parentId = picked?.mediaMetadata?.extras?.getString(
                AutoContentProvider.EXTRA_PARENT_ID
            )

            if (parentId == null) {
                // In-app or other non-Auto controller — preserve default behaviour
                // by passing items through untouched.
                return Futures.immediateFuture(
                    MediaSession.MediaItemsWithStartPosition(
                        ImmutableList.copyOf(mediaItems),
                        startIndex,
                        startPositionMs
                    )
                )
            }

            return serviceScope.future {
                try {
                    val siblings = autoContentProvider.getChildrenForParent(parentId)
                    if (siblings.isEmpty()) {
                        Log.d(TAG, "No siblings for parent=$parentId, playing single item")
                        MediaSession.MediaItemsWithStartPosition(
                            ImmutableList.copyOf(rebuildAutoItems(mediaItems)),
                            startIndex,
                            startPositionMs
                        )
                    } else {
                        val pickedIndex = siblings.indexOfFirst { it.mediaId == picked.mediaId }
                            .coerceAtLeast(0)
                        Log.d(
                            TAG,
                            "Auto sibling queue: parent=$parentId size=${siblings.size} startIndex=$pickedIndex"
                        )
                        MediaSession.MediaItemsWithStartPosition(
                            ImmutableList.copyOf(siblings),
                            pickedIndex,
                            0L
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error building sibling queue for parent=$parentId", e)
                    MediaSession.MediaItemsWithStartPosition(
                        ImmutableList.copyOf(rebuildAutoItems(mediaItems)),
                        startIndex,
                        startPositionMs
                    )
                }
            }
        }

        /**
         * Called when items are added (rather than set) to the queue. Only
         * Auto-origin items (those carrying [AutoContentProvider.EXTRA_PARENT_ID])
         * get a synthesized zimba:// URI if theirs was stripped across IPC —
         * in-app items are passed through unchanged.
         */
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> {
            return Futures.immediateFuture(rebuildAutoItems(mediaItems).toMutableList())
        }

        /**
         * For items that originated from an Auto browse node
         * ([AutoContentProvider.EXTRA_PARENT_ID] present), ensure they carry a
         * zimba://track/$mediaId URI so the ResolvingDataSource can fetch the
         * real stream. Items without that extra are left untouched so the
         * in-app playback path is unaffected.
         */
        private fun rebuildAutoItems(items: List<MediaItem>): List<MediaItem> =
            items.map { item ->
                val isAutoItem = item.mediaMetadata.extras?.getString(
                    AutoContentProvider.EXTRA_PARENT_ID
                ) != null
                when {
                    !isAutoItem -> item
                    item.localConfiguration?.uri != null -> item
                    item.mediaId.isBlank() -> item
                    else -> item.buildUpon()
                        .setUri(Uri.parse("${AutoContentProvider.AUTO_URI_SCHEME}://track/${item.mediaId}"))
                        .build()
            }
        }
    }
}
