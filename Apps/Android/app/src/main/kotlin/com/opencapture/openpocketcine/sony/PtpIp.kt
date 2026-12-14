package com.opencapture.openpocketcine.sony

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * PTP/IP (CIPA DC-005) over TCP: one command/data socket and one event socket. Blocking; callers
 * run it on an IO dispatcher. One transaction at a time ([transact] is synchronized).
 */
class PtpIp(
    private val host: String,
    private val port: Int = PORT,
    /** Binds each socket to the shared Wi-Fi before it connects (Android multi-network). */
    private val bind: (Socket) -> Unit = {},
    private val guid: ByteArray = defaultGuid(),
    private val friendlyName: String = "PocketCine",
) {
    class PtpException(message: String, val code: Int = 0) : IOException(message)

    data class Response(val code: Int, val params: IntArray, val data: ByteArray) {
        val ok: Boolean get() = code == RC_OK
    }

    private var command: Socket? = null
    private var event: Socket? = null
    private var cmdIn: DataInputStream? = null
    private var cmdOut: OutputStream? = null
    private var transaction = 0
    @Volatile var closed = false
        private set

    /** The camera's PTP/IP name from InitCommandAck (e.g. "ILCE-7M4"). */
    var responderName: String = ""
        private set
    /** The camera's PTP/IP GUID from InitCommandAck; Multiview's identity for this body. */
    var responderGuid: ByteArray = ByteArray(16)
        private set

    /** Event packets the camera sends (code, params); called on the event reader thread. */
    var onEvent: ((Int, IntArray) -> Unit)? = null

    fun open(connectTimeoutMs: Int = 4_000, readTimeoutMs: Int = 10_000) {
        val c = Socket()
        bind(c)
        c.tcpNoDelay = true
        c.connect(InetSocketAddress(host, port), connectTimeoutMs)
        c.soTimeout = readTimeoutMs
        command = c
        cmdIn = DataInputStream(c.getInputStream().buffered(64 * 1024))
        cmdOut = c.getOutputStream()
        // InitCommandRequest: GUID, UTF-16LE name + NUL, protocol version 1.0.
        val name = (friendlyName + "\u0000").toByteArray(Charsets.UTF_16LE)
        writePacket(cmdOut!!, INIT_COMMAND_REQUEST, guid + name + le32(PROTOCOL_VERSION))
        val (type, body) = readPacket(cmdIn!!)
        if (type == INIT_FAIL) throw PtpException("camera refused the connection (InitFail ${if (body.size >= 4) u32(body, 0) else -1})")
        if (type != INIT_COMMAND_ACK || body.size < 20) throw PtpException("unexpected init reply $type")
        val connection = u32(body, 0)
        responderGuid = body.copyOfRange(4, 20)
        responderName = utf16z(body, 20)
        // Event channel: the session is not usable until it is up.
        val e = Socket()
        bind(e)
        e.tcpNoDelay = true
        e.connect(InetSocketAddress(host, port), connectTimeoutMs)
        e.soTimeout = 0
        event = e
        writePacket(e.getOutputStream(), INIT_EVENT_REQUEST, le32(connection))
        val eventIn = DataInputStream(e.getInputStream().buffered())
        e.soTimeout = readTimeoutMs
        val (eType, _) = readPacket(eventIn)
        if (eType != INIT_EVENT_ACK) throw PtpException("unexpected event init reply $eType")
        e.soTimeout = 0
        Thread({ readEvents(eventIn) }, "SonyPtpEvents").apply { isDaemon = true }.start()
    }

    private fun readEvents(input: DataInputStream) {
        try {
            while (!closed) {
                val (type, body) = readPacket(input)
                if (type == EVENT && body.size >= 6) {
                    val code = u16(body, 0)
                    val params = IntArray((body.size - 6) / 4) { u32(body, 6 + it * 4) }
                    onEvent?.invoke(code, params)
                } else if (type == PROBE_REQUEST) {
                    event?.getOutputStream()?.let { synchronized(it) { writePacket(it, PROBE_RESPONSE, ByteArray(0)) } }
                }
            }
        } catch (_: Exception) {
            // Closed or lost; the command channel reports the failure.
        }
    }

    /**
     * One PTP transaction. [dataOut] sends a host→camera data phase; otherwise any camera→host
     * data phase is returned in [Response.data].
     */
    @Synchronized
    fun transact(opcode: Int, params: IntArray = IntArray(0), dataOut: ByteArray? = null): Response {
        if (closed) throw PtpException("closed")
        val out = cmdOut ?: throw PtpException("not open")
        val input = cmdIn ?: throw PtpException("not open")
        val tid = ++transaction
        val req = ByteBuffer.allocate(4 + 2 + 4 + params.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        req.putInt(if (dataOut != null) 2 else 1)
        req.putShort(opcode.toShort())
        req.putInt(tid)
        params.forEach { req.putInt(it) }
        try {
            writePacket(out, OPERATION_REQUEST, req.array())
            if (dataOut != null) {
                val start = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(tid).putLong(dataOut.size.toLong())
                writePacket(out, START_DATA, start.array())
                writePacket(out, END_DATA, le32(tid) + dataOut)
            }
            val data = ByteArrayOutputStream()
            while (true) {
                val (type, body) = readPacket(input)
                when (type) {
                    START_DATA -> {}
                    DATA, END_DATA -> data.write(body, 4, body.size - 4)
                    OPERATION_RESPONSE -> {
                        val code = u16(body, 0)
                        val rparams = IntArray(((body.size - 6) / 4).coerceAtLeast(0)) { u32(body, 6 + it * 4) }
                        return Response(code, rparams, data.toByteArray())
                    }
                    PROBE_REQUEST -> writePacket(out, PROBE_RESPONSE, ByteArray(0))
                    else -> throw PtpException("unexpected packet $type in transaction")
                }
            }
        } catch (e: IOException) {
            close()
            throw e
        } catch (e: RuntimeException) {
            // A short or malformed reply leaves the channel out of step: never reuse it.
            close()
            throw PtpException("bad reply to 0x%04X: %s".format(opcode, e.javaClass.simpleName))
        }
    }

    /** The command channel's read timeout (pairing waits long; a live session should not). */
    fun setReadTimeout(ms: Int) {
        runCatching { command?.soTimeout = ms }
    }

    fun close() {
        if (closed) return
        closed = true
        runCatching { command?.close() }
        runCatching { event?.close() }
        command = null
        event = null
    }

    companion object {
        const val PORT = 15740
        const val PROTOCOL_VERSION = 0x00010000

        const val INIT_COMMAND_REQUEST = 1
        const val INIT_COMMAND_ACK = 2
        const val INIT_EVENT_REQUEST = 3
        const val INIT_EVENT_ACK = 4
        const val INIT_FAIL = 5
        const val OPERATION_REQUEST = 6
        const val OPERATION_RESPONSE = 7
        const val EVENT = 8
        const val START_DATA = 9
        const val DATA = 10
        const val CANCEL = 11
        const val END_DATA = 12
        const val PROBE_REQUEST = 13
        const val PROBE_RESPONSE = 14

        const val RC_OK = 0x2001
        const val RC_GENERAL_ERROR = 0x2002
        const val RC_SESSION_ALREADY_OPEN = 0x201E
        const val RC_DEVICE_BUSY = 0x2019
        const val RC_ACCESS_DENIED = 0x200F

        private const val MAX_PACKET = 8 * 1024 * 1024

        /** One stable GUID per install, so the camera's pairing remembers this phone. */
        @Volatile var installGuid: ByteArray? = null

        fun defaultGuid(): ByteArray = installGuid ?: run {
            val u = UUID.randomUUID()
            ByteBuffer.allocate(16).putLong(u.mostSignificantBits).putLong(u.leastSignificantBits).array()
        }

        fun le32(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
        fun le16(v: Int): ByteArray = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
        fun u16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
        fun u32(b: ByteArray, o: Int): Int = u16(b, o) or (u16(b, o + 2) shl 16)
        fun u64(b: ByteArray, o: Int): Long = (u32(b, o).toLong() and 0xFFFFFFFFL) or (u32(b, o + 4).toLong() shl 32)

        fun utf16z(b: ByteArray, o: Int): String {
            val sb = StringBuilder()
            var i = o
            while (i + 1 < b.size) {
                val c = u16(b, i)
                if (c == 0) break
                sb.append(c.toChar())
                i += 2
            }
            return sb.toString()
        }

        fun writePacket(out: OutputStream, type: Int, body: ByteArray) {
            val header = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(8 + body.size).putInt(type).array()
            synchronized(out) {
                out.write(header + body)
                out.flush()
            }
        }

        fun readPacket(input: DataInputStream): Pair<Int, ByteArray> {
            val header = ByteArray(8)
            readFully(input, header)
            val length = u32(header, 0)
            val type = u32(header, 4)
            if (length < 8 || length > MAX_PACKET) throw PtpException("bad packet length $length")
            val body = ByteArray(length - 8)
            readFully(input, body)
            return type to body
        }

        private fun readFully(input: InputStream, buf: ByteArray) {
            var off = 0
            while (off < buf.size) {
                val n = input.read(buf, off, buf.size - off)
                if (n < 0) throw EOFException("camera closed the connection")
                off += n
            }
        }
    }
}
