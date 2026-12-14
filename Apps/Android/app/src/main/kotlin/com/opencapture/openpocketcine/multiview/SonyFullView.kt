package com.opencapture.openpocketcine.multiview

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.opencapture.opencine.appkit.MultiviewSettingsCategory
import com.opencapture.openpocketcine.sony.SonySettings
import com.opencapture.openpocketcine.sony.SonySettingsControls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Coral = Color(0xFFFF6F61)
private val Panel = Color(0xCC1E2124)

/**
 * sony-build: a Sony tile full screen (double tap on its tile). The tile keeps its own picture;
 * this view is a second, aspect-fit target of the same JPEG stream. Double tap, ✕ or Back return.
 */
@Composable
internal fun SonyFullView(tile: MultiviewSession.Tile, exit: () -> Unit) {
    val link = tile.sony
    val s = link.state
    val scope = rememberCoroutineScope()
    var settingsOpen by remember { mutableStateOf(false) }
    var focusMark by remember { mutableStateOf<androidx.compose.ui.geometry.Offset?>(null) }
    var category by remember { mutableStateOf<MultiviewSettingsCategory>(SonySettings.categories.first()) }
    BackHandler { if (settingsOpen) settingsOpen = false else exit() }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                TextureView(ctx).apply {
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        var surface: Surface? = null
                        override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                            surface = Surface(st).also(link::attachFullSurface)
                        }
                        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit
                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                            surface?.let(link::detachFullSurface)
                            surface?.release()
                            surface = null
                            return true
                        }
                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                    }
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        // Double tap anywhere on the picture goes back to the grid, like DJI's Live View; a single
        // tap on the picture focuses there (closes the settings panel first when it is open).
        Box(Modifier.fillMaxSize().pointerInput(Unit) {
            detectTapGestures(onDoubleTap = { exit() }, onTap = { at ->
                if (settingsOpen) settingsOpen = false else {
                    val pw = link.pictureWidth.toFloat().coerceAtLeast(1f)
                    val ph = link.pictureHeight.toFloat().coerceAtLeast(1f)
                    val scale = minOf(size.width / pw, size.height / ph)
                    val w = pw * scale
                    val h = ph * scale
                    val fx = (at.x - (size.width - w) / 2f) / w
                    val fy = (at.y - (size.height - h) / 2f) / h
                    if (fx in 0f..1f && fy in 0f..1f) {
                        focusMark = at
                        link.focusAt(fx, fy)
                    }
                }
            })
        })
        focusMark?.let { at ->
            val d = LocalDensity.current
            Box(
                Modifier.offset { IntOffset((at.x - with(d) { 28.dp.toPx() }).toInt(), (at.y - with(d) { 28.dp.toPx() }).toInt()) }
                    .size(56.dp).border(2.dp, if (s.focusFound == true) Color(0xFF7CD992) else Color.White, RoundedCornerShape(6.dp)),
            )
            LaunchedEffect(at) { kotlinx.coroutines.delay(2500); focusMark = null }
        }
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(44.dp).clip(CircleShape).background(Panel).clickable { exit() },
                    contentAlignment = Alignment.Center,
                ) { Text("✕", color = Color.White, fontSize = 18.sp) }
                Spacer(Modifier.width(10.dp))
                Text(
                    tile.camera?.name ?: s.model.ifEmpty { "Sony" },
                    color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                s.focusMode?.current?.let { fm ->
                    Text(com.opencapture.openpocketcine.sony.SonyFormat.focusMode(fm), color = Color.White, fontSize = 14.sp,
                        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Panel).padding(horizontal = 10.dp, vertical = 6.dp))
                    Spacer(Modifier.width(8.dp))
                }
                val battery = s.battery?.let { "$it%" } ?: s.batteryBars?.let { (n, of) -> "$n/$of" }
                if (battery != null) Text("▮ $battery", color = Color.White, fontSize = 14.sp,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Panel).padding(horizontal = 10.dp, vertical = 6.dp))
            }
            Spacer(Modifier.weight(1f))
            if (settingsOpen) {
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xEE1E2124)).padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (c in SonySettings.categories) {
                            FilterChip(selected = category == c, onClick = { category = c }, label = { Text(c.title) })
                        }
                    }
                    SonySettingsControls(link, category, maxHeight = 260f)
                }
                Spacer(Modifier.size(8.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(Panel).padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    for (r in sonyStageReadouts(s)) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(r.value, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                            Text(r.title, color = Color(0xFFAAAAAA), fontSize = 10.sp)
                        }
                    }
                }
                Spacer(Modifier.width(8.dp))
                Box(
                    Modifier.size(52.dp).clip(CircleShape).background(if (settingsOpen) Coral else Panel)
                        .clickable { settingsOpen = !settingsOpen },
                    contentAlignment = Alignment.Center,
                ) { Text("⚙", color = Color.White, fontSize = 22.sp) }
                Spacer(Modifier.width(8.dp))
                val recording = s.recording == true
                Box(
                    Modifier.size(64.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.15f)).clickable {
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { link.record(!recording) }
                            if (!ok) link.note = "REC: the camera did not confirm"
                        }
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.size(if (recording) 26.dp else 46.dp)
                            .clip(if (recording) RoundedCornerShape(6.dp) else CircleShape).background(Coral),
                    )
                }
            }
            link.note?.let { Text(it, color = Coral, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp)) }
        }
    }
}
