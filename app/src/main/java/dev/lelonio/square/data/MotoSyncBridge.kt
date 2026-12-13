package dev.lelonio.square.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import dev.lelonio.square.backend.MusicBackend
import dev.lelonio.square.backend.lyrics.LyricsLibrary
import dev.lelonio.square.ui.player.PlaybackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

@Immutable
data class MotoRemoteState(
    val mediaId: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val positionMs: Long,
    val receivedElapsedMs: Long,
    val isPlaying: Boolean,
    val speed: Float,
    val deviceName: String,
    val artworkFileUri: String?,
    val lyricsState: String,
    val lyrics: Lyrics?,
) {
    fun toPlaybackState(sourceLabel: String): PlaybackState = PlaybackState(
        hasItem = mediaId.isNotBlank() && title.isNotBlank(),
        mediaId = mediaId,
        title = title,
        artist = artist,
        album = album,
        artworkUrl = artworkFileUri,
        isPlaying = isPlaying,
        wantsPlay = isPlaying,
        durationMs = durationMs,
        hasNext = true,
        hasPrevious = true,
        speed = speed.coerceIn(0.25f, 3f),
        source = sourceLabel,
    )
}

/**
 * 2-way Bluetooth bridge (via MotoCompanion <-> MotoLauncher) synchronizing
 * active track metadata, offline artwork thumbnails, synced lyrics, and
 * transport controls between the primary phone's Square and Note 4's Square.
 */
object MotoSyncBridge {
    private const val TAG = "MotoSyncBridge"

    const val COMPANION_PKG = "com.motoos.companion"
    const val LAUNCHER_PKG = "com.motoos.launcher"

    const val ACTION_SYNC_OUT = "com.motoos.SYNC_SQUARE_STATE"
    const val ACTION_SYNC_IN = "dev.lelonio.square.MOTO_SYNC"
    const val ACTION_CMD_FROM_COMPANION = "dev.lelonio.square.MOTO_CMD"
    const val ACTION_PULL_TO_LAUNCHER = "com.motoos.SQUARE_PULL"
    const val ACTION_CMD_TO_LAUNCHER = "com.motoos.SQUARE_CMD"

    private const val MAX_ART_BYTES = 24 * 1024
    private const val MAX_LYRICS_RAW_BYTES = 512 * 1024
    private const val POS_HEARTBEAT_MS = 6_000L

    private val jsonCodec = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    // --------------------------------------------------------- Receiver (Note 4)

    private val _remoteState = MutableStateFlow<MotoRemoteState?>(null)
    val remoteState: StateFlow<MotoRemoteState?> = _remoteState.asStateFlow()

    @Volatile private var receiverAppCtx: Context? = null
    @Volatile private var receiverRegistered = false
    private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val decodeMutex = Mutex()
    private var lastDecodedMediaId: String = ""
    private var lastDecodedLyricsHash: Int = 0
    private var lastDecodedLyrics: Lyrics? = null

    private val syncInReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_SYNC_IN) return
            val raw = intent.getStringExtra("payload") ?: return
            val recvElapsed = SystemClock.elapsedRealtime()
            receiverScope.launch {
                handleIncomingPayload(raw, recvElapsed)
            }
        }
    }

    fun startReceiver(context: Context) {
        val appCtx = context.applicationContext
        receiverAppCtx = appCtx
        if (receiverRegistered) return
        synchronized(this) {
            if (receiverRegistered) return
            val filter = IntentFilter(ACTION_SYNC_IN)
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(syncInReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appCtx.registerReceiver(syncInReceiver, filter)
            }
            receiverRegistered = true
        }
        requestPull(appCtx)
    }

    fun requestPull(context: Context) {
        val appCtx = context.applicationContext
        if (!isPackageInstalled(appCtx, LAUNCHER_PKG)) return
        runCatching {
            appCtx.sendBroadcast(Intent(ACTION_PULL_TO_LAUNCHER).setPackage(LAUNCHER_PKG))
        }.onFailure { t -> Log.w(TAG, "requestPull failed: ${t.message}") }
    }

    fun sendCommand(context: Context, action: String, positionMs: Long = -1L) {
        val appCtx = context.applicationContext
        // Optimistic update on Note 4 so buttons and synced lyrics feel immediate.
        val cur = _remoteState.value
        if (cur != null) {
            val now = SystemClock.elapsedRealtime()
            val estPos = estimatedPos(cur, now)
            _remoteState.value = when (action) {
                "play" -> cur.copy(isPlaying = true, positionMs = estPos, receivedElapsedMs = now)
                "pause" -> cur.copy(isPlaying = false, positionMs = estPos, receivedElapsedMs = now)
                "toggle" -> cur.copy(isPlaying = !cur.isPlaying, positionMs = estPos, receivedElapsedMs = now)
                "seek" -> if (positionMs >= 0L) {
                    val clamped = if (cur.durationMs > 0L) positionMs.coerceIn(0L, cur.durationMs) else positionMs
                    cur.copy(positionMs = clamped, receivedElapsedMs = now)
                } else cur
                else -> cur
            }
        }

        if (!isPackageInstalled(appCtx, LAUNCHER_PKG)) return
        val intent = Intent(ACTION_CMD_TO_LAUNCHER).apply {
            setPackage(LAUNCHER_PKG)
            putExtra("action", action)
            if (positionMs >= 0L) {
                putExtra("positionMs", positionMs)
            }
        }
        runCatching { appCtx.sendBroadcast(intent) }
            .onFailure { t -> Log.w(TAG, "sendCommand($action) failed: ${t.message}") }
    }

    private suspend fun handleIncomingPayload(raw: String, recvElapsedMs: Long) {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val cmd = obj.optString("cmd", "")
        decodeMutex.withLock {
            when (cmd) {
                "square_pos" -> {
                    val cur = _remoteState.value ?: return@withLock
                    val mediaId = obj.optString("mediaId", "")
                    if (mediaId.isNotEmpty() && cur.mediaId != mediaId) return@withLock
                    val pos = obj.optLong("positionMs", cur.positionMs).coerceAtLeast(0L)
                    val isPlaying = obj.optBoolean("isPlaying", cur.isPlaying)
                    val speed = obj.optDouble("speed", cur.speed.toDouble()).toFloat().coerceIn(0.25f, 3f)
                    val dur = obj.optLong("durationMs", cur.durationMs).coerceAtLeast(0L)
                    _remoteState.value = cur.copy(
                        positionMs = pos,
                        receivedElapsedMs = recvElapsedMs,
                        isPlaying = isPlaying,
                        speed = speed,
                        durationMs = if (dur > 0L) dur else cur.durationMs,
                    )
                }
                "square_sync" -> {
                    if (!obj.optBoolean("active", false)) {
                        _remoteState.value = null
                        Log.i(TAG, "rx square_sync active=false")
                        return@withLock
                    }
                    val mediaId = obj.optString("mediaId", "").trim()
                    val title = obj.optString("title", "").trim()
                    if (mediaId.isEmpty() || title.isEmpty()) return@withLock

                    val prev = _remoteState.value
                    val sameTrack = prev != null && prev.mediaId == mediaId

                    val inLyricsState = obj.optString("lyricsState", "loading")
                    val lyricsGz = obj.optString("lyricsGz", "")
                    val resolvedLyricsState: String
                    val resolvedLyrics: Lyrics?
                    when {
                        inLyricsState == "loaded" && lyricsGz.isNotEmpty() -> {
                            val gzHash = lyricsGz.hashCode()
                            val decoded = if (lastDecodedMediaId == mediaId && lastDecodedLyricsHash == gzHash) {
                                lastDecodedLyrics
                            } else {
                                decodeLyricsGz(lyricsGz)?.also {
                                    lastDecodedMediaId = mediaId
                                    lastDecodedLyricsHash = gzHash
                                    lastDecodedLyrics = it
                                }
                            }
                            if (decoded != null) {
                                resolvedLyricsState = "loaded"
                                resolvedLyrics = decoded
                            } else {
                                resolvedLyricsState = "none"
                                resolvedLyrics = null
                            }
                        }
                        inLyricsState == "unchanged" && sameTrack -> {
                            resolvedLyricsState = prev!!.lyricsState
                            resolvedLyrics = prev.lyrics
                        }
                        inLyricsState == "loading" -> {
                            resolvedLyricsState = "loading"
                            resolvedLyrics = null
                        }
                        else -> {
                            resolvedLyricsState = "none"
                            resolvedLyrics = null
                        }
                    }

                    val artB64 = obj.optString("artB64", "")
                    val artUnchanged = obj.optBoolean("artUnchanged", false)
                    val artUri = when {
                        artB64.isNotEmpty() -> saveArtB64ToCache(mediaId, artB64)
                        artUnchanged && sameTrack -> prev!!.artworkFileUri
                        sameTrack && prev!!.artworkFileUri != null && obj.isNull("artB64") && artUnchanged -> prev.artworkFileUri
                        else -> null
                    }

                    _remoteState.value = MotoRemoteState(
                        mediaId = mediaId,
                        title = title,
                        artist = obj.optString("artist", ""),
                        album = obj.optString("album", ""),
                        durationMs = obj.optLong("durationMs", 0L).coerceAtLeast(0L),
                        positionMs = obj.optLong("positionMs", 0L).coerceAtLeast(0L),
                        receivedElapsedMs = recvElapsedMs,
                        isPlaying = obj.optBoolean("isPlaying", false),
                        speed = obj.optDouble("speed", 1.0).toFloat().coerceIn(0.25f, 3f),
                        deviceName = obj.optString("deviceName", "Điện thoại"),
                        artworkFileUri = artUri,
                        lyricsState = resolvedLyricsState,
                        lyrics = resolvedLyrics,
                    )
                    Log.i(
                        TAG,
                        "rx square_sync mediaId=$mediaId inState=$inLyricsState gzLen=${lyricsGz.length} -> state=$resolvedLyricsState lines=${resolvedLyrics?.lines?.size ?: -1} art=${artUri != null}",
                    )
                }
            }
        }
    }

    private fun saveArtB64ToCache(mediaId: String, artB64: String): String? {
        val ctx = receiverAppCtx ?: return null
        return runCatching {
            val bytes = Base64.decode(artB64, Base64.DEFAULT)
            if (bytes.isEmpty()) return null
            val targetName = "moto_sync_art_${mediaId.hashCode()}.jpg"
            ctx.cacheDir.listFiles { _, name ->
                name.startsWith("moto_sync_art_") && name.endsWith(".jpg") && name != targetName
            }?.forEach { runCatching { it.delete() } }
            val file = File(ctx.cacheDir, targetName)
            file.writeBytes(bytes)
            Uri.fromFile(file).toString()
        }.getOrNull()
    }

    private fun estimatedPos(state: MotoRemoteState, nowElapsedMs: Long): Long {
        if (!state.isPlaying) return state.positionMs
        val dt = (nowElapsedMs - state.receivedElapsedMs).coerceAtLeast(0L)
        val raw = state.positionMs + (dt * state.speed).toLong()
        return if (state.durationMs > 0L) raw.coerceIn(0L, state.durationMs) else raw
    }

    // --------------------------------------------------------- Sender (Main Phone)

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var senderAppCtx: Context? = null
    @Volatile private var senderScope: CoroutineScope? = null
    @Volatile private var playerGetter: (() -> Player)? = null
    @Volatile private var backendGetter: (() -> MusicBackend)? = null
    @Volatile private var watchedPlayer: Player? = null
    @Volatile private var cmdReceiverRegistered = false

    private var watchJob: Job? = null
    private var fetchJob: Job? = null
    private var upgradesJob: Job? = null
    private var heartbeatJob: Job? = null

    @Volatile private var currentMediaId: String? = null
    @Volatile private var currentTitle: String = ""
    @Volatile private var currentArtist: String = ""
    @Volatile private var currentAlbum: String = ""
    @Volatile private var currentArtUrl: String? = null
    @Volatile private var currentDurationMs: Long = 0L

    @Volatile private var cachedArtMediaId: String = ""
    @Volatile private var cachedArtB64: String = ""
    @Volatile private var cachedLyricsMediaId: String = ""
    @Volatile private var cachedLyricsState: String = "none"
    @Volatile private var cachedLyricsGz: String = ""

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            onTrackMaybeChanged(force = true)
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            onTrackMaybeChanged(force = false)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            emitPositionUpdate()
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK ||
                reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
            ) {
                emitPositionUpdate()
            }
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            emitPositionUpdate()
        }
    }

    private val cmdFromCompanionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_CMD_FROM_COMPANION) return
            val action = intent.getStringExtra("action").orEmpty()
            val pos = intent.getLongExtra("positionMs", -1L)
            if (action.isBlank()) return
            mainHandler.post { executePlayerCommand(action, pos) }
        }
    }

    fun attachPlaybackService(
        context: Context,
        scope: CoroutineScope,
        playerProvider: () -> Player,
        backendProvider: () -> MusicBackend,
    ) {
        val appCtx = context.applicationContext
        senderAppCtx = appCtx
        senderScope = scope
        playerGetter = playerProvider
        backendGetter = backendProvider

        if (!cmdReceiverRegistered) {
            val filter = IntentFilter(ACTION_CMD_FROM_COMPANION)
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(cmdFromCompanionReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appCtx.registerReceiver(cmdFromCompanionReceiver, filter)
            }
            cmdReceiverRegistered = true
        }

        watchJob?.cancel()
        watchJob = scope.launch(Dispatchers.Main) {
            while (isActive) {
                val p = playerProvider()
                if (watchedPlayer !== p) {
                    watchedPlayer?.removeListener(playerListener)
                    watchedPlayer = p
                    p.addListener(playerListener)
                    onTrackMaybeChanged(force = true)
                }
                delay(1_000L)
            }
        }

        upgradesJob?.cancel()
        upgradesJob = scope.launch(Dispatchers.IO) {
            LyricsLibrary.upgrades.collect { (uri, better) ->
                val ctx = senderAppCtx ?: return@collect
                if (uri != currentMediaId || !isPackageInstalled(ctx, COMPANION_PKG)) return@collect
                val gz = encodeLyricsGz(better) ?: return@collect
                cachedLyricsMediaId = uri
                cachedLyricsState = "loaded"
                cachedLyricsGz = gz
                mainHandler.post {
                    if (currentMediaId == uri) {
                        sendCurrentSyncSnapshot(includeCachedLyrics = true, includeCachedArt = false)
                    }
                }
            }
        }

        heartbeatJob?.cancel()
        heartbeatJob = scope.launch(Dispatchers.Main) {
            while (isActive) {
                delay(POS_HEARTBEAT_MS)
                val ctx = senderAppCtx ?: continue
                val p = watchedPlayer ?: continue
                if (p.isPlaying && currentMediaId != null && isPackageInstalled(ctx, COMPANION_PKG)) {
                    emitPositionUpdate()
                }
            }
        }
    }

    fun detachPlaybackService(context: Context) {
        watchJob?.cancel()
        watchJob = null
        fetchJob?.cancel()
        fetchJob = null
        upgradesJob?.cancel()
        upgradesJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        mainHandler.post {
            watchedPlayer?.removeListener(playerListener)
            watchedPlayer = null
        }
        if (cmdReceiverRegistered) {
            runCatching { context.applicationContext.unregisterReceiver(cmdFromCompanionReceiver) }
            cmdReceiverRegistered = false
        }
        senderAppCtx?.let { ctx ->
            if (isPackageInstalled(ctx, COMPANION_PKG)) {
                sendOutJson(JSONObject().put("cmd", "square_sync").put("active", false))
            }
        }
        senderAppCtx = null
        senderScope = null
        playerGetter = null
        backendGetter = null
    }

    fun notifyManualLyrics(context: Context, uri: String?, lyrics: Lyrics) {
        val ctx = senderAppCtx ?: context.applicationContext
        if (uri.isNullOrBlank() || uri != currentMediaId || !isPackageInstalled(ctx, COMPANION_PKG)) return
        val scope = senderScope ?: return
        scope.launch(Dispatchers.IO) {
            val gz = encodeLyricsGz(lyrics) ?: return@launch
            cachedLyricsMediaId = uri
            cachedLyricsState = "loaded"
            cachedLyricsGz = gz
            mainHandler.post {
                if (currentMediaId == uri) {
                    sendCurrentSyncSnapshot(includeCachedLyrics = true, includeCachedArt = false)
                }
            }
        }
    }

    private fun executePlayerCommand(action: String, positionMs: Long) {
        val p = playerGetter?.invoke() ?: return
        when (action.lowercase()) {
            "play" -> p.play()
            "pause" -> p.pause()
            "toggle" -> if (p.isPlaying) p.pause() else p.play()
            "next" -> p.seekToNextMediaItem()
            "prev", "previous" -> p.seekToPrevious()
            "seek" -> if (positionMs >= 0L) p.seekTo(positionMs)
            "pull" -> {
                if (p.currentMediaItem == null || currentMediaId.isNullOrBlank()) {
                    onTrackMaybeChanged(force = true)
                }
                if (currentMediaId != null) {
                    val haveLyrics = cachedLyricsMediaId == currentMediaId
                    val haveArt = cachedArtMediaId == currentMediaId && cachedArtB64.isNotEmpty()
                    sendCurrentSyncSnapshot(
                        includeCachedLyrics = haveLyrics,
                        includeCachedArt = haveArt,
                    )
                } else {
                    sendOutJson(JSONObject().put("cmd", "square_sync").put("active", false))
                }
            }
        }
    }

    private fun onTrackMaybeChanged(force: Boolean) {
        val ctx = senderAppCtx ?: return
        val p = watchedPlayer ?: playerGetter?.invoke() ?: return
        val item = p.currentMediaItem
        val meta = item?.mediaMetadata
        val mediaId = item?.mediaId?.takeIf { it.isNotBlank() }
        val title = meta?.title?.toString().orEmpty().trim()
        val artist = meta?.artist?.toString().orEmpty().trim()
        val album = meta?.albumTitle?.toString().orEmpty().trim()
        val artUri = meta?.artworkUri?.toString()
        val durationMs = (meta?.durationMs ?: p.duration).coerceAtLeast(0L)

        if (mediaId == null || title.isBlank()) {
            if (currentMediaId != null || force) {
                fetchJob?.cancel()
                currentMediaId = null
                currentTitle = ""
                currentArtist = ""
                currentAlbum = ""
                currentArtUrl = null
                currentDurationMs = 0L
                if (isPackageInstalled(ctx, COMPANION_PKG)) {
                    sendOutJson(JSONObject().put("cmd", "square_sync").put("active", false))
                }
            }
            return
        }

        val trackChanged = mediaId != currentMediaId || title != currentTitle || artist != currentArtist
        val artChanged = artUri != currentArtUrl
        if (!force && !trackChanged && !artChanged) {
            if (durationMs != currentDurationMs && durationMs > 0L) {
                currentDurationMs = durationMs
                emitPositionUpdate()
            }
            return
        }

        currentMediaId = mediaId
        currentTitle = title
        currentArtist = artist
        currentAlbum = album
        currentArtUrl = artUri
        currentDurationMs = durationMs

        if (!isPackageInstalled(ctx, COMPANION_PKG)) return

        if (trackChanged) {
            cachedLyricsMediaId = ""
            cachedLyricsState = "loading"
            cachedLyricsGz = ""
            cachedArtMediaId = ""
            cachedArtB64 = ""
            // Emit track change immediately while lyrics & artwork resolve in background.
            sendCurrentSyncSnapshot(includeCachedLyrics = false, includeCachedArt = false, immediateLoading = true)
        }

        val scope = senderScope ?: return
        fetchJob?.cancel()
        fetchJob = scope.launch(Dispatchers.IO) {
            val needLyrics = cachedLyricsMediaId != mediaId || cachedLyricsState == "loading"
            val needArt = cachedArtMediaId != mediaId && !artUri.isNullOrBlank()

            if (needArt && artUri != null) {
                val b64 = loadEncodedArt(ctx, artUri)
                if (currentMediaId == mediaId && b64.isNotEmpty()) {
                    cachedArtMediaId = mediaId
                    cachedArtB64 = b64
                }
            }

            if (needLyrics) {
                val backend = backendGetter?.invoke()
                val fetched = runCatching {
                    backend?.lyrics(
                        uri = mediaId,
                        title = title,
                        artist = artist,
                        durationMs = durationMs,
                    )
                }.getOrNull()
                if (currentMediaId == mediaId) {
                    val gz = fetched?.let { encodeLyricsGz(it) }
                    cachedLyricsMediaId = mediaId
                    if (!gz.isNullOrEmpty()) {
                        cachedLyricsState = "loaded"
                        cachedLyricsGz = gz
                    } else {
                        cachedLyricsState = "none"
                        cachedLyricsGz = ""
                    }
                }
            }

            mainHandler.post {
                if (currentMediaId == mediaId) {
                    sendCurrentSyncSnapshot(
                        includeCachedLyrics = cachedLyricsMediaId == mediaId,
                        includeCachedArt = cachedArtMediaId == mediaId && cachedArtB64.isNotEmpty(),
                    )
                }
            }
        }
    }

    private fun sendCurrentSyncSnapshot(
        includeCachedLyrics: Boolean,
        includeCachedArt: Boolean,
        immediateLoading: Boolean = false,
    ) {
        val ctx = senderAppCtx ?: return
        if (!isPackageInstalled(ctx, COMPANION_PKG)) return
        val p = watchedPlayer ?: playerGetter?.invoke() ?: return
        val mediaId = currentMediaId ?: return
        val title = currentTitle.takeIf { it.isNotBlank() } ?: return

        val json = JSONObject()
            .put("cmd", "square_sync")
            .put("active", true)
            .put("mediaId", mediaId)
            .put("title", title)
            .put("artist", currentArtist)
            .put("album", currentAlbum)
            .put("durationMs", currentDurationMs.coerceAtLeast(p.duration.coerceAtLeast(0L)))
            .put("positionMs", p.currentPosition.coerceAtLeast(0L))
            .put("isPlaying", p.isPlaying)
            .put("speed", p.playbackParameters.speed.coerceIn(0.25f, 3f).toDouble())
            .put("deviceName", "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}")

        when {
            immediateLoading -> {
                json.put("lyricsState", "loading")
            }
            includeCachedLyrics && cachedLyricsMediaId == mediaId -> {
                json.put("lyricsState", cachedLyricsState)
                if (cachedLyricsState == "loaded" && cachedLyricsGz.isNotEmpty()) {
                    json.put("lyricsGz", cachedLyricsGz)
                }
            }
            else -> {
                json.put("lyricsState", "unchanged")
            }
        }

        if (includeCachedArt && cachedArtMediaId == mediaId && cachedArtB64.isNotEmpty()) {
            json.put("artUnchanged", false)
            json.put("artB64", cachedArtB64)
        } else {
            json.put("artUnchanged", !immediateLoading)
        }

        sendOutJson(json)
    }

    private fun emitPositionUpdate() {
        val ctx = senderAppCtx ?: return
        if (!isPackageInstalled(ctx, COMPANION_PKG)) return
        val p = watchedPlayer ?: playerGetter?.invoke() ?: return
        val mediaId = currentMediaId ?: return
        val dur = currentDurationMs.coerceAtLeast(p.duration.coerceAtLeast(0L))
        val json = JSONObject()
            .put("cmd", "square_pos")
            .put("mediaId", mediaId)
            .put("positionMs", p.currentPosition.coerceAtLeast(0L))
            .put("isPlaying", p.isPlaying)
            .put("speed", p.playbackParameters.speed.coerceIn(0.25f, 3f).toDouble())
            .put("durationMs", dur)
        sendOutJson(json)
    }

    private fun sendOutJson(json: JSONObject) {
        val ctx = senderAppCtx ?: return
        val intent = Intent(ACTION_SYNC_OUT).apply {
            setPackage(COMPANION_PKG)
            putExtra("payload", json.toString())
        }
        runCatching { ctx.sendBroadcast(intent) }
            .onFailure { t -> Log.w(TAG, "sendOutJson failed: ${t.message}") }
    }

    private suspend fun loadEncodedArt(context: Context, uriString: String): String {
        return runCatching {
            val req = ImageRequest.Builder(context)
                .data(uriString)
                .size(160)
                .allowHardware(false)
                .build()
            val bmp = (context.imageLoader.execute(req) as? SuccessResult)
                ?.drawable
                ?.let { (it as? BitmapDrawable)?.bitmap }
                ?: return ""
            encodeBitmapJpeg(bmp)
        }.getOrDefault("")
    }

    private fun encodeBitmapJpeg(bmp: Bitmap): String {
        var bytes = compressScaledJpeg(bmp, 160, 78)
        if (bytes.size > MAX_ART_BYTES) {
            bytes = compressScaledJpeg(bmp, 120, 65)
        }
        return if (bytes.isNotEmpty() && bytes.size <= MAX_ART_BYTES) {
            Base64.encodeToString(bytes, Base64.NO_WRAP)
        } else {
            ""
        }
    }

    private fun compressScaledJpeg(bmp: Bitmap, maxDim: Int, quality: Int): ByteArray {
        val w = bmp.width.coerceAtLeast(1)
        val h = bmp.height.coerceAtLeast(1)
        val scaled = if (w <= maxDim && h <= maxDim) {
            bmp
        } else {
            val scale = maxDim.toFloat() / maxOf(w, h).toFloat()
            Bitmap.createScaledBitmap(
                bmp,
                (w * scale).toInt().coerceAtLeast(1),
                (h * scale).toInt().coerceAtLeast(1),
                true,
            )
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (scaled !== bmp) scaled.recycle()
        return out.toByteArray()
    }

    // --------------------------------------------------------- Shared Helpers

    private fun encodeLyricsGz(lyrics: Lyrics): String? {
        return runCatching {
            val json = jsonCodec.encodeToString(Lyrics.serializer(), lyrics)
            val baos = ByteArrayOutputStream()
            GZIPOutputStream(baos).use { gz ->
                gz.write(json.toByteArray(Charsets.UTF_8))
            }
            Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        }.getOrNull()
    }

    private fun decodeLyricsGz(b64: String): Lyrics? {
        return runCatching {
            val compressed = Base64.decode(b64, Base64.DEFAULT)
            val out = ByteArrayOutputStream()
            GZIPInputStream(ByteArrayInputStream(compressed)).use { gz ->
                val buf = ByteArray(4096)
                var total = 0
                while (true) {
                    val n = gz.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_LYRICS_RAW_BYTES) return null
                    out.write(buf, 0, n)
                }
            }
            val json = out.toString(Charsets.UTF_8.name())
            jsonCodec.decodeFromString(Lyrics.serializer(), json)
        }.onFailure { t ->
            Log.w(TAG, "decodeLyricsGz failed: ${t.javaClass.simpleName}: ${t.message}", t)
        }.getOrNull()
    }

    private fun isPackageInstalled(context: Context, packageName: String): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                context.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(packageName, 0)
            }
            true
        }.getOrDefault(false)
    }
}
