package com.phonecaster.app

import com.phonecaster.app.cast.CastMessage
import com.phonecaster.app.cast.CastWire
import com.phonecaster.app.cast.FeedbackParser
import com.phonecaster.app.cast.FramePacketizer
import com.phonecaster.app.cast.LostPacket
import com.phonecaster.app.stage.desktopUserAgent
import com.phonecaster.app.stage.startsWithParameterSet
import java.io.IOException
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CastProtocolTest {
  /** Expected bytes come from the Mac test sender, whose stream a real Chromecast played. */
  @Test
  fun packetsMatchTheSenderARealChromecastAccepted() {
    val packetizer = FramePacketizer(96, 654321, ByteArray(16) { it.toByte() }, ByteArray(16) { (100 + it).toByte() })
    val frame = ByteArray(1500) { (it * 7).toByte() }
    val packets = packetizer.packetize(300, isKeyFrame = false, rtpTimestamp = 123456789, frame = frame)
    packets.forEach { it.setSequence(0xABCD) }

    assertEquals(listOf(1419, 119), packets.map { it.bytes.size })
    assertEquals("8060abcd075bcd150009fbf1402c000000012b074b815f5093d85fe6c9835c9b9b788b", packets[0].bytes.take(35).toHex())
    assertEquals("5d4d1dff50898bd6", packets[0].bytes.takeLast(8).toHex())
    assertEquals("80e0abcd075bcd150009fbf1402c000100012bab737b903ccb23b317d0c80bd1b7aed4", packets[1].bytes.take(35).toHex())
    assertEquals("65febbdf708ef8ec", packets[1].bytes.takeLast(8).toHex())
  }

  @Test
  fun controlMessagesSurviveARoundTrip() {
    val message = CastMessage("sender", "receiver-0", "urn:x-cast:test", "{\"text\":\"${"投屏".repeat(100)}\"}")
    assertEquals(message, CastWire.decode(CastWire.encode(message)))
  }

  @Test
  fun truncatedControlMessageIsRejected() {
    val encoded = CastWire.encode(CastMessage("sender", "receiver-0", "urn:x-cast:test", "{}"))
    assertThrows(IOException::class.java) { CastWire.decode(encoded.copyOf(encoded.size - 1)) }
  }

  @Test
  fun feedbackTracksProgressAndLostPackets() {
    val parser = FeedbackParser(STREAM)
    assertEquals(-1, parser.checkpoint)
    parser.parse(feedback(checkpoint = 255), 20)
    assertEquals("nothing received yet", -1, parser.checkpoint)

    val withLoss = feedback(checkpoint = 9, loss = Triple(11, 4, 0b101))
    val report = parser.parse(withLoss, withLoss.size)
    assertEquals(9, parser.checkpoint)
    assertEquals(listOf(LostPacket(11, 4), LostPacket(11, 5), LostPacket(11, 7)), report.lost)
    assertFalse(report.needsKeyFrame)
  }

  @Test
  fun frameNumbersContinuePastTheEightBitLimit() {
    val parser = FeedbackParser(STREAM)
    for (frame in listOf(80, 170, 255, 256, 340, 430, 512)) parser.parse(feedback(frame and 0xFF), 20)
    assertEquals(512, parser.checkpoint)
    parser.parse(feedback(500 and 0xFF), 20)
    assertEquals("a late report must not move it", 512, parser.checkpoint)
  }

  @Test
  fun pictureLossAsksForAKeyFrame() {
    val message = ByteBuffer.allocate(12).put(0x81.toByte()).put(206.toByte()).putShort(2).putInt(1).putInt(STREAM).array()
    assertTrue(FeedbackParser(STREAM).parse(message, message.size).needsKeyFrame)
    assertFalse("meant for the other stream", FeedbackParser(STREAM + 1).parse(message, message.size).needsKeyFrame)
  }

  @Test
  fun feedbackForTheOtherStreamIsIgnored() {
    val parser = FeedbackParser(STREAM + 1)
    parser.parse(feedback(checkpoint = 9), 20)
    assertEquals(-1, parser.checkpoint)
  }

  @Test
  fun addressesAreCheckedAndCompleted() {
    assertEquals("https://example.com/watch?v=1", normalizeUrl(" example.com/watch?v=1 "))
    assertEquals("http://10.0.2.2:8765/index.html", normalizeUrl("http://10.0.2.2:8765/index.html"))
    assertEquals("https://example.com/视频?q=a|b", normalizeUrl("https://example.com/视频?q=a|b"))
    for (bad in listOf("", "hello", "two words.com", "javascript:alert(1)", "file:///etc/hosts", "https://")) {
      assertNull(bad, normalizeUrl(bad))
    }
  }

  @Test
  fun pagesSeeADesktopBrowser() {
    val mobile =
      "Mozilla/5.0 (Linux; Android 16; Pixel 10; wv) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Version/4.0 Chrome/160.0.1.2 Mobile Safari/537.36"
    val desktop = desktopUserAgent(mobile)
    assertTrue(desktop, "Chrome/160.0.1.2 Safari" in desktop)
    assertFalse(desktop, "Mobile" in desktop || "Android" in desktop || "wv" in desktop)
  }

  @Test
  fun parameterSetsAreRecognised() {
    assertTrue(startsWithParameterSet(byteArrayOf(0, 0, 0, 1, 0x67, 1)))
    assertTrue(startsWithParameterSet(byteArrayOf(0, 0, 1, 0x27, 1)))
    assertFalse(startsWithParameterSet(byteArrayOf(0, 0, 0, 1, 0x65, 1)))
    assertFalse(startsWithParameterSet(ByteArray(4)))
  }

  private fun feedback(checkpoint: Int, loss: Triple<Int, Int, Int>? = null): ByteArray {
    val size = if (loss == null) 20 else 24
    val buffer = ByteBuffer.allocate(size)
    buffer.put((0x80 or 15).toByte()).put(206.toByte()).putShort((size / 4 - 1).toShort())
    buffer.putInt(1).putInt(STREAM).put("CAST".toByteArray())
    buffer.put(checkpoint.toByte()).put(if (loss == null) 0 else 1).putShort(400)
    loss?.let { (frame, packet, following) ->
      buffer.put(frame.toByte()).putShort(packet.toShort()).put(following.toByte())
    }
    return buffer.array()
  }

  @Test
  fun sharedTextMayContainATitle() {
    assertEquals("https://example.com/watch?v=1&t=2", sharedUrl("https://example.com/watch?v=1&t=2"))
    assertEquals("https://example.com/a", sharedUrl("一个标题 https://example.com/a\n来自浏览器"))
    assertEquals("https://example.com/a", sharedUrl("《标题》https://example.com/a，快来看"))
    assertEquals(null, sharedUrl("没有网址"))
    assertEquals(null, sharedUrl("javascript:alert(1) file:///sdcard/x"))
  }

  private fun List<Byte>.toHex() = joinToString("") { "%02x".format(it) }

  private companion object {
    const val STREAM = 2
  }
}
