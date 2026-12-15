package com.opencapture.openpocketcine.sony

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.net.InetSocketAddress
import java.net.Socket

/**
 * One Sony body's link for a Multiview tile (or the Sony test screen): the PTP/IP session, a
 * live-view thread that draws the camera's JPEG frames onto the tile's surface, and a property
 * poll that feeds [state] and the record report. Main-thread state; the worker is one thread.
 */
/** Whether a Sony PTP/IP (or, with authentication, SSH) service answers at [address]. A TCP connect only. */
fun sonyProbe(bind: (Socket) -> Unit, address: String, authenticated: Boolean, timeoutMs: Int = 600): Boolean = runCatching {
    Socket().use { s ->
        bind(s)
        s.connect(InetSocketAddress(address, if (authenticated) SonySshTunnel.SSH_PORT else PtpIp.PORT), timeoutMs)
        true
    }
}.getOrDefault(false)

class SonyTileLink(
    private val app: Context,
    /** Binds a socket to the shared Wi-Fi (Multiview's path); identity by default. */
    private val bind: (Socket) -> Unit = {},
    private val log: (String) -> Unit = { Log.i(TAG, it) },
) {
    @Volatile var camera: SonyCamera? = null
        private set

    var state by mutableStateOf(SonyState())
        private set
    var hasPicture by mutableStateOf(false)
        private set
    var note by mutableStateOf<String?>(null)

    /** The recording flag the camera last reported and when (elapsed realtime). */
    @Volatile var recordingObservation: Pair<Boolean, Long>? = null
        private set
    @Volatile var lastFrameAt: Long = 0L
        private set
    @Volatile var frames: Long = 0L
        private set
    @Volatile var failed: String? = null
        private set
    /** When the camera last delivered a live-view JPEG (drawn or not): the link's health. */
    @Volatile var lastJpegAt: Long = 0L
        private set

    private var signalFrames = 0L
    private var signalAt = 0L
    private var signalFps = -1.0
    private var wifiLabel = ""
    private var wifiAt = 0L

    /**
     * "▂▄▆█ 5 GHz ch36" for the Multiview tile: live-view JPEGs per second (4 bars from 15 fps, Sony's
     * Wi-Fi live view runs below the DJI 25), dots without picture, then the phone's Wi-Fi band.
     */
    @Synchronized
    fun signalLine(): String {
        val now = SystemClock.elapsedRealtime()
        val f = frames
        val dt = now - signalAt
        if (f < signalFrames || signalAt == 0L) { signalFrames = f; signalAt = now; signalFps = -1.0 }
        else if (dt >= 1000L) { signalFps = (f - signalFrames) * 1000.0 / dt; signalFrames = f; signalAt = now }
        val stale = lastJpegAt == 0L || now - lastJpegAt > 2000L
        val bars = when {
            !hasPicture || stale -> 0
            signalFps < 0.0 || signalFps >= 15.0 -> 4
            signalFps >= 10.0 -> 3
            signalFps >= 5.0 -> 2
            else -> 1
        }
        if (wifiAt == 0L || now - wifiAt > 3000L) {
            wifiAt = now
            wifiLabel = runCatching {
                val wifi = app.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
                @Suppress("DEPRECATION") val mhz = wifi.connectionInfo?.frequency ?: -1
                when (mhz) {
                    in 2401..2499 -> "2.4 GHz ch${(mhz - 2407) / 5}"
                    in 4900..5899 -> "5 GHz ch${(mhz - 5000) / 5}"
                    in 5925..7125 -> "6 GHz ch${(mhz - 5950) / 5}"
                    else -> ""
                }
            }.getOrDefault("")
        }
        return "▂▄▆█".take(bars) + "·".repeat(4 - bars) + (if (wifiLabel.isEmpty()) "" else " $wifiLabel")
    }

    /** Bumped by close(): an open() that finishes after it must not install its camera. */
    @Volatile private var generation = 0
    @Volatile private var opening: SonyCamera? = null
    private val recording = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Picture size of the last frame (for Fit/Fill). */
    @Volatile var pictureWidth = 1024
        private set
    @Volatile var pictureHeight = 576
        private set

    private val surfaceLock = Any()
    private var surface: Surface? = null
    private var worker: Thread? = null
    @Volatile private var running = false
    private val main = Handler(Looper.getMainLooper())

    val isOpen: Boolean get() = camera?.isOpen == true

    fun attachSurface(next: Surface?) = synchronized(surfaceLock) { surface = next }

    fun detachSurface(expected: Surface) = synchronized(surfaceLock) { if (surface === expected) surface = null }

    val hasSurface: Boolean get() = synchronized(surfaceLock) { surface != null }

    /** A second target: the full-screen Sony view, drawn aspect-fit next to the tile. */
    private var fullSurface: Surface? = null

    fun attachFullSurface(next: Surface?) = synchronized(surfaceLock) { fullSurface = next }

    fun detachFullSurface(expected: Surface) = synchronized(surfaceLock) { if (fullSurface === expected) fullSurface = null }

    /** Whether a Sony PTP/IP (or SSH, with authentication) service answers at [address]. */
    fun probe(address: String, authenticated: Boolean, timeoutMs: Int = 600): Boolean =
        sonyProbe(bind, address, authenticated, timeoutMs)

    /**
     * Opens the camera at [address] (blocking; call on IO). Returns the body's identity (its
     * PTP/IP GUID). Throws when nothing answers or another body answers than [expecting].
     */
    fun open(config: SonyCameraConfig, address: String, expecting: ByteArray?): ByteArray {
        close()
        failed = null
        val gen = generation
        val cam = SonyCamera(config, address, bind, SonyStore.installGuid(app), log)
        opening = cam
        val identity = try {
            cam.connect()
        } finally {
            if (opening === cam) opening = null
        }
        if (gen != generation) {
            // Closed (tile removed, repair, timeout) while pairing: do not leave a session open.
            cam.close()
            throw java.io.IOException("Sony link closed")
        }
        if (expecting != null && !identity.contentEquals(expecting)) {
            cam.close()
            throw java.io.IOException("Another Sony camera answered at $address.")
        }
        // The address is a hint, kept current: the camera may get another one from DHCP.
        val learnedKey = config.usesAuthentication && config.hostKey.isEmpty() && cam.hostKey.isNotEmpty()
        if (learnedKey || config.host != address) {
            SonyStore.upsert(app, config.copy(hostKey = if (learnedKey) cam.hostKey else config.hostKey, host = address))
        }
        camera = cam
        publish(cam.refresh())
        return identity
    }

    /** Starts the live-view and property threads on the open camera. */
    fun startPreview(onFirstPicture: () -> Unit) {
        val cam = camera ?: throw java.io.IOException("Sony link closed")
        running = true
        val t = Thread({ loop(cam, onFirstPicture) }, "SonyLiveView")
        t.isDaemon = true
        worker = t
        t.start()
    }

    private fun loop(cam: SonyCamera, onFirstPicture: () -> Unit) {
        var lastPoll = 0L
        var reuse: Bitmap? = null
        var prevJpeg: ByteArray? = null
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        var misses = 0
        try {
            cam.startLiveView()
            while (running && camera === cam && cam.isOpen) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastPoll >= POLL_MS) {
                    lastPoll = now
                    val s = cam.refresh()
                    main.post { if (camera === cam) publish(s) }
                }
                val jpeg = cam.liveViewJpeg()
                if (jpeg == null) {
                    misses++
                    Thread.sleep(if (misses > 20) 200 else 50)
                    continue
                }
                misses = 0
                // The body can hand the same live-view frame out twice: skip decoding and drawing it again.
                if (prevJpeg?.contentEquals(jpeg) == true) {
                    lastJpegAt = SystemClock.elapsedRealtime()
                    Thread.sleep(8)
                    continue
                }
                prevJpeg = jpeg
                val options = BitmapFactory.Options().apply {
                    inMutable = true
                    inBitmap = reuse
                }
                val bitmap = runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options) }.getOrNull()
                    ?: runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }.getOrNull()
                    ?: continue
                reuse = bitmap
                lastJpegAt = SystemClock.elapsedRealtime()
                pictureWidth = bitmap.width
                pictureHeight = bitmap.height
                if (draw(bitmap, paint)) {
                    lastFrameAt = SystemClock.elapsedRealtime()
                    frames++
                    if (frames == 1L || !hasPicture) main.post { if (camera === cam) { hasPicture = true; onFirstPicture() } }
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: Throwable) {
            // Only the current session may report: an old worker must not fail the new one.
            if (running && camera === cam) failed = e.message ?: e.javaClass.simpleName
            log("sony: live view stopped: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    private fun draw(bitmap: Bitmap, paint: Paint): Boolean = synchronized(surfaceLock) {
        val tile = surface?.let { drawOn(it, bitmap, paint, fit = false) } == true
        val full = fullSurface?.let { drawOn(it, bitmap, paint, fit = true) } == true
        tile || full
    }

    private fun drawOn(target: Surface, bitmap: Bitmap, paint: Paint, fit: Boolean): Boolean {
        if (!target.isValid) return false
        val canvas: Canvas = runCatching { target.lockHardwareCanvas() }.getOrNull()
            ?: runCatching { target.lockCanvas(null) }.getOrNull()
            ?: return false
        try {
            canvas.drawColor(Color.BLACK)
            val dest = if (!fit) Rect(0, 0, canvas.width, canvas.height) else {
                val scale = minOf(canvas.width.toFloat() / bitmap.width, canvas.height.toFloat() / bitmap.height)
                val w = (bitmap.width * scale).toInt()
                val h = (bitmap.height * scale).toInt()
                val x = (canvas.width - w) / 2
                val y = (canvas.height - h) / 2
                Rect(x, y, x + w, y + h)
            }
            canvas.drawBitmap(bitmap, null, dest, paint)
        } finally {
            runCatching { target.unlockCanvasAndPost(canvas) }
        }
        return true
    }

    private fun publish(s: SonyState) {
        state = s
        s.recording?.let { recordingObservation = it to SystemClock.elapsedRealtime() }
        val rec = s.recording == true
        if (rec && recordingSince == null) recordingSince = SystemClock.elapsedRealtime()
        if (!rec) recordingSince = null
    }

    /** When this camera was first seen recording (elapsed realtime); null while it is not. */
    @Volatile var recordingSince: Long? = null
        private set

    /** A note a control block leaves for [control] to show when it succeeds. */
    @Volatile private var pendingNote: String? = null

    /** Shows [text] as the link's note once the running [control] call ends. */
    fun postNote(text: String) { pendingNote = text }

    /** Tap to focus at a fraction of the picture (full view), off the main thread. */
    fun focusAt(fx: Float, fy: Float) = control("Focus") { cam ->
        val found = cam.focusAt(fx, fy)
        postNote(if (found) "Focus: locked" else "Focus: point set")
    }

    /** Runs one control call on the camera off the main thread; refreshes [state] after. */
    fun control(label: String, block: (SonyCamera) -> Unit) {
        val cam = camera ?: return
        Thread({
            pendingNote = null
            val result = runCatching { block(cam) }
            val after = pendingNote
            val s = runCatching { cam.refresh() }.getOrNull()
            main.post {
                if (camera !== cam) return@post
                s?.let(::publish)
                note = result.exceptionOrNull()?.let { "$label: ${it.message ?: "refused"}" } ?: after
            }
        }, "SonyControl").start()
    }

    /** Record start/stop on the camera (blocking). True when the camera accepted it. */
    fun record(start: Boolean): Boolean {
        val cam = camera ?: return false
        // One press at a time (stage, tile and full view): two would toggle twice.
        if (!recording.compareAndSet(false, true)) return false
        val ok = try {
            runCatching { cam.setRecording(start) }.onFailure { e -> main.post { note = "REC: ${e.message}" } }.getOrDefault(false)
        } finally {
            recording.set(false)
        }
        val s = runCatching { cam.refresh() }.getOrNull()
        if (s != null) main.post { if (camera === cam) publish(s) }
        return ok
    }

    fun close() {
        generation++
        opening?.close()
        opening = null
        running = false
        worker?.interrupt()
        worker = null
        camera?.close()
        camera = null
        hasPicture = false
        frames = 0
        lastFrameAt = 0L
        lastJpegAt = 0L
        recordingObservation = null
    }

    fun clear() {
        close()
        state = SonyState()
        note = null
    }

    companion object {
        private const val TAG = "SonyLink"
        private const val POLL_MS = 700L
    }
}
