package com.rog.mp3freer

import android.content.Context
import android.content.Intent
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

class PlaybackService : MediaSessionService() {
  companion object {
    fun ensureStarted(context: Context) {
      try {
        val intent = Intent(context, PlaybackService::class.java)
        context.startService(intent)
      } catch (_: Throwable) {
        // On Android 12+ background start restrictions may reject non-foreground startService;
        // Media3 will bind/start the service automatically when playback commands arrive.
      }
    }
  }

  override fun onCreate() {
    super.onCreate()
    PlayerHolder.getOrCreateSession(this)
  }

  override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
    return PlayerHolder.getOrCreateSession(this)
  }

  override fun onTaskRemoved(rootIntent: Intent?) {
    if (!PlayerHolder.isActivelyPlaying()) {
      stopSelf()
    }
  }
}
