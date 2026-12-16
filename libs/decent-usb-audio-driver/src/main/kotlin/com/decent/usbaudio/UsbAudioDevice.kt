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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil

class UsbAudioDevice private constructor(private val context: Context) {

    data class StreamAltConfig(
        val altSetting: Int,
        val bitDepth: Int,
        val isRawDsd: Boolean,
        val maxPacketSize: Int
    )

    private var usbManager: UsbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private var connection: UsbDeviceConnection? = null
    private var currentDevice: UsbDevice? = null
    private var claimedInterface: UsbInterface? = null
    private var claimedControlInterface: UsbInterface? = null
    private var zeroAltInterface: UsbInterface? = null

    companion object {
        private const val TAG = "UsbAudioDevice"
        private const val ACTION_USB_PERMISSION_SUFFIX = ".USB_AUDIO_PERMISSION"
        private const val HW_VOLUME_RANGE_DB = 60
        private const val UAC2_FORMAT_TYPE_I_RAW_DATA = -0x80000000 // 0x80000000 (bit 31)

        @Volatile
        private var instance: UsbAudioDevice? = null

        fun getInstance(context: Context): UsbAudioDevice {
            return instance ?: synchronized(this) {
                instance ?: UsbAudioDevice(context.applicationContext).also { instance = it }
            }
        }
    }

    fun findUsbAudioDevice(): UsbDevice? {
        for (device in usbManager.deviceList.values) {
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == UsbConstants.USB_CLASS_AUDIO &&
                    iface.interfaceSubclass == 2
                ) {
                    return device
                }
            }
        }
        return null
    }

    fun hasPermission(device: UsbDevice): Boolean {
        return usbManager.hasPermission(device)
    }

    fun requestPermission(device: UsbDevice, callback: (Boolean) -> Unit) {
        if (usbManager.hasPermission(device)) {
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
    }

    private var cachedDeviceInfo: UsbAudioDeviceInfo? = null
    private var parsedAltSettings: List<Pair<Int, Int>> = emptyList()
    private var parsedAllAltConfigs: List<StreamAltConfig> = emptyList()
    private var supportedDiscreteRates: Set<Int> = emptySet()
    private var supportedRateRanges: List<IntRange> = emptyList()

    fun openDevice(device: UsbDevice): UsbAudioDeviceInfo? {
        val cached = cachedDeviceInfo
        if (cached != null && connection != null) {
            val cur = currentDevice
            if (cur != null &&
                cur.deviceId == device.deviceId &&
                cur.vendorId == device.vendorId &&
                cur.productId == device.productId &&
                cur.deviceName == device.deviceName
            ) return cached
            Log.i(TAG, "Device changed (${currentDevice?.productName} -> ${device.productName}), reopening")
        }
        closeDevice()
        val conn = usbManager.openDevice(device)
        if (conn == null) {
            Log.e(TAG, "Failed to open device ${device.productName}")
            return null
        }

        var streamingInterface: UsbInterface? = null
        var endpointOut = -1
        var endpointFeedback = -1
        var maxPacketSize = 0
        var altSettingCount = 0

        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_AUDIO &&
                iface.interfaceSubclass == 2
            ) {
                altSettingCount++

                if (iface.endpointCount > 0 && streamingInterface == null) {
                    streamingInterface = iface

                    for (e in 0 until iface.endpointCount) {
                        val ep = iface.getEndpoint(e)
                        when {
                            ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC &&
                                ep.direction == UsbConstants.USB_DIR_OUT -> {
                                endpointOut = ep.address
                                maxPacketSize = ep.maxPacketSize
                            }
                            ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC &&
                                ep.direction == UsbConstants.USB_DIR_IN -> {
                                endpointFeedback = ep.address
                            }
                        }
                    }
                }
            }
        }

        if (streamingInterface == null || endpointOut < 0) {
            conn.close()
            return null
        }

        val controlInterface = (0 until device.interfaceCount)
            .map { device.getInterface(it) }
            .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_AUDIO && it.interfaceSubclass == 1 }

        if (controlInterface != null && conn.claimInterface(controlInterface, true)) {
            claimedControlInterface = controlInterface
        }

        val claimed = conn.claimInterface(streamingInterface, true)
        if (!claimed) {
            claimedControlInterface?.let { conn.releaseInterface(it) }
            claimedControlInterface = null
            conn.close()
            return null
        }
        claimedInterface = streamingInterface

        val zeroAlt = (0 until device.interfaceCount)
            .map { device.getInterface(it) }
            .firstOrNull {
                it.interfaceClass == UsbConstants.USB_CLASS_AUDIO &&
                    it.interfaceSubclass == 2 && it.alternateSetting == 0
            }
        zeroAltInterface = zeroAlt
        if (zeroAlt != null) {
            conn.setInterface(zeroAlt)
        }
        Thread.sleep(100)

        val fd = conn.fileDescriptor
        val interfaceId = streamingInterface.id

        connection = conn
        currentDevice = device

        parseAudioControl(conn, controlInterface?.id ?: 0)
        val clockSourceId = parseClockSourceId(conn)
        parseClockSourceRates(conn, clockSourceId)
        val (bestAlt, bestBits) = parseBestAltSetting(conn, maxPacketSize)

        Log.i(
            TAG,
            "Opened ${device.productName}: uac=$uacMajor cs=0x${clockSourceId.toString(16)} " +
                "bestAlt=$bestAlt bestBits=$bestBits alts=$parsedAllAltConfigs"
        )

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

    fun resetAndReopen() {
        val conn = connection ?: return
        val fd = conn.fileDescriptor
        UsbAudioStream.nativeUsbReset(fd)
        cachedDeviceInfo = null
        claimedInterface = null
    }

    private fun parseClockSourceId(conn: UsbDeviceConnection): Int {
        val raw = conn.rawDescriptors ?: return -1
        var i = 0
        var inAudioControl = false

        while (i + 1 < raw.size) {
            val bLength = raw[i].toInt() and 0xFF
            if (bLength < 2 || i + bLength > raw.size) break
            val bDescriptorType = raw[i + 1].toInt() and 0xFF

            if (bDescriptorType == 0x04 && bLength >= 9) {
                val bInterfaceClass = raw[i + 5].toInt() and 0xFF
                val bInterfaceSubClass = raw[i + 6].toInt() and 0xFF
                inAudioControl = (bInterfaceClass == 1 && bInterfaceSubClass == 1)
            }

            if (inAudioControl && bDescriptorType == 0x24 && bLength >= 5) {
                val bDescriptorSubtype = raw[i + 2].toInt() and 0xFF
                if (bDescriptorSubtype == 0x0A) {
                    return raw[i + 3].toInt() and 0xFF
                }
            }
            i += bLength
        }
        return -1
    }

    private fun parseClockSourceRates(conn: UsbDeviceConnection, clockSourceId: Int) {
        val discrete = HashSet<Int>()
        val ranges = ArrayList<IntRange>()
        if (clockSourceId > 0 && uacMajor >= 2) {
            val wIndex = (clockSourceId shl 8) or ctrlInterface
            val buf = ByteArray(2 + 12 * 32)
            val ret = conn.controlTransfer(0xA1, 0x02, 0x0100, wIndex, buf, buf.size, 1000)
            if (ret >= 14) {
                val numSubRanges = u8(buf, 0) or (u8(buf, 1) shl 8)
                for (r in 0 until numSubRanges) {
                    val o = 2 + r * 12
                    if (o + 11 >= ret) break
                    val minHz = u8(buf, o) or (u8(buf, o + 1) shl 8) or
                        (u8(buf, o + 2) shl 16) or (u8(buf, o + 3) shl 24)
                    val maxHz = u8(buf, o + 4) or (u8(buf, o + 5) shl 8) or
                        (u8(buf, o + 6) shl 16) or (u8(buf, o + 7) shl 24)
                    val resHz = u8(buf, o + 8) or (u8(buf, o + 9) shl 8) or
                        (u8(buf, o + 10) shl 16) or (u8(buf, o + 11) shl 24)
                    if (minHz > 0 && maxHz >= minHz) {
                        if (minHz == maxHz || resHz == 0) {
                            discrete.add(minHz)
                        } else {
                            ranges.add(minHz..maxHz)
                        }
                    }
                }
            }
        }
        supportedDiscreteRates = discrete
        supportedRateRanges = ranges
        Log.i(TAG, "ClockSource rates: discrete=$discrete ranges=$ranges")
    }

    private fun isClockRateSupported(rateHz: Int): Boolean {
        if (rateHz <= 0) return false
        if (supportedDiscreteRates.isEmpty() && supportedRateRanges.isEmpty()) {
            return if (uacMajor < 2) rateHz <= 96000 else true
        }
        if (rateHz in supportedDiscreteRates) return true
        return supportedRateRanges.any { rateHz in it }
    }

    fun isSampleRateSupported(rateHz: Int): Boolean = isClockRateSupported(rateHz)

    fun getBestPcmBitDepth(): Int = cachedDeviceInfo?.bestBitDepth ?: 16

    private fun parseBestAltSetting(
        conn: UsbDeviceConnection,
        fallbackMaxPacket: Int
    ): Pair<Int, Int> {
        val raw = conn.rawDescriptors ?: return Pair(1, 16)
        val pcmAltSettings = mutableListOf<Pair<Int, Int>>()
        val allConfigs = mutableListOf<StreamAltConfig>()

        var i = 0
        var currentAlt = 0
        var inAudioStreaming = false
        var currentIsRawDsd = false
        var currentBitResolution = 0
        var currentMaxPacket = fallbackMaxPacket
        var hasFormatDesc = false

        var bestAlt = 1
        var bestBits = 16

        fun flushAlt() {
            if (currentAlt > 0 && hasFormatDesc) {
                val resolvedBits = if (currentIsRawDsd && currentBitResolution <= 8) 32 else currentBitResolution
                allConfigs.add(
                    StreamAltConfig(
                        altSetting = currentAlt,
                        bitDepth = resolvedBits,
                        isRawDsd = currentIsRawDsd,
                        maxPacketSize = currentMaxPacket
                    )
                )
                if (!currentIsRawDsd && currentBitResolution > 0) {
                    pcmAltSettings.add(Pair(currentAlt, currentBitResolution))
                    if (currentBitResolution > bestBits) {
                        bestBits = currentBitResolution
                        bestAlt = currentAlt
                    }
                }
            }
        }

        while (i + 1 < raw.size) {
            val bLength = raw[i].toInt() and 0xFF
            if (bLength < 2 || i + bLength > raw.size) break
            val bDescriptorType = raw[i + 1].toInt() and 0xFF

            if (bDescriptorType == 0x04 && bLength >= 9) {
                flushAlt()
                val bInterfaceClass = raw[i + 5].toInt() and 0xFF
                val bInterfaceSubClass = raw[i + 6].toInt() and 0xFF
                val bAlternateSetting = raw[i + 3].toInt() and 0xFF
                inAudioStreaming = (bInterfaceClass == 1 && bInterfaceSubClass == 2)
                currentAlt = if (inAudioStreaming) bAlternateSetting else 0
                currentIsRawDsd = false
                currentBitResolution = 0
                currentMaxPacket = fallbackMaxPacket
                hasFormatDesc = false
            } else if (inAudioStreaming && currentAlt > 0 && bDescriptorType == 0x24 && bLength >= 4) {
                val bDescriptorSubtype = raw[i + 2].toInt() and 0xFF
                if (bDescriptorSubtype == 0x01 && bLength >= 10) {
                    val bmFormats = u8(raw, i + 6) or (u8(raw, i + 7) shl 8) or
                        (u8(raw, i + 8) shl 16) or (u8(raw, i + 9) shl 24)
                    currentIsRawDsd = (bmFormats and UAC2_FORMAT_TYPE_I_RAW_DATA) != 0
                } else if (bDescriptorSubtype == 0x02 && bLength >= 6) {
                    currentBitResolution = u8(raw, i + 5)
                    hasFormatDesc = true
                }
            } else if (inAudioStreaming && currentAlt > 0 && bDescriptorType == 0x05 && bLength >= 7) {
                val epAddr = u8(raw, i + 2)
                val epAttr = u8(raw, i + 3) and 0x03
                if ((epAddr and 0x80) == 0 && epAttr == 0x01) {
                    val rawMaxPkt = u8(raw, i + 4) or (u8(raw, i + 5) shl 8)
                    val baseSize = rawMaxPkt and 0x07FF
                    val mult = 1 + ((rawMaxPkt shr 11) and 0x03)
                    currentMaxPacket = baseSize * mult
                }
            }

            i += bLength
        }
        flushAlt()

        parsedAltSettings = pcmAltSettings
        parsedAllAltConfigs = allConfigs
        return Pair(bestAlt, bestBits)
    }

    /**
     * Find UAC2 Native DSD (TYPE_I_RAW_DATA) alt setting if the connected DAC supports
     * the given 1-bit DSD sample rate (e.g. 2822400, 5644800, 11289600, 22579200).
     */
    fun findDsdAltSetting(dsdBitRate: Int): StreamAltConfig? {
        val dsdCfg = parsedAllAltConfigs.firstOrNull { it.isRawDsd } ?: return null
        if (dsdBitRate <= 0) return null

        val wordRate = dsdBitRate / 32
        if (!isClockRateSupported(wordRate) && !isClockRateSupported(dsdBitRate)) {
            Log.i(TAG, "findDsdAltSetting($dsdBitRate): clock rate $wordRate/$dsdBitRate not in DAC range")
            return null
        }

        val bytesPerMicroframe = ceil((dsdBitRate * 2.0 / 8.0) / 8000.0).toInt()
        if (dsdCfg.maxPacketSize > 0 && bytesPerMicroframe > dsdCfg.maxPacketSize) {
            Log.i(
                TAG,
                "findDsdAltSetting($dsdBitRate): packet $bytesPerMicroframe > maxPacket ${dsdCfg.maxPacketSize}"
            )
            return null
        }

        return dsdCfg
    }

    /**
     * Configure UAC2 Clock Source for Native DSD playback.
     * Standard UAC2 TYPE_I_RAW_DATA (DSD_U32) clocks at dsdBitRate / 32 (e.g. 352800 Hz for DSD256).
     */
    fun setDsdSampleRate(dsdBitRate: Int): Boolean {
        val wordRate = dsdBitRate / 32
        val preferRawBitRate = supportedDiscreteRates.contains(dsdBitRate) &&
            !supportedDiscreteRates.contains(wordRate)
        val primaryRate = if (preferRawBitRate) dsdBitRate else wordRate
        val secondaryRate = if (preferRawBitRate) wordRate else dsdBitRate

        if (setSampleRate(primaryRate)) return true
        return setSampleRate(secondaryRate)
    }

    fun findAltSettingForBitDepth(targetBitDepth: Int): Pair<Int, Int> {
        if (parsedAltSettings.isEmpty()) {
            val info = cachedDeviceInfo ?: return Pair(1, 16)
            return Pair(info.bestAltSetting, info.bestBitDepth)
        }

        val exact = parsedAltSettings.firstOrNull { it.second == targetBitDepth }
        if (exact != null) return exact

        val higher = parsedAltSettings
            .filter { it.second > targetBitDepth }
            .minByOrNull { it.second }
        if (higher != null) return higher

        return parsedAltSettings.maxByOrNull { it.second } ?: Pair(1, 16)
    }

    // ------------------------------------------------------------------------------------------
    // AudioControl topology + hardware volume (UAC1 and UAC2)
    // ------------------------------------------------------------------------------------------

    @Volatile
    private var ctrlInterface: Int = 0

    @Volatile
    private var uacMajor: Int = 2

    private class VolumeControl(
        val unitId: Int,
        val channels: IntArray,
        val minRaw: Int,
        val maxRaw: Int,
        val resRaw: Int
    )

    @Volatile
    private var volumeControl: VolumeControl? = null

    val hasHardwareVolume: Boolean get() = volumeControl != null

    private val pendingVolumePercent = AtomicInteger(-1)
    private val volumeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "UsbDacVolume").apply { isDaemon = true }
    }

    private fun u8(raw: ByteArray, idx: Int): Int = raw[idx].toInt() and 0xFF
    private fun s16(lo: Byte, hi: Byte): Int =
        ((lo.toInt() and 0xFF) or (hi.toInt() shl 8)).toShort().toInt()

    private fun parseAudioControl(conn: UsbDeviceConnection, fallbackCtrlIface: Int) {
        volumeControl = null
        ctrlInterface = fallbackCtrlIface
        val raw = conn.rawDescriptors ?: return

        class FeatureUnit(val id: Int, val volumeChannels: List<Int>)

        val inputTypes = HashMap<Int, Int>()
        val sources = HashMap<Int, IntArray>()
        val featureUnits = ArrayList<FeatureUnit>()
        var inAc = false
        var ctrl = -1
        var major = 0

        var i = 0
        while (i + 1 < raw.size) {
            val len = u8(raw, i)
            if (len < 2 || i + len > raw.size) break
            val type = u8(raw, i + 1)

            if (type == 0x04 && len >= 9) {
                inAc = u8(raw, i + 5) == 1 && u8(raw, i + 6) == 1
                if (inAc && ctrl < 0) ctrl = u8(raw, i + 2)
            } else if (inAc && type == 0x24 && len >= 4) {
                when (u8(raw, i + 2)) {
                    0x01 -> if (len >= 5) major = u8(raw, i + 4)
                    0x02 -> if (len >= 6) inputTypes[u8(raw, i + 3)] = u8(raw, i + 4) or (u8(raw, i + 5) shl 8)
                    0x03 -> if (len >= 8) sources[u8(raw, i + 3)] = intArrayOf(u8(raw, i + 7))
                    0x04, 0x05 -> if (len >= 6) {
                        val pins = u8(raw, i + 4)
                        if (i + 5 + pins <= i + len) {
                            sources[u8(raw, i + 3)] = IntArray(pins) { u8(raw, i + 5 + it) }
                        }
                    }
                    0x06 -> if (len >= 7) {
                        val id = u8(raw, i + 3)
                        sources[id] = intArrayOf(u8(raw, i + 4))
                        val volCh = ArrayList<Int>()
                        if (major >= 2) {
                            val n = (len - 6) / 4
                            for (c in 0 until n) {
                                val o = i + 5 + c * 4
                                if (o + 3 >= i + len) break
                                val word = u8(raw, o) or (u8(raw, o + 1) shl 8) or
                                    (u8(raw, o + 2) shl 16) or (u8(raw, o + 3) shl 24)
                                if (((word shr 2) and 0x3) == 0x3) volCh.add(c)
                            }
                        } else {
                            val size = u8(raw, i + 5)
                            if (size > 0) {
                                val n = (len - 7) / size
                                for (c in 0 until n) {
                                    val o = i + 6 + c * size
                                    if (o >= i + len) break
                                    if (u8(raw, o) and 0x02 != 0) volCh.add(c)
                                }
                            }
                        }
                        featureUnits.add(FeatureUnit(id, volCh))
                    }
                }
            }
            i += len
        }

        if (ctrl >= 0) ctrlInterface = ctrl
        if (major > 0) uacMajor = major

        fun fromUsbStreaming(id: Int, seen: MutableSet<Int>): Boolean {
            if (!seen.add(id)) return false
            if (inputTypes[id] == 0x0101) return true
            return sources[id]?.any { fromUsbStreaming(it, seen) } == true
        }

        val unit = featureUnits.firstOrNull {
            it.volumeChannels.isNotEmpty() && fromUsbStreaming(it.id, HashSet())
        } ?: return

        val channels = if (0 in unit.volumeChannels) intArrayOf(0)
        else unit.volumeChannels.filter { it > 0 }.take(2).toIntArray()
        if (channels.isEmpty()) return

        val range = readVolumeRange(conn, unit.id, channels[0]) ?: return
        volumeControl = VolumeControl(unit.id, channels, range[0], range[1], range[2])
    }

    private fun readVolumeRange(conn: UsbDeviceConnection, unitId: Int, channel: Int): IntArray? {
        val wValue = (0x02 shl 8) or channel
        val wIndex = (unitId shl 8) or ctrlInterface
        if (uacMajor >= 2) {
            val buf = ByteArray(2 + 6 * 16)
            val ret = conn.controlTransfer(0xA1, 0x02, wValue, wIndex, buf, buf.size, 1000)
            if (ret < 8) return null
            val n = (buf[0].toInt() and 0xFF) or ((buf[1].toInt() and 0xFF) shl 8)
            if (n <= 0) return null
            var mn = Int.MAX_VALUE
            var mx = Int.MIN_VALUE
            var res = 0
            for (k in 0 until n) {
                val o = 2 + k * 6
                if (o + 5 >= ret) break
                mn = minOf(mn, s16(buf[o], buf[o + 1]))
                mx = maxOf(mx, s16(buf[o + 2], buf[o + 3]))
                if (res == 0) res = s16(buf[o + 4], buf[o + 5])
            }
            if (mn == Int.MAX_VALUE || mx <= mn) return null
            return intArrayOf(mn, mx, if (res > 0) res else 1)
        }
        val b = ByteArray(2)
        fun get(req: Int): Int? =
            if (conn.controlTransfer(0xA1, req, wValue, wIndex, b, 2, 1000) >= 2) s16(b[0], b[1]) else null
        val mn = get(0x82) ?: return null
        val mx = get(0x83) ?: return null
        val res = get(0x84) ?: 1
        if (mx <= mn) return null
        return intArrayOf(mn, mx, if (res > 0) res else 1)
    }

    fun setHardwareVolumePercent(percent: Int): Boolean {
        if (volumeControl == null) return false
        pendingVolumePercent.set(percent.coerceIn(0, 100))
        volumeExecutor.execute {
            val p = pendingVolumePercent.getAndSet(-1)
            if (p >= 0) applyHardwareVolume(p)
        }
        return true
    }

    private fun applyHardwareVolume(percent: Int) {
        val conn = connection ?: return
        val vc = volumeControl ?: return
        val target = if (percent <= 0) {
            vc.minRaw
        } else {
            val hi = vc.maxRaw
            val lo = maxOf(vc.minRaw, hi - HW_VOLUME_RANGE_DB * 256)
            val raw = lo + ((hi - lo) * (percent / 100f)).toInt()
            val steps = Math.round((hi - raw).toFloat() / vc.resRaw)
            (hi - steps * vc.resRaw).coerceIn(vc.minRaw, vc.maxRaw)
        }
        val data = byteArrayOf((target and 0xFF).toByte(), ((target shr 8) and 0xFF).toByte())
        val wIndex = (vc.unitId shl 8) or ctrlInterface
        for (ch in vc.channels) {
            conn.controlTransfer(0x21, 0x01, (0x02 shl 8) or ch, wIndex, data, 2, 1000)
        }
    }

    fun closeDevice() {
        cachedDeviceInfo = null
        parsedAltSettings = emptyList()
        parsedAllAltConfigs = emptyList()
        supportedDiscreteRates = emptySet()
        supportedRateRanges = emptyList()
        volumeControl = null
        pendingVolumePercent.set(-1)

        val conn = connection
        if (conn != null) {
            try {
                zeroAltInterface?.let { conn.setInterface(it) }
            } catch (_: Exception) {
            }
            claimedInterface?.let { iface ->
                try {
                    conn.releaseInterface(iface)
                } catch (_: Exception) {
                }
            }
            claimedControlInterface?.let { ctrlIface ->
                try {
                    conn.releaseInterface(ctrlIface)
                } catch (_: Exception) {
                }
            }
            // Reset bus USB agar driver kernel snd-usb-audio otomatis menempel kembali tanpa cabut-colok DAC
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    conn.resetDevice()
                } else {
                    UsbAudioStream.nativeUsbReset(conn.fileDescriptor)
                }
            } catch (e: Exception) {
                Log.w(TAG, "resetDevice on close failed: ${e.message}")
            }
            try {
                conn.close()
            } catch (_: Exception) {
            }
        }

        zeroAltInterface = null
        claimedInterface = null
        claimedControlInterface = null
        connection = null
        currentDevice = null
    }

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
            intArrayOf(
                0x05, 0x09, 0x0A, 0x0B, 0x0C, 0x0D,
                0x28, 0x29, 0x2A, 0x06, 0x07, 0x08,
                0x10, 0x11, 0x12, 0x20, 0x21, 0x22
            )
        }

        for (csId in clockSourceIds) {
            val wIndex = (csId shl 8) or ctrlInterface
            val ret = conn.controlTransfer(
                0x21,
                0x01,
                0x0100,
                wIndex,
                data,
                data.size,
                1000
            )
            if (ret >= 0) {
                Log.i(TAG, "setSampleRate($sampleRateHz Hz): SUCCESS cs=0x${csId.toString(16)}")
                return true
            }
        }

        Log.w(TAG, "setSampleRate($sampleRateHz Hz): failed")
        return false
    }

    fun readSampleRate(): Int {
        val conn = connection ?: return -1
        val data = ByteArray(4)

        val detectedId = cachedDeviceInfo?.clockSourceId ?: -1
        val clockSourceIds = if (detectedId > 0) intArrayOf(detectedId)
        else intArrayOf(0x05, 0x09, 0x0A, 0x0B, 0x0C, 0x28, 0x29)
        for (csId in clockSourceIds) {
            val wIndex = (csId shl 8) or ctrlInterface
            val ret = conn.controlTransfer(
                0xA1,
                0x01,
                0x0100,
                wIndex,
                data,
                data.size,
                1000
            )
            if (ret >= 4) {
                return (data[0].toInt() and 0xFF) or
                    ((data[1].toInt() and 0xFF) shl 8) or
                    ((data[2].toInt() and 0xFF) shl 16) or
                    ((data[3].toInt() and 0xFF) shl 24)
            }
        }
        return -1
    }

    fun readClockValid(): Boolean {
        val conn = connection ?: return false
        val data = ByteArray(1)

        val detectedId = cachedDeviceInfo?.clockSourceId ?: -1
        val clockSourceIds = if (detectedId > 0) intArrayOf(detectedId)
        else intArrayOf(0x05, 0x09, 0x0A, 0x0B, 0x0C, 0x28, 0x29)
        for (csId in clockSourceIds) {
            val wIndex = (csId shl 8) or ctrlInterface
            val ret = conn.controlTransfer(
                0xA1,
                0x01,
                0x0200,
                wIndex,
                data,
                data.size,
                1000
            )
            if (ret >= 1) {
                return (data[0].toInt() and 0x01) == 1
            }
        }
        return false
    }

    fun setAltSetting(altSetting: Int): Boolean {
        val conn = connection ?: return false
        val device = currentDevice ?: return false

        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_AUDIO &&
                iface.interfaceSubclass == 2 &&
                iface.alternateSetting == altSetting
            ) {
                val result = conn.setInterface(iface)
                Log.i(TAG, "setAltSetting($altSetting): $result")
                return result
            }
        }
        return false
    }
}
