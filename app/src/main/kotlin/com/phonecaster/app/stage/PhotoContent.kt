package com.phonecaster.app.stage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ImageView
import java.util.concurrent.Executors

/** Photos from the phone, one at a time, each fitted to the screen on a black background. */
class PhotoContent(
  private var photos: List<Uri>,
  private val maxWidth: Int,
  private val maxHeight: Int,
  private val onUnreadable: () -> Unit,
) : ScreenContent {
  private val mainThread = Handler(Looper.getMainLooper())
  private val loader = Executors.newSingleThreadExecutor()
  private var imageView: ImageView? = null

  var position = 0
    private set

  val count: Int
    get() = photos.size

  override fun createView(context: Context): View =
    ImageView(context).also {
      it.scaleType = ImageView.ScaleType.FIT_CENTER
      imageView = it
      load()
    }

  fun replace(newPhotos: List<Uri>) {
    photos = newPhotos
    position = 0
    load()
  }

  fun move(step: Int) {
    val target = (position + step).coerceIn(photos.indices)
    if (target == position) return
    position = target
    load()
  }

  override fun release() {
    imageView = null
    loader.shutdownNow()
  }

  private fun load() {
    val resolver = imageView?.context?.contentResolver ?: return
    val photo = photos[position]
    loader.execute {
      val bitmap =
        runCatching {
          ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, photo)) { decoder, info, _ ->
            val scale =
              minOf(1f, maxWidth.toFloat() / info.size.width, maxHeight.toFloat() / info.size.height)
            decoder.setTargetSize(
              maxOf(1, (info.size.width * scale).toInt()),
              maxOf(1, (info.size.height * scale).toInt()),
            )
          }
        }
      mainThread.post { show(photo, bitmap.getOrNull()) }
    }
  }

  private fun show(photo: Uri, bitmap: Bitmap?) {
    // The user may already have moved on while this photo was loading.
    if (photo != photos[position]) return
    imageView?.setImageBitmap(bitmap)
    if (bitmap == null && imageView != null) onUnreadable()
  }
}
