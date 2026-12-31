package com.phonecaster.app.stage

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Process
import java.io.IOException
import kotlin.concurrent.thread
import kotlin.math.abs

/** Records only the sound this app itself plays (the web page) and encodes it as Opus. */
class AudioCapture(
  private val projection: MediaProjection,
  private val onPacket: (data: ByteArray, samplePosition: Long, captureNanos: Long) -> Unit,
  private val onFailed: (Exception) -> Unit,
) {
  @Volatile private var stopped = false

  fun start() {
    thread(name = "audio-capture", isDaemon = true) {
      Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
      try {
        run()
      } catch (error: Exception) {
        if (!stopped) onFailed(error)
      }
    }
  }

  fun stop() {
    stopped = true
  }

  // The caller asks for RECORD_AUDIO before it gets a projection.
  @SuppressLint("MissingPermission")
  private fun run() {
    val format =
      AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(SAMPLE_RATE)
        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
        .build()
    val ownSound =
      AudioPlaybackCaptureConfiguration.Builder(projection).addMatchingUid(Process.myUid()).build()
    val recorder =
      AudioRecord.Builder()
        .setAudioFormat(format)
        .setBufferSizeInBytes(FRAME_BYTES * 8)
        .setAudioPlaybackCaptureConfig(ownSound)
        .build()
    val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
    try {
      val encoderFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, SAMPLE_RATE, 2)
      encoderFormat.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
      encoderFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME_BYTES)
      encoder.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
      encoder.start()
      recorder.startRecording()
      encodeLoop(recorder, encoder)
    } finally {
      runCatching { recorder.stop() }
      recorder.release()
      runCatching { encoder.stop() }
      encoder.release()
    }
  }

  private fun encodeLoop(recorder: AudioRecord, encoder: MediaCodec) {
    val pcm = ByteArray(FRAME_BYTES)
    val info = MediaCodec.BufferInfo()
    var position = 0L
    while (!stopped) {
      var filled = 0
      while (filled < pcm.size && !stopped) {
        val count = recorder.read(pcm, filled, pcm.size - filled)
        if (count < 0) throw IOException("Recording failed with code $count")
        filled += count
      }
      if (stopped) return
      val startNanos = startOfRecording(recorder, position + FRAME_SAMPLES)

      val input = encoder.dequeueInputBuffer(ENCODER_TIMEOUT_MICROS)
      if (input >= 0) {
        encoder.getInputBuffer(input)?.put(pcm)
        encoder.queueInputBuffer(input, 0, pcm.size, position * 1_000_000 / SAMPLE_RATE, 0)
      }
      position += FRAME_SAMPLES

      while (true) {
        val output = encoder.dequeueOutputBuffer(info, 0)
        if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
        if (output < 0) break
        val packet = ByteArray(info.size)
        encoder.getOutputBuffer(output)?.apply {
          position(info.offset)
          get(packet)
        }
        encoder.releaseOutputBuffer(output, false)
        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 || packet.isEmpty()) continue
        // Encoder times are in microseconds; whole 20 ms packets make this exact again.
        val packetPosition = (info.presentationTimeUs + 10_000) / 20_000 * FRAME_SAMPLES
        onPacket(packet, packetPosition, startNanos + packetPosition * 1_000_000_000 / SAMPLE_RATE)
      }
    }
  }

  /** The nanoTime at which sample 0 was recorded, given that [samplesRead] have been read by now. */
  private fun startOfRecording(recorder: AudioRecord, samplesRead: Long): Long {
    val estimate = System.nanoTime() - samplesRead * 1_000_000_000 / SAMPLE_RATE
    val stamp = AudioTimestamp()
    if (recorder.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) != AudioRecord.SUCCESS) return estimate
    val measured = stamp.nanoTime - stamp.framePosition * 1_000_000_000 / SAMPLE_RATE
    return if (abs(measured - estimate) < MAX_CLOCK_ERROR_NANOS) measured else estimate
  }

  private companion object {
    const val SAMPLE_RATE = 48_000
    const val FRAME_SAMPLES = 960
    const val FRAME_BYTES = FRAME_SAMPLES * 4
    const val BIT_RATE = 128_000
    const val ENCODER_TIMEOUT_MICROS = 20_000L
    const val MAX_CLOCK_ERROR_NANOS = 300_000_000L
  }
}
