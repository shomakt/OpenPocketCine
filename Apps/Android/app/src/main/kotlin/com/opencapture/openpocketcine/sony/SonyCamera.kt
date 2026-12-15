package com.opencapture.openpocketcine.sony

import java.io.IOException
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One Sony device property as the camera describes it (0x9209 descriptor). */
data class SonyProp(
    val code: Int,
    val dataType: Int,
    val writable: Boolean,
    val enabled: Boolean,
    val current: Long,
    /** Enumerated values the camera accepts now; empty for a range or no form. */
    val choices: List<Long> = emptyList(),
    val rangeMin: Long? = null,
    val rangeMax: Long? = null,
    val rangeStep: Long? = null,
)

/** What the stage and the controls read from a Sony body. */
data class SonyState(
    val model: String = "",
    val iso: SonyProp? = null,
    val shutter: SonyProp? = null,
    val fNumber: SonyProp? = null,
    val whiteBalance: SonyProp? = null,
    val colorTemp: SonyProp? = null,
    val exposureProgram: SonyProp? = null,
    /** 0xD21D: true while the camera records; null until reported. */
    val recording: Boolean? = null,
    val battery: Int? = null,
    val liveViewEnabled: Boolean? = null,
    /** 0xD023: the ISO the body uses now (with ISO AUTO the only ISO it reports). */
    val isoActual: Long? = null,
    /** 0xD20E battery icon as (lit bars, bar count); null when unknown or not reported. */
    val batteryBars: Pair<Int, Int>? = null,
    /** 0xD20E reports USB power. */
    val externalPower: Boolean = false,
    /** 0x500A: MF, AF-S, AF-C, AF-A, DMF. */
    val focusMode: SonyProp? = null,
    /** 0xD22C: wide, zone, center, flexible spot, tracking variants. */
    val focusArea: SonyProp? = null,
    /** 0xD213: true while the body reports focus achieved; null until reported. */
    val focusFound: Boolean? = null,
    /** 0xD24A/0xD258: movie time left on the card slots in seconds (the larger); null when not reported. */
    val mediaSeconds: Long? = null,
)

/**
 * A Sony Alpha (2020+ "Camera Control PTP 3": ILCE-7M4, ILCE-7SM3) over PTP/IP: the SDIO
 * session, property polling (0x9209), settings (0x9205), buttons (0x9207) and JPEG live view
 * (GetObject 0xFFFFC002). With Access Authentication, PTP/IP runs through an SSH tunnel.
 * Blocking; call from an IO thread.
 */
class SonyCamera(
    private val config: SonyCameraConfig,
    private val address: String,
    private val bind: (Socket) -> Unit,
    private val guid: ByteArray,
    private val rawLog: (String) -> Unit,
) {
    private var tunnel: SonySshTunnel? = null
    private var ptp: PtpIp? = null
    private val props = java.util.concurrent.ConcurrentHashMap<Int, SonyProp>()
    @Volatile private var liveViewReady = false

    /** The SSH host key fingerprint (Access Authentication only). */
    var hostKey: String = ""
        private set
    var modelName: String = ""
        private set

    val isOpen: Boolean get() = ptp?.closed == false && (tunnel == null || tunnel?.isOpen == true)

    /** Opens the session and returns the body's identity (its PTP/IP GUID). */
    fun connect(): ByteArray {
        try {
            val (host, port, sockBind) = if (config.usesAuthentication) {
                val t = SonySshTunnel(address, config.user, config.password, config.hostKey, bind)
                tunnel = t
                val local = t.open()
                hostKey = t.hostKey
                log("sony: ssh tunnel up ($address) key=$hostKey")
                Triple("127.0.0.1", local, { _: Socket -> })
            } else {
                Triple(address, PtpIp.PORT, bind)
            }
            val p = PtpIp(host, port, sockBind, guid, "PocketCine")
            ptp = p
            p.onEvent = { code, _ -> if (code == EV_PROP_CHANGED) changed = true }
            // Pairing mode: the camera answers only after OK on its screen.
            p.open(connectTimeoutMs = 5_000, readTimeoutMs = PAIRING_TIMEOUT_MS)
            modelName = p.responderName
            log("sony: ptp/ip up name=${p.responderName}")
            check(p.transact(OC_OPEN_SESSION, intArrayOf(1)), "OpenSession", allow = setOf(PtpIp.RC_SESSION_ALREADY_OPEN))
            // Paired: a silent camera (powered off, out of range) must fail fast, not after 60 s.
            p.setReadTimeout(SESSION_TIMEOUT_MS)
            p.transact(OC_GET_DEVICE_INFO)
            check(p.transact(OC_SDIO_CONNECT, intArrayOf(1, 0, 0)), "SDIO connect 1")
            check(p.transact(OC_SDIO_CONNECT, intArrayOf(2, 0, 0)), "SDIO connect 2")
            var info = p.transact(OC_SDIO_GET_EXT_DEVICE_INFO, intArrayOf(SDI_VERSION, 1))
            var tries = 0
            while (info.ok && info.data.isEmpty() && tries++ < 20) {
                Thread.sleep(100)
                info = p.transact(OC_SDIO_GET_EXT_DEVICE_INFO, intArrayOf(SDI_VERSION, 1))
            }
            check(info, "SDIO device info")
            if (info.data.size >= 2) log("sony: sdi version 0x%x".format(PtpIp.u16(info.data, 0)))
            check(p.transact(OC_SDIO_CONNECT, intArrayOf(3, 0, 0)), "SDIO connect 3")
            // PC remote setting priority (the camera resets it when the session closes).
            runCatching { setValue(DPC_POSITION_KEY, 1, DT_UINT8) }
            refreshAll(onlyChanged = false)
            return p.responderGuid
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    @Volatile private var changed = true

    /** Every line names the body ("sony[ILCE-7M4]: ..."), so two Sony cameras can be told apart in the log. */
    private fun log(line: String) {
        val name = modelName.ifEmpty { "?" }
        rawLog(if (line.startsWith("sony: ")) "sony[$name]: " + line.removePrefix("sony: ") else line)
    }

    /**
     * Last battery percent the camera reported in 0..100. Some bodies drop 0xD218 to -1 for a few
     * seconds after a battery swap or on USB power; the readout keeps the last real value then
     * instead of falling back to the coarse icon.
     */
    @Volatile private var lastBatteryPercent: Int? = null

    private fun check(r: PtpIp.Response, what: String, allow: Set<Int> = emptySet()) {
        if (!r.ok && r.code !in allow) throw IOException("$what refused (0x%04X)${authHint(r.code)}".format(r.code))
    }

    private fun authHint(code: Int): String = when (code) {
        0xA101 -> " – authentication failed"
        0xA104 -> " – camera needs a newer protocol"
        0xA106 -> " – camera busy (menu open?)"
        PtpIp.RC_ACCESS_DENIED -> " – access denied"
        else -> ""
    }

    @Synchronized
    private fun refreshAll(onlyChanged: Boolean) {
        val p = ptp ?: throw IOException("closed")
        val r = p.transact(OC_SDIO_GET_ALL_EXT_DEVICE_PROP_INFO, intArrayOf(if (onlyChanged) 1 else 0, 1))
        check(r, "read settings")
        val parsed = parseAll(r.data) { msg -> if (!parseLogged) log("sony: 9209 $msg") }
        // Diagnostics: which property moved, so a dial turned on the body names its code.
        if (parseLogged) {
            val moved = parsed.mapNotNull { n ->
                val o = props[n.code]
                if (o != null && o.current != n.current) "0x%04X:%d>%d".format(n.code, o.current, n.current) else null
            }
            if (moved.isNotEmpty() && moved.size < 40) log("sony: changed ${moved.joinToString(" ")}")
        }
        for (prop in parsed) props[prop.code] = prop
        if (!onlyChanged && !parseLogged) {
            parseLogged = true
            log("sony: 9209 bytes=${r.data.size} props=${parsed.size} iso=${props[DPC_ISO]?.current} battery=${props[DPC_BATTERY]?.current} head=${hex(r.data, 0, 48)}")
            parsed.chunked(50).forEachIndexed { i, part ->
                log("sony: props[$i] " + part.joinToString(" ") { "%04X/%d%s=%d#%d".format(it.code, it.dataType, if (it.writable) "w" else "", it.current, it.choices.size) })
            }
        }
    }

    @Volatile private var parseLogged = false

    /** Reads the camera's settings now (changes only, unless an event or 5 s asks for all). */
    fun refresh(): SonyState {
        val now = System.currentTimeMillis()
        val full = now - lastFull > 5_000
        if (full) lastFull = now
        // Cleared before the read: an event arriving during it asks for the next read.
        val all = full || changed
        changed = false
        refreshAll(onlyChanged = !all)
        return snapshot()
    }

    private var lastFull = 0L

    fun snapshot(): SonyState = synchronized(this) {
        SonyState(
            model = modelName,
            iso = props[DPC_ISO],
            shutter = props[DPC_SHUTTER],
            fNumber = props[DPC_FNUMBER],
            whiteBalance = props[DPC_WHITE_BALANCE],
            colorTemp = props[DPC_COLOR_TEMP],
            exposureProgram = props[DPC_EXPOSURE_PROGRAM],
            recording = props[DPC_RECORDING_STATE]?.current?.let { it == 1L },
            battery = props[DPC_BATTERY]?.current?.toInt()?.takeIf { it in 0..100 }
                ?.also { lastBatteryPercent = it } ?: lastBatteryPercent,
            liveViewEnabled = props[DPC_LIVE_VIEW_STATUS]?.current?.let { it == 1L },
            isoActual = props[DPC_ISO_ACTUAL]?.current?.takeIf { it in 1..10_000_000 },
            batteryBars = props[DPC_BATTERY_INDICATOR]?.current?.let(::batteryBars),
            externalPower = props[DPC_BATTERY_INDICATOR]?.current?.let { it in 0x10000L..0x1FFFFL } == true,
            focusMode = props[DPC_FOCUS_MODE],
            focusArea = props[DPC_FOCUS_AREA],
            focusFound = props[DPC_FOCUS_FOUND]?.current?.let { it == 2L },
            mediaSeconds = listOfNotNull(props[DPC_SLOT1_TIME]?.current, props[DPC_SLOT2_TIME]?.current)
                .filter { it in 0L..0xFFFFFFF0L }.maxOrNull(),
        )
    }

    /** Sets a value property (0x9205) in its descriptor's datatype. */
    fun setValue(code: Int, value: Long, dataType: Int? = null) {
        val p = ptp ?: throw IOException("closed")
        val type = dataType ?: props[code]?.dataType ?: DT_UINT32
        val r = p.transact(OC_SDIO_SET_EXT_DEVICE_PROP_VALUE, intArrayOf(code, 1), encode(value, type))
        check(r, "set 0x%04X".format(code))
        changed = true
    }

    /** Presses a button control (0x9207): Down then Up. */
    fun press(code: Int) {
        val p = ptp ?: throw IOException("closed")
        check(p.transact(OC_SDIO_CONTROL_DEVICE, intArrayOf(code, 1), encode(2, DT_UINT16)), "button down")
        Thread.sleep(80)
        check(p.transact(OC_SDIO_CONTROL_DEVICE, intArrayOf(code, 1), encode(1, DT_UINT16)), "button up")
        changed = true
    }

    /** Sets a control (0x9207) to one value, without the Down/Up pair of [press]. */
    fun controlValue(code: Int, value: Long, type: Int) {
        val p = ptp ?: throw IOException("closed")
        check(p.transact(OC_SDIO_CONTROL_DEVICE, intArrayOf(code, 1), encode(value, type)), "control 0x%04X".format(code))
        changed = true
    }

    /**
     * One-shot AF: S1 half-press (0xD2C1), wait up to 1.5 s for focus (0xD213), release. True when the
     * body reports focus; in movie AF-C it keeps focusing on its own and may not report it.
     */
    fun autoFocus(): Boolean {
        controlValue(DPC_HALF_PRESS, 2, DT_UINT16)
        try {
            for (i in 0 until 15) {
                Thread.sleep(100)
                refreshAll(onlyChanged = true)
                if (props[DPC_FOCUS_FOUND]?.current == 2L) return true
            }
            return false
        } finally {
            runCatching { controlValue(DPC_HALF_PRESS, 1, DT_UINT16) }
        }
    }

    /**
     * Tap to focus: the AF point (0xD2DC, x<<16|y on Sony's 640x480 touch grid) at ([fx], [fy]) of the
     * picture, after switching a non-spot focus area to Flexible Spot; then one AF unless the lens is MF.
     */
    fun focusAt(fx: Float, fy: Float): Boolean {
        val area = props[DPC_FOCUS_AREA]
        if (area != null && area.writable && area.enabled && area.current !in POINT_FOCUS_AREAS) {
            val pick = area.choices.firstOrNull { it == AREA_FLEXIBLE_SPOT_M } ?: area.choices.firstOrNull { it in POINT_FOCUS_AREAS }
            if (pick != null) setValue(DPC_FOCUS_AREA, pick)
        }
        val x = (fx.coerceIn(0f, 1f) * 639f).toLong()
        val y = (fy.coerceIn(0f, 1f) * 479f).toLong()
        controlValue(DPC_AF_AREA_POSITION, (x shl 16) or y, DT_UINT32)
        return if (props[DPC_FOCUS_MODE]?.current == FOCUS_MF) false else autoFocus()
    }

    /** Manual focus drive (0xD2D1): negative steps toward Near, positive toward Far, 1..7 per call. */
    fun manualFocus(steps: Int) = controlValue(DPC_MF_ADJUST, steps.coerceIn(-7, 7).toLong(), DT_INT16)

    /**
     * Sets the camera clock (0xD223, write-only string "YYYYMMDDThhmmss.0", local time) from [at].
     * Sony bodies take the digits as their local clock, like libgphoto2's "datetime".
     */
    fun setClock(at: java.time.LocalDateTime) {
        val p = ptp ?: throw IOException("closed")
        val text = "%04d%02d%02dT%02d%02d%02d.0".format(at.year, at.monthValue, at.dayOfMonth, at.hour, at.minute, at.second)
        val r = p.transact(OC_SDIO_SET_EXT_DEVICE_PROP_VALUE, intArrayOf(DPC_DATE_TIME, 1), encodeString(text))
        check(r, "set clock")
        log("sony: clock set to $text")
    }

    fun setFocusMode(value: Long) = setValue(DPC_FOCUS_MODE, value)
    fun setFocusArea(value: Long) = setValue(DPC_FOCUS_AREA, value)

    fun setIso(value: Long) = setValue(DPC_ISO, value)
    fun setShutter(value: Long) = setValue(DPC_SHUTTER, value)
    fun setFNumber(value: Long) = setValue(DPC_FNUMBER, value)
    fun setWhiteBalance(value: Long) = setValue(DPC_WHITE_BALANCE, value)
    fun setColorTemp(kelvin: Long) {
        if (props[DPC_WHITE_BALANCE]?.current != WB_COLOR_TEMP) setValue(DPC_WHITE_BALANCE, WB_COLOR_TEMP)
        setValue(DPC_COLOR_TEMP, kelvin)
    }

    /**
     * Starts or stops movie recording. The Movie button toggles, so it is pressed only when the
     * camera's own recording state differs; true when the camera then reports [start].
     */
    fun setRecording(start: Boolean): Boolean { synchronized(recordLock) {
        refreshAll(onlyChanged = false)
        val now = props[DPC_RECORDING_STATE]?.current?.let { it == 1L }
        if (now == start) return true
        // The Movie button toggles: pressing it without knowing the state could do the opposite.
        if (now == null) throw IOException("the camera does not report its recording state")
        press(DPC_MOVIE_REC)
        repeat(30) {
            Thread.sleep(100)
            refreshAll(onlyChanged = true)
            if (props[DPC_RECORDING_STATE]?.current?.let { it == 1L } == start) return true
        }
        return false
    } }

    fun startLiveView() {
        val p = ptp ?: throw IOException("closed")
        runCatching { p.transact(OC_GET_OBJECT_INFO, intArrayOf(LIVE_VIEW_HANDLE)) }
        liveViewReady = true
    }

    /** One live-view JPEG, or null when the camera has no new frame yet. */
    fun liveViewJpeg(): ByteArray? {
        val p = ptp ?: throw IOException("closed")
        if (!liveViewReady) startLiveView()
        val r = p.transact(OC_GET_OBJECT, intArrayOf(LIVE_VIEW_HANDLE))
        if (!r.ok) {
            if (r.code == PtpIp.RC_ACCESS_DENIED || r.code == RC_INVALID_OBJECT_HANDLE || r.code == PtpIp.RC_DEVICE_BUSY) return null
            throw IOException("live view refused (0x%04X)".format(r.code))
        }
        val d = r.data
        if (d.size < 8) return null
        val offset = PtpIp.u32(d, 0)
        val size = PtpIp.u32(d, 4)
        if (offset < 8 || size <= 0 || offset.toLong() + size > d.size) return null
        return d.copyOfRange(offset, offset + size)
    }

    private val recordLock = Any()

    /**
     * Ends the session. Never blocks the main thread: a live-view read may hold the channel for
     * seconds, so CloseSession gets 1.5 s and the sockets are closed regardless.
     */
    fun close() {
        val p = ptp
        val t = tunnel
        ptp = null
        tunnel = null
        if (p == null && t == null) return
        val work = Runnable {
            if (p != null && !p.closed) {
                val sender = Thread({ runCatching { p.transact(OC_CLOSE_SESSION) } }, "SonyCloseSession")
                sender.isDaemon = true
                sender.start()
                runCatching { sender.join(1_500) }
            }
            p?.close()
            t?.close()
            Unit
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            Thread(work, "SonyClose").apply { isDaemon = true }.start()
        } else {
            work.run()
        }
    }

    companion object {
        const val SESSION_TIMEOUT_MS = 8_000
        const val OC_GET_DEVICE_INFO = 0x1001
        const val OC_OPEN_SESSION = 0x1002
        const val OC_CLOSE_SESSION = 0x1003
        const val OC_GET_OBJECT_INFO = 0x1008
        const val OC_GET_OBJECT = 0x1009
        const val OC_SDIO_CONNECT = 0x9201
        const val OC_SDIO_GET_EXT_DEVICE_INFO = 0x9202
        const val OC_SDIO_SET_EXT_DEVICE_PROP_VALUE = 0x9205
        const val OC_SDIO_CONTROL_DEVICE = 0x9207
        const val OC_SDIO_GET_ALL_EXT_DEVICE_PROP_INFO = 0x9209

        const val SDI_VERSION = 0x012C
        /** 0xFFFFC002 as a signed Int. */
        const val LIVE_VIEW_HANDLE = -0x3FFE
        const val RC_INVALID_OBJECT_HANDLE = 0x2009
        const val EV_PROP_CHANGED = 0xC203
        const val PAIRING_TIMEOUT_MS = 60_000

        const val DPC_WHITE_BALANCE = 0x5005
        const val DPC_FNUMBER = 0x5007
        const val DPC_EXPOSURE_PROGRAM = 0x500E
        const val DPC_SHUTTER = 0xD20D
        const val DPC_COLOR_TEMP = 0xD20F
        const val DPC_BATTERY = 0xD218
        const val DPC_BATTERY_INDICATOR = 0xD20E
        const val DPC_ISO_ACTUAL = 0xD023
        const val DPC_RECORDING_STATE = 0xD21D
        const val DPC_ISO = 0xD21E
        const val DPC_LIVE_VIEW_STATUS = 0xD221
        const val DPC_POSITION_KEY = 0xD25A
        const val DPC_MOVIE_REC = 0xD2C8
        const val DPC_DATE_TIME = 0xD223
        const val DPC_SLOT1_TIME = 0xD24A
        const val DPC_SLOT2_TIME = 0xD258
        const val DPC_FOCUS_MODE = 0x500A
        const val DPC_FOCUS_AREA = 0xD22C
        const val DPC_FOCUS_FOUND = 0xD213
        const val DPC_HALF_PRESS = 0xD2C1
        const val DPC_MF_ADJUST = 0xD2D1
        const val DPC_AF_AREA_POSITION = 0xD2DC
        const val FOCUS_MF = 0x0001L
        const val AREA_FLEXIBLE_SPOT_M = 0x0102L
        /** Focus areas that follow a point: Flexible Spot S/M/L, Expand, and their tracking forms. */
        val POINT_FOCUS_AREAS = setOf(0x0101L, 0x0102L, 0x0103L, 0x0104L, 0x0204L, 0x0205L, 0x0206L, 0x0207L)

        const val WB_AUTO = 0x0002L
        const val WB_COLOR_TEMP = 0x8012L
        const val ISO_AUTO = 0x00FFFFFFL

        const val DT_INT8 = 1
        const val DT_UINT8 = 2
        const val DT_INT16 = 3
        const val DT_UINT16 = 4
        const val DT_INT32 = 5
        const val DT_UINT32 = 6
        const val DT_INT64 = 7
        const val DT_UINT64 = 8
        const val DT_INT128 = 9
        const val DT_UINT128 = 10
        const val DT_STRING = 0xFFFF

        /**
         * Sony's battery icon over PTP/IP: 2 pre-end, 3..6 = 1/4..4/4, 7 and above full; the same plus
         * 0x10000 on USB power (0x10000 alone: USB power, no level). Measured 2026-12-15 with both
         * batteries full: A7S III reads 6 or 7, A7 IV reads 7 with 0xD218 = 100 (so 7..9 are not
         * thirds, as the Remote SDK numbering suggested); A7 IV reads 4 at 14 % and 5 at 21 %.
         */
        fun batteryBars(v: Long): Pair<Int, Int>? {
            val level = if (v > 0x10000L) v - 0x10000L else v
            return when (level) {
                2L -> 0 to 4
                in 3L..6L -> (level - 2).toInt() to 4
                in 7L..9L -> 4 to 4
                else -> null
            }
        }

        fun hex(d: ByteArray, from: Int, n: Int): String =
            (from until minOf(d.size, from + n)).joinToString("") { "%02x".format(d[it].toInt() and 0xFF) }

        fun size(type: Int): Int = when (type) {
            DT_INT8, DT_UINT8 -> 1
            DT_INT16, DT_UINT16 -> 2
            DT_INT32, DT_UINT32 -> 4
            DT_INT64, DT_UINT64 -> 8
            DT_INT128, DT_UINT128 -> 16
            else -> -1
        }

        /** A PTP string: u8 character count (with the terminator), UTF-16LE characters, 0x0000. */
        fun encodeString(text: String): ByteArray {
            val b = ByteBuffer.allocate(1 + (text.length + 1) * 2).order(ByteOrder.LITTLE_ENDIAN)
            b.put((text.length + 1).toByte())
            for (c in text) b.putShort(c.code.toShort())
            b.putShort(0)
            return b.array()
        }

        fun encode(value: Long, type: Int): ByteArray {
            val n = size(type).takeIf { it > 0 } ?: 4
            val b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()
            return b.copyOf(n)
        }

        /** Parses a 0x9209 reply: u64 count, then Sony property descriptors. */
        fun parseAll(data: ByteArray, report: (String) -> Unit = {}): List<SonyProp> {
            val out = ArrayList<SonyProp>()
            if (data.size < 8) return out
            val count = PtpIp.u64(data, 0)
            val r = Reader(data, 8)
            var i = 0L
            while (i < count && r.remaining >= 6) {
                val at = r.o
                val prop = runCatching { r.descriptor() }.getOrElse { e ->
                    report("stopped at #$i offset=$at after ${out.lastOrNull()?.code?.let { "0x%04X".format(it) }}: ${e.message} bytes=${hex(data, at, 32)}")
                    null
                } ?: break
                out += prop
                i++
            }
            return out
        }
    }

    /** Little-endian reader over one 0x9209 reply. */
    private class Reader(val d: ByteArray, var o: Int) {
        val remaining: Int get() = d.size - o

        fun u8(): Int = (d[o++].toInt() and 0xFF)
        fun u16(): Int = PtpIp.u16(d, o).also { o += 2 }

        fun value(type: Int): Long {
            if (type == DT_STRING) {
                val chars = u8()
                o += chars * 2
                return 0
            }
            if (type and 0x4000 != 0) {
                // Array: u32 count + elements.
                val n = PtpIp.u32(d, o).toLong() and 0xFFFFFFFFL
                o += 4
                o += (n * size(type and 0x0FFF).coerceAtLeast(1)).toInt()
                return 0
            }
            val n = size(type)
            if (n < 0 || o + n > d.size) throw IOException("bad datatype 0x%04X".format(type))
            var v = 0L
            for (k in 0 until minOf(n, 8)) v = v or ((d[o + k].toLong() and 0xFF) shl (8 * k))
            if (type == DT_INT8 && v >= 0x80) v -= 0x100
            if (type == DT_INT16 && v >= 0x8000) v -= 0x10000
            if (type == DT_INT32 && v >= 0x80000000L) v -= 0x100000000L
            o += n
            return v
        }

        fun descriptor(): SonyProp {
            val code = u16()
            val type = u16()
            val getSet = u8()
            val enabled = u8()
            value(type) // default
            val current = value(type)
            val form = u8()
            var choices: List<Long> = emptyList()
            var min: Long? = null
            var max: Long? = null
            var step: Long? = null
            when (form) {
                1 -> {
                    min = value(type); max = value(type); step = value(type)
                }
                2 -> {
                    val first = List(u16()) { value(type) }
                    // 3.00 bodies append a second ("Get/Set") list; the next u16 is then a small
                    // count, not the next property's 0x5xxx/0xDxxx code (libgphoto2's test).
                    choices = if (remaining >= 2 && PtpIp.u16(d, o) < 0x200) List(u16()) { value(type) }.ifEmpty { first } else first
                }
            }
            return SonyProp(code, type, getSet == 1, enabled == 1, current, choices, min, max, step)
        }
    }
}
