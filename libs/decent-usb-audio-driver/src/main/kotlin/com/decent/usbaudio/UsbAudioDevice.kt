package com.decent.usbaudio

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log


/**
 * Manages the lifecycle of a USB Audio Class device for bit-perfect output.
 *
 * Responsibilities:
 * - Discover connected USB audio devices
 * - Request user permission via [UsbManager.requestPermission]
 * - Open the device and extract endpoint/interface info
 * - Provide the file descriptor and endpoint addresses to [UsbAudioStream]
 *
 * This class does NOT perform audio I/O — that's handled by the native layer
 * via [UsbAudioStream].
 *
 * @author DecentPlayer project
 */
class UsbAudioDevice private constructor(private val context: Context) {

    private var usbManager: UsbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private var connection: UsbDeviceConnection? = null
    private var currentDevice: UsbDevice? = null
    private var claimedInterface: UsbInterface? = null
    private var controlInterfaceId: Int = 0

    private data class HardwareVolumeInfo(
        val supported: Boolean,
        val unitId: Int = -1,
        val isUac2: Boolean = false,
        val useMaster: Boolean = true,
        val minRaw: Int = 0,
        val maxRaw: Int = 0,
        val resRaw: Int = 256
    )

    private var hardwareVolumeInfo: HardwareVolumeInfo = HardwareVolumeInfo(supported = false)

    val hasHardwareVolume: Boolean
        get() = hardwareVolumeInfo.supported

    companion object {
        private const val TAG = "UsbAudioDevice"
        private const val ACTION_USB_PERMISSION_SUFFIX = ".USB_AUDIO_PERMISSION"

        @Volatile
        private var instance: UsbAudioDevice? = null

        /**
         * Get the singleton instance. All callers share the same connection
         * and fd, preventing ENODEV from competing opens.
         */
        fun getInstance(context: Context): UsbAudioDevice {
            return instance ?: synchronized(this) {
                instance ?: UsbAudioDevice(context.applicationContext).also { instance = it }
            }
        }
    }


    /**
     * Find the first connected USB audio output device.
     *
     * Scans all USB devices for one with an AudioStreaming interface
     * (class=1, subclass=2) that has an isochronous OUT endpoint.
     *
     * @return The USB device, or null if none found.
     */
    fun findUsbAudioDevice(): UsbDevice? {
        for (device in usbManager.deviceList.values) {
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                // USB Audio Class: class=1 (Audio), subclass=2 (AudioStreaming)
                if (iface.interfaceClass == UsbConstants.USB_CLASS_AUDIO &&
                    iface.interfaceSubclass == 2) {
                    Log.i(TAG, "Found USB audio device: ${device.productName} " +
                            "(vendor=0x${device.vendorId.toString(16)}, " +
                            "product=0x${device.productId.toString(16)})")
                    return device
                }
            }
        }
        Log.d(TAG, "No USB audio device found")
        return null
    }

    /**
     * Check if we already have permission to access the device.
     */
    fun hasPermission(device: UsbDevice): Boolean {
        return usbManager.hasPermission(device)
    }

    /**
     * Request permission from the user to access the USB device.
     *
     * @param device   The USB device to request access for.
     * @param callback Called with true if permission granted, false otherwise.
     */
    fun requestPermission(device: UsbDevice, callback: (Boolean) -> Unit) {
        if (usbManager.hasPermission(device)) {
            Log.i(TAG, "Permission already granted for ${device.productName}")
            callback(true)
            return
        }

        val intent = Intent(context.packageName + ACTION_USB_PERMISSION_SUFFIX)
        intent.setPackage(context.packageName)
        val permissionIntent = PendingIntent.getBroadcast(
                context, 0,
                intent,
                PendingIntent.FLAG_MUTABLE
        )

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action == context.packageName + ACTION_USB_PERMISSION_SUFFIX) {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    Log.i(TAG, "USB permission result: granted=$granted for ${device.productName}")
                    context.unregisterReceiver(this)
                    callback(granted)
                }
            }
        }

        val filter = IntentFilter(context.packageName + ACTION_USB_PERMISSION_SUFFIX)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }

        usbManager.requestPermission(device, permissionIntent)
        Log.i(TAG, "Permission requested for ${device.productName}")
    }

    /** Cached device info from the last successful openDevice() call. */
    private var cachedDeviceInfo: UsbAudioDeviceInfo? = null

    fun openDevice(device: UsbDevice): UsbAudioDeviceInfo? {
        // Return cached info if already open with valid connection
        val cached = cachedDeviceInfo
        if (cached != null && connection != null) {
            Log.i(TAG, "Device already open, reusing fd=${cached.fd}")
            return cached
        }
        // Close any stale connection before opening new
        closeDevice()
        val conn = usbManager.openDevice(device)
        if (conn == null) {
            Log.e(TAG, "Failed to open device ${device.productName}")
            return null
        }

        // Find the AudioStreaming interface and its endpoints
        var streamingInterface: UsbInterface? = null
        var endpointOut = -1
        var endpointFeedback = -1
        var maxPacketSize = 0
        var altSettingCount = 0

        // Count alternate settings for the streaming interface
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_AUDIO &&
                iface.interfaceSubclass == 2) {
                altSettingCount++

                // Look for endpoints in non-zero alt settings
                if (iface.endpointCount > 0 && streamingInterface == null) {
                    streamingInterface = iface

                    for (e in 0 until iface.endpointCount) {
                        val ep = iface.getEndpoint(e)
                        when {
                            // Isochronous OUT endpoint (audio data)
                            ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC &&
                                    ep.direction == UsbConstants.USB_DIR_OUT -> {
                                endpointOut = ep.address
                                maxPacketSize = ep.maxPacketSize
                                Log.i(TAG, "Found ISO OUT endpoint: address=0x${ep.address.toString(16)}, " +
                                        "maxPacket=$maxPacketSize, interval=${ep.interval}")
                            }
                            // Isochronous IN endpoint (feedback)
                            ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC &&
                                    ep.direction == UsbConstants.USB_DIR_IN -> {
                                endpointFeedback = ep.address
                                Log.i(TAG, "Found ISO IN (feedback) endpoint: address=0x${ep.address.toString(16)}, " +
                                        "interval=${ep.interval}")
                            }
                        }
                    }
                }
            }
        }

        if (streamingInterface == null || endpointOut < 0) {
            Log.e(TAG, "No suitable AudioStreaming interface/endpoint found")
            conn.close()
            return null
        }

        // Claim the AudioControl interface with force=true to disconnect kernel driver
        val controlInterface = (0 until device.interfaceCount)
                .map { device.getInterface(it) }
                .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_AUDIO && it.interfaceSubclass == 1 }

        if (controlInterface != null) {
            controlInterfaceId = controlInterface.id
            val claimed = conn.claimInterface(controlInterface, true)
            Log.i(TAG, "Claimed AudioControl interface ${controlInterface.id} force=true: $claimed")
        } else {
            controlInterfaceId = 0
        }

        // Claim the AudioStreaming interface with force=true to disconnect kernel driver (snd-usb-audio)
        val claimed = conn.claimInterface(streamingInterface, true)
        Log.i(TAG, "Claimed AudioStreaming interface ${streamingInterface.id} force=true: $claimed " +
                "(alt=${streamingInterface.alternateSetting}, endpoints=${streamingInterface.endpointCount})")
        if (!claimed) {
            Log.e(TAG, "Failed to claim streaming interface — kernel driver may still be active")
            conn.close()
            return null
        }
        claimedInterface = streamingInterface

        // Force alt=0 to stop any streaming left by kernel driver
        val zeroAlt = (0 until device.interfaceCount)
                .map { device.getInterface(it) }
                .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_AUDIO &&
                        it.interfaceSubclass == 2 && it.alternateSetting == 0 }
        if (zeroAlt != null) {
            conn.setInterface(zeroAlt)
            Log.i(TAG, "Reset streaming to alt=0 (zero-bandwidth)")
        }
        Thread.sleep(100)

        // Log all available alt settings for debugging
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_AUDIO && iface.interfaceSubclass == 2) {
                Log.d(TAG, "  AudioStreaming alt=${iface.alternateSetting}: " +
                        "id=${iface.id}, endpoints=${iface.endpointCount}")
            }
        }

        val fd = conn.fileDescriptor
        val interfaceId = streamingInterface.id

        Log.i(TAG, "Device opened: ${device.productName}, fd=$fd, " +
                "iface=$interfaceId, ctrlIface=$controlInterfaceId, epOut=0x${endpointOut.toString(16)}, " +
                "epFb=0x${endpointFeedback.toString(16)}, " +
                "maxPacket=$maxPacketSize, altSettings=$altSettingCount")

        connection = conn
        currentDevice = device

        // Auto-detect Clock Source ID, best PCM alt setting, and UAC hardware volume
        val clockSourceId = parseClockSourceId(conn)
        val (bestAlt, bestBits) = parseBestAltSetting(conn)
        hardwareVolumeInfo = parseAndVerifyHardwareVolume(conn)
        Log.i(TAG, "Auto-detected: clockSourceId=0x${clockSourceId.toString(16)}, " +
                "bestAlt=$bestAlt, bestBits=$bestBits, hwVol=${hardwareVolumeInfo.supported}")

        val info = UsbAudioDeviceInfo(
                connection = conn,
                fd = fd,
                deviceName = device.productName ?: "USB Audio Device",
                interfaceId = interfaceId,
                endpointOutAddress = endpointOut,
                endpointFeedbackAddress = endpointFeedback,
                maxPacketSize = maxPacketSize,
                altSettingCount = altSettingCount,
                clockSourceId = clockSourceId,
                bestAltSetting = bestAlt,
                bestBitDepth = bestBits
        )
        cachedDeviceInfo = info
        return info
    }

    /**
     * Set hardware volume on USB DAC via UAC1/UAC2 Feature Unit SET_CUR control transfer.
     * Returns false if DAC does not support hardware volume control.
     */
    fun setHardwareVolume(percent: Int): Boolean {
        val conn = connection ?: return false
        val info = hardwareVolumeInfo
        if (!info.supported) return false

        val clamped = percent.coerceIn(0, 100)
        val rawValue = if (clamped == 0) {
            0x8000 // UAC silence (-inf dB)
        } else {
            val span = (info.maxRaw - info.minRaw).coerceAtLeast(0)
            val target = info.minRaw + ((span * clamped) / 100)
            val steps = (target - info.minRaw) / info.resRaw
            (info.minRaw + steps * info.resRaw).coerceIn(info.minRaw, info.maxRaw)
        }

        val data = byteArrayOf(
            (rawValue and 0xFF).toByte(),
            ((rawValue shr 8) and 0xFF).toByte()
        )
        val channels = if (info.useMaster) intArrayOf(0) else intArrayOf(1, 2)
        var allOk = true

        for (ch in channels) {
            val wValue = (0x02 shl 8) or ch // VOLUME_CONTROL (0x02)
            val wIndex = (info.unitId shl 8) or controlInterfaceId
            val ret = conn.controlTransfer(
                0x21,   // Host-to-Device | Class | Interface
                0x01,   // SET_CUR
                wValue,
                wIndex,
                data,
                data.size,
                500
            )
            if (ret < 0) allOk = false
        }
        return allOk
    }

    private fun parseAndVerifyHardwareVolume(conn: UsbDeviceConnection): HardwareVolumeInfo {
        val raw = conn.rawDescriptors ?: return HardwareVolumeInfo(supported = false)
        var i = 0
        var inAudioControl = false
        var isUac2 = false

        data class FeatureUnit(val unitId: Int, val masterVol: Boolean, val ch1Vol: Boolean)
        val featureUnits = mutableListOf<FeatureUnit>()
        val outputTerminalSources = mutableSetOf<Int>()

        while (i + 1 < raw.size) {
            val len = raw[i].toInt() and 0xFF
            val type = raw[i + 1].toInt() and 0xFF
            if (len < 2 || i + len > raw.size) break

            if (type == 0x04 && len >= 9) {
                val cls = raw[i + 5].toInt() and 0xFF
                val sub = raw[i + 6].toInt() and 0xFF
                val proto = raw[i + 7].toInt() and 0xFF
                inAudioControl = (cls == 1 && sub == 1)
                if (inAudioControl) isUac2 = (proto == 0x20)
            }

            if (inAudioControl && type == 0x24 && len >= 6) {
                val subtype = raw[i + 2].toInt() and 0xFF
                if (subtype == 0x03 && len >= 8) {
                    outputTerminalSources.add(raw[i + 7].toInt() and 0xFF)
                } else if (subtype == 0x06) {
                    val unitId = raw[i + 3].toInt() and 0xFF
                    if (isUac2 && len >= 10) {
                        val mCtrl = raw[i + 6].toInt() and 0xFF
                        val c1Ctrl = if (len >= 14) (raw[i + 10].toInt() and 0xFF) else 0
                        featureUnits.add(FeatureUnit(unitId, (mCtrl and 0x0C) == 0x0C, (c1Ctrl and 0x0C) == 0x0C))
                    } else if (!isUac2 && len >= 7) {
                        val ctrlSize = raw[i + 5].toInt() and 0xFF
                        val mCtrl = raw[i + 6].toInt() and 0xFF
                        val c1Offset = 6 + ctrlSize
                        val c1Ctrl = if (c1Offset < len) (raw[i + c1Offset].toInt() and 0xFF) else 0
                        featureUnits.add(FeatureUnit(unitId, (mCtrl and 0x02) != 0, (c1Ctrl and 0x02) != 0))
                    }
                }
            }
            i += len
        }

        val target = featureUnits.firstOrNull { it.unitId in outputTerminalSources && (it.masterVol || it.ch1Vol) }
            ?: featureUnits.firstOrNull { it.masterVol || it.ch1Vol }
            ?: return HardwareVolumeInfo(supported = false)

        val useMaster = target.masterVol
        val channel = if (useMaster) 0 else 1
        val wValue = (0x02 shl 8) or channel
        val wIndex = (target.unitId shl 8) or controlInterfaceId

        return if (isUac2) {
            val buf = ByteArray(8)
            val r = conn.controlTransfer(0xA1, 0x02, wValue, wIndex, buf, buf.size, 500) // RANGE (0x02)
            if (r >= 8) {
                val min = ((buf[2].toInt() and 0xFF) or (buf[3].toInt() shl 8)).toShort().toInt()
                val max = ((buf[4].toInt() and 0xFF) or (buf[5].toInt() shl 8)).toShort().toInt()
                val res = ((buf[6].toInt() and 0xFF) or ((buf[7].toInt() and 0xFF) shl 8)).coerceAtLeast(1)
                HardwareVolumeInfo(min < max, target.unitId, true, useMaster, min, max, res)
            } else HardwareVolumeInfo(supported = false)
        } else {
            val minB = ByteArray(2)
            val maxB = ByteArray(2)
            val resB = ByteArray(2)
            val rMin = conn.controlTransfer(0xA1, 0x82, wValue, wIndex, minB, 2, 500) // GET_MIN
            val rMax = conn.controlTransfer(0xA1, 0x83, wValue, wIndex, maxB, 2, 500) // GET_MAX
            conn.controlTransfer(0xA1, 0x84, wValue, wIndex, resB, 2, 500) // GET_RES
            if (rMin == 2 && rMax == 2) {
                val min = ((minB[0].toInt() and 0xFF) or (minB[1].toInt() shl 8)).toShort().toInt()
                val max = ((maxB[0].toInt() and 0xFF) or (maxB[1].toInt() shl 8)).toShort().toInt()
                val res = ((resB[0].toInt() and 0xFF) or ((resB[1].toInt() and 0xFF) shl 8)).coerceAtLeast(1)
                HardwareVolumeInfo(min < max, target.unitId, false, useMaster, min, max, res)
            } else HardwareVolumeInfo(supported = false)
        }
    }

    /**
     * Perform a USB device reset via native ioctl, then close and reopen.
     */
    fun resetAndReopen() {
        val conn = connection ?: return
        val fd = conn.fileDescriptor

        Log.i(TAG, "Performing REAL USBDEVFS_RESET on fd=$fd...")

        val ret = UsbAudioStream.nativeUsbReset(fd)
        Log.i(TAG, "USBDEVFS_RESET result: $ret")

        cachedDeviceInfo = null
        claimedInterface = null
    }

    /**
     * Parse raw USB descriptors to find the UAC2 Clock Source entity ID.
     */
    private fun parseClockSourceId(conn: UsbDeviceConnection): Int {
        val raw = conn.rawDescriptors ?: return -1

        var i = 0
        var inAudioControl = false

        while (i + 1 < raw.size) {
            val bLength = raw[i].toInt() and 0xFF
            if (bLength < 2) break
            if (i + bLength > raw.size) break

            val bDescriptorType = raw[i + 1].toInt() and 0xFF

            // Interface descriptor (0x04)
            if (bDescriptorType == 0x04 && bLength >= 9) {
                val bInterfaceClass = raw[i + 5].toInt() and 0xFF
                val bInterfaceSubClass = raw[i + 6].toInt() and 0xFF
                inAudioControl = (bInterfaceClass == 1 && bInterfaceSubClass == 1)
            }

            // CS_INTERFACE descriptor (0x24) inside AudioControl
            if (inAudioControl && bDescriptorType == 0x24 && bLength >= 3) {
                val bDescriptorSubtype = raw[i + 2].toInt() and 0xFF
                // CLOCK_SOURCE = 0x0A
                if (bDescriptorSubtype == 0x0A && bLength >= 5) {
                    val bClockID = raw[i + 3].toInt() and 0xFF
                    Log.i(TAG, "parseClockSourceId: found CLOCK_SOURCE bClockID=0x${bClockID.toString(16)}")
                    return bClockID
                }
            }

            i += bLength
        }

        Log.w(TAG, "parseClockSourceId: no CLOCK_SOURCE descriptor found")
        return -1
    }

    /** Parsed alt setting: (altNumber, bitResolution) */
    private var parsedAltSettings: List<Pair<Int, Int>> = emptyList()

    /**
     * Parse raw USB descriptors to find the best PCM alt setting for AudioStreaming.
     * Filters out non-PCM alt settings (such as Native DSD RAW_DATA 0x80000000)
     * by checking AS_GENERAL (subtype 0x01) bmFormats.
     */
    private fun parseBestAltSetting(conn: UsbDeviceConnection): Pair<Int, Int> {
        val raw = conn.rawDescriptors ?: return Pair(1, 16)
        val altSettings = mutableListOf<Pair<Int, Int>>()

        var i = 0
        var currentAlt = 0
        var inAudioStreaming = false
        var currentIsPcm = true
        var bestAlt = 1
        var bestBits = 16

        while (i + 1 < raw.size) {
            val bLength = raw[i].toInt() and 0xFF
            if (bLength < 2) break
            if (i + bLength > raw.size) break

            val bDescriptorType = raw[i + 1].toInt() and 0xFF

            // Interface descriptor (0x04)
            if (bDescriptorType == 0x04 && bLength >= 9) {
                val bInterfaceClass = raw[i + 5].toInt() and 0xFF
                val bInterfaceSubClass = raw[i + 6].toInt() and 0xFF
                val bAlternateSetting = raw[i + 3].toInt() and 0xFF
                inAudioStreaming = (bInterfaceClass == 1 && bInterfaceSubClass == 2)
                if (inAudioStreaming) {
                    currentAlt = bAlternateSetting
                    currentIsPcm = true // default true until AS_GENERAL is parsed
                }
            }

            // CS_INTERFACE (0x24) in AudioStreaming
            if (inAudioStreaming && bDescriptorType == 0x24 && bLength >= 6) {
                val bDescriptorSubtype = raw[i + 2].toInt() and 0xFF

                // AS_GENERAL (subtype 0x01): check bmFormats / wFormatTag
                if (bDescriptorSubtype == 0x01) {
                    if (bLength >= 10) {
                        // UAC2 AS_GENERAL (length 16): bmFormats is 4-byte LE at offset 6..9
                        val bmFormats = (raw[i + 6].toInt() and 0xFF) or
                                ((raw[i + 7].toInt() and 0xFF) shl 8) or
                                ((raw[i + 8].toInt() and 0xFF) shl 16) or
                                ((raw[i + 9].toInt() and 0xFF) shl 24)
                        // Bit 0 (0x00000001) = PCM; 0x80000000 = RAW_DATA (Native DSD)
                        currentIsPcm = (bmFormats and 0x01) != 0
                        Log.i(TAG, "parseBestAltSetting: alt=$currentAlt bmFormats=0x${bmFormats.toUInt().toString(16)} isPcm=$currentIsPcm")
                    } else if (bLength >= 7) {
                        // UAC1 AS_GENERAL (length 7): wFormatTag is 2-byte LE at offset 5..6 (0x0001 = PCM)
                        val wFormatTag = (raw[i + 5].toInt() and 0xFF) or
                                ((raw[i + 6].toInt() and 0xFF) shl 8)
                        currentIsPcm = (wFormatTag == 0x0001)
                        Log.i(TAG, "parseBestAltSetting: alt=$currentAlt wFormatTag=0x${wFormatTag.toString(16)} isPcm=$currentIsPcm")
                    }
                }

                // Format Type I (subtype 0x02)
                if (bDescriptorSubtype == 0x02) {
                    val bSubslotSize = raw[i + 4].toInt() and 0xFF
                    val bBitResolution = raw[i + 5].toInt() and 0xFF
                    Log.i(TAG, "parseBestAltSetting: alt=$currentAlt subslotSize=$bSubslotSize bitResolution=$bBitResolution isPcm=$currentIsPcm")

                    if (currentAlt > 0 && currentIsPcm) {
                        altSettings.add(Pair(currentAlt, bBitResolution))
                        if (bBitResolution > bestBits) {
                            bestBits = bBitResolution
                            bestAlt = currentAlt
                        }
                    }
                }
            }

            i += bLength
        }

        parsedAltSettings = altSettings
        Log.i(TAG, "parseBestAltSetting: best PCM alt=$bestAlt bits=$bestBits, allPCM=$altSettings")
        return Pair(bestAlt, bestBits)
    }

    /**
     * Find the alt setting that matches the given source bit depth exactly.
     * If no exact match, returns the next higher bit depth.
     * Fallback: returns the best (highest) alt setting.
     *
     * @return Pair(altSetting, bitDepth)
     */
    fun findAltSettingForBitDepth(targetBitDepth: Int): Pair<Int, Int> {
        if (parsedAltSettings.isEmpty()) {
            val info = cachedDeviceInfo ?: return Pair(1, 16)
            return Pair(info.bestAltSetting, info.bestBitDepth)
        }

        // Exact match
        val exact = parsedAltSettings.firstOrNull { it.second == targetBitDepth }
        if (exact != null) {
            Log.i(TAG, "findAltSettingForBitDepth($targetBitDepth): exact match alt=${exact.first}")
            return exact
        }

        // Next higher
        val higher = parsedAltSettings
                .filter { it.second > targetBitDepth }
                .minByOrNull { it.second }
        if (higher != null) {
            Log.i(TAG, "findAltSettingForBitDepth($targetBitDepth): next higher alt=${higher.first} bits=${higher.second}")
            return higher
        }

        // Fallback to best
        val best = parsedAltSettings.maxByOrNull { it.second } ?: Pair(1, 16)
        Log.i(TAG, "findAltSettingForBitDepth($targetBitDepth): fallback to best alt=${best.first} bits=${best.second}")
        return best
    }

    /**
     * Close the USB device and release all resources.
     */
    fun closeDevice() {
        hardwareVolumeInfo = HardwareVolumeInfo(supported = false)
        cachedDeviceInfo = null
        claimedInterface?.let { iface ->
            connection?.releaseInterface(iface)
            claimedInterface = null
        }
        connection?.close()
        connection = null
        currentDevice = null
        Log.i(TAG, "USB device closed")
    }

    /**
     * Set the sample rate on a UAC2 Clock Source entity via SET_CUR control transfer.
     */
    fun setSampleRate(sampleRateHz: Int): Boolean {
        val conn = connection ?: return false

        val data = ByteArray(4)
        data[0] = (sampleRateHz and 0xFF).toByte()
        data[1] = ((sampleRateHz shr 8) and 0xFF).toByte()
        data[2] = ((sampleRateHz shr 16) and 0xFF).toByte()
        data[3] = ((sampleRateHz shr 24) and 0xFF).toByte()

        val detectedId = cachedDeviceInfo?.clockSourceId ?: -1
        val clockSourceIds = if (detectedId > 0) {
            intArrayOf(detectedId)
        } else {
            intArrayOf(0x05, 0x09, 0x0A, 0x0B, 0x0C, 0x0D,
                    0x28, 0x29, 0x2A, 0x06, 0x07, 0x08,
                    0x10, 0x11, 0x12, 0x20, 0x21, 0x22)
        }

        for (csId in clockSourceIds) {
            val wIndex = (csId shl 8) or controlInterfaceId
            val ret = conn.controlTransfer(
                    0x21,    // bmRequestType: Host-to-Device, Class, Interface
                    0x01,    // bRequest: SET_CUR
                    0x0100,  // wValue: CS_SAM_FREQ_CONTROL
                    wIndex,
                    data,
                    data.size,
                    1000     // timeout ms
            )
            if (ret >= 0) {
                Log.i(TAG, "setSampleRate($sampleRateHz Hz): SUCCESS with clockSourceId=0x${csId.toString(16)} (wIndex=0x${wIndex.toString(16)}, ret=$ret)")
                return true
            }
        }

        Log.w(TAG, "setSampleRate($sampleRateHz Hz): all clock source IDs failed (ctrlIface=$controlInterfaceId), DAC may auto-detect")
        return false
    }

    /**
     * Read the current sample rate from the DAC via UAC2 GET_CUR.
     */
    fun readSampleRate(): Int {
        val conn = connection ?: return -1
        val data = ByteArray(4)

        val detectedId = cachedDeviceInfo?.clockSourceId ?: -1
        val clockSourceIds = if (detectedId > 0) intArrayOf(detectedId)
                else intArrayOf(0x05, 0x09, 0x0A, 0x0B, 0x0C, 0x28, 0x29)
        for (csId in clockSourceIds) {
            val wIndex = (csId shl 8) or controlInterfaceId
            val ret = conn.controlTransfer(
                    0xA1,    // bmRequestType: Device-to-Host, Class, Interface
                    0x01,    // bRequest: GET_CUR
                    0x0100,  // wValue: CS_SAM_FREQ_CONTROL
                    wIndex,
                    data,
                    data.size,
                    1000
            )
            if (ret >= 4) {
                val rate = (data[0].toInt() and 0xFF) or
                        ((data[1].toInt() and 0xFF) shl 8) or
                        ((data[2].toInt() and 0xFF) shl 16) or
                        ((data[3].toInt() and 0xFF) shl 24)
                Log.i(TAG, "readSampleRate: GET_CUR clockSourceId=0x${csId.toString(16)} " +
                        "returned $rate Hz (raw=${data.joinToString(",") { "0x${(it.toInt() and 0xFF).toString(16)}" }})")
                return rate
            }
        }
        Log.w(TAG, "readSampleRate: all GET_CUR attempts failed")
        return -1
    }

    /**
     * Read the CLOCK_VALID control from the DAC via UAC2 GET_CUR.
     */
    fun readClockValid(): Boolean {
        val conn = connection ?: return false
        val data = ByteArray(1)

        val detectedId = cachedDeviceInfo?.clockSourceId ?: -1
        val clockSourceIds = if (detectedId > 0) intArrayOf(detectedId)
                else intArrayOf(0x05, 0x09, 0x0A, 0x0B, 0x0C, 0x28, 0x29)
        for (csId in clockSourceIds) {
            val wIndex = (csId shl 8) or controlInterfaceId
            val ret = conn.controlTransfer(
                    0xA1,    // bmRequestType: Device-to-Host, Class, Interface
                    0x01,    // bRequest: GET_CUR
                    0x0200,  // wValue: CS=0x02 (CLOCK_VALID_CONTROL), CN=0x00
                    wIndex,
                    data,
                    data.size,
                    1000
            )
            if (ret >= 1) {
                val valid = data[0].toInt() and 0x01
                Log.i(TAG, "readClockValid: clockSourceId=0x${csId.toString(16)} valid=$valid")
                return valid == 1
            }
        }
        Log.w(TAG, "readClockValid: all GET_CUR attempts failed")
        return false
    }

    /**
     * Set the alternate setting on the streaming interface via Java API.
     */
    fun setAltSetting(altSetting: Int): Boolean {
        val conn = connection ?: return false
        val device = currentDevice ?: return false

        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_AUDIO &&
                iface.interfaceSubclass == 2 &&
                iface.alternateSetting == altSetting) {
                val result = conn.setInterface(iface)
                Log.i(TAG, "setAltSetting($altSetting) via Java API: $result " +
                        "(iface id=${iface.id}, endpoints=${iface.endpointCount})")
                return result
            }
        }

        Log.w(TAG, "setAltSetting($altSetting): no matching UsbInterface found")
        return false
    }

}
