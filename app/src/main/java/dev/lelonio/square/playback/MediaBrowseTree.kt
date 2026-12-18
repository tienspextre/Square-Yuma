package dev.lelonio.square.playback

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dev.lelonio.square.R
import dev.lelonio.square.SquareApplication
import dev.lelonio.square.data.Catalog
import dev.lelonio.square.data.CatalogTrack
import dev.lelonio.square.data.toCatalogTrack
import dev.lelonio.square.nativecore.NativeBridge
import dev.lelonio.square.ui.EXTRA_ALBUM_URI
import dev.lelonio.square.ui.EXTRA_ARTIST_NAMES
import dev.lelonio.square.ui.EXTRA_ARTIST_URI
import dev.lelonio.square.ui.EXTRA_ARTIST_URIS
import dev.lelonio.square.ui.EXTRA_CONTEXT_LABEL
import dev.lelonio.square.ui.EXTRA_CONTEXT_ORDERED
import dev.lelonio.square.ui.EXTRA_CONTEXT_URI
import dev.lelonio.square.ui.EXTRA_EXPLICIT
import java.net.URLDecoder
import java.net.URLEncoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The browse tree Android Auto (and any other `MediaBrowser`) reads.
 *
 * Auto never draws the app's own UI: it asks the session for a root, walks the
 * children it answers with, and plays whatever item is tapped. So everything
 * the car can reach has to exist here rather than in Compose.
 *
 * Two things make this more than a listing:
 *
 * - **The engine may not be running.** The car can bind the service with the
 *   app never having been opened, so every read waits for the native session to
 *   finish connecting instead of answering with an empty shelf.
 * - **A tapped track is not a queue.** Auto sends back exactly the one item it
 *   was given, which would play a single song and stop. The id of every track
 *   carries the node it was listed under, and [onSetMediaItems] expands it back
 *   into the whole playlist positioned at that track — which is what tapping
 *   the third song in a playlist means everywhere else.
 */
@UnstableApi
class MediaBrowseTree(
    context: Context,
    private val scope: CoroutineScope,
    /**
     * Puts the right player behind the session for a queue about to be set.
     *
     * The service's own, passed in rather than reached for: this class is the
     * one place every queue goes through, whoever set it — the app, the car,
     * an assistant — and the music on the phone plays through a different
     * player than either streaming service. See PlaybackService.ensurePlayerFor.
     */
    private val ensurePlayerFor: suspend (String?) -> Unit = {},
    /**
     * What to play when something asks to resume with nothing loaded: a media
     * button, a headset, the system's media controls after a restart. Null when
     * there is nothing saved either.
     */
    private val resumption: () -> MediaSession.MediaItemsWithStartPosition? = { null },
) : MediaLibrarySession.Callback {

    /**
     * Play pressed on a player with nothing in it.
     *
     * Without an answer here Media3 has nothing to start, and a service it has
     * already brought to the foreground for the button has to show a playing
     * notification within seconds or Android ends the app. The answer is the
     * session last saved, which is also what the app itself opens on.
     */
    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
        resumption()?.let { Futures.immediateFuture(it) }
            ?: Futures.immediateFailedFuture(UnsupportedOperationException("nothing to resume"))

    private val app = context.applicationContext as SquareApplication

    /**
     * Resources read in the app's own language.
     *
     * A service is not re-created when the language changes and below Android 13
     * its configuration is the phone's, not the app's — the same reason the
     * engine asks [SquareApplication.language] rather than its own resources.
     */
    private val strings: Context = app.language.wrap(app)

    /** Track lists already resolved, keyed by the node they were listed under. */
    private val trackCache = mutableMapOf<String, List<CatalogTrack>>()

    /** Playlist names, so a queue built from the car is labelled like one built in the app. */
    private val nodeLabels = mutableMapOf<String, String>()

    /** One catalogue read at a time: the car fires children requests in parallel. */
    private val lock = Mutex()

    /**
     * The buttons the car draws beside play and skip.
     *
     * Android Auto shows the transport it knows about and nothing else: shuffle
     * and repeat are the player's own modes, and a session that does not offer
     * them as commands simply has no way to say so. They are declared per
     * controller rather than for everyone, so the phone's notification keeps
     * its own two buttons instead of growing four.
     *
     * The icons say what pressing will show, not what pressing does: this is
     * how every other player behaves, and the alternative is a control whose
     * picture disagrees with the thing it is describing.
     */
    @JvmOverloads
    fun layoutFor(
        player: androidx.media3.common.Player,
        /**
         * The buttons of the system's own session, which two places read.
         *
         * The car does not get a layout of its own: Android Auto connects the
         * old way and draws whatever the platform session carries, and that is
         * the shade's. So this one list serves both. The shade has room for
         * two beside the transport and takes the first two, shuffle and the
         * heart; the car has room for more and gets radio after them, which is
         * where it was before the heart arrived and pushed it out. Repeat is a
         * setting people change once, and stays in the app.
         */
        shadeAndCar: Boolean = false,
        isLiked: Boolean? = null,
    ): ImmutableList<CommandButton> {
        val shuffle = CommandButton.Builder(
            if (player.shuffleModeEnabled) {
                CommandButton.ICON_SHUFFLE_ON
            } else {
                CommandButton.ICON_SHUFFLE_OFF
            },
        )
            .setSessionCommand(SessionCommand(CMD_SHUFFLE, Bundle.EMPTY))
            .setDisplayName(strings.getString(R.string.shuffle))
            // Where each goes, said rather than left to the order. Some
            // phones' media controls (OxygenOS, #84) showed only the transport
            // for a layout that did not say, and Spotify's two beside it.
            .setSlots(CommandButton.SLOT_BACK_SECONDARY, CommandButton.SLOT_OVERFLOW)
            .build()

        val repeat = CommandButton.Builder(
            when (player.repeatMode) {
                androidx.media3.common.Player.REPEAT_MODE_ONE ->
                    CommandButton.ICON_REPEAT_ONE
                androidx.media3.common.Player.REPEAT_MODE_ALL ->
                    CommandButton.ICON_REPEAT_ALL
                else -> CommandButton.ICON_REPEAT_OFF
            },
        )
            .setSessionCommand(SessionCommand(CMD_REPEAT, Bundle.EMPTY))
            .setDisplayName(strings.getString(R.string.repeat))
            .setSlots(CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW)
            .build()

        if (!shadeAndCar) return ImmutableList.of(shuffle, repeat)

        val currentUri = player.currentMediaItem?.mediaId
        val liked = isLiked ?: app.likedStore.isLiked(currentUri)
        val heart = CommandButton.Builder()
            .setIconResId(if (liked) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline)
            .setSessionCommand(SessionCommand(CMD_LIKE, Bundle.EMPTY))
            .setDisplayName(
                strings.getString(if (liked) R.string.remove_from_liked else R.string.liked_songs),
            )
            .setSlots(CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW)
            .build()
        // The heart only where it can do something: a button that did nothing
        // was what a YouTube Music listener with no account found here.
        // Repeat rather than radio in the shade: the one a listener reaches for there.
        return if (likeable(currentUri)) ImmutableList.of(shuffle, heart, repeat) else ImmutableList.of(shuffle, repeat)
    }

    /**
     * Whether the song can be liked from here: any Spotify track, and a YouTube
     * Music one when an account is signed in to keep it in.
     */
    private fun likeable(uri: String?): Boolean = uri != null && (
        uri.startsWith("spotify:track:") ||
            (uri.startsWith(dev.lelonio.square.backend.youtube.YouTubeBackend.TRACK_PREFIX) && app.youtubeAccount.isSignedIn)
        )

    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): MediaSession.ConnectionResult {
        val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
            .buildUpon()
            .add(SessionCommand(CMD_SHUFFLE, Bundle.EMPTY))
            .add(SessionCommand(dev.lelonio.square.data.SmartShuffle.COMMAND, Bundle.EMPTY))
            .add(SessionCommand(CMD_REPEAT, Bundle.EMPTY))
            .add(SessionCommand(CMD_RADIO, Bundle.EMPTY))
            .add(SessionCommand(CMD_LIKE, Bundle.EMPTY))
            .build()

        return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
            .setAvailableSessionCommands(commands)
            .setMediaButtonPreferences(
                layoutFor(
                    session.player,
                    shadeAndCar = session.isMediaNotificationController(controller),
                ),
            )
            .build()
    }

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle,
    ): ListenableFuture<SessionResult> {
        val player = session.player
        when (customCommand.customAction) {
            dev.lelonio.square.data.SmartShuffle.COMMAND -> {
                return scope.future {
                    try {
                        var core = player
                        while (core is androidx.media3.common.ForwardingPlayer) {
                            core = core.wrappedPlayer
                        }
                        if (core is LibrespotPlayer) core.cycleShuffle()
                        else player.shuffleModeEnabled = !player.shuffleModeEnabled
                        SessionResult(SessionResult.RESULT_SUCCESS)
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        android.util.Log.w("SquareSmartShuffle", "cannot enable: ${e.message}")
                        android.widget.Toast.makeText(app, R.string.smart_shuffle_unavailable, android.widget.Toast.LENGTH_LONG).show()
                        SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED)
                    }
                }
            }
            CMD_SHUFFLE -> player.shuffleModeEnabled = !player.shuffleModeEnabled
            CMD_REPEAT -> player.repeatMode = when (player.repeatMode) {
                androidx.media3.common.Player.REPEAT_MODE_OFF ->
                    androidx.media3.common.Player.REPEAT_MODE_ALL
                androidx.media3.common.Player.REPEAT_MODE_ALL ->
                    androidx.media3.common.Player.REPEAT_MODE_ONE
                else -> androidx.media3.common.Player.REPEAT_MODE_OFF
            }
            CMD_RADIO -> {
                startRadio(session)
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            CMD_LIKE -> {
                toggleLike(session)
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }

            else -> return Futures.immediateFuture(
                SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED),
            )
        }
        // Redrawn at once on each controller so their layouts (car vs shade) remain distinct.
        session.connectedControllers.forEach { ctrl ->
            session.setMediaButtonPreferences(
                ctrl,
                layoutFor(
                    player,
                    shadeAndCar = session.isMediaNotificationController(ctrl),
                ),
            )
        }
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    private fun toggleLike(session: MediaSession) {
        val player = session.player
        val uri = player.currentMediaItem?.mediaId ?: return
        if (!likeable(uri)) return
        val youtube = uri.startsWith(dev.lelonio.square.backend.youtube.YouTubeBackend.TRACK_PREFIX)

        val nowLiked = app.likedStore.toggle(uri)
        val id = uri.substringAfterLast(':')

        // Redraw immediately on all connected controllers so the heart flips without latency
        session.connectedControllers.forEach { ctrl ->
            session.setMediaButtonPreferences(
                ctrl,
                layoutFor(
                    player,
                    shadeAndCar = session.isMediaNotificationController(ctrl),
                    isLiked = nowLiked,
                ),
            )
        }

        scope.launch {
            val callResult = runCatching {
                // YouTube Music keeps liked songs as a list of its own, and
                // liking is adding to it, as the app's own plus does.
                if (youtube) {
                    val liked = dev.lelonio.square.backend.youtube.YouTubeBackend.LIKED_MUSIC_URI
                    if (nowLiked) app.youtubeBackend.addToPlaylist(liked, uri)
                    else app.youtubeBackend.removeFromPlaylist(liked, uri)
                } else if (nowLiked) {
                    app.api.saveToLibrary("spotify:track:$id", dev.lelonio.square.data.SpotifyApi.EMPTY_BODY)
                } else {
                    app.api.removeFromLibrary("spotify:track:$id")
                }
            }
            callResult.onSuccess {
                android.util.Log.i(TAG, "toggleLike remote sync OK for $id (nowLiked=$nowLiked)")
            }.onFailure { ex ->
                android.util.Log.w(TAG, "toggleLike remote sync failed for $id: ${ex.message}", ex)
                app.likedStore.toggle(uri)
                val revertedLiked = !nowLiked
                session.connectedControllers.forEach { ctrl ->
                    session.setMediaButtonPreferences(
                        ctrl,
                        layoutFor(
                            player,
                            shadeAndCar = session.isMediaNotificationController(ctrl),
                            isLiked = revertedLiked,
                        ),
                    )
                }
            }

            if (callResult.isSuccess && app.downloadSettings.downloadLikedSongs.value) {
                if (nowLiked) {
                    val meta = player.currentMediaItem?.mediaMetadata
                    val track = app.downloads.trackOf(uri) ?: CatalogTrack(
                        uri = uri,
                        name = meta?.title?.toString().orEmpty(),
                        artist = meta?.artist?.toString().orEmpty(),
                        album = meta?.albumTitle?.toString().orEmpty(),
                        durationMs = meta?.durationMs ?: 0L,
                        artworkUrl = meta?.artworkUri?.toString(),
                    )
                    app.downloads.addLiked(track)
                    dev.lelonio.square.download.DownloadService.start(app)
                } else {
                    app.downloads.removeLiked(uri)
                    app.downloads.pruneOrphans().forEach { orphanUri ->
                        runCatching { dev.lelonio.square.download.YouTubeDownloads.forget(app, orphanUri) }
                        dev.lelonio.square.download.DownloadExtras.forget(orphanUri)
                    }
                }
            }
        }
    }

    /**
     * A station from what is playing, without a screen to ask anything of.
     *
     * The same list the player's own radio button builds: the service assembles it
     * and this asks for it. If it will not, the queue is left alone rather than
     * replaced with something nobody chose.
     */
    private fun startRadio(session: MediaSession) {
        val player = session.player
        val uri = player.currentMediaItem?.mediaId ?: return
        val youtube = uri.startsWith(dev.lelonio.square.backend.youtube.YouTubeBackend.TRACK_PREFIX) ||
            uri.startsWith(dev.lelonio.square.backend.youtube.YouTubeBackend.VIDEO_PREFIX)
        if (!uri.startsWith("spotify:track:") && !youtube) return

        scope.launch {
            val station = "spotify:station:track:${uri.substringAfterLast(':')}"
            val tracks = runCatching {
                if (youtube) app.youtubeBackend.radio(uri) else Catalog.tracks(Catalog.contextTrackUris(station))
            }
                .onFailure { android.util.Log.w(TAG, "no station for $uri: $it") }
                .getOrDefault(emptyList())
            if (tracks.isEmpty()) return@launch

            player.setMediaItems(tracks.map { queueItem(it, strings.getString(R.string.radio)) })
            player.prepare()
            player.play()
        }
    }

    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(
        LibraryResult.ofItem(
            browsable(ID_ROOT, strings.getString(R.string.app_name), MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
            params,
        ),
    )

    override fun onGetItem(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String,
    ): ListenableFuture<LibraryResult<MediaItem>> = scope.future {
        val item = when {
            mediaId == ID_ROOT ->
                browsable(ID_ROOT, strings.getString(R.string.app_name), MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
            mediaId == ID_PLAYLISTS ->
                browsable(ID_PLAYLISTS, strings.getString(R.string.playlists), MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS)
            mediaId == ID_RECENT ->
                browsable(ID_RECENT, strings.getString(R.string.play_again), MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
            mediaId.startsWith(TRACK_PREFIX) -> {
                val (parentId, trackUri) = splitTrackId(mediaId) ?: return@future notFound()
                val track = tracksOf(parentId).firstOrNull { it.uri == trackUri } ?: return@future notFound()
                playable(parentId, track)
            }
            else -> browsable(mediaId, nodeLabels[mediaId].orEmpty(), MediaMetadata.MEDIA_TYPE_PLAYLIST)
        }
        LibraryResult.ofItem(item, null)
    }

    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
        val children = runCatching { childrenOf(parentId) }
            .onFailure { android.util.Log.w(TAG, "children of $parentId failed: $it") }
            .getOrElse { emptyList() }

        // Media3 hands the page through untouched; a browser that asks for one
        // and gets the whole list shows the first page repeated forever.
        val from = (page.toLong() * pageSize.toLong()).coerceIn(0L, children.size.toLong()).toInt()
        val to = (from.toLong() + pageSize.toLong()).coerceIn(from.toLong(), children.size.toLong()).toInt()
        LibraryResult.ofItemList(ImmutableList.copyOf(children.subList(from, to)), params)
    }

    private suspend fun childrenOf(parentId: String): List<MediaItem> = when {
        parentId == ID_ROOT -> listOf(
            browsable(ID_PLAYLISTS, strings.getString(R.string.playlists), MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
            browsable(ID_RECENT, strings.getString(R.string.play_again), MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
        )

        parentId == ID_PLAYLISTS -> {
            if (!engineReady()) emptyList() else lock.withLock {
                app.activeBackend.playlists().map { playlist ->
                    nodeLabels[playlist.uri] = playlist.name
                    browsable(
                        playlist.uri,
                        playlist.name,
                        MediaMetadata.MEDIA_TYPE_PLAYLIST,
                        playlist.artworkUrl?.let(Uri::parse),
                    )
                }
            }
        }

        // Local, so it answers even with no engine and no network — which is the
        // state the car is in for the first few seconds after it connects.
        parentId == ID_RECENT ->
            app.recentStore.tracks.value.map { playable(ID_RECENT, it) }

        parentId.startsWith("spotify:") || parentId.startsWith("subsonic:") || parentId.startsWith("local:") ||
            parentId.startsWith("ytmusic:") ->
            tracksOf(parentId).map { playable(parentId, it) }

        else -> emptyList()
    }

    /**
     * The tracks of a node, resolved once.
     *
     * Each track is its own access-point round trip, so the list is capped: a
     * car screen shows a handful of rows at a time and nobody scrolls two
     * thousand of them while driving.
     */
    private suspend fun tracksOf(parentId: String): List<CatalogTrack> {
        if (parentId == ID_RECENT) return app.recentStore.tracks.value
        trackCache[parentId]?.let { return it }
        if (!engineReady()) return emptyList()

        return lock.withLock {
            trackCache[parentId] ?: runCatching {
                app.activeBackend.tracksOf(parentId).take(TRACK_LIMIT)
            }.getOrElse {
                android.util.Log.w(TAG, "tracks of $parentId failed: $it")
                emptyList()
            }.also { if (it.isNotEmpty()) trackCache[parentId] = it }
        }
    }

    // --- Voice search -------------------------------------------------------

    override fun onSearch(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<Void>> = scope.future {
        val results = search(query)
        session.notifySearchResultChanged(browser, query, results.size, params)
        LibraryResult.ofVoid()
    }

    override fun onGetSearchResult(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
        val node = searchNode(query)
        val items = search(query).map { playable(node, it) }
        val from = (page.toLong() * pageSize.toLong()).coerceIn(0L, items.size.toLong()).toInt()
        val to = (from.toLong() + pageSize.toLong()).coerceIn(from.toLong(), items.size.toLong()).toInt()
        LibraryResult.ofItemList(ImmutableList.copyOf(items.subList(from, to)), params)
    }

    /**
     * Search runs on the Web API, which is the only place Spotify exposes it —
     * the access point has no search endpoint at all. It therefore needs the
     * user's own registered application: without it the car gets nothing rather
     * than an error it has no way to show.
     */
    private suspend fun search(query: String): List<CatalogTrack> {
        val node = searchNode(query)
        trackCache[node]?.let { return it }

        val tracks = runCatching {
            val l = strings
            app.activeBackend.search(
                query,
                dev.lelonio.square.backend.SearchLabels(
                    l.getString(R.string.artist), l.getString(R.string.album), l.getString(R.string.playlist),
                ),
            ).tracks.take(SEARCH_LIMIT)
        }.getOrElse {
            android.util.Log.w(TAG, "search failed: $it")
            emptyList()
        }
        if (tracks.isNotEmpty()) {
            trackCache[node] = tracks
            nodeLabels[node] = strings.getString(R.string.search)
        }
        return tracks
    }

    private fun searchNode(query: String) = "$SEARCH_PREFIX$query"

    // --- Playback -----------------------------------------------------------

    /**
     * Expands the single item a browser plays back into its whole list.
     *
     * Required, not optional, for a second reason too: a session never hands a
     * controller's items to the player directly, and the default implementation
     * rejects every item that carries no playback URI. Ours carry a Spotify URI
     * as their media id and nothing else, so without this the `setMediaItems`
     * call is dropped silently and only the following `play()` reaches the
     * engine — "Player::play called from invalid state: Stopped".
     */
    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
        val safePositionMs = if (startPositionMs == androidx.media3.common.C.TIME_UNSET || startPositionMs < 0L) {
            0L
        } else {
            startPositionMs
        }

        // "Play X" from an assistant, the car or the app's own MEDIA_PLAY_FROM_SEARCH: an item
        // that carries only the words spoken.
        mediaItems.singleOrNull()?.requestMetadata?.searchQuery?.let { return@future playFromSearch(it) }

        val single = mediaItems.singleOrNull()
        val parts = single?.mediaId?.let(::decodeBrowseTrackId)
        if (parts != null) {
            val (parentId, trackUri) = parts
            ensurePlayerFor(trackUri)
            val rawTracks = tracksOf(parentId)
            // Recent can mix tracks across backends; keep items compatible with the selected player.
            val tracks = if (parentId == ID_RECENT) {
                val family = playerFamilyOf(trackUri)
                if (family.isEmpty()) rawTracks else rawTracks.filter { playerFamilyOf(it.uri) == family }
            } else {
                rawTracks
            }
            val index = tracks.indexOfFirst { it.uri == trackUri }
            if (index >= 0) {
                return@future MediaSession.MediaItemsWithStartPosition(
                    tracks.map { queueItem(it, parentId) }.toMutableList(),
                    index,
                    safePositionMs,
                )
            }
            return@future MediaSession.MediaItemsWithStartPosition(
                mutableListOf(stripBrowseId(single)),
                0,
                safePositionMs,
            )
        }

        if (single != null && isPlayableContainerId(single.mediaId)) {
            val rawTracks = tracksOf(single.mediaId)
            if (rawTracks.isNotEmpty()) {
                val firstUri = rawTracks.first().uri
                val tracks = if (single.mediaId == ID_RECENT) {
                    val family = playerFamilyOf(firstUri)
                    if (family.isEmpty()) rawTracks else rawTracks.filter { playerFamilyOf(it.uri) == family }
                } else {
                    rawTracks
                }
                ensurePlayerFor(firstUri)
                return@future MediaSession.MediaItemsWithStartPosition(
                    tracks.map { queueItem(it, single.mediaId) }.toMutableList(),
                    0,
                    safePositionMs,
                )
            }
        }

        val resolved = mediaItems.map(::stripBrowseId).toMutableList()
        val safeStartIndex = if (startIndex == androidx.media3.common.C.INDEX_UNSET) 0 else startIndex
        val firstPlayableUri = resolved.getOrNull(safeStartIndex.coerceAtLeast(0))?.mediaId
            ?: resolved.firstOrNull()?.mediaId
        ensurePlayerFor(firstPlayableUri)
        MediaSession.MediaItemsWithStartPosition(
            resolved,
            if (startIndex == androidx.media3.common.C.INDEX_UNSET) 0 else startIndex,
            safePositionMs,
        )
    }

    /**
     * The search's tracks from the top; nothing said ("play music on Square") resumes what was
     * playing, else the recent list. Nothing found fails, so the player is left as it was.
     */
    private suspend fun playFromSearch(query: String): MediaSession.MediaItemsWithStartPosition {
        if (query.isBlank()) {
            resumption()?.let { return it }
            val recent = tracksOf(ID_RECENT)
            ensurePlayerFor(recent.firstOrNull()?.uri)
            if (recent.isEmpty()) throw UnsupportedOperationException("nothing to play")
            return MediaSession.MediaItemsWithStartPosition(recent.map { queueItem(it, ID_RECENT) }.toMutableList(), 0, 0L)
        }
        if (!engineReady()) throw IllegalStateException("not connected")
        val tracks = search(query)
        if (tracks.isEmpty()) throw NoSuchElementException("no result for $query")
        ensurePlayerFor(tracks.first().uri)
        val node = searchNode(query)
        return MediaSession.MediaItemsWithStartPosition(tracks.map { queueItem(it, node) }.toMutableList(), 0, 0L)
    }

    override fun onAddMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
    ): ListenableFuture<MutableList<MediaItem>> =
        Futures.immediateFuture(mediaItems.map(::stripBrowseId).toMutableList())

    /** Turns a browse id back into the plain playable URI, ensuring [MediaItem.localConfiguration] is present. */
    private fun stripBrowseId(item: MediaItem): MediaItem {
        val uri = decodeBrowseTrackId(item.mediaId)?.second ?: item.mediaId
        val needsId = uri != item.mediaId
        val needsUri = item.localConfiguration == null && uri.isNotBlank()
        if (!needsId && !needsUri) return item
        return item.buildUpon().apply {
            if (needsId) setMediaId(uri)
            if (needsUri) setUri(uri)
        }.build()
    }

    private fun queueItem(track: CatalogTrack, parentId: String): MediaItem =
        MediaItem.Builder()
            .setMediaId(track.uri)
            .setUri(track.uri)
            .setMediaMetadata(
                metadata(track)
                    .setExtras(
                        Bundle().apply {
                            val isRealContext = parentId.startsWith("spotify:") ||
                                parentId.startsWith("ytmusic:") ||
                                parentId.startsWith("subsonic:") ||
                                parentId.startsWith("local:")
                            if (isRealContext) {
                                putString(EXTRA_CONTEXT_URI, parentId)
                            }
                            putBoolean(EXTRA_CONTEXT_ORDERED, parentId.startsWith("spotify:"))
                            nodeLabels[parentId]?.let { putString(EXTRA_CONTEXT_LABEL, it) }
                            track.artistUri?.let { putString(EXTRA_ARTIST_URI, it) }
                            track.albumUri?.let { putString(EXTRA_ALBUM_URI, it) }
                            if (track.explicit) putBoolean(EXTRA_EXPLICIT, true)
                            val credited = track.artists.filter { it.uri != null }
                            if (credited.isNotEmpty()) {
                                putStringArrayList(EXTRA_ARTIST_NAMES, ArrayList(credited.map { it.name }))
                                putStringArrayList(EXTRA_ARTIST_URIS, ArrayList(credited.map { it.uri!! }))
                            }
                        },
                    )
                    .build(),
            )
            .build()

    // --- Items --------------------------------------------------------------

    private fun browsable(
        id: String,
        title: String,
        mediaType: Int,
        artworkUri: Uri? = null,
    ): MediaItem = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(mediaType)
                .setArtworkUri(artworkUri)
                .build(),
        )
        .build()

    private fun playable(parentId: String, track: CatalogTrack): MediaItem =
        MediaItem.Builder()
            .setMediaId(trackId(parentId, track.uri))
            .setMediaMetadata(metadata(track).build())
            .build()

    private fun metadata(track: CatalogTrack): MediaMetadata.Builder =
        MediaMetadata.Builder()
            .setTitle(track.name)
            .setArtist(track.artist)
            .setAlbumTitle(track.album)
            .setDurationMs(track.durationMs.takeIf { it > 0 })
            .setArtworkUri(track.artworkUrl?.let(Uri::parse))
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)

    private fun trackId(parentId: String, trackUri: String) = encodeBrowseTrackId(parentId, trackUri)

    private fun splitTrackId(mediaId: String): Pair<String, String>? = decodeBrowseTrackId(mediaId)

    private fun notFound(): LibraryResult<MediaItem> =
        LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)

    /**
     * Waits for the native session, rather than answering with an empty shelf.
     *
     * The car binds the service cold — the app may not have been opened since
     * the phone booted — and the access-point handshake takes a moment. An empty
     * list at that point is indistinguishable from an empty account, and Auto
     * caches what it is told.
     */
    private suspend fun engineReady(): Boolean {
        repeat(CONNECT_TRIES) {
            if (ready()) return true
            delay(CONNECT_POLL_MS)
        }
        return ready()
    }

    // Only Spotify needs the native session; Subsonic/Local answer over HTTP or from disk.
    private fun ready() = app.activeBackend.id != dev.lelonio.square.backend.BackendId.SPOTIFY || NativeBridge.isConnected

    internal companion object {
        const val TAG = "MediaBrowseTree"

        /** The two modes the car cannot reach through the standard transport. */
        const val CMD_SHUFFLE = "dev.lelonio.square.SHUFFLE"
        const val CMD_REPEAT = "dev.lelonio.square.REPEAT"
        const val CMD_RADIO = "dev.lelonio.square.RADIO"
        const val CMD_LIKE = "dev.lelonio.square.LIKE"

        const val ID_ROOT = "sq/root"
        const val ID_PLAYLISTS = "sq/playlists"
        const val ID_RECENT = "sq/recent"
        const val TRACK_PREFIX = "sq/t/"
        const val SEARCH_PREFIX = "sq/q/"

        const val TRACK_LIMIT = 100
        const val SEARCH_LIMIT = 30

        const val CONNECT_TRIES = 40
        const val CONNECT_POLL_MS = 250L

        internal fun encodeBrowseTrackId(parentId: String, trackUri: String): String =
            "$TRACK_PREFIX${URLEncoder.encode(parentId, "UTF-8")}/$trackUri"

        internal fun decodeBrowseTrackId(mediaId: String): Pair<String, String>? {
            if (!mediaId.startsWith(TRACK_PREFIX)) return null
            val body = mediaId.removePrefix(TRACK_PREFIX)
            val cut = body.indexOf('/')
            if (cut <= 0 || cut >= body.lastIndex) return null
            val parentId = runCatching { URLDecoder.decode(body.take(cut), "UTF-8") }.getOrNull() ?: return null
            return parentId to body.substring(cut + 1)
        }

        internal fun isPlayableContainerId(mediaId: String): Boolean = when {
            mediaId == ID_RECENT -> true
            mediaId.startsWith("spotify:") ->
                !mediaId.startsWith("spotify:track:") && !mediaId.startsWith("spotify:episode:")
            mediaId.startsWith("ytmusic:") ->
                !mediaId.startsWith("ytmusic:track:") && !mediaId.startsWith("ytmusic:video:")
            mediaId.startsWith("subsonic:") -> !mediaId.startsWith("subsonic:track:")
            mediaId.startsWith("local:") -> !mediaId.startsWith("local:track:")
            else -> false
        }

        internal fun playerFamilyOf(uri: String): String = when {
            uri.startsWith("local:") || uri.startsWith("subsonic:") -> "local"
            uri.startsWith("ytmusic:") -> "youtube"
            uri.startsWith("spotify:") -> "spotify"
            else -> ""
        }
    }
}
