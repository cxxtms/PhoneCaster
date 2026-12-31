package com.phonecaster.app.cast

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

data class VideoFormat(val width: Int, val height: Int, val frameRate: Int, val bitRate: Int)

/** Streams H.264 pictures and Opus sound to the mirroring receiver built into a Cast device. */
class MirrorSession(
  private val host: String,
  private val format: VideoFormat,
  private val offerSound: Boolean,
  private val onKeyFrameNeeded: () -> Unit,
  private val onEnded: () -> Unit,
) {
  private val random = SecureRandom()
  private val audio =
    MediaStream(AUDIO_PAYLOAD_TYPE, AUDIO_CLOCK, 1 + random.nextInt(500_000), random, ::transmit)
  private val video =
    MediaStream(VIDEO_PAYLOAD_TYPE, VIDEO_CLOCK, 500_001 + random.nextInt(500_000), random, ::transmit)

  // Used only on the thread that calls sendVideo.
  private var firstVideoNanos: Long? = null
  private var skippingToKeyFrame = false
  private var keyFrameRequestedNanos = 0L

  @Volatile private var closed = false

  // Until open() is done, only open() cleans up: the receiver may be starting at this very moment.
  private var opening = true
  @Volatile private var mediaSocket: DatagramSocket? = null
  private var channel: CastChannel? = null
  private var sessionId: String? = null

  /** Whether the device agreed to play sound. Valid after [open]. */
  var hasSound = false
    private set

  val framesSent: Long
    get() = video.framesSent

  val framesAcknowledged: Long
    get() = video.framesAcknowledged

  /** Starts the receiver and agrees on the streams. Blocks; call it off the main thread. */
  fun open() {
    try {
      failIfClosed()
      val channel = CastChannel.connect(host).also { this.channel = it }
      failIfClosed()
      val transportId = launchReceiver(channel)
      failIfClosed()
      val port = negotiate(channel, transportId)
      val socket = DatagramSocket()
      socket.connect(InetSocketAddress(host, port))
      socket.soTimeout = FEEDBACK_POLL_MILLIS
      mediaSocket = socket
      channel.listen(
        onMessage = { message ->
          val isClose = JSONObject(message.payload).optString("type") == "CLOSE"
          if (isClose && message.source == transportId) end()
        },
        onClosed = ::end,
      )
      synchronized(this) {
        failIfClosed()
        opening = false
      }
      thread(name = "cast-feedback", isDaemon = true) { feedbackLoop(socket) }
    } catch (error: Exception) {
      synchronized(this) {
        closed = true
        opening = false
      }
      cleanUp()
      throw error
    }
  }

  private fun failIfClosed() {
    if (closed) throw IOException("Cancelled")
  }

  /** Sends one encoded picture. [captureNanos] is on the System.nanoTime clock. */
  fun sendVideo(data: ByteArray, isKeyFrame: Boolean, captureNanos: Long) {
    if (closed || mediaSocket == null) return

    // When the network falls behind, skip ahead to a new key frame instead of queueing forever.
    if (video.framesInFlight > MAX_VIDEO_IN_FLIGHT) skippingToKeyFrame = true
    if (skippingToKeyFrame) {
      if (!isKeyFrame || video.framesInFlight > MAX_VIDEO_IN_FLIGHT / 2) {
        val now = System.nanoTime()
        if (now - keyFrameRequestedNanos > KEY_FRAME_REQUEST_NANOS) {
          keyFrameRequestedNanos = now
          onKeyFrameNeeded()
        }
        return
      }
      skippingToKeyFrame = false
    }

    val first = firstVideoNanos ?: captureNanos.also { firstVideoNanos = it }
    val rtpTime = ((captureNanos - first) / 100_000 * (VIDEO_CLOCK / 10_000)).toInt()
    video.send(data, isKeyFrame, rtpTime, captureNanos)
  }

  /** Sends one Opus packet whose first sample is number [samplePosition] of the recording. */
  fun sendAudio(data: ByteArray, samplePosition: Long, captureNanos: Long) {
    if (closed || !hasSound || audio.framesInFlight > MAX_AUDIO_IN_FLIGHT) return
    audio.send(data, isKeyFrame = true, rtpTime = samplePosition.toInt(), captureNanos = captureNanos)
  }

  /** Stops only the receiver session this object started. */
  fun close() {
    synchronized(this) {
      if (closed) return
      closed = true
      if (opening) return
    }
    cleanUp()
  }

  private fun cleanUp() {
    val session = sessionId
    if (session != null) {
      runCatching {
        channel?.send(
          CastChannel.PLATFORM_RECEIVER,
          CastChannel.RECEIVER_NAMESPACE,
          JSONObject().put("type", "STOP").put("requestId", 2).put("sessionId", session),
        )
      }
    }
    mediaSocket?.close()
    channel?.close()
  }

  private fun end() {
    if (closed) return
    close()
    onEnded()
  }

  private fun launchReceiver(channel: CastChannel): String {
    channel.connectTo(CastChannel.PLATFORM_RECEIVER)
    channel.send(
      CastChannel.PLATFORM_RECEIVER,
      CastChannel.RECEIVER_NAMESPACE,
      JSONObject().put("type", "LAUNCH").put("requestId", 1).put("appId", MIRRORING_APP_ID),
    )
    val application =
      channel.await(LAUNCH_TIMEOUT_MILLIS) { payload ->
        if (payload.optString("type") == "LAUNCH_ERROR") {
          throw IOException("LAUNCH refused: ${payload.optString("reason")}")
        }
        val applications = payload.optJSONObject("status")?.optJSONArray("applications") ?: JSONArray()
        (0 until applications.length())
          .map(applications::getJSONObject)
          .firstOrNull { it.optString("appId") == MIRRORING_APP_ID }
      } ?: throw IOException("The mirroring receiver did not start")
    sessionId = application.getString("sessionId")
    return application.getString("transportId")
  }

  private fun negotiate(channel: CastChannel, transportId: String): Int {
    val streams = JSONArray()
    if (offerSound) {
      streams.put(
        describe(audio, streams.length())
          .put("type", "audio_source")
          .put("codecName", "opus")
          .put("channels", 2)
          .put("bitRate", AUDIO_BIT_RATE)
      )
    }
    val videoIndex = streams.length()
    val resolution = JSONObject().put("width", format.width).put("height", format.height)
    streams.put(
      describe(video, videoIndex)
        .put("type", "video_source")
        .put("codecName", "h264")
        .put("channels", 1)
        .put("maxFrameRate", format.frameRate.toString())
        .put("maxBitRate", format.bitRate)
        .put("profile", "main")
        .put("level", "4")
        .put("protection", "")
        .put("errorRecoveryMode", "castv2")
        .put("resolutions", JSONArray().put(resolution))
    )
    channel.connectTo(transportId)
    channel.send(
      transportId,
      CastChannel.WEBRTC_NAMESPACE,
      JSONObject()
        .put("type", "OFFER")
        .put("seqNum", 1)
        .put("offer", JSONObject().put("castMode", "mirroring").put("supportedStreams", streams)),
    )
    val reply =
      channel.await(ANSWER_TIMEOUT_MILLIS) { it.takeIf { payload -> payload.optString("type") == "ANSWER" } }
        ?: throw IOException("No answer to the stream offer")
    if (reply.optString("result") != "ok") throw IOException("Offer refused: ${reply.opt("error")}")
    val answer = reply.getJSONObject("answer")
    val accepted = answer.getJSONArray("sendIndexes").let { list -> List(list.length(), list::getInt) }
    if (videoIndex !in accepted) throw IOException("The device refused the picture stream")
    hasSound = offerSound && 0 in accepted
    return answer.getInt("udpPort")
  }

  private fun describe(stream: MediaStream, index: Int) =
    JSONObject()
      .put("index", index)
      .put("rtpProfile", "cast")
      .put("rtpPayloadType", stream.payloadType)
      .put("ssrc", stream.ssrc)
      .put("targetDelay", TARGET_DELAY_MILLIS)
      .put("aesKey", stream.aesKey.toHex())
      .put("aesIvMask", stream.ivMask.toHex())
      .put("timeBase", "1/${stream.clockRate}")

  private fun feedbackLoop(socket: DatagramSocket) {
    val packet = DatagramPacket(ByteArray(2048), 2048)
    var nextReportNanos = System.nanoTime()
    while (!closed) {
      try {
        if (System.nanoTime() >= nextReportNanos) {
          audio.sendReport()
          video.sendReport()
          nextReportNanos = System.nanoTime() + REPORT_INTERVAL_NANOS
        }
        packet.length = packet.data.size
        socket.receive(packet)
        audio.handleFeedback(packet.data, packet.length)
        if (video.handleFeedback(packet.data, packet.length)) onKeyFrameNeeded()
      } catch (timeout: SocketTimeoutException) {
        continue
      } catch (error: IOException) {
        end()
        return
      }
    }
  }

  /** A failed send is treated like a lost packet; the feedback loop ends a dead session. */
  private fun transmit(bytes: ByteArray) {
    if (!closed) runCatching { mediaSocket?.send(DatagramPacket(bytes, bytes.size)) }
  }

  private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

  private companion object {
    const val MIRRORING_APP_ID = "0F5096E8"

    // Android TV receivers expect these payload types whatever the codec is.
    const val AUDIO_PAYLOAD_TYPE = 127
    const val VIDEO_PAYLOAD_TYPE = 96
    const val AUDIO_CLOCK = 48_000
    const val VIDEO_CLOCK = 90_000
    const val AUDIO_BIT_RATE = 128_000
    const val TARGET_DELAY_MILLIS = 400
    const val LAUNCH_TIMEOUT_MILLIS = 20_000L
    const val ANSWER_TIMEOUT_MILLIS = 10_000L
    const val FEEDBACK_POLL_MILLIS = 50
    const val REPORT_INTERVAL_NANOS = 500_000_000L
    const val KEY_FRAME_REQUEST_NANOS = 500_000_000L
    const val MAX_VIDEO_IN_FLIGHT = 90
    const val MAX_AUDIO_IN_FLIGHT = 100
  }
}
