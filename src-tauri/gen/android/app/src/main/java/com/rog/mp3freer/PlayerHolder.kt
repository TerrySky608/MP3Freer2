package com.rog.mp3freer

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs

@OptIn(UnstableApi::class)
object PlayerHolder {
  private const val MAX_AUDIO_CACHE_BYTES = 512L * 1024L * 1024L // 512 MB LRU
  private const val CACHE_DIR_NAME = "exo_audio_cache"
  private const val PROGRESS_INTERVAL_MS = 250L
  private const val DEFAULT_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

  private val mainHandler = Handler(Looper.getMainLooper())
  private val cacheIoExecutor = Executors.newSingleThreadExecutor()

  private var simpleCache: SimpleCache? = null
  private var exoPlayer: ExoPlayer? = null
  private var mediaSession: MediaSession? = null

  var activeSeq: Long = 0L
  var activeCacheKey: String? = null
  var nextSeq: Long = 0L
  var nextCacheKey: String? = null
  var repeatOne: Boolean = false

  private var lastReportedDurationSec: Double = -1.0
  private var lastMetaTitle: String = ""
  private var lastMetaArtist: String = ""
  private var lastMetaCover: String = ""

  @Volatile
  var actionDispatcher: ((String) -> Unit)? = null

  @Volatile
  var eventDispatcher: ((String) -> Unit)? = null

  private val progressRunnable = object : Runnable {
    override fun run() {
      val player = exoPlayer ?: return
      if (!player.isPlaying) return
      val seq = activeSeq
      if (seq > 0L) {
        val posSec = player.currentPosition.coerceAtLeast(0L) / 1000.0
        val durSec = extractDurationSec(player)
        if (durSec > 0.0 && abs(durSec - lastReportedDurationSec) > 0.05) {
          lastReportedDurationSec = durSec
        }
        emitEvent(
          JSONObject().apply {
            put("type", "timeupdate")
            put("seq", seq)
            put("currentTime", posSec)
            put("duration", durSec)
          }
        )
      }
      mainHandler.postDelayed(this, PROGRESS_INTERVAL_MS)
    }
  }

  private val playerListener = object : Player.Listener {
    override fun onPlaybackStateChanged(playbackState: Int) {
      val player = exoPlayer ?: return
      val seq = activeSeq
      if (seq <= 0L) return
      val posSec = player.currentPosition.coerceAtLeast(0L) / 1000.0
      val durSec = extractDurationSec(player)
      when (playbackState) {
        Player.STATE_READY -> {
          if (durSec > 0.0) {
            lastReportedDurationSec = durSec
          }
          emitEvent(
            JSONObject().apply {
              put("type", "ready")
              put("seq", seq)
              put("duration", durSec)
              put("currentTime", posSec)
            }
          )
        }
        Player.STATE_ENDED -> {
          stopProgressUpdates()
          emitEvent(
            JSONObject().apply {
              put("type", "ended")
              put("seq", seq)
            }
          )
        }
      }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
      val player = exoPlayer ?: return
      val seq = activeSeq
      if (isPlaying) {
        startProgressUpdates()
      } else {
        stopProgressUpdates()
      }
      if (seq <= 0L) return
      val posSec = player.currentPosition.coerceAtLeast(0L) / 1000.0
      val durSec = extractDurationSec(player)
      emitEvent(
        JSONObject().apply {
          put("type", if (isPlaying) "play" else "pause")
          put("seq", seq)
          put("currentTime", posSec)
          put("duration", durSec)
        }
      )
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
      val player = exoPlayer ?: return
      val seq = activeSeq
      if (seq <= 0L) return
      val durSec = extractDurationSec(player)
      if (durSec > 0.0 && abs(durSec - lastReportedDurationSec) > 0.05) {
        lastReportedDurationSec = durSec
        emitEvent(
          JSONObject().apply {
            put("type", "durationchange")
            put("seq", seq)
            put("duration", durSec)
          }
        )
      }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
      val player = exoPlayer ?: return
      if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) return
      val item = mediaItem ?: return
      if (!item.mediaId.startsWith("seq:")) return
      val newSeq = item.mediaId.removePrefix("seq:").toLongOrNull() ?: activeSeq
      if (newSeq != activeSeq) {
        activeSeq = newSeq
        activeCacheKey = nextCacheKey
        nextSeq = 0L
        nextCacheKey = null
        lastReportedDurationSec = -1.0
        lastMetaTitle = item.mediaMetadata.title?.toString() ?: ""
        lastMetaArtist = item.mediaMetadata.artist?.toString() ?: ""
        lastMetaCover = item.mediaMetadata.artworkUri?.toString() ?: ""

        val idx = player.currentMediaItemIndex
        if (idx > 0) {
          player.removeMediaItems(0, idx)
        }

        val posSec = player.currentPosition.coerceAtLeast(0L) / 1000.0
        val durSec = extractDurationSec(player)
        if (durSec > 0.0) {
          lastReportedDurationSec = durSec
        }
        emitEvent(
          JSONObject().apply {
            put("type", "trackchange")
            put("seq", activeSeq)
            put("currentTime", posSec)
            put("duration", durSec)
            put("ready", player.playbackState == Player.STATE_READY)
          }
        )
      }
    }

    override fun onPlayerError(error: PlaybackException) {
      stopProgressUpdates()
      val seq = activeSeq
      val badCacheKey = activeCacheKey
      if (!badCacheKey.isNullOrBlank()) {
        evictCacheKey(badCacheKey)
      }
      if (seq <= 0L) return
      emitEvent(
        JSONObject().apply {
          put("type", "error")
          put("seq", seq)
          put("code", error.errorCode)
          put("message", error.message ?: "Playback error")
        }
      )
    }
  }

  @Synchronized
  private fun getOrCreateCache(context: Context): SimpleCache {
    val existing = simpleCache
    if (existing != null) return existing
    val appContext = context.applicationContext
    val cacheDir = File(appContext.cacheDir, CACHE_DIR_NAME)
    if (!cacheDir.exists()) {
      cacheDir.mkdirs()
    }
    val evictor = LeastRecentlyUsedCacheEvictor(MAX_AUDIO_CACHE_BYTES)
    val dbProvider = StandaloneDatabaseProvider(appContext)
    return SimpleCache(cacheDir, evictor, dbProvider).also {
      simpleCache = it
    }
  }

  fun evictCacheKey(key: String?) {
    if (key.isNullOrBlank()) return
    cacheIoExecutor.execute {
      try {
        simpleCache?.removeResource(key)
      } catch (_: Throwable) {
        // ignore cache eviction errors
      }
    }
  }

  fun getOrCreatePlayer(context: Context): ExoPlayer {
    val existing = exoPlayer
    if (existing != null) return existing

    val appContext = context.applicationContext
    val httpFactory = DefaultHttpDataSource.Factory()
      .setAllowCrossProtocolRedirects(true)
      .setConnectTimeoutMs(12_000)
      .setReadTimeoutMs(15_000)
      .setUserAgent(DEFAULT_USER_AGENT)

    val dataSourceFactory = try {
      val cacheDataSourceFactory = CacheDataSource.Factory()
        .setCache(getOrCreateCache(appContext))
        .setUpstreamDataSourceFactory(httpFactory)
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
      DefaultDataSource.Factory(appContext, cacheDataSourceFactory)
    } catch (_: Throwable) {
      DefaultDataSource.Factory(appContext, httpFactory)
    }

    val mediaSourceFactory = DefaultMediaSourceFactory(appContext)
      .setDataSourceFactory(dataSourceFactory)

    val audioAttributes = AudioAttributes.Builder()
      .setUsage(C.USAGE_MEDIA)
      .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
      .build()

    return ExoPlayer.Builder(appContext)
      .setMediaSourceFactory(mediaSourceFactory)
      .setAudioAttributes(audioAttributes, true)
      .setHandleAudioBecomingNoisy(true)
      .setWakeMode(C.WAKE_MODE_NETWORK)
      .build()
      .also { player ->
        player.addListener(playerListener)
        exoPlayer = player
      }
  }

  fun getOrCreateSession(context: Context): MediaSession {
    val existing = mediaSession
    if (existing != null) return existing

    val appContext = context.applicationContext
    val rawPlayer = getOrCreatePlayer(appContext)

    val forwardingPlayer = object : ForwardingPlayer(rawPlayer) {
      override fun getAvailableCommands(): Player.Commands {
        return super.getAvailableCommands().buildUpon()
          .addAll(
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
          )
          .build()
      }

      override fun isCommandAvailable(command: Int): Boolean {
        return when (command) {
          Player.COMMAND_SEEK_TO_NEXT,
          Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
          Player.COMMAND_SEEK_TO_PREVIOUS,
          Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> true
          else -> super.isCommandAvailable(command)
        }
      }

      override fun seekToNext() {
        val dispatcher = actionDispatcher
        if (dispatcher != null) {
          dispatcher("next")
        } else if (mediaItemCount > 1) {
          super.seekToNextMediaItem()
        }
      }

      override fun seekToNextMediaItem() {
        val dispatcher = actionDispatcher
        if (dispatcher != null) {
          dispatcher("next")
        } else if (mediaItemCount > 1) {
          super.seekToNextMediaItem()
        }
      }

      override fun seekToPrevious() {
        val dispatcher = actionDispatcher
        if (dispatcher != null) {
          dispatcher("prev")
        } else {
          super.seekTo(0)
        }
      }

      override fun seekToPreviousMediaItem() {
        val dispatcher = actionDispatcher
        if (dispatcher != null) {
          dispatcher("prev")
        } else {
          super.seekTo(0)
        }
      }
    }

    val sessionActivity = PendingIntent.getActivity(
      appContext,
      0,
      Intent(appContext, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
      },
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    return MediaSession.Builder(appContext, forwardingPlayer)
      .setSessionActivity(sessionActivity)
      .build()
      .also { session ->
        mediaSession = session
      }
  }

  fun buildItem(
    seq: Long,
    urlOrPath: String,
    cacheKey: String?,
    title: String?,
    artist: String?,
    coverUrl: String?
  ): MediaItem {
    val uri = if (urlOrPath.startsWith("/")) {
      Uri.fromFile(File(urlOrPath))
    } else {
      Uri.parse(urlOrPath)
    }
    val isHttp = uri.scheme.equals("http", true) || uri.scheme.equals("https", true)
    val safeTitle = title?.takeIf { it.isNotBlank() } ?: "MP3Freer"
    val safeArtist = artist?.takeIf { it.isNotBlank() } ?: "自由听音乐"

    val metaBuilder = MediaMetadata.Builder()
      .setTitle(safeTitle)
      .setArtist(safeArtist)

    if (!coverUrl.isNullOrBlank() && isValidArtworkUri(coverUrl)) {
      metaBuilder.setArtworkUri(Uri.parse(coverUrl))
    }

    val itemBuilder = MediaItem.Builder()
      .setMediaId("seq:$seq")
      .setUri(uri)
      .setMediaMetadata(metaBuilder.build())

    if (isHttp && !cacheKey.isNullOrBlank()) {
      itemBuilder.setCustomCacheKey(cacheKey)
    }
    return itemBuilder.build()
  }

  fun resetMetadataTracking(title: String?, artist: String?, coverUrl: String?) {
    lastMetaTitle = title?.takeIf { it.isNotBlank() } ?: "MP3Freer"
    lastMetaArtist = artist?.takeIf { it.isNotBlank() } ?: "自由听音乐"
    lastMetaCover = coverUrl ?: ""
    lastReportedDurationSec = -1.0
  }

  fun updateCurrentMetadata(title: String, artist: String, coverUrl: String) {
    val player = exoPlayer ?: return
    if (player.mediaItemCount == 0) return
    val safeTitle = title.ifBlank { "MP3Freer" }
    val safeArtist = artist.ifBlank { "自由听音乐" }
    if (safeTitle == lastMetaTitle && safeArtist == lastMetaArtist && coverUrl == lastMetaCover) {
      return
    }
    lastMetaTitle = safeTitle
    lastMetaArtist = safeArtist
    lastMetaCover = coverUrl

    val current = player.getMediaItemAt(0)
    val metaBuilder = current.mediaMetadata.buildUpon()
      .setTitle(safeTitle)
      .setArtist(safeArtist)
    if (coverUrl.isNotBlank() && isValidArtworkUri(coverUrl)) {
      metaBuilder.setArtworkUri(Uri.parse(coverUrl))
    } else if (coverUrl.isBlank()) {
      metaBuilder.setArtworkUri(null)
    }
    val updated = current.buildUpon()
      .setMediaMetadata(metaBuilder.build())
      .build()
    player.replaceMediaItem(0, updated)
  }

  fun isActivelyPlaying(): Boolean {
    val player = exoPlayer ?: return false
    return player.playWhenReady && player.mediaItemCount > 0 && player.playbackState != Player.STATE_ENDED
  }

  fun getExistingPlayer(): ExoPlayer? = exoPlayer

  private fun isValidArtworkUri(url: String): Boolean {
    return url.startsWith("http://", true) ||
      url.startsWith("https://", true) ||
      url.startsWith("file://", true) ||
      url.startsWith("content://", true)
  }

  private fun extractDurationSec(player: ExoPlayer): Double {
    val durMs = player.duration
    return if (durMs != C.TIME_UNSET && durMs > 0L) durMs / 1000.0 else 0.0
  }

  private fun startProgressUpdates() {
    mainHandler.removeCallbacks(progressRunnable)
    mainHandler.postDelayed(progressRunnable, PROGRESS_INTERVAL_MS)
  }

  private fun stopProgressUpdates() {
    mainHandler.removeCallbacks(progressRunnable)
  }

  private fun emitEvent(json: JSONObject) {
    eventDispatcher?.invoke(json.toString())
  }

  @Synchronized
  fun release() {
    stopProgressUpdates()
    lastReportedDurationSec = -1.0
    lastMetaTitle = ""
    lastMetaArtist = ""
    lastMetaCover = ""
    activeSeq = 0L
    activeCacheKey = null
    nextSeq = 0L
    nextCacheKey = null
    try {
      mediaSession?.release()
    } catch (_: Throwable) {}
    mediaSession = null
    try {
      exoPlayer?.removeListener(playerListener)
      exoPlayer?.release()
    } catch (_: Throwable) {}
    exoPlayer = null
    try {
      simpleCache?.release()
    } catch (_: Throwable) {}
    simpleCache = null
  }
}
