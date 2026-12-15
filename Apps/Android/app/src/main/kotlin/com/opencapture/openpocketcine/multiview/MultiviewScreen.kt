package com.opencapture.openpocketcine.multiview

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.viewinterop.AndroidView
import com.opencapture.opencine.appkit.MultiviewNetworkSetup
import com.opencapture.opencine.core.StationNetwork
import com.opencapture.openpocketcine.AppModel
import com.opencapture.openpocketcine.LiveViewScreen
import com.opencapture.openpocketcine.feed.LiveFeedEffectsSession
import com.opencapture.openpocketcine.pairing.POCKET_STATION_BRAND
import com.opencapture.openpocketcine.pairing.asStationNetworks
import com.opencapture.openpocketcine.pairing.lastSSID
import com.opencapture.openpocketcine.pairing.rememberWifiNameAccess

/**
 * Android Multiview stage. As iOS `MultiviewView`: OpenCine's shared Multiview screen (stage, Add
 * list, network wizard, camera settings popup, Live View, prompts) over this session, which hosts
 * what only Pocket has: one persistent tile picture per camera, the readings, the editors, the
 * borrowed Live View and the wizard's Wi-Fi values.
 */
@Composable
fun MultiviewScreen(model: AppModel, session: MultiviewSession, onClose: () -> Unit) {
    // The stage lives in the model (started by openMultiview, disposed by closeMultiview).
    DisposableEffect(model, session) {
        session.appModel = model
        onDispose { if (session.appModel === model) session.appModel = null }
    }
    // sony-build: while Multiview is open the phone must not freeze the app in the background.
    val keepAliveContext = LocalContext.current.applicationContext
    val rateActivity = MultiviewDisplayRate.activityOf(LocalContext.current)
    DisposableEffect(session) {
        MultiviewKeepAlive.start(keepAliveContext)
        rateActivity?.let { MultiviewDisplayRate.apply(it) }
        onDispose {
            rateActivity?.let { MultiviewDisplayRate.restore(it) }
            MultiviewKeepAlive.stop(keepAliveContext)
            session.sonyFullSlot = null
        }
    }
    // sony-build: times every start/stop burst and flags a camera that did not follow in 2 s.
    LaunchedEffect(session) { session.watchRecording() }
    // sony-build: the shared stage plus Pocket's Sony cameras screen (saved bodies join the Add list).
    var sonyOpen by remember { mutableStateOf(false) }
    val landscape = androidx.compose.ui.platform.LocalConfiguration.current.orientation ==
        android.content.res.Configuration.ORIENTATION_LANDSCAPE
    androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
        com.opencapture.opencine.appkit.MultiviewScreen(session.coordinator, session.screenHost, onClose)
        // Hidden while a tile is open in Live View: its own corner holds the grid button there.
        if (session.sonyFullSlot == null && session.tiles.none { it.liveModel != null }) androidx.compose.material3.SmallFloatingActionButton(
            onClick = { sonyOpen = true },
            containerColor = androidx.compose.ui.graphics.Color(0xCC1E2124),
            contentColor = androidx.compose.ui.graphics.Color(0xFFFF6F61),
            // Landscape: the stage's tool rail owns the bottom-left corner, so sit under the Wi-Fi icon.
            modifier = if (landscape) Modifier.align(Alignment.TopStart).padding(start = 8.dp, top = 118.dp)
            else Modifier.align(Alignment.BottomStart).padding(start = 12.dp, bottom = 12.dp),
        ) { androidx.compose.material3.Text("SONY", fontSize = 11.sp) }
        // Sets every connected Sony body's clock from the tablet (Sony has no timecode over PTP/IP).
        if (session.sonyFullSlot == null && session.tiles.none { it.liveModel != null } &&
            session.tiles.any { it.isSonyTile && it.sony.camera != null }) {
            val ctx = LocalContext.current
            androidx.compose.material3.SmallFloatingActionButton(
                onClick = {
                    val n = session.syncSonyClocks()
                    android.widget.Toast.makeText(ctx, "Clock set on $n Sony camera(s) from the tablet", android.widget.Toast.LENGTH_SHORT).show()
                },
                containerColor = androidx.compose.ui.graphics.Color(0xCC1E2124),
                contentColor = androidx.compose.ui.graphics.Color.White,
                modifier = if (landscape) Modifier.align(Alignment.TopStart).padding(start = 8.dp, top = 166.dp)
                else Modifier.align(Alignment.BottomStart).padding(start = 64.dp, bottom = 12.dp),
            ) { androidx.compose.material3.Text("CLK", fontSize = 11.sp) }
        }
        if (session.sonyFullSlot == null && session.tiles.none { it.liveModel != null }) {
            MultiviewAlertStrip(session, Modifier.align(Alignment.TopCenter).padding(top = 6.dp))
        }
        // Shown only while that tile is still a Sony camera (removed or swapped: gone).
        session.sonyFullSlot?.let { session.tiles[it] }?.takeIf { it.isSonyTile }?.let { tile ->
            SonyFullView(tile) { session.sonyFullSlot = null }
        }
    }
    if (sonyOpen) {
        com.opencapture.openpocketcine.sony.SonyCamerasDialog(
            bind = { session.path.bindSocket(it) },
            subnet = { session.path.addressWithPrefix() },
            onClose = {
                sonyOpen = false
                session.scan()
            },
        )
    }
}

/** The borrowed Live View over the stage; its own return button and Back go back to the stage. */
@Composable
internal fun MultiviewBorrowedLiveView(tile: MultiviewSession.Tile, exit: () -> Unit) {
    val borrowed = tile.liveModel ?: return
    val leave by rememberUpdatedState(exit)
    DisposableEffect(borrowed) {
        borrowed.multiviewExit = {
            borrowed.shell.close()
            leave()
        }
        onDispose {}
    }
    LiveViewScreen(borrowed)
}

/** HEVC/AVC → OES → optional Auto LUT → TextureView. Fit/Fill sizes the view, never the decoder. */
@Composable
internal fun TileFeed(session: MultiviewSession, tile: MultiviewSession.Tile, fill: Boolean) {
    val context = LocalContext.current
    var gpuFailed by remember { mutableStateOf(false) }
    val handed = remember { arrayOfNulls<Surface>(1) }
    val feed = remember(tile) {
        LiveFeedEffectsSession(
            context = context,
            scopeBus = tile.scopeBus,
            preview = tile.inspectorPreview,
            onDecoderSurface = { surface ->
                handed[0] = surface
                session.attachTileSurface(tile, surface)
            },
            onGpuFailed = { gpuFailed = true },
            onFramePresented = { tile.decoder.notePresented(it) },
        )
    }
    val previewOwner = tile.previewOwner
    LaunchedEffect(feed, tile.plan, previewOwner) {
        feed.updatePlan(if (previewOwner == null) tile.plan else tile.plan.withPreviewOwner(previewOwner))
    }
    // Camera settings' preview borrows this feed's GL present tap, like Live View's inspector.
    LaunchedEffect(feed, previewOwner != null) {
        feed.configurePreviewSource(tile, ready = true, active = previewOwner != null)
    }
    DisposableEffect(feed) {
        feed.setSourceSize(tile.decoder.pictureWidth, tile.decoder.pictureHeight)
        // The decoder drops its output when the coded raster changes; the GL window keeps
        // its OES surface, so hand the same one back after resizing the grade targets.
        tile.decoder.onOutputSizeChanged = { w, h ->
            feed.setSourceSize(w, h)
            handed[0]?.let { session.attachTileSurface(tile, it) }
        }
        onDispose {
            tile.decoder.onOutputSizeChanged = null
            handed[0]?.let { session.detachTileSurface(tile, it) }
            handed[0] = null
            feed.close()
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.Center) {
        // Reading `hasPicture` recomposes once the coded raster is known.
        val ratio = tile.hasPicture.let {
            if (tile.isSonyTile) tile.sony.pictureWidth.toFloat() / tile.sony.pictureHeight.coerceAtLeast(1)
            else tile.decoder.pictureAspect.toFloat()
        }
        val width: Dp = if (fill) maxOf(maxWidth, maxHeight * ratio) else maxWidth
        val height: Dp = if (fill) maxOf(maxHeight, maxWidth / ratio) else maxHeight
        key(gpuFailed) {
            AndroidView(
                factory = { viewContext ->
                    TextureView(viewContext).apply {
                        isOpaque = true
                        surfaceTextureListener = TileTextureListener(
                            gles = !gpuFailed, feed = feed,
                            onPlainSurface = { surface ->
                                handed[0] = surface
                                session.attachTileSurface(tile, surface)
                            },
                            onDestroyed = {
                                handed[0]?.let { session.detachTileSurface(tile, it) }
                                handed[0] = null
                            },
                            onUpdated = { texture -> if (gpuFailed) tile.decoder.notePresented(texture.timestamp) },
                        )
                    }
                },
                modifier = Modifier.requiredSize(width, height)
                    .graphicsLayer { scaleX = if (tile.poseViewFlip) -1f else 1f },
            )
        }
    }
}

/** The decoder output is dropped before the GL window, so MediaCodec never writes a dead Surface. */
private class TileTextureListener(
    private val gles: Boolean,
    private val feed: LiveFeedEffectsSession,
    private val onPlainSurface: (Surface) -> Unit,
    private val onDestroyed: () -> Unit,
    private val onUpdated: (SurfaceTexture) -> Unit,
) : TextureView.SurfaceTextureListener {
    private var plain: Surface? = null

    override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        if (gles) {
            feed.attachDisplay(surfaceTexture, width, height)
        } else {
            val next = Surface(surfaceTexture)
            plain?.release()
            plain = next
            onPlainSurface(next)
        }
    }

    override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        if (gles) feed.resize(width, height)
    }

    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
        onDestroyed()
        if (gles) feed.detachDisplay()
        plain?.release()
        plain = null
        return true
    }

    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = onUpdated(surfaceTexture)
}

// --- Network setup ---------------------------------------------------------------------------------

/** OpenCine's network wizard with Pocket's values: Wi-Fi name access, saved networks and the bound path. */
@Composable
internal fun PocketMultiviewNetworkSetup(
    session: MultiviewSession,
    lockedNetwork: StationNetwork?,
    cancel: () -> Unit,
    complete: () -> Unit,
) {
    val saved = remember { session.savedNetworks().asStationNetworks() }
    MultiviewNetworkSetup(
        coordinator = session.coordinator,
        brand = POCKET_STATION_BRAND,
        wifiNameAccess = rememberWifiNameAccess(),
        savedNetworks = saved,
        currentSsid = session.path::currentSsid,
        lockedNetwork = lockedNetwork,
        cancel = cancel,
        complete = complete,
        cameraSsids = session.appModel?.savedCameras?.mapNotNull { it.lastSSID }?.toSet().orEmpty(),
        sourceChosen = { hotspot -> session.path.hotspot = hotspot },
    )
}
