package com.phonecaster.app.stage

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.phonecaster.app.cast.VideoFormat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Plays the outgoing video on the phone, so the user sees and can touch what the TV shows. */
class StreamPreview(private val format: VideoFormat, private val requestKeyFrame: () -> Unit) {
  private val thread = HandlerThread("stream-preview").apply { start() }
  private val handler = Handler(thread.looper)
  private val info = MediaCodec.BufferInfo()

  // Used only on the preview thread.
  private var decoder: MediaCodec? = null
  private var waitingForKeyFrame = true

  @Volatile private var attached = false

  fun attach(surface: Surface) {
    attached = true
    handler.post {
      releaseDecoder()
      decoder =
        runCatching {
            MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
              val video =
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, format.width, format.height)
              configure(video, surface, null, 0)
              start()
            }
          }
          .getOrNull()
      waitingForKeyFrame = true
      requestKeyFrame()
    }
  }

  /** Returns once the surface is no longer in use, because it is destroyed right after this. */
  fun detach() {
    attached = false
    val released = CountDownLatch(1)
    handler.post {
      releaseDecoder()
      released.countDown()
    }
    released.await(1, TimeUnit.SECONDS)
  }

  fun onFrame(data: ByteArray, isKeyFrame: Boolean) {
    if (attached) handler.post { decode(data, isKeyFrame) }
  }

  fun release() {
    attached = false
    handler.post { releaseDecoder() }
    thread.quitSafely()
  }

  private fun decode(data: ByteArray, isKeyFrame: Boolean) {
    val decoder = decoder ?: return
    if (waitingForKeyFrame && !isKeyFrame) return
    try {
      val input = decoder.dequeueInputBuffer(10_000)
      if (input < 0) {
        // The decoder is behind: skip to the next key frame rather than show damaged pictures.
        waitingForKeyFrame = true
        requestKeyFrame()
      } else {
        waitingForKeyFrame = false
        decoder.getInputBuffer(input)?.put(data)
        decoder.queueInputBuffer(input, 0, data.size, System.nanoTime() / 1000, 0)
      }
      while (true) {
        val output = decoder.dequeueOutputBuffer(info, 0)
        if (output >= 0) decoder.releaseOutputBuffer(output, true)
        else if (output == MediaCodec.INFO_TRY_AGAIN_LATER) break
      }
    } catch (error: IllegalStateException) {
      // The preview is a convenience; casting continues without it.
      releaseDecoder()
    }
  }

  private fun releaseDecoder() {
    decoder?.let { codec ->
      runCatching { codec.stop() }
      codec.release()
    }
    decoder = null
  }
}
