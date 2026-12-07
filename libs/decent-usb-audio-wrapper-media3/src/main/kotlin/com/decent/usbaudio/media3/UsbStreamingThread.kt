package com.decent.usbaudio.media3

import android.util.Log
import androidx.media3.common.C
import com.decent.usbaudio.UsbAudioStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Dedicated thread for USB audio streaming, decoupled from ExoPlayer's
 * render thread.
 *
 * Supports two buffer types:
 * - [FloatBuffer]: float PCM from FFmpeg (MP3, AAC, FLAC via float path)
 * - [RawBuffer]: raw integer PCM from libFLAC (zero float, true bit-perfect)
 *
 * @param usbStream The native USB audio stream to write to.
 *                  Must only be accessed from the USB thread.
 */
class UsbStreamingThread(private val usbStream: UsbAudioStream) {

    companion object {
        private const val TAG = "UsbStreamingThread"
        private const val QUEUE_CAPACITY = 128
        private const val POLL_TIMEOUT_MS = 100L
    }

    /** Sealed class for type-safe audio buffer queueing. */
    private sealed class AudioBuffer {
        class FloatBuffer(val data: FloatArray) : AudioBuffer()
        class RawBuffer(val data: ByteArray, val encoding: Int) : AudioBuffer()
    }

    private val audioQueue = ArrayBlockingQueue<AudioBuffer>(QUEUE_CAPACITY)

    @Volatile
    private var running = false
    @Volatile
    private var paused = false

    /**
     * Linear software gain (0f..1f) applied just before data is written to USB.
     * 1f = bypass (bit-perfect, samples untouched). Used for DACs without
     * hardware volume control.
     */
    @Volatile
    var gain: Float = 1f
    private var thread: Thread? = null
    private var dropCount = 0

    /** @param startPaused true when ExoPlayer is not playing yet (e.g. prepare() while paused). */
    fun start(startPaused: Boolean = false) {
        paused = startPaused
        running = true
        thread = Thread({
            Log.i(TAG, "USB streaming thread started")
            while (running) {
                if (paused) {
                    Thread.sleep(50)
                    continue
                }
                val qBefore = audioQueue.size
                when (val buf = audioQueue.poll(POLL_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    is AudioBuffer.FloatBuffer -> {
                        val g = gain
                        if (g < 1f) { val d = buf.data; for (i in d.indices) d[i] *= g }
                        usbStream.write(buf.data)
                        if (qBefore <= 1) Log.w(TAG, "Queue nearly empty: $qBefore before write")
                    }
                    is AudioBuffer.RawBuffer -> {
                        val g = gain
                        if (g < 1f) applyGain(buf.data, buf.encoding, g)
                        usbStream.writeRaw(buf.data, buf.encoding)
                        if (qBefore <= 1) Log.w(TAG, "Queue nearly empty: $qBefore before writeRaw")
                    }
                    null -> Log.w(TAG, "Queue EMPTY — poll timeout")
                }
            }
            Log.i(TAG, "USB streaming thread exited")
        }, "UsbStreamingThread").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    /** In-place gain on little-endian integer PCM (16/24/32-bit). */
    private fun applyGain(d: ByteArray, encoding: Int, g: Float) {
        when (encoding) {
            C.ENCODING_PCM_16BIT -> {
                var i = 0
                while (i + 1 < d.size) {
                    val v = ((d[i].toInt() and 0xFF) or (d[i + 1].toInt() shl 8)).toShort().toInt()
                    val o = Math.round(v * g)
                    d[i] = o.toByte(); d[i + 1] = (o shr 8).toByte()
                    i += 2
                }
            }
            C.ENCODING_PCM_24BIT -> {
                var i = 0
                while (i + 2 < d.size) {
                    var v = (d[i].toInt() and 0xFF) or ((d[i + 1].toInt() and 0xFF) shl 8) or (d[i + 2].toInt() shl 16)
                    v = Math.round(v * g)
                    d[i] = v.toByte(); d[i + 1] = (v shr 8).toByte(); d[i + 2] = (v shr 16).toByte()
                    i += 3
                }
            }
            C.ENCODING_PCM_32BIT -> {
                var i = 0
                while (i + 3 < d.size) {
                    val v = (d[i].toInt() and 0xFF) or ((d[i + 1].toInt() and 0xFF) shl 8) or
                            ((d[i + 2].toInt() and 0xFF) shl 16) or (d[i + 3].toInt() shl 24)
                    val o = (v.toDouble() * g).toLong().toInt()
                    d[i] = o.toByte(); d[i + 1] = (o shr 8).toByte()
                    d[i + 2] = (o shr 16).toByte(); d[i + 3] = (o shr 24).toByte()
                    i += 4
                }
            }
        }
    }

    /** Enqueue float PCM (FFmpeg path). Non-blocking, drop-oldest on full. */
    fun enqueue(floatBuf: FloatArray) {
        val buf = AudioBuffer.FloatBuffer(floatBuf)
        if (!audioQueue.offer(buf)) {
            audioQueue.poll()
            audioQueue.offer(buf)
            dropCount++
            if (dropCount <= 3 || dropCount % 100 == 0) {
                Log.w(TAG, "Queue full, dropped buffer #$dropCount")
            }
        }
    }

    /** Enqueue raw integer PCM (libFLAC path). Non-blocking, drop-oldest on full. */
    fun enqueueRaw(rawBytes: ByteArray, encoding: Int) {
        val buf = AudioBuffer.RawBuffer(rawBytes, encoding)
        if (!audioQueue.offer(buf)) {
            audioQueue.poll()
            audioQueue.offer(buf)
            dropCount++
            if (dropCount <= 3 || dropCount % 100 == 0) {
                Log.w(TAG, "Queue full, dropped raw buffer #$dropCount")
            }
        }
    }

    fun pauseStreaming() { paused = true }
    fun resumeStreaming() { paused = false }

    fun hasPendingData(): Boolean = !audioQueue.isEmpty()

    fun queueSize(): Int = audioQueue.size

    fun flush() {
        audioQueue.clear()
    }

    fun stop() {
        running = false
        audioQueue.clear()
        thread?.join(2000)
        thread = null
    }
}
