package com.phonecaster.app

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.phonecaster.app.cast.MirrorSession
import com.phonecaster.app.cast.VideoFormat
import com.phonecaster.app.stage.AudioCapture
import com.phonecaster.app.stage.PageInput
import com.phonecaster.app.stage.PhotoContent
import com.phonecaster.app.stage.ScreenContent
import com.phonecaster.app.stage.StreamPreview
import com.phonecaster.app.stage.TypingResult
import com.phonecaster.app.stage.VirtualScreen
import com.phonecaster.app.stage.WebContent
import java.net.URI
import kotlin.concurrent.thread

sealed interface CastSource {
  data class Page(val url: String) : CastSource

  data class Photos(val uris: List<Uri>) : CastSource
}

sealed interface CastState {
  data object Idle : CastState

  data object Connecting : CastState

  /**
   * [photo] is the 1-based position and the number of photos, or null for a web page. [input] is the
   * page's text field the user is typing into.
   */
  data class Casting(
    val framesSent: Long = 0,
    val framesAcknowledged: Long = 0,
    val hasSound: Boolean = false,
    val photo: Pair<Int, Int>? = null,
    val notice: String? = null,
    val input: PageInput? = null,
  ) : CastState

  data class Failed(val reason: String) : CastState
}

/** Runs one cast at a time: virtual screen, sound, preview and connection. Main thread only. */
class CastController(private val context: Context) {
  var state by mutableStateOf<CastState>(CastState.Idle)
    private set

  private class Request(val source: CastSource, val host: String)

  private val mainThread = Handler(Looper.getMainLooper())
  private val audioManager = context.getSystemService(AudioManager::class.java)
  private var waiting: Request? = null
  private var session: MirrorSession? = null
  private var screen: VirtualScreen? = null
  private var content: ScreenContent? = null
  private var preview: StreamPreview? = null
  private var previewSurface: Surface? = null
  private var projection: MediaProjection? = null
  private var audio: AudioCapture? = null
  private var mutedPhone = false

  // Android stops the app if a service is stopped before it could go to the foreground.
  private var serviceRunning = false

  /** [soundConsent] is the user's permission to record, or null to cast without sound. */
  fun start(source: CastSource, host: String, soundConsent: Intent?) {
    if (state is CastState.Connecting || state is CastState.Casting) return
    state = CastState.Connecting
    waiting = Request(source, host)
    try {
      CastService.start(context, soundConsent)
    } catch (error: RuntimeException) {
      fail("无法在后台启动投屏：${error.message}")
    }
  }

  fun stop() {
    if (state is CastState.Connecting || state is CastState.Casting) state = CastState.Idle
    release()
  }

  /** The service is running, so work may continue when the app leaves the screen. */
  fun onServiceStarted(projection: MediaProjection?) {
    serviceRunning = true
    val request = waiting
    waiting = null
    if (request == null || state !is CastState.Connecting) {
      projection?.stop()
      // Cancelled in the meantime. A cast that is already running keeps the service.
      if (state !is CastState.Casting) stopService()
      return
    }
    this.projection = projection
    projection?.registerCallback(
      object : MediaProjection.Callback() {
        override fun onStop() {
          if (this@CastController.projection === projection) stopSound("系统停止了录音，声音回到手机上")
        }
      },
      mainThread,
    )
    connect(request, projection != null)
  }

  fun touch(event: MotionEvent, width: Int, height: Int) {
    if (content is WebContent) screen?.touch(event, width, height)
  }

  fun back() {
    (content as? WebContent)?.back()
  }

  fun toggleFullscreen() {
    (content as? WebContent)?.toggleFullscreen { notify("这个网页里没找到视频") }
  }

  /** Shows another page in the running cast. Returns false when no page is being cast. */
  fun openPage(url: String): Boolean {
    val page = content as? WebContent ?: return false
    page.open(url)
    updateCasting { it.copy(input = null, notice = null) }
    return true
  }

  /** The user tapped the page. If that put the cursor in a text field, let them type. */
  fun onTap() {
    mainThread.removeCallbacks(checkAfterTap)
    TAP_CHECKS_MILLIS.forEach { mainThread.postDelayed(checkAfterTap, it) }
  }

  private val checkAfterTap = Runnable { openInput(onNone = {}) }

  fun startTyping() = openInput(onNone = { notify("先在画面上点一下网页的输入框") })

  private fun openInput(onNone: () -> Unit) {
    val page = content as? WebContent ?: return
    page.findInput { input ->
      if (content !== page) return@findInput
      if (input == null) {
        onNone()
      } else {
        mainThread.removeCallbacks(checkAfterTap)
        updateCasting { if (it.input == null) it.copy(input = input, notice = null) else it }
      }
    }
  }

  fun type(text: String, thenEnter: Boolean) {
    val page = content as? WebContent ?: return
    cancelTyping()
    page.type(text, thenEnter) { result ->
      if (content !== page) return@type
      when (result) {
        TypingResult.DONE -> Unit
        TypingResult.FAILED -> notify("没能填进去，请再点一下输入框")
        TypingResult.LATIN_ONLY -> notify("这个输入框属于嵌入的其他网站，只能输入英文、数字和常用符号")
      }
    }
  }

  fun cancelTyping() = updateCasting { it.copy(input = null) }

  /** Shows other photos in the running cast. Returns false when no photos are being cast. */
  fun showPhotos(uris: List<Uri>): Boolean {
    val photos = content as? PhotoContent ?: return false
    photos.replace(uris)
    updateCasting { it.copy(photo = 1 to uris.size, notice = null) }
    return true
  }

  fun movePhoto(step: Int) {
    val photos = content as? PhotoContent ?: return
    photos.move(step)
    updateCasting { it.copy(photo = photos.position + 1 to photos.count, notice = null) }
  }

  fun attachPreview(surface: Surface) {
    previewSurface = surface
    preview?.attach(surface)
  }

  fun detachPreview(surface: Surface) {
    if (previewSurface !== surface) return
    previewSurface = null
    preview?.detach()
  }

  private fun connect(request: Request, withSound: Boolean) {
    lateinit var newSession: MirrorSession
    newSession =
      MirrorSession(
        host = request.host,
        format = FORMAT,
        offerSound = withSound,
        onKeyFrameNeeded = { screen?.requestKeyFrame() },
        onEnded = { mainThread.post { if (session === newSession) fail("Chromecast 结束了投屏") } },
      )
    session = newSession
    thread(name = "cast-open") {
      val result = runCatching { newSession.open() }
      mainThread.post {
        if (session !== newSession) return@post
        result.fold(
          onSuccess = { show(request.source, newSession) },
          onFailure = { error -> fail("连不上 Chromecast：${error.message ?: error.javaClass.simpleName}") },
        )
      }
    }
  }

  private fun show(source: CastSource, session: MirrorSession) {
    val newContent =
      when (source) {
        is CastSource.Page -> WebContent(source.url)
        is CastSource.Photos ->
          PhotoContent(source.uris, FORMAT.width, FORMAT.height) { notify("这张图片打不开") }
      }
    val newPreview = StreamPreview(FORMAT) { screen?.requestKeyFrame() }
    val newScreen =
      VirtualScreen(
        context = context,
        format = FORMAT,
        content = newContent,
        onFrame = { data, isKeyFrame, captureNanos ->
          newPreview.onFrame(data, isKeyFrame)
          session.sendVideo(data, isKeyFrame, captureNanos)
        },
        onFailed = { error -> mainThread.post { if (this.session === session) fail("视频编码出错：${error.message}") } },
      )
    content = newContent
    preview = newPreview
    screen = newScreen
    try {
      newScreen.start()
    } catch (error: Exception) {
      fail("打不开虚拟屏幕：${error.message}")
      return
    }
    previewSurface?.let(newPreview::attach)
    val photo = (source as? CastSource.Photos)?.let { 1 to it.uris.size }
    state = CastState.Casting(photo = photo)
    startSound(session)
    mainThread.post(progress)
  }

  private fun startSound(session: MirrorSession) {
    val projection = projection ?: return
    if (!session.hasSound) {
      stopSound("这台 Chromecast 不接受声音，声音留在手机上")
      return
    }
    audio =
      AudioCapture(
          projection = projection,
          onPacket = session::sendAudio,
          onFailed = { mainThread.post { if (this.session === session) stopSound("录音出错，声音留在手机上") } },
        )
        .also { it.start() }
    // The TV plays the sound a moment later, so hearing the phone as well would be an echo.
    if (!audioManager.isStreamMute(AudioManager.STREAM_MUSIC)) {
      audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
      mutedPhone = true
    }
    updateCasting { it.copy(hasSound = true) }
  }

  private fun stopSound(notice: String?) {
    audio?.stop()
    audio = null
    val oldProjection = projection
    projection = null
    oldProjection?.stop()
    if (mutedPhone) {
      mutedPhone = false
      audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
    }
    updateCasting { it.copy(hasSound = false, notice = notice) }
  }

  private fun notify(text: String) = updateCasting { it.copy(notice = text) }

  private fun updateCasting(change: (CastState.Casting) -> CastState.Casting) {
    (state as? CastState.Casting)?.let { state = change(it) }
  }

  private val progress =
    object : Runnable {
      override fun run() {
        val current = session ?: return
        updateCasting {
          it.copy(framesSent = current.framesSent, framesAcknowledged = current.framesAcknowledged)
        }
        mainThread.postDelayed(this, 500)
      }
    }

  private fun fail(reason: String) {
    state = CastState.Failed(reason)
    release()
  }

  private fun release() {
    waiting = null
    mainThread.removeCallbacks(progress)
    mainThread.removeCallbacks(checkAfterTap)
    stopSound(null)
    screen?.stop()
    screen = null
    content = null
    preview?.release()
    preview = null
    val oldSession = session
    session = null
    // Closing writes to the network, which is not allowed on the main thread.
    if (oldSession != null) thread(name = "cast-close") { oldSession.close() }
    stopService()
  }

  private fun stopService() {
    if (serviceRunning) CastService.stop(context)
    serviceRunning = false
  }

  private companion object {
    val FORMAT = VideoFormat(width = 1920, height = 1080, frameRate = 30, bitRate = 6_000_000)

    // A page needs a moment to move the focus, and slow ones a little longer.
    val TAP_CHECKS_MILLIS = listOf(400L, 1_000L)
  }
}

/** The first web address in a text shared by another app, which may also contain a title. */
fun sharedUrl(text: String): String? =
  Regex("https?://[^\\s<>\"“”《》，。]+", RegexOption.IGNORE_CASE).find(text)?.value?.let(::normalizeUrl)

/** Returns a full http(s) address, or null when [input] is not one. */
fun normalizeUrl(input: String): String? {
  val trimmed = input.trim()
  if (trimmed.isEmpty() || trimmed.any(Char::isWhitespace)) return null
  val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
  val scheme = withScheme.substringBefore("://").lowercase()
  if (scheme != "http" && scheme != "https") return null
  val authority = withScheme.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
  val host = runCatching { URI("$scheme://$authority").host }.getOrNull() ?: return null
  if ('.' !in host && host != "localhost") return null
  return scheme + "://" + withScheme.substringAfter("://")
}
