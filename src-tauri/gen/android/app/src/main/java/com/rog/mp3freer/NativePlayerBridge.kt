package com.rog.mp3freer

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import androidx.media3.common.Player

class NativePlayerBridge(context: Context) {
  private val appContext = context.applicationContext
  private val mainHandler = Handler(Looper.getMainLooper())

  @JavascriptInterface
  fun prepare(
    seq: Double,
    url: String,
    cacheKey: String?,
    title: String?,
    artist: String?,
    coverUrl: String?
  ) {
    mainHandler.post {
      PlaybackService.ensureStarted(appContext)
      val player = PlayerHolder.getOrCreatePlayer(appContext)
      val seqLong = seq.toLong()
      PlayerHolder.activeSeq = seqLong
      PlayerHolder.activeCacheKey = cacheKey?.takeIf { it.isNotBlank() }
      PlayerHolder.nextSeq = 0L
      PlayerHolder.nextCacheKey = null
      PlayerHolder.resetMetadataTracking(title, artist, coverUrl)
      player.playWhenReady = false
      player.repeatMode = if (PlayerHolder.repeatOne) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
      player.setMediaItem(PlayerHolder.buildItem(seqLong, url, cacheKey, title, artist, coverUrl))
      player.prepare()
    }
  }

  @JavascriptInterface
  fun play(seq: Double) {
    mainHandler.post {
      PlaybackService.ensureStarted(appContext)
      val player = PlayerHolder.getOrCreatePlayer(appContext)
      if (seq.toLong() == PlayerHolder.activeSeq && player.mediaItemCount > 0) {
        if (player.playbackState == Player.STATE_IDLE) {
          player.prepare()
        }
        if (player.playbackState == Player.STATE_ENDED) {
          player.seekTo(0L)
        }
        player.playWhenReady = true
        player.play()
      }
    }
  }

  @JavascriptInterface
  fun pause() {
    mainHandler.post {
      val player = PlayerHolder.getExistingPlayer() ?: return@post
      player.playWhenReady = false
      player.pause()
    }
  }

  @JavascriptInterface
  fun stop(seq: Double) {
    mainHandler.post {
      PlayerHolder.activeSeq = seq.toLong()
      PlayerHolder.activeCacheKey = null
      PlayerHolder.nextSeq = 0L
      PlayerHolder.nextCacheKey = null
      val player = PlayerHolder.getExistingPlayer() ?: return@post
      player.playWhenReady = false
      player.stop()
      player.clearMediaItems()
    }
  }

  @JavascriptInterface
  fun seek(positionMs: Double) {
    mainHandler.post {
      val player = PlayerHolder.getExistingPlayer() ?: return@post
      if (player.mediaItemCount > 0) {
        player.seekTo(positionMs.toLong().coerceAtLeast(0L))
      }
    }
  }

  @JavascriptInterface
  fun setVolume(volume: Double) {
    mainHandler.post {
      val player = PlayerHolder.getOrCreatePlayer(appContext)
      player.volume = volume.toFloat().coerceIn(0f, 1f)
    }
  }

  @JavascriptInterface
  fun setNext(
    nextSeq: Double,
    url: String,
    cacheKey: String?,
    title: String?,
    artist: String?,
    coverUrl: String?
  ) {
    mainHandler.post {
      val player = PlayerHolder.getExistingPlayer() ?: return@post
      if (PlayerHolder.repeatOne || player.mediaItemCount == 0) return@post
      val nSeq = nextSeq.toLong()
      PlayerHolder.nextSeq = nSeq
      PlayerHolder.nextCacheKey = cacheKey?.takeIf { it.isNotBlank() }
      if (player.mediaItemCount > 1) {
        player.removeMediaItems(1, player.mediaItemCount)
      }
      player.addMediaItem(1, PlayerHolder.buildItem(nSeq, url, cacheKey, title, artist, coverUrl))
    }
  }

  @JavascriptInterface
  fun clearNext() {
    mainHandler.post {
      PlayerHolder.nextSeq = 0L
      PlayerHolder.nextCacheKey = null
      val player = PlayerHolder.getExistingPlayer() ?: return@post
      if (player.mediaItemCount > 1) {
        player.removeMediaItems(1, player.mediaItemCount)
      }
    }
  }

  @JavascriptInterface
  fun setRepeatOne(enabled: Boolean) {
    mainHandler.post {
      PlayerHolder.repeatOne = enabled
      val player = PlayerHolder.getOrCreatePlayer(appContext)
      player.repeatMode = if (enabled) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
      if (enabled && player.mediaItemCount > 1) {
        PlayerHolder.nextSeq = 0L
        PlayerHolder.nextCacheKey = null
        player.removeMediaItems(1, player.mediaItemCount)
      }
    }
  }

  @JavascriptInterface
  fun updateMetadata(title: String?, artist: String?, coverUrl: String?) {
    mainHandler.post {
      PlayerHolder.updateCurrentMetadata(
        title ?: "MP3Freer",
        artist ?: "自由听音乐",
        coverUrl ?: ""
      )
    }
  }

  @JavascriptInterface
  fun evictCache(cacheKey: String?) {
    PlayerHolder.evictCacheKey(cacheKey)
  }
}
