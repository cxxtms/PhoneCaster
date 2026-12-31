package com.phonecaster.app.stage

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Display
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import com.phonecaster.app.cast.VideoFormat

/** Something that can be shown on the virtual screen. All calls are on the main thread. */
interface ScreenContent {
  fun createView(context: Context): View

  fun release()
}

/** Shows [content] on a private 16:9 screen the phone's own screen never sees, encoded as H.264. */
class VirtualScreen(
  private val context: Context,
  private val format: VideoFormat,
  private val content: ScreenContent,
  private val onFrame: (data: ByteArray, isKeyFrame: Boolean, captureNanos: Long) -> Unit,
  private val onFailed: (Exception) -> Unit,
) {
  private val encoderThread = HandlerThread("screen-encoder")
  private var encoder: MediaCodec? = null
  private var display: VirtualDisplay? = null
  private var presentation: ContentPresentation? = null
  @Volatile private var stopped = false

  /** Call on the main thread. */
  fun start() {
    encoderThread.start()
    val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    this.encoder = encoder
    encoder.setCallback(EncoderCallback(), Handler(encoderThread.looper))
    encoder.configure(encoderFormat(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    val surface = encoder.createInputSurface()
    encoder.start()
    val display =
      context
        .getSystemService(DisplayManager::class.java)
        .createVirtualDisplay(
          "PhoneCaster",
          format.width,
          format.height,
          // Lays pages out as if on a screen 1280 CSS pixels wide.
          format.width * 160 / 1280,
          surface,
          DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION,
        )
    this.display = display
    presentation = ContentPresentation(context, display.display, content).also { it.show() }
  }

  /** Passes on a touch from a [width] by [height] preview of this screen. Call on the main thread. */
  fun touch(event: MotionEvent, width: Int, height: Int) {
    if (width <= 0 || height <= 0) return
    val copy = MotionEvent.obtain(event)
    copy.transform(
      Matrix().apply { setScale(format.width.toFloat() / width, format.height.toFloat() / height) }
    )
    presentation?.root?.dispatchTouchEvent(copy)
    copy.recycle()
  }

  /** Call from any thread. */
  fun requestKeyFrame() {
    if (stopped) return
    val request = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
    runCatching { encoder?.setParameters(request) }
  }

  /** Call on the main thread. */
  fun stop() {
    if (stopped) return
    stopped = true
    presentation?.dismiss()
    content.release()
    display?.release()
    encoder?.let { codec ->
      runCatching { codec.stop() }
      codec.release()
    }
    encoderThread.quitSafely()
  }

  private fun encoderFormat() =
    MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, format.width, format.height).apply {
      setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
      setInteger(MediaFormat.KEY_BIT_RATE, format.bitRate)
      setInteger(MediaFormat.KEY_FRAME_RATE, format.frameRate)
      setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5)
      setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
      setInteger(MediaFormat.KEY_LATENCY, 1)
      setInteger(MediaFormat.KEY_PRIORITY, 0)
      setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, format.frameRate.toFloat())
      setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
    }

  private inner class EncoderCallback : MediaCodec.Callback() {
    private var parameterSets = ByteArray(0)
    private var clockOffsetNanos: Long? = null

    override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
      if (stopped) return
      val data = ByteArray(info.size)
      codec.getOutputBuffer(index)?.apply {
        position(info.offset)
        get(data)
      }
      codec.releaseOutputBuffer(index, false)
      if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
        parameterSets = data
        return
      }
      if (data.isEmpty()) return
      val isKeyFrame = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
      val frame = if (isKeyFrame && !startsWithParameterSet(data)) parameterSets + data else data
      onFrame(frame, isKeyFrame, captureNanos(info.presentationTimeUs * 1000))
    }

    /** Frames are normally stamped on the nanoTime clock; for other clocks only the spacing is used. */
    private fun captureNanos(stampNanos: Long): Long {
      val offset =
        clockOffsetNanos
          ?: (System.nanoTime() - stampNanos)
            .let { age -> if (age in 0..MAX_ENCODER_DELAY_NANOS) 0 else age }
            .also { clockOffsetNanos = it }
      return stampNanos + offset
    }

    override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

    override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = Unit

    override fun onError(codec: MediaCodec, error: MediaCodec.CodecException) {
      if (!stopped) onFailed(error)
    }
  }

  private companion object {
    const val MAX_ENCODER_DELAY_NANOS = 2_000_000_000L
  }
}

/** True when an Annex B frame already begins with the stream's parameter set (NAL type 7). */
internal fun startsWithParameterSet(frame: ByteArray): Boolean {
  val start = frame.indexOfFirst { it.toInt() != 0 }
  return start >= 2 && start + 1 < frame.size && frame[start].toInt() == 1 &&
    frame[start + 1].toInt() and 0x1F == 7
}

private class ContentPresentation(
  context: Context,
  display: Display,
  private val content: ScreenContent,
) : Presentation(context, display) {
  lateinit var root: FrameLayout
    private set

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    root = FrameLayout(context)
    root.setBackgroundColor(Color.BLACK)
    root.addView(content.createView(context), FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    root.addView(PulseView(context), FrameLayout.LayoutParams(2, 2))
    setContentView(root)
  }
}

/**
 * Redraws two pixels a few times a second. A still page or photo would otherwise produce no new
 * pictures, and the receiver would be left without a stream.
 */
@SuppressLint("ViewConstructor")
private class PulseView(context: Context) : View(context) {
  private var bright = false
  private val pulse =
    object : Runnable {
      override fun run() {
        bright = !bright
        invalidate()
        postDelayed(this, PULSE_MILLIS)
      }
    }

  override fun onDraw(canvas: Canvas) = canvas.drawColor(if (bright) 0xFF020202.toInt() else Color.BLACK)

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    post(pulse)
  }

  override fun onDetachedFromWindow() {
    removeCallbacks(pulse)
    super.onDetachedFromWindow()
  }

  private companion object {
    const val PULSE_MILLIS = 100L
  }
}
