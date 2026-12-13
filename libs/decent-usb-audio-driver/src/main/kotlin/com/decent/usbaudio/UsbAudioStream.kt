package com.decent.usbaudio

import android.util.Log

/**
 * JNI handle for a direct USB audio output stream (PCM, DoP & Native DSD).
 */
class UsbAudioStream(
    fd: Int,
    interfaceId: Int,
    endpointOut: Int,
    endpointFeedback: Int,
    sampleRate: Int,
    channelCount: Int,
    bitDepth: Int,
    maxPacketSize: Int
) {

    var nativeHandle: Long = 0L
        private set

    @Volatile
    private var isDopMode: Boolean = false

    init {
        nativeHandle = nativeUsbAudioCreate(
            fd, interfaceId, endpointOut, endpointFeedback,
            sampleRate, channelCount, bitDepth, maxPacketSize
        )
        if (nativeHandle == 0L) {
            Log.e(TAG, "nativeUsbAudioCreate returned 0 — check logcat for native errors")
        }
    }

    val isReady: Boolean
        get() = nativeHandle != 0L

    val isAlive: Boolean
        get() = nativeHandle != 0L && nativeIsRunning(nativeHandle)

    val framesWritten: Long
        get() = if (nativeHandle != 0L) nativeGetFramesWritten(nativeHandle) else 0L

    fun setDsdMode(isDsd: Boolean) {
        if (isDsd) {
            isDopMode = false
        }
        if (nativeHandle == 0L) return
        nativeSetDsdMode(nativeHandle, isDsd)
    }

    fun setDopMode(isDop: Boolean) {
        isDopMode = isDop
        if (isDop && nativeHandle != 0L) {
            nativeSetSoftwareGain(nativeHandle, 1.0f)
        }
    }

    fun setAltSetting(altSetting: Int): Boolean {
        if (nativeHandle == 0L) return false
        return nativeUsbAudioSetAltSetting(nativeHandle, altSetting)
    }

    fun setSampleRate(sampleRateHz: Int, clockSourceId: Int = 0): Boolean {
        if (nativeHandle == 0L) return false
        return nativeUsbAudioSetSampleRate(nativeHandle, sampleRateHz, clockSourceId)
    }

    fun setSoftwareGain(gain: Float) {
        if (nativeHandle == 0L) return
        val effectiveGain = if (isDopMode) 1.0f else gain.coerceIn(0f, 1f)
        nativeSetSoftwareGain(nativeHandle, effectiveGain)
    }

    fun start(): Boolean {
        if (nativeHandle == 0L) return false
        return nativeUsbAudioStart(nativeHandle)
    }

    fun write(pcmBuffer: FloatArray) {
        if (nativeHandle == 0L) return
        nativeUsbAudioWrite(nativeHandle, pcmBuffer)
    }

    fun writeRaw(pcmBuffer: ByteArray, encoding: Int) {
        if (nativeHandle == 0L) return
        val inputBitDepth = when (encoding) {
            2 -> 16             // C.ENCODING_PCM_16BIT
            0x15 -> 24          // C.ENCODING_PCM_24BIT
            0x50000000 -> 24    // C.ENCODING_PCM_24BIT_PACKED
            0x16 -> 32          // C.ENCODING_PCM_32BIT
            else -> {
                Log.w(TAG, "writeRaw: unsupported encoding=$encoding")
                return
            }
        }
        nativeUsbAudioWriteRaw(nativeHandle, pcmBuffer, inputBitDepth)
    }

    fun stop() {
        if (nativeHandle == 0L) return
        nativeUsbAudioStop(nativeHandle)
    }

    fun flush() {
        if (nativeHandle == 0L) return
        nativeFlush(nativeHandle)
    }

    fun drainUrbs(): Int {
        if (nativeHandle == 0L) return 0
        return nativeDrainUrbs(nativeHandle)
    }

    fun release() {
        if (nativeHandle == 0L) return
        isDopMode = false
        nativeUsbAudioDestroy(nativeHandle)
        nativeHandle = 0L
        Log.i(TAG, "UsbAudioStream released")
    }

    // JNI declarations

    private external fun nativeUsbAudioCreate(
        fd: Int, interfaceId: Int, endpointOut: Int, endpointFeedback: Int,
        sampleRate: Int, channelCount: Int, bitDepth: Int, maxPacketSize: Int
    ): Long

    private external fun nativeSetDsdMode(handle: Long, isDsd: Boolean)
    private external fun nativeUsbAudioSetAltSetting(handle: Long, altSetting: Int): Boolean
    private external fun nativeUsbAudioSetSampleRate(handle: Long, sampleRateHz: Int, clockSourceId: Int): Boolean
    private external fun nativeSetSoftwareGain(handle: Long, gain: Float)
    private external fun nativeUsbAudioStart(handle: Long): Boolean
    private external fun nativeUsbAudioWrite(handle: Long, pcmBuffer: FloatArray)
    private external fun nativeUsbAudioWriteRaw(handle: Long, pcmBuffer: ByteArray, inputBitDepth: Int)
    private external fun nativeUsbAudioStop(handle: Long)
    private external fun nativeFlush(handle: Long)
    private external fun nativeDrainUrbs(handle: Long): Int
    private external fun nativeUsbAudioDestroy(handle: Long)
    private external fun nativeIsRunning(handle: Long): Boolean
    private external fun nativeGetFramesWritten(handle: Long): Long

    companion object {
        private const val TAG = "UsbAudioStream"

        init {
            System.loadLibrary("decent_usb_audio")
        }

        @JvmStatic
        external fun nativeUsbReset(fd: Int): Int
    }
}
