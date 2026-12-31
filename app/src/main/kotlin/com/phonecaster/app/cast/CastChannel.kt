package com.phonecaster.app.cast

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import org.json.JSONObject

data class CastMessage(
  val source: String,
  val destination: String,
  val namespace: String,
  val payload: String,
)

/** The protobuf encoding of CastMessage, limited to the text messages this app needs. */
object CastWire {
  fun encode(message: CastMessage): ByteArray {
    val output = ByteArrayOutputStream()
    writeVarint(output, 1 shl 3)
    writeVarint(output, 0)
    writeText(output, 2, message.source)
    writeText(output, 3, message.destination)
    writeText(output, 4, message.namespace)
    writeVarint(output, 5 shl 3)
    writeVarint(output, 0)
    writeText(output, 6, message.payload)
    return output.toByteArray()
  }

  fun decode(bytes: ByteArray): CastMessage {
    val texts = HashMap<Int, String>()
    var offset = 0

    fun readVarint(): Long {
      var value = 0L
      var shift = 0
      while (true) {
        if (offset >= bytes.size || shift > 63) throw IOException("Malformed Cast message")
        val current = bytes[offset++].toInt()
        value = value or ((current and 0x7F).toLong() shl shift)
        if (current and 0x80 == 0) return value
        shift += 7
      }
    }

    while (offset < bytes.size) {
      val key = readVarint().toInt()
      when (key and 7) {
        0 -> readVarint()
        2 -> {
          val length = readVarint()
          if (length < 0 || length > bytes.size - offset) throw IOException("Malformed Cast message")
          texts[key shr 3] = String(bytes, offset, length.toInt(), Charsets.UTF_8)
          offset += length.toInt()
        }
        else -> throw IOException("Unexpected field type in Cast message")
      }
    }
    return CastMessage(texts[2].orEmpty(), texts[3].orEmpty(), texts[4].orEmpty(), texts[6].orEmpty())
  }

  private fun writeVarint(output: ByteArrayOutputStream, value: Int) {
    var rest = value
    while (rest and 0x7F.inv() != 0) {
      output.write((rest and 0x7F) or 0x80)
      rest = rest ushr 7
    }
    output.write(rest)
  }

  private fun writeText(output: ByteArrayOutputStream, field: Int, text: String) {
    val raw = text.toByteArray(Charsets.UTF_8)
    writeVarint(output, (field shl 3) or 2)
    writeVarint(output, raw.size)
    output.write(raw)
  }
}

/** The TLS control connection to a Cast device. Heartbeats are answered here. */
class CastChannel private constructor(private val socket: SSLSocket) {
  private val output = DataOutputStream(socket.outputStream)
  private val inbox = LinkedBlockingQueue<CastMessage>()

  @Volatile private var listener: ((CastMessage) -> Unit)? = null
  @Volatile private var closedListener: (() -> Unit)? = null
  @Volatile private var closing = false

  init {
    thread(name = "cast-channel", isDaemon = true) { readLoop() }
  }

  fun connectTo(destination: String) =
    send(destination, CONNECTION_NAMESPACE, JSONObject().put("type", "CONNECT"))

  fun send(destination: String, namespace: String, payload: JSONObject) {
    val body = CastWire.encode(CastMessage(SENDER_ID, destination, namespace, payload.toString()))
    synchronized(output) {
      output.writeInt(body.size)
      output.write(body)
      output.flush()
    }
  }

  /** Waits until [select] returns something for an incoming payload, or returns null on timeout. */
  fun <Result : Any> await(timeoutMillis: Long, select: (JSONObject) -> Result?): Result? {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    while (true) {
      val message = inbox.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) ?: return null
      if (message === END_OF_STREAM) throw IOException("The Cast device closed the connection")
      select(JSONObject(message.payload))?.let { return it }
    }
  }

  /** From now on messages go to [onMessage] instead of [await]. */
  fun listen(onMessage: (CastMessage) -> Unit, onClosed: () -> Unit) {
    closedListener = onClosed
    listener = onMessage
  }

  fun close() {
    closing = true
    runCatching { socket.close() }
  }

  private fun readLoop() {
    try {
      val input = DataInputStream(socket.inputStream)
      while (true) {
        val length = input.readInt()
        if (length !in 1..MAX_MESSAGE_SIZE) throw IOException("Unexpected message size $length")
        val message = CastWire.decode(ByteArray(length).also(input::readFully))
        if (message.namespace == HEARTBEAT_NAMESPACE) {
          if (JSONObject(message.payload).optString("type") == "PING") {
            send(message.source, HEARTBEAT_NAMESPACE, JSONObject().put("type", "PONG"))
          }
          continue
        }
        listener?.invoke(message) ?: inbox.put(message)
      }
    } catch (error: Exception) {
      inbox.put(END_OF_STREAM)
      if (!closing) closedListener?.invoke()
    }
  }

  companion object {
    const val CONNECTION_NAMESPACE = "urn:x-cast:com.google.cast.tp.connection"
    const val HEARTBEAT_NAMESPACE = "urn:x-cast:com.google.cast.tp.heartbeat"
    const val RECEIVER_NAMESPACE = "urn:x-cast:com.google.cast.receiver"
    const val WEBRTC_NAMESPACE = "urn:x-cast:com.google.cast.webrtc"
    const val PLATFORM_RECEIVER = "receiver-0"
    private const val SENDER_ID = "sender-phonecaster"
    private const val PORT = 8009
    private const val TIMEOUT_MILLIS = 5000
    private const val MAX_MESSAGE_SIZE = 1 shl 20
    private val END_OF_STREAM = CastMessage("", "", "", "{}")

    fun connect(host: String): CastChannel {
      val plainSocket = Socket()
      try {
        plainSocket.connect(InetSocketAddress(host, PORT), TIMEOUT_MILLIS)
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf(DeviceCertificateTrust), SecureRandom())
        val secureSocket =
          context.socketFactory.createSocket(plainSocket, host, PORT, true) as SSLSocket
        secureSocket.soTimeout = TIMEOUT_MILLIS
        secureSocket.startHandshake()
        secureSocket.soTimeout = 0
        return CastChannel(secureSocket)
      } catch (error: Exception) {
        runCatching { plainSocket.close() }
        throw error
      }
    }
  }

  /**
   * Cast devices on the local network present self-signed certificates, so there is no public CA to
   * check them against. Used only for this connection, never for web pages.
   */
  @Suppress("CustomX509TrustManager")
  private object DeviceCertificateTrust : X509TrustManager {
    @Suppress("TrustAllX509TrustManager")
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit

    @Suppress("TrustAllX509TrustManager")
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
  }
}
