package com.phonecaster.app.cast

import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.experimental.xor

/** One RTP packet. The sequence number is filled in each time it is sent. */
class MediaPacket(val bytes: ByteArray) {
  var lastSentNanos = Long.MIN_VALUE

  fun setSequence(sequence: Int) {
    bytes[2] = (sequence shr 8).toByte()
    bytes[3] = sequence.toByte()
  }
}

/** Encrypts encoded frames and splits them into Cast Streaming packets. */
class FramePacketizer(
  private val payloadType: Int,
  private val ssrc: Int,
  private val aesKey: ByteArray,
  private val ivMask: ByteArray,
) {
  fun packetize(frameId: Long, isKeyFrame: Boolean, rtpTimestamp: Int, frame: ByteArray): List<MediaPacket> {
    val encrypted = encrypt(frameId, frame)
    val packetCount = maxOf(1, (encrypted.size + MAX_PAYLOAD - 1) / MAX_PAYLOAD)
    val referencedFrame = if (isKeyFrame) frameId else frameId - 1
    return List(packetCount) { packetId ->
      val start = packetId * MAX_PAYLOAD
      val length = minOf(MAX_PAYLOAD, encrypted.size - start)
      val isLast = packetId == packetCount - 1
      val packet = ByteBuffer.allocate(HEADER_SIZE + length)
      packet.put(0x80.toByte())
      packet.put(((if (isLast) 0x80 else 0) or payloadType).toByte())
      packet.putShort(0)
      packet.putInt(rtpTimestamp)
      packet.putInt(ssrc)
      packet.put(((if (isKeyFrame) 0x80 else 0) or 0x40).toByte())
      packet.put(frameId.toByte())
      packet.putShort(packetId.toShort())
      packet.putShort((packetCount - 1).toShort())
      packet.put(referencedFrame.toByte())
      packet.put(encrypted, start, length)
      MediaPacket(packet.array())
    }
  }

  private fun encrypt(frameId: Long, frame: ByteArray): ByteArray {
    val counter = ByteArray(16)
    ByteBuffer.wrap(counter).putInt(8, frameId.toInt())
    for (index in counter.indices) counter[index] = counter[index] xor ivMask[index]
    val cipher = Cipher.getInstance("AES/CTR/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(counter))
    return cipher.doFinal(frame)
  }

  companion object {
    const val HEADER_SIZE = 19
    const val MAX_PAYLOAD = 1400
  }
}

/** A packet the receiver is missing; [packetId] is [ALL_PACKETS] when the whole frame is missing. */
data class LostPacket(val frameId: Long, val packetId: Int) {
  companion object {
    const val ALL_PACKETS = 0xFFFF
  }
}

data class Feedback(val lost: List<LostPacket>, val needsKeyFrame: Boolean)

/** Reads the receiver's RTCP feedback about one stream and tracks how much of it has arrived. */
class FeedbackParser(private val streamSsrc: Int) {
  /** Every frame up to and including this one has arrived; -1 before the first. */
  @Volatile
  var checkpoint = -1L
    private set

  fun parse(data: ByteArray, size: Int): Feedback {
    val lost = ArrayList<LostPacket>()
    var needsKeyFrame = false
    val buffer = ByteBuffer.wrap(data, 0, size)
    var offset = 0
    while (offset + 4 <= size) {
      val subtype = buffer.get(offset).toInt() and 0x1F
      val packetType = buffer.get(offset + 1).toInt() and 0xFF
      val bodySize = (buffer.getShort(offset + 2).toInt() and 0xFFFF) * 4
      val body = offset + 4
      if (body + bodySize > size) break
      if (packetType == PAYLOAD_SPECIFIC && bodySize >= 8 && buffer.getInt(body + 4) == streamSsrc) {
        if (subtype == PICTURE_LOSS) needsKeyFrame = true
        if (subtype == CAST_FEEDBACK && bodySize >= 16 && buffer.getInt(body + 8) == CAST_IDENTIFIER) {
          readCastFeedback(buffer, body, bodySize, lost)
        }
      }
      offset = body + bodySize
    }
    return Feedback(lost, needsKeyFrame)
  }

  private fun readCastFeedback(buffer: ByteBuffer, body: Int, bodySize: Int, lost: MutableList<LostPacket>) {
    // Frame IDs are cut to 8 bits on the wire. A step of 128 or more is an old, late report.
    val step = (buffer.get(body + 12).toInt() - checkpoint.toInt()) and 0xFF
    if (step < 128) checkpoint += step
    val lossCount = buffer.get(body + 13).toInt() and 0xFF
    for (index in 0 until lossCount) {
      val entry = body + 16 + index * 4
      if (entry + 4 > body + bodySize) return
      val frameId = checkpoint + ((buffer.get(entry).toInt() - checkpoint.toInt()) and 0xFF)
      val packetId = buffer.getShort(entry + 1).toInt() and 0xFFFF
      lost += LostPacket(frameId, packetId)
      if (packetId == LostPacket.ALL_PACKETS) continue
      val following = buffer.get(entry + 3).toInt() and 0xFF
      for (bit in 0 until 8) {
        if (following shr bit and 1 == 1) lost += LostPacket(frameId, packetId + 1 + bit)
      }
    }
  }

  private companion object {
    const val PAYLOAD_SPECIFIC = 206
    const val PICTURE_LOSS = 1
    const val CAST_FEEDBACK = 15
    const val CAST_IDENTIFIER = 0x43415354
  }
}
