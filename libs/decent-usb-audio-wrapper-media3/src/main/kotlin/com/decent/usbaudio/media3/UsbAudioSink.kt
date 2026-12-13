package com.decent.usbaudio.media3

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import com.decent.usbaudio.NativeAudioEngine
import com.decent.usbaudio.UsbAudioDevice
import com.decent.usbaudio.UsbAudioStream
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * ExoPlayer [androidx.media3.exoplayer.audio.AudioSink] that sends PCM, DoP, and Native DSD
 * directly to a USB Audio Class 2.0 DAC via isochronous transfers, bypassing the entire
 * Android audio stack (AudioFlinger, AudioTrack, AAudio).
 */
@OptIn(UnstableApi::class)
class UsbAudioSink(
    private val delegate: DefaultAudioSink,
    private val context: Context,
    private val config: UsbAudioSinkConfig = UsbAudioSinkConfig()
) : ForwardingAudioSink(delegate) {

    @Volatile
    private var trackBitDepth: Int = 0

    private fun encodingToBitDepth(encoding: Int): Int = when (encoding) {
        C.ENCODING_PCM_16BIT -> 16
        C.ENCODING_PCM_24BIT -> 24
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 32
        else -> 0
    }

    @Volatile
    var isNativeEngineActive: Boolean = false
        private set

    private var currentTrackPath: String? = null

    private fun cleanupFinishedEngine(): Boolean {
        val engine = nativeEngine
        if (engine != null && !engine.isRunning) {
            engine.destroy()
            nativeEngine = null
            isNativeEngineActive = false
            activeEnginePath = null
            trackBitDepth = 0
            windowOffsetUs = -1L
            usbStartMediaTimeNeedsInit = true
            Log.i(TAG, "cleanupFinishedEngine: old engine cleared")

            if (hasDeferredConfig) {
                Log.i(TAG, "cleanupFinishedEngine: applying deferred config rate=$deferredRate")
                configureUsbBitPerfect(deferredRate, deferredChannels, deferredEncoding)
                hasDeferredConfig = false
            }
            return true
        }
        return false
    }

    private fun createEngineIfNeeded() {
        if (nativeEngine?.isRunning == true) return
        val stream = usbAudioStream
        if (stream != null && stream.isAlive) {
            val old = nativeEngine
            if (old != null && !old.isRunning) {
                old.destroy()
                nativeEngine = null
                activeEnginePath = null
            }
            if (nativeEngine == null) {
                startNativeEngineIfFlac(stream)
                val engine = nativeEngine
                if (engine != null) {
                    if (!usbStartMediaTimeNeedsInit && windowOffsetUs >= 0) {
                        val seekPosUs = maxOf(0L, initialPlayerPositionUs)
                        engine.seek(seekPosUs)
                        if (isPlaying) engine.resume()
                        engineNeedsInitialSeek = false
                        isNativeEngineActive = true
                        Log.i(TAG, "createEngineIfNeeded: immediate seek to ${seekPosUs / 1_000_000}s (playing=$isPlaying)")
                    } else {
                        isNativeEngineActive = false
                    }
                }
                Log.i(TAG, "createEngineIfNeeded: engine=${nativeEngine != null}")
            }
        }
    }

    private var usbAudioStream: UsbAudioStream? = null
    private val usbAudioDevice = UsbAudioDevice.getInstance(context)
    private var usbStreamingThread: UsbStreamingThread? = null

    @Volatile
    private var nativeEngine: NativeAudioEngine? = null
    private val engineLock = Any()

    private var currentEncoding: Int = C.ENCODING_PCM_16BIT
    private var currentSampleRate: Int = 0
    private var currentChannelCount: Int = 0
    private var currentIsNativeDsd: Boolean = false
    private var currentIsDop: Boolean = false
    private var pendingVolume: Float = 1f
    private var delegateMuted: Boolean = false
    private var handleBufferCallCount: Long = 0

    private var usbStartMediaTimeUs: Long = 0L

    @Volatile
    private var usbStartMediaTimeNeedsInit: Boolean = true
    private var usbStartFramesWritten: Long = 0L
    private var handledEndOfStream: Boolean = false

    @Volatile
    private var windowOffsetUs: Long = -1L

    @Volatile
    private var engineNeedsInitialSeek: Boolean = false

    @Volatile
    private var pendingSeekTargetUs: Long = -1L

    @Volatile
    private var postSeekDropCount: Int = 0

    private var activeEnginePath: String? = null

    private val QUEUE_BACKPRESSURE_THRESHOLD = 16
    private val DSD_QUEUE_BACKPRESSURE_THRESHOLD = 12

    private fun backpressureThreshold(): Int =
        if (currentIsNativeDsd || currentIsDop) DSD_QUEUE_BACKPRESSURE_THRESHOLD
        else if (currentSampleRate > 96000) 8 else QUEUE_BACKPRESSURE_THRESHOLD

    @Volatile
    private var isPlaying = false

    // ── DAC volume ──────────────────────────────────────────────────

    val isUsbOutputActive: Boolean
        get() = config.bitPerfectEnabled && usbAudioStream?.isAlive == true

    var hasHardwareVolume: Boolean = false
        private set

    @Volatile
    private var dacVolumePercent: Int = 100

    /** Linear gain for DACs without hardware volume. 100%, Native DSD, or DoP = 1f (bit-exact bypass). */
    private fun softwareGain(): Float {
        if (hasHardwareVolume || currentIsNativeDsd || currentIsDop) return 1f
        val p = dacVolumePercent.coerceIn(0, 100) / 100f
        return if (p >= 1f) 1f else p * p
    }

    fun setDacVolume(percent: Int) {
        dacVolumePercent = percent.coerceIn(0, 100)
        applyDacVolume()
    }

    private fun applyDacVolume() {
        hasHardwareVolume = usbAudioDevice.hasHardwareVolume
        if (hasHardwareVolume) usbAudioDevice.setHardwareVolumePercent(dacVolumePercent)
        val g = softwareGain()
        usbStreamingThread?.gain = g
        nativeEngine?.setGain(g)
    }

    private var deferredRate: Int = 0
    private var deferredChannels: Int = 0
    private var deferredEncoding: Int = 0
    private var hasDeferredConfig: Boolean = false

    override fun supportsFormat(format: Format): Boolean {
        if (format.codecs == CODEC_DSD_NATIVE) {
            if (!config.bitPerfectEnabled || format.channelCount != 2 || format.sampleRate <= 0) {
                return false
            }
            val device = usbAudioDevice.findUsbAudioDevice() ?: return false
            if (!usbAudioDevice.hasPermission(device)) return false
            val dsdBitRate = format.sampleRate * 32
            // Selalu validasi lewat openDevice: cache lama bisa milik DAC yang sudah dicabut.
            usbAudioDevice.openDevice(device) ?: return false
            return usbAudioDevice.findDsdAltSetting(dsdBitRate) != null
        }
        if (format.codecs == CODEC_DSD_DOP) {
            if (!config.bitPerfectEnabled || format.channelCount != 2 || format.sampleRate <= 0) {
                return false
            }
            val device = usbAudioDevice.findUsbAudioDevice() ?: return false
            if (!usbAudioDevice.hasPermission(device)) return false
            val info = usbAudioDevice.openDevice(device) ?: return false
            return info.bestBitDepth >= 24 && usbAudioDevice.isSampleRateSupported(format.sampleRate)
        }
        val mime = format.sampleMimeType
        if (mime == MIME_DSD_LSBF_PLANAR || mime == MIME_DSD_MSBF_PLANAR) {
            if (!config.bitPerfectEnabled || format.channelCount != 2 || format.sampleRate <= 0) {
                return false
            }
            val device = usbAudioDevice.findUsbAudioDevice() ?: return false
            if (!usbAudioDevice.hasPermission(device)) return false
            val info = usbAudioDevice.openDevice(device) ?: return false
            val hasNative = usbAudioDevice.findDsdAltSetting(format.sampleRate) != null
            val dopRate = format.sampleRate / 16
            val hasDop = info.bestBitDepth >= 24 && dopRate > 0 && usbAudioDevice.isSampleRateSupported(dopRate)
            return hasNative || hasDop
        }
        if (mime == MimeTypes.AUDIO_RAW && config.bitPerfectEnabled && format.sampleRate > 0) {
            val device = usbAudioDevice.findUsbAudioDevice()
            if (device != null && usbAudioDevice.hasPermission(device)) {
                usbAudioDevice.openDevice(device)
                return usbAudioDevice.isSampleRateSupported(format.sampleRate)
            }
        }
        return super.supportsFormat(format)
    }

    private fun failIfDsdPassthrough(isDsdPassthrough: Boolean, format: Format) {
        if (isDsdPassthrough) {
            Log.e(TAG, "DSD native/DoP butuh DAC USB aktif — ditolak agar tidak bocor ke speaker")
            throw AudioSink.ConfigurationException("DSD native/DoP requires an active USB DAC", format)
        }
    }

    /** True jika format yang sedang dikonfigurasi adalah DSD native/DoP (butuh stream USB). */
    private var configuredForDsdPassthrough: Boolean = false

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        configuredForDsdPassthrough =
            inputFormat.codecs == CODEC_DSD_NATIVE || inputFormat.codecs == CODEC_DSD_DOP
        val enc = inputFormat.pcmEncoding
        if (enc != Format.NO_VALUE) currentEncoding = enc

        if (nativeEngine?.isRunning == true) {
            val trackChanged = currentTrackPath != activeEnginePath
            if (!trackChanged) {
                if (inputFormat.sampleRate != currentSampleRate || inputFormat.channelCount != currentChannelCount) {
                    deferredRate = inputFormat.sampleRate
                    deferredChannels = inputFormat.channelCount
                    deferredEncoding = enc
                    hasDeferredConfig = true
                    Log.i(TAG, "configure: engine running, pre-buffer — deferred rate=${inputFormat.sampleRate}")
                } else {
                    Log.i(TAG, "configure: engine running, same rate — keeping alive")
                }
                super.configure(inputFormat, specifiedBufferSize, outputChannels)
                muteDelegateIfNeeded()
                return
            }
            Log.i(TAG, "configure: track changed, destroying engine")
        }

        val oldEngine = nativeEngine
        if (oldEngine != null) {
            oldEngine.stop()
            oldEngine.destroy()
            nativeEngine = null
            isNativeEngineActive = false
            activeEnginePath = null
            Log.i(TAG, "configure: destroyed old engine")
        }

        trackBitDepth = encodingToBitDepth(currentEncoding)
        handleBufferCallCount = 0
        val sr = inputFormat.sampleRate.takeIf { it > 0 }
        val ch = inputFormat.channelCount.takeIf { it > 0 }
        val isNativeDsdRequest = inputFormat.codecs == CODEC_DSD_NATIVE
        val isDopRequest = inputFormat.codecs == CODEC_DSD_DOP
        val isDsdPassthrough = isNativeDsdRequest || isDopRequest
        val dsdBitRate = if (isNativeDsdRequest) inputFormat.sampleRate * 32 else 0

        Log.i(TAG, "configure: pcmEncoding=${when(enc) {
            C.ENCODING_PCM_FLOAT -> "FLOAT"; C.ENCODING_PCM_16BIT -> "16BIT"
            C.ENCODING_PCM_24BIT -> "24BIT"; C.ENCODING_PCM_32BIT -> "32BIT"
            else -> "UNKNOWN($enc)"
        }} rate=${inputFormat.sampleRate} ch=${inputFormat.channelCount} nativeDsd=$isNativeDsdRequest dop=$isDopRequest")

        if (config.bitPerfectEnabled && sr != null && ch != null) {
            val device = usbAudioDevice.findUsbAudioDevice()
            if (device != null && usbAudioDevice.hasPermission(device)) {
                configureUsbBitPerfect(sr, ch, enc, isNativeDsdRequest, dsdBitRate, isDopRequest)
                if (usbAudioStream?.isAlive == true) {
                    windowOffsetUs = -1L
                    usbStartMediaTimeNeedsInit = true
                    postSeekDropCount = 0
                    if (config.forceRouteToSpeaker) forceMediaToSpeaker()
                    val delegateFormat = if (isDsdPassthrough || inputFormat.sampleRate > 192000) {
                        inputFormat.buildUpon()
                            .setSampleRate(48000)
                            .setCodecs(null)
                            .build()
                    } else {
                        inputFormat
                    }
                    super.configure(delegateFormat, specifiedBufferSize, outputChannels)
                    muteDelegateIfNeeded()
                    Log.i(TAG, "Delegate configured (muted, routed to speaker)")
                    return
                }
                // Stream USB gagal dibuat (mis. rate tidak didukung DAC).
                failIfDsdPassthrough(isDsdPassthrough, inputFormat)
                // PCM biasa: jangan bisukan delegate, biarkan audio sistem yang bunyi.
                Log.w(TAG, "USB bit-perfect tidak aktif untuk rate=$sr — fallback ke audio sistem")
                clearForcedRouting()
                unmuteDelegateIfNeeded()
            } else if (device != null) {
                Log.w(TAG, "USB DAC found but no permission")
            }
        }

        // Tanpa jalur USB, bit DSD mentah/DoP tidak boleh sampai ke speaker (hissing keras).
        failIfDsdPassthrough(isDsdPassthrough, inputFormat)

        super.configure(inputFormat, specifiedBufferSize, outputChannels)

        if (usbAudioStream != null && !config.bitPerfectEnabled) {
            releaseUsbStream()
        }
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int
    ): Boolean {
        val stream = usbAudioStream
        if (config.bitPerfectEnabled && stream?.isAlive == true) {
            muteDelegateIfNeeded()

            if (nativeEngine == null && usbStreamingThread == null) {
                startNativeEngineIfFlac(stream)
            }

            if (usbStartMediaTimeNeedsInit) {
                val seekTarget = pendingSeekTargetUs
                if (seekTarget >= 0L && windowOffsetUs >= 0L) {
                    val relativePosUs = presentationTimeUs - windowOffsetUs
                    if (abs(relativePosUs - seekTarget) > 400_000L) {
                        if (postSeekDropCount < 6) {
                            postSeekDropCount++
                            buffer.position(buffer.limit())
                            return true
                        } else {
                            Log.w(TAG, "Recalibrating windowOffset after seek: old=$windowOffsetUs new=${presentationTimeUs - seekTarget}")
                            windowOffsetUs = presentationTimeUs - seekTarget
                        }
                    }
                }
                postSeekDropCount = 0
                pendingSeekTargetUs = -1L
                usbStartMediaTimeUs = maxOf(0L, presentationTimeUs)
                usbStartFramesWritten = stream.framesWritten
                usbStartMediaTimeNeedsInit = false
                if (windowOffsetUs < 0) {
                    windowOffsetUs = presentationTimeUs - initialPlayerPositionUs
                }
                Log.i(TAG, "startMediaTimeUs=$usbStartMediaTimeUs windowOffset=$windowOffsetUs initialPos=${initialPlayerPositionUs / 1000}ms")

                val engine = nativeEngine
                if (engine != null && windowOffsetUs >= 0) {
                    val flacPositionUs = presentationTimeUs - windowOffsetUs
                    if (flacPositionUs >= 0) {
                        engine.seek(flacPositionUs)
                        if (isPlaying) engine.resume()
                        engineNeedsInitialSeek = false
                        Log.i(TAG, "Native engine seek to ${flacPositionUs / 1_000_000}s (playing=$isPlaying)")
                    }
                }
                if (nativeEngine?.isRunning == true) {
                    isNativeEngineActive = true
                }
            }

            val engine = nativeEngine
            if (engine != null) {
                if (engine.isRunning) {
                    if (engineNeedsInitialSeek) {
                        if (windowOffsetUs < 0) {
                            windowOffsetUs = presentationTimeUs - initialPlayerPositionUs
                        }
                        val flacPositionUs = maxOf(0L, presentationTimeUs - windowOffsetUs)
                        engine.seek(flacPositionUs)
                        if (isPlaying) engine.resume()
                        engineNeedsInitialSeek = false
                        isNativeEngineActive = true
                        Log.i(TAG, "Native engine late seek to ${flacPositionUs / 1_000_000}s (playing=$isPlaying)")
                    }
                    buffer.position(buffer.limit())
                    return true
                }
                Log.i(TAG, "Native engine finished — cleaning up for next track")
                engine.destroy()
                nativeEngine = null
                isNativeEngineActive = false
                activeEnginePath = null
                trackBitDepth = 0
                windowOffsetUs = -1L
                usbStartMediaTimeNeedsInit = true
                buffer.position(buffer.limit())
                return true
            }

            val thread = usbStreamingThread ?: return true

            if (thread.queueSize() >= backpressureThreshold()) {
                return false
            }

            handleBufferCallCount++
            val snapshot: ByteBuffer = buffer.slice().order(buffer.order())

            if (currentEncoding == C.ENCODING_PCM_FLOAT) {
                val totalSamples = snapshot.remaining() / 4
                if (totalSamples > 0) {
                    val floatBuf = FloatArray(totalSamples)
                    snapshot.asFloatBuffer().get(floatBuf)
                    if (handleBufferCallCount <= 3) {
                        Log.i(TAG, "handleBuffer #$handleBufferCallCount: FLOAT samples=$totalSamples")
                    }
                    thread.enqueue(floatBuf)
                }
            } else {
                val remaining = snapshot.remaining()
                if (remaining > 0) {
                    val rawBytes = ByteArray(remaining)
                    snapshot.get(rawBytes)
                    if (handleBufferCallCount <= 3) {
                        val bps = PcmUtils.bytesPerSample(currentEncoding)
                        Log.i(TAG, "handleBuffer #$handleBufferCallCount: RAW ${bps*8}bit bytes=$remaining isDsd=$currentIsNativeDsd isDop=$currentIsDop")
                    }
                    thread.enqueueRaw(rawBytes, currentEncoding)
                }
            }

            buffer.position(buffer.limit())
            return true
        }

        if (configuredForDsdPassthrough) {
            // Stream USB sudah mati (mis. DAC dicabut saat native DSD/DoP) tapi player belum
            // dibangun ulang: buffer ini berisi bit DSD mentah. Jangan teruskan ke delegate
            // (akan terdengar sebagai noise keras di speaker); buang sampai format berganti.
            buffer.position(buffer.limit())
            return true
        }

        unmuteDelegateIfNeeded()
        val accepted = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        if (accepted && pendingSeekTargetUs >= 0L) {
            pendingSeekTargetUs = -1L
            postSeekDropCount = 0
        }
        return accepted
    }

    // ── Position tracking via USB framesWritten ────────────────────────

    private var posLogCount = 0L
    private var engineEndNotified = false

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        if (config.bitPerfectEnabled) {
            val streamAlive = usbAudioStream?.isAlive == true
            val engine = nativeEngine
            val engineCreated = engine?.isCreated == true

            if (++posLogCount % 500 == 1L) {
                Log.i(TAG, "getPositionUs: streamAlive=$streamAlive engine=$engineCreated " +
                        "running=${engine?.isRunning} window=$windowOffsetUs enginePos=${engine?.getPositionUs()}")
            }

            if (engine != null && !engine.isRunning && !engineEndNotified) {
                engineEndNotified = true
                Log.i(TAG, "Engine finished — advancing to next track")
                val p = attachedPlayer
                if (p != null) {
                    Handler(Looper.getMainLooper()).post {
                        if (p.hasNextMediaItem()) {
                            p.seekToNextMediaItem()
                        } else {
                            p.pause()
                        }
                    }
                }
            }

            if (streamAlive && engineCreated && windowOffsetUs >= 0) {
                if (engineNeedsInitialSeek) return AudioSink.CURRENT_POSITION_NOT_SET
                return windowOffsetUs + engine!!.getPositionUs()
            }

            if (streamAlive) {
                if (usbStartMediaTimeNeedsInit) return AudioSink.CURRENT_POSITION_NOT_SET
                val totalFrames = usbAudioStream?.framesWritten ?: 0L
                val trackFrames = (totalFrames - usbStartFramesWritten).coerceAtLeast(0L)
                return if (currentSampleRate > 0) {
                    usbStartMediaTimeUs + trackFrames * C.MICROS_PER_SECOND / currentSampleRate
                } else AudioSink.CURRENT_POSITION_NOT_SET
            }
        }
        if (pendingSeekTargetUs >= 0L) {
            return AudioSink.CURRENT_POSITION_NOT_SET
        }
        return super.getCurrentPositionUs(sourceEnded)
    }

    override fun isEnded(): Boolean {
        if (config.bitPerfectEnabled) {
            val engine = nativeEngine
            if (engine != null && engine.isRunning) return false
            if (engine != null && !engine.isRunning) return true
        }
        return super.isEnded()
    }

    override fun hasPendingData(): Boolean {
        if (config.bitPerfectEnabled) {
            if (nativeEngine?.isRunning == true) return true
            if (usbStreamingThread?.hasPendingData() == true) return true
        }
        return super.hasPendingData()
    }

    override fun playToEndOfStream() {
        handledEndOfStream = true
        super.playToEndOfStream()
    }

    override fun play() {
        super.play()
        isPlaying = true
        val resumed = if (!engineNeedsInitialSeek) { nativeEngine?.resume(); true } else false
        usbStreamingThread?.resumeStreaming()
        Log.i(TAG, "play() needsSeek=$engineNeedsInitialSeek resumed=$resumed")
    }

    override fun pause() {
        isPlaying = false
        if (!engineNeedsInitialSeek) nativeEngine?.pause()
        usbStreamingThread?.pauseStreaming()
        super.pause()
    }

    override fun setVolume(volume: Float) {
        pendingVolume = volume
        if (config.bitPerfectEnabled && usbAudioStream?.isAlive == true) {
            muteDelegateIfNeeded()
        } else {
            unmuteDelegateIfNeeded()
        }
    }

    override fun flush() {
        super.flush()
        usbStreamingThread?.flush()
        usbAudioStream?.flush()
        usbStartFramesWritten = usbAudioStream?.framesWritten ?: 0L
        usbStartMediaTimeNeedsInit = true
        postSeekDropCount = 0
        handledEndOfStream = false
        if (nativeEngine?.isRunning == true) {
            engineNeedsInitialSeek = true
            isNativeEngineActive = false
        }
    }

    override fun reset() {
        pendingSeekTargetUs = -1L
        pendingDiscontinuityPositionUs = -1L
        postSeekDropCount = 0
        super.reset()
    }

    override fun release() {
        releaseUsbStream()
        super.release()
    }

    // ── USB bit-perfect configuration (PCM, DoP & Native DSD) ─────────

    private fun configureUsbBitPerfect(
        sampleRate: Int,
        channelCount: Int,
        encoding: Int,
        isNativeDsd: Boolean = false,
        dsdBitRate: Int = 0,
        isDop: Boolean = false,
        retried: Boolean = false
    ) {
        if (sampleRate == currentSampleRate &&
            channelCount == currentChannelCount &&
            isNativeDsd == currentIsNativeDsd &&
            usbAudioStream?.isAlive == true
        ) {
            currentIsDop = isDop
            usbAudioStream?.setDopMode(isDop)
            usbStartFramesWritten = usbAudioStream?.framesWritten ?: 0L
            applyDacVolume()
            Log.d(TAG, "USB stream cached for rate=$sampleRate ch=$channelCount dsd=$isNativeDsd dop=$isDop — reusing")
            return
        }

        if (usbAudioStream != null) releaseUsbStream()

        val usbDevice = usbAudioDevice.findUsbAudioDevice() ?: return
        var deviceInfo = usbAudioDevice.openDevice(usbDevice)
        if (deviceInfo == null) {
            Log.e(TAG, "Failed to open USB device")
            return
        }

        if (!isNativeDsd && !usbAudioDevice.isSampleRateSupported(sampleRate)) {
            Log.w(TAG, "DAC tidak mendukung $sampleRate Hz — USB bit-perfect dilewati")
            return
        }

        val dsdConfig = if (isNativeDsd) usbAudioDevice.findDsdAltSetting(dsdBitRate) else null
        if (isNativeDsd && dsdConfig == null) {
            Log.w(TAG, "Native DSD requested for $dsdBitRate Hz, but no DSD altsetting available")
            return
        }

        val bitDepth = if (isNativeDsd) 32 else deviceInfo.bestBitDepth
        val altSetting = dsdConfig?.altSetting ?: deviceInfo.bestAltSetting
        val maxPkt = dsdConfig?.maxPacketSize ?: deviceInfo.maxPacketSize
        val modeLabel = when {
            isNativeDsd -> "NATIVE_DSD($dsdBitRate)"
            isDop -> "DoP($sampleRate)"
            else -> "PCM"
        }
        Log.i(TAG, "Bit-perfect: mode=$modeLabel " +
                "source=${trackBitDepth}bit → alt=$altSetting usb=${bitDepth}bit " +
                "clockSource=0x${deviceInfo.clockSourceId.toString(16)}")

        var stream = UsbAudioStream(
            fd = deviceInfo.fd,
            interfaceId = deviceInfo.interfaceId,
            endpointOut = deviceInfo.endpointOutAddress,
            endpointFeedback = deviceInfo.endpointFeedbackAddress,
            sampleRate = sampleRate,
            channelCount = channelCount,
            bitDepth = bitDepth,
            maxPacketSize = maxPkt
        )

        if (!stream.isReady) {
            Log.e(TAG, "USB stream creation failed")
            stream.release()
            return
        }

        if (!usbAudioDevice.setAltSetting(0)) {
            Log.w(TAG, "setAlt(0) failed — stale fd, reopening device...")
            usbAudioDevice.closeDevice()
            stream.release()
            if (!retried) {
                // Alt setting, endpoint & rate tadi diambil dari info lama (mungkin DAC lain):
                // hitung ulang dari nol dengan perangkat yang baru dibuka.
                configureUsbBitPerfect(
                    sampleRate, channelCount, encoding, isNativeDsd, dsdBitRate, isDop, retried = true
                )
                return
            }
            deviceInfo = usbAudioDevice.openDevice(usbDevice)
            if (deviceInfo == null) {
                Log.e(TAG, "Failed to reopen USB device")
                return
            }
            stream = UsbAudioStream(
                fd = deviceInfo.fd,
                interfaceId = deviceInfo.interfaceId,
                endpointOut = deviceInfo.endpointOutAddress,
                endpointFeedback = deviceInfo.endpointFeedbackAddress,
                sampleRate = sampleRate,
                channelCount = channelCount,
                bitDepth = bitDepth,
                maxPacketSize = maxPkt
            )
            if (!stream.isReady) {
                Log.e(TAG, "USB stream recreation failed after reopen")
                stream.release()
                return
            }
            Log.i(TAG, "Device reopened with fresh fd=${deviceInfo.fd}")
        }
        Log.i(TAG, "Step 1: setAlt(0) — old ISO ring freed")

        stream.setDsdMode(isNativeDsd)
        stream.setDopMode(isDop)

        if (isNativeDsd) {
            usbAudioDevice.setDsdSampleRate(dsdBitRate)
        } else {
            usbAudioDevice.setSampleRate(sampleRate)
        }

        val clockValid = usbAudioDevice.readClockValid()
        Log.i(TAG, "Step 2-3: SET_CUR=$sampleRate (dsd=$isNativeDsd/$dsdBitRate dop=$isDop), CLOCK_VALID=$clockValid")

        usbAudioDevice.setAltSetting(0)
        Log.i(TAG, "Step 4: setAlt(0) again — defensive reset")

        val altResult = usbAudioDevice.setAltSetting(altSetting)
        Log.i(TAG, "Step 5: setAlt($altSetting): $altResult — new ISO ring allocated")
        if (!altResult) {
            // Tanpa alt setting aktif tidak ada ISO ring: stream akan "hidup" tapi senyap.
            Log.e(TAG, "setAlt($altSetting) gagal — stream dibatalkan")
            stream.release()
            return
        }

        Thread.sleep(50)

        if (!stream.start()) {
            Log.e(TAG, "USB stream start failed")
            stream.release()
            return
        }

        usbAudioStream = stream
        usbStartFramesWritten = 0L
        currentSampleRate = sampleRate
        currentChannelCount = channelCount
        currentIsNativeDsd = isNativeDsd
        currentIsDop = isDop
        muteDelegateIfNeeded()

        startNativeEngineIfFlac(stream)
        applyDacVolume()

        Log.i(TAG, "USB bit-perfect stream ACTIVE: mode=$modeLabel " +
                "rate=$sampleRate ch=$channelCount bits=$bitDepth device=${deviceInfo.deviceName}")
    }

    @Synchronized
    private fun startNativeEngineIfFlac(stream: UsbAudioStream) {
        if (nativeEngine != null) return

        usbStreamingThread?.stop()
        usbStreamingThread = null

        val path = currentTrackPath
        if (!currentIsNativeDsd && !currentIsDop && path != null && path.lowercase().endsWith(".flac")) {
            val engine = NativeAudioEngine()
            try {
                val fd = android.os.ParcelFileDescriptor.open(
                    File(path), android.os.ParcelFileDescriptor.MODE_READ_ONLY
                )
                val created = engine.createFromFd(fd.fd, stream.nativeHandle)
                fd.close()
                if (created && engine.start()) {
                    if (engine.getSampleRate() != currentSampleRate) {
                        Log.w(TAG, "Rate mismatch: FLAC=${engine.getSampleRate()} USB=$currentSampleRate" +
                                " — falling back to ExoPlayer pipeline")
                        engine.stop()
                        engine.destroy()
                    } else {
                        engine.pause()
                        nativeEngine = engine
                        engine.setGain(softwareGain())
                        isNativeEngineActive = true
                        engineNeedsInitialSeek = true
                        engineEndNotified = false
                        activeEnginePath = path
                        trackBitDepth = engine.getBitsPerSample()
                        Log.i(TAG, "Native FLAC engine started (paused, awaiting seek) for: ${File(path).name} ${trackBitDepth}-bit")
                        return
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Native engine failed: ${e.message}")
            }
            engine.destroy()
        }

        trackBitDepth = encodingToBitDepth(currentEncoding)
        usbStreamingThread = UsbStreamingThread(stream).also {
            it.gain = softwareGain()
            it.start(startPaused = !isPlaying)
        }
        Log.i(TAG, "Using ExoPlayer pipeline (${trackBitDepth}-bit, isDsd=$currentIsNativeDsd, isDop=$currentIsDop)")
    }

    // ── USB stream release ──────────────────────────────────────────

    private fun releaseUsbStream() {
        val stream = usbAudioStream ?: return
        usbAudioStream = null
        currentSampleRate = 0
        currentChannelCount = 0
        currentIsNativeDsd = false
        currentIsDop = false
        trackBitDepth = 0
        usbStartFramesWritten = 0L

        stream.stop()

        nativeEngine?.stop()
        nativeEngine?.destroy()
        nativeEngine = null
        isNativeEngineActive = false

        usbStreamingThread?.stop()
        usbStreamingThread = null

        val drained = stream.drainUrbs()
        Log.i(TAG, "USB stream drained $drained URBs")

        stream.release()

        clearForcedRouting()
        unmuteDelegateIfNeeded()
        Log.i(TAG, "USB audio stream released (device kept open)")
    }

    // ── Delegate volume management ──────────────────────────────────

    private fun muteDelegateIfNeeded() {
        if (!delegateMuted) { super.setVolume(0f); delegateMuted = true }
    }

    private fun unmuteDelegateIfNeeded() {
        if (delegateMuted) { super.setVolume(pendingVolume); delegateMuted = false }
    }

    // ── Audio routing helpers ───────────────────────────────────────

    private fun forceMediaToSpeaker() {
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val speaker = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (speaker != null) {
                delegate.setPreferredDevice(speaker)
                Log.i(TAG, "Delegate routed to speaker")
            }
        } catch (e: Exception) {
            Log.w(TAG, "forceMediaToSpeaker failed: ${e.message}")
        }
    }

    private fun clearForcedRouting() {
        try { delegate.setPreferredDevice(null) } catch (_: Exception) {}
    }

    // ── Player integration (attachToPlayer) ──────────────────────

    @Volatile private var attachedPlayer: Player? = null
    private var integrationListener: Player.Listener? = null

    fun attachToPlayer(player: Player) {
        val oldListener = integrationListener
        val oldPlayer = attachedPlayer
        if (oldListener != null && oldPlayer != null) {
            oldPlayer.removeListener(oldListener)
        }

        val listener = PlayerIntegrationListener()
        player.addListener(listener)
        attachedPlayer = player
        integrationListener = listener
        Log.i(TAG, "attachToPlayer: integration listener registered")
    }

    fun detachFromPlayer() {
        val listener = integrationListener
        val player = attachedPlayer
        if (listener != null && player != null) {
            player.removeListener(listener)
        }
        attachedPlayer = null
        integrationListener = null
    }

    @Volatile
    private var initialPlayerPositionUs: Long = 0L

    @Volatile
    private var pendingDiscontinuityPositionUs: Long = -1L

    private inner class PlayerIntegrationListener : Player.Listener {
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK ||
                reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
            ) {
                val targetUs = newPosition.positionMs.coerceAtLeast(0L) * 1000L
                initialPlayerPositionUs = targetUs
                pendingSeekTargetUs = targetUs
                postSeekDropCount = 0
                pendingDiscontinuityPositionUs =
                    if (oldPosition.mediaItemIndex != newPosition.mediaItemIndex) targetUs else -1L
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (mediaItem == null) return

            val pending = pendingDiscontinuityPositionUs
            pendingDiscontinuityPositionUs = -1L
            pendingSeekTargetUs = -1L
            postSeekDropCount = 0

            initialPlayerPositionUs = when {
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK && pending >= 0L -> pending
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED ->
                    (attachedPlayer?.currentPosition ?: 0L).coerceAtLeast(0L) * 1000L
                else -> 0L
            }
            Log.i(TAG, "onMediaItemTransition: initialPlayerPos=${initialPlayerPositionUs / 1000}ms")

            val uri = mediaItem.localConfiguration?.uri

            val engineFinished = cleanupFinishedEngine()

            val resolvedPath = resolveTrackPath(uri)
            currentTrackPath = resolvedPath
            Log.i(TAG, "onMediaItemTransition: uri=$uri path=$resolvedPath")

            if (resolvedPath != null) {
                createEngineIfNeeded()
            }

            if (engineFinished) {
                attachedPlayer?.seekTo(0)
            }
        }
    }

    private fun resolveTrackPath(uri: Uri?): String? {
        if (uri == null) return null
        return when (uri.scheme) {
            "file" -> uri.path
            "content" -> resolveContentUri(uri)
            "http", "https" -> {
                Log.i(TAG, "resolveTrackPath: HTTP URI → ExoPlayer pipeline (no native engine)")
                null
            }
            null -> {
                val pathStr = uri.toString()
                if (pathStr.startsWith("/")) pathStr else null
            }
            else -> null
        }
    }

    private fun resolveContentUri(uri: Uri): String? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.Audio.Media.DATA),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                    if (idx >= 0) cursor.getString(idx) else null
                } else null
            }
        } catch (e: Exception) {
            Log.w(TAG, "resolveContentUri failed: ${e.message}")
            null
        }
    }

    companion object {
        private const val TAG = "UsbAudioSink"
        const val MIME_DSD_LSBF_PLANAR = "audio/dsd-lsbf-planar"
        const val MIME_DSD_MSBF_PLANAR = "audio/dsd-msbf-planar"
        const val CODEC_DSD_NATIVE = "dsd-native"
        const val CODEC_DSD_DOP = "dsd-dop"

        @JvmStatic
        @OptIn(UnstableApi::class)
        fun wrapLoadControl(
            delegate: LoadControl,
            isEngineActive: () -> Boolean
        ): LoadControl = NativeEngineAwareLoadControl(delegate, isEngineActive)
    }
}
