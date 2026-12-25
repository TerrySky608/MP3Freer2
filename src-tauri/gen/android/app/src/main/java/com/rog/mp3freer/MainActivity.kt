package com.rog.mp3freer

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import java.io.File

class MainActivity : TauriActivity() {
  private var webView: WebView? = null
  private val mainHandler = Handler(Looper.getMainLooper())

  override fun onWebViewCreate(wv: WebView) {
    super.onWebViewCreate(wv)
    configureWebView(wv)
  }

  private fun configureWebView(wv: WebView) {
    webView = wv
    wv.setBackgroundColor(0xFF0F0A1A.toInt())
    wv.setLayerType(View.LAYER_TYPE_HARDWARE, null)
    try {
      wv.settings.mediaPlaybackRequiresUserGesture = false
      wv.settings.domStorageEnabled = true
      wv.settings.databaseEnabled = true
      wv.settings.javaScriptEnabled = true
      wv.settings.setNeedInitialFocus(false)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, false)
      }
      wv.addJavascriptInterface(AndroidMediaBridge(), "AndroidMediaBridge")
      wv.addJavascriptInterface(NativePlayerBridge(applicationContext), "AndroidNativePlayer")
    } catch (_: Throwable) {
      // ignore
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    try {
      WebView.setWebContentsDebuggingEnabled(true)
    } catch (_: Throwable) {
      // ignore
    }

    PlayerHolder.getOrCreateSession(this)
    PlaybackService.ensureStarted(this)

    PlayerHolder.actionDispatcher = { action ->
      mainHandler.post {
        try {
          webView?.resumeTimers()
          webView?.evaluateJavascript(
            "window.dispatchEvent(new CustomEvent('nativeMediaAction', { detail: '$action' }));",
            null
          )
        } catch (_: Throwable) {
          // ignore
        }
      }
    }

    PlayerHolder.eventDispatcher = { json ->
      mainHandler.post {
        try {
          val isCritical = json.contains("\"ended\"") ||
            json.contains("\"error\"") ||
            json.contains("\"trackchange\"")
          if (isCritical) {
            webView?.resumeTimers()
          }
          webView?.evaluateJavascript(
            "window.__onNativePlayerEvent && window.__onNativePlayerEvent($json);",
            null
          )
        } catch (_: Throwable) {
          // ignore
        }
      }
    }

    // 兜底：若 onWebViewCreate 未被触发，延迟查找 DecorView
    mainHandler.postDelayed({
      val wv = findWebView(window.decorView)
      if (wv != null && webView == null) {
        configureWebView(wv)
      }
    }, 200)
  }

  override fun onPause() {
    super.onPause()
    // 保持 JS 定时器轻量运行，确保后台切歌与预载网络请求不被挂起
    try {
      webView?.resumeTimers()
    } catch (_: Throwable) {}
  }

  override fun onStop() {
    super.onStop()
    try {
      webView?.resumeTimers()
    } catch (_: Throwable) {}
  }

  override fun onResume() {
    super.onResume()
    try {
      webView?.resumeTimers()
    } catch (_: Throwable) {}
  }

  override fun onDestroy() {
    PlayerHolder.actionDispatcher = null
    PlayerHolder.eventDispatcher = null
    super.onDestroy()
  }

  inner class AndroidMediaBridge {
    @JavascriptInterface
    fun updateMedia(
      title: String?,
      artist: String?,
      coverUrl: String?,
      isPlaying: Boolean,
      durationSec: Double,
      currentSec: Double
    ) {
      val sTitle = title ?: "MP3Freer"
      val sArtist = artist ?: "自由听音乐"
      val sCover = coverUrl ?: ""
      mainHandler.post {
        PlayerHolder.updateCurrentMetadata(sTitle, sArtist, sCover)
      }
    }

    @JavascriptInterface
    fun clearMedia() {
      mainHandler.post {
        val player = PlayerHolder.getExistingPlayer() ?: return@post
        PlayerHolder.activeCacheKey = null
        PlayerHolder.nextSeq = 0L
        PlayerHolder.nextCacheKey = null
        player.playWhenReady = false
        player.stop()
        player.clearMediaItems()
      }
    }

    @JavascriptInterface
    fun getDeviceId(): String {
      return try {
        Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: ""
      } catch (_: Throwable) {
        ""
      }
    }

    @JavascriptInterface
    fun getDefaultDownloadDir(): String {
      return try {
        val extMusic = getExternalFilesDir(Environment.DIRECTORY_MUSIC)
        if (extMusic != null) {
          val dir = File(extMusic, "MP3Terry")
          if (!dir.exists()) dir.mkdirs()
          if (dir.exists() && dir.canWrite()) {
            return dir.absolutePath
          }
        }
        val internalDir = File(filesDir, "MP3Terry_Downloads")
        if (!internalDir.exists()) internalDir.mkdirs()
        internalDir.absolutePath
      } catch (_: Throwable) {
        ""
      }
    }

    @JavascriptInterface
    fun exitApp() {
      mainHandler.post {
        PlayerHolder.release()
        try {
          stopService(Intent(this@MainActivity, PlaybackService::class.java))
        } catch (_: Throwable) {}
        finishAffinity()
      }
    }
  }

  // 手机系统返回键 / 边缘手势返回拦截
  override fun onBackPressed() {
    val wv = webView
    if (wv != null) {
      wv.evaluateJavascript(
        "(function() { return window.__handleAppBack ? window.__handleAppBack() : false; })();"
      ) { result ->
        val handled = result?.toBoolean() ?: false
        if (!handled) {
          // 前端无可返回内容：将应用退到后台保持音乐播放，不销毁 Activity
          moveTaskToBack(true)
        }
      }
    } else {
      moveTaskToBack(true)
    }
  }

  private fun findWebView(view: View): WebView? {
    if (view is WebView) return view
    if (view is ViewGroup) {
      for (i in 0 until view.childCount) {
        val found = findWebView(view.getChildAt(i))
        if (found != null) return found
      }
    }
    return null
  }
}
