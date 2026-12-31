package com.phonecaster.app

import android.Manifest
import android.app.Activity
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.phonecaster.app.cast.CastDevice
import com.phonecaster.app.cast.CastDiscovery

class MainActivity : ComponentActivity() {
  private val controller
    get() = (application as PhoneCasterApp).controller

  private lateinit var discovery: CastDiscovery
  private var devices by mutableStateOf(emptyList<CastDevice>())
  private val form = CastForm()

  // The page the user asked for, kept while the system asks for permissions.
  private var pageUrl = ""

  private val pagePermissions =
    registerForActivityResult(RequestMultiplePermissions()) { askForSound() }
  private val soundConsent =
    registerForActivityResult(StartActivityForResult()) { result ->
      startPage(result.data.takeIf { result.resultCode == Activity.RESULT_OK })
    }
  private val photoPermissions =
    registerForActivityResult(RequestMultiplePermissions()) { pickPhotos() }
  private val sharedPhotoPermissions =
    registerForActivityResult(RequestMultiplePermissions()) { castSharedPhotos() }
  private val photoPicker =
    registerForActivityResult(PickMultipleVisualMedia()) { uris ->
      if (uris.isNotEmpty()) start(CastSource.Photos(uris), soundConsent = null)
    }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    if (savedInstanceState != null) {
      pageUrl = savedInstanceState.getString("pageUrl").orEmpty()
      form.url = savedInstanceState.getString("url").orEmpty()
      form.host = savedInstanceState.getString("host").orEmpty()
    } else {
      form.host = getPreferences(MODE_PRIVATE).getString(LAST_HOST, "").orEmpty()
      // Reopening the app from the list of recent apps repeats the old intent.
      if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) receiveShare(intent)
    }
    discovery = CastDiscovery(this) { devices = it }
    setContent {
      CastScreen(
        state = controller.state,
        devices = devices,
        form = form,
        actions =
          CastActions(
            castPage = { url, _ ->
              pageUrl = url
              pagePermissions.launch(permissions(Manifest.permission.RECORD_AUDIO))
            },
            castPhotos = {
              val needed = permissions()
              if (needed.isEmpty()) pickPhotos() else photoPermissions.launch(needed)
            },
            castSharedPhotos = {
              val needed = permissions()
              if (needed.isEmpty()) castSharedPhotos() else sharedPhotoPermissions.launch(needed)
            },
            stop = controller::stop,
            touch = controller::touch,
            tap = controller::onTap,
            startTyping = controller::startTyping,
            type = controller::type,
            cancelTyping = controller::cancelTyping,
            back = controller::back,
            toggleFullscreen = controller::toggleFullscreen,
            movePhoto = controller::movePhoto,
            attachPreview = controller::attachPreview,
            detachPreview = controller::detachPreview,
          ),
      )
    }
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    outState.putString("pageUrl", pageUrl)
    outState.putString("url", form.url)
    outState.putString("host", form.host)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    receiveShare(intent)
  }

  private fun receiveShare(intent: Intent) {
    if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
    if (intent.type.orEmpty().startsWith("image/")) receivePhotos(intent) else receiveAddress(intent)
  }

  /** Shared photos replace the photos being cast, or wait for the user to press the button. */
  private fun receivePhotos(intent: Intent) {
    val shared =
      if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
        IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
      } else {
        listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
      }
    // Other kinds of address could point to this app's own files.
    val photos = shared.filter { it.scheme == ContentResolver.SCHEME_CONTENT }
    if (photos.size > MAX_SHARED_PHOTOS) tell("一次最多投 $MAX_SHARED_PHOTOS 张，只取前 $MAX_SHARED_PHOTOS 张")
    val accepted = photos.take(MAX_SHARED_PHOTOS)
    val sharedPhotos = (application as PhoneCasterApp).sharedPhotos
    form.isReceivingPhotos = true
    sharedPhotos.copy(accepted) { copies ->
      form.isReceivingPhotos = false
      if (copies.isEmpty()) {
        tell("分享来的图片读不出来")
        return@copy
      }
      if (copies.size < accepted.size) tell("有 ${accepted.size - copies.size} 张图片读不出来")
      form.sharedPhotos = copies
      if (!controller.showPhotos(copies) && controller.state is CastState.Casting) {
        tell("正在投网页。停止后就可以投这些图片")
      }
      // A cast that is just starting may still need the earlier copies.
      if (controller.state !is CastState.Connecting) sharedPhotos.keepOnly(copies)
    }
  }

  private fun castSharedPhotos() {
    if (form.sharedPhotos.isNotEmpty()) start(CastSource.Photos(form.sharedPhotos), soundConsent = null)
  }

  private fun tell(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

  /** A shared address replaces the page being cast, or waits for the user to press the button. */
  private fun receiveAddress(intent: Intent) {
    val url = sharedUrl(intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty())
    if (url == null) {
      tell("分享的内容里没有网址")
      return
    }
    form.url = url
    if (!controller.openPage(url) && controller.state is CastState.Casting) {
      tell("正在投图片。停止后就可以投这个网页，网址已经填好")
    }
  }

  override fun onStart() {
    super.onStart()
    discovery.start()
  }

  override fun onStop() {
    discovery.stop()
    super.onStop()
  }

  /** The notification lets the user stop casting from any app. */
  private fun permissions(vararg needed: String): Array<String> =
    if (Build.VERSION.SDK_INT >= 33) arrayOf(*needed, Manifest.permission.POST_NOTIFICATIONS)
    else arrayOf(*needed)

  /** Recording the page's sound needs a second consent; without it the page is cast silently. */
  private fun askForSound() {
    val allowed =
      ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED
    if (!allowed) {
      startPage(null)
      return
    }
    val manager = getSystemService(MediaProjectionManager::class.java)
    soundConsent.launch(
      if (Build.VERSION.SDK_INT >= 34) {
        manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
      } else {
        manager.createScreenCaptureIntent()
      }
    )
  }

  private fun startPage(consent: Intent?) = start(CastSource.Page(pageUrl), consent)

  private fun start(source: CastSource, soundConsent: Intent?) {
    getPreferences(MODE_PRIVATE).edit().putString(LAST_HOST, form.host).apply()
    controller.start(source, form.host, soundConsent)
  }

  private fun pickPhotos() =
    photoPicker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))

  private companion object {
    const val LAST_HOST = "lastHost"

    // The same limit as the system's photo picker.
    const val MAX_SHARED_PHOTOS = 100
  }
}
