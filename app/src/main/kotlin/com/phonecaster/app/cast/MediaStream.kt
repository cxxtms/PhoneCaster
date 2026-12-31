package com.phonecaster.app.cast

import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.TreeMap
import java.util.concurrent.locks.LockSupport

/** One encrypted audio or video stream: sends frames, resends lost packets, reports its clock. */
internal class MediaStream(
  val payloadType: Int,
  val clockRate: Int,
  val ssrc: Int,
  random: SecureRandom,
  private val transmit: (ByteArray) -> Unit,
) {
  val aesKey = ByteArray(16).also(random::nextBytes)
  val ivMask = ByteArray(16).also(random::nextBytes)
  private val packetizer = FramePacketizer(payloadType, ssrc, aesKey, ivMask)
  private val feedback = FeedbackParser(ssrc)

  // Guarded by lock.
  private val lock = Any()
  private val unacknowledged = TreeMap<Long, List<MediaPacket>>()
  private var sequence = random.nextInt(65536)
  private var packetsSent = 0
  private var bytesSent = 0
  private var clockRtpTime = 0
  private var clockNanos = NOT_STARTED

  @Volatile
  var framesSent = 0L
    private set

  val framesAcknowledged: Long
    get() = feedback.checkpoint + 1

  val framesInFlight: Long
    get() = framesSent - framesAcknowledged

  /** [rtpTime] is when the frame was captured on the stream's clock, [captureNanos] on nanoTime. */
  fun send(data: ByteArray, isKeyFrame: Boolean, rtpTime: Int, captureNanos: Long) {
    val frameId = framesSent
    val packets = packetizer.packetize(frameId, isKeyFrame, rtpTime, data)
    synchronized(lock) {
      unacknowledged[frameId] = packets
      clockRtpTime = rtpTime
      clockNanos = captureNanos
    }
    framesSent = frameId + 1
    packets.forEachIndexed { index, packet ->
      sendPacket(packet)
      // Large frames are spread out a little so that Wi-Fi does not drop part of the burst.
      if (index % BURST_PACKETS == BURST_PACKETS - 1) LockSupport.parkNanos(BURST_PAUSE_NANOS)
    }
  }

  /** Returns true when the receiver asks for a new key frame. */
  fun handleFeedback(data: ByteArray, size: Int): Boolean {
    val report = feedback.parse(data, size)
    val now = System.nanoTime()
    val resend =
      synchronized(lock) {
        unacknowledged.headMap(feedback.checkpoint, true).clear()
        report.lost
          .flatMap { lost ->
            val packets = unacknowledged[lost.frameId].orEmpty()
            if (lost.packetId == LostPacket.ALL_PACKETS) packets
            else listOfNotNull(packets.getOrNull(lost.packetId))
          }
          .filter { now - it.lastSentNanos > RESEND_AFTER_NANOS }
      }
    resend.forEach(::sendPacket)
    return report.needsKeyFrame
  }

  /** Ties this stream's clock to wall-clock time, so the receiver can keep sound and picture together. */
  fun sendReport() {
    val report = ByteBuffer.allocate(28)
    synchronized(lock) {
      if (clockNanos == NOT_STARTED) return
      val wallMillis = System.currentTimeMillis()
      val sinceCapture = (System.nanoTime() - clockNanos) / 1000 * clockRate / 1_000_000
      report.put(0x80.toByte()).put(200.toByte()).putShort(6)
      report.putInt(ssrc)
      report.putInt((wallMillis / 1000 + NTP_EPOCH_OFFSET).toInt())
      report.putInt(((wallMillis % 1000 shl 32) / 1000).toInt())
      report.putInt(clockRtpTime + sinceCapture.toInt())
      report.putInt(packetsSent).putInt(bytesSent)
    }
    transmit(report.array())
  }

  private fun sendPacket(packet: MediaPacket) {
    synchronized(lock) {
      packet.setSequence(sequence)
      packet.lastSentNanos = System.nanoTime()
      sequence = (sequence + 1) and 0xFFFF
      packetsSent++
      bytesSent += packet.bytes.size - FramePacketizer.HEADER_SIZE
      transmit(packet.bytes)
    }
  }

  private companion object {
    const val RESEND_AFTER_NANOS = 40_000_000L
    const val BURST_PACKETS = 12
    const val BURST_PAUSE_NANOS = 1_000_000L
    const val NTP_EPOCH_OFFSET = 2_208_988_800L
    const val NOT_STARTED = Long.MIN_VALUE
  }
}
