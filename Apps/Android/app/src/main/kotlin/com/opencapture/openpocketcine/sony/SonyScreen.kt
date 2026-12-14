package com.opencapture.openpocketcine.sony

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.opencapture.opencine.appkit.MultiviewSettingsCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Socket

private val Panel = Color(0xFF1E2124)
private val Coral = Color(0xFFFF6F61)

/**
 * sony-build: Sony cameras on this phone. Save a body (model, optional address, Access
 * Authentication user and password from the camera's Access Authen. Info), find it on the
 * shared Wi-Fi, and test it alone: live picture, REC, ISO, shutter, iris and WB.
 * [bind] binds sockets to the Multiview Wi-Fi; [subnet] is this phone's address and prefix there.
 */
@Composable
fun SonyCamerasDialog(
    bind: (Socket) -> Unit,
    subnet: () -> Pair<String, Int>?,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val cameras = remember { mutableStateListOf<SonyCameraConfig>().apply { addAll(SonyStore.load(context)) } }
    var editing by remember { mutableStateOf<SonyCameraConfig?>(null) }
    var testing by remember { mutableStateOf<SonyCameraConfig?>(null) }
    fun reload() {
        cameras.clear()
        cameras.addAll(SonyStore.load(context))
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color(0xFF121416)).padding(16.dp)) {
            val test = testing
            val edit = editing
            when {
                test != null -> SonyTestPanel(test, bind) { testing = null; reload() }
                edit != null -> SonyEditPanel(edit, bind, subnet, onSave = {
                    SonyStore.upsert(context, it)
                    editing = null
                    reload()
                }, onCancel = { editing = null })
                else -> Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Sony cameras", color = Color.White, fontSize = 22.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = onClose) { Text("Close", color = Coral) }
                    }
                    Text(
                        "On the camera: Network › Wi-Fi Connect On (join this router), Remote Shoot Function › " +
                            "Remote Shooting On. With Access Authen. On, copy user and password from Access Authen. Info. " +
                            "Without it, the camera asks to allow pairing on first connect. Saved cameras appear in Multiview's Add list.",
                        color = Color(0xFFB0B4B8), fontSize = 12.sp,
                    )
                    for (c in cameras) {
                        Column(Modifier.fillMaxWidth().background(Panel).padding(12.dp)) {
                            Text("${c.name}  ·  ${c.model}", color = Color.White, fontSize = 16.sp)
                            Text(
                                (c.host.ifEmpty { "address: find on Wi-Fi" }) +
                                    if (c.usesAuthentication) "  ·  Access Authentication" else "  ·  pairing",
                                color = Color(0xFFB0B4B8), fontSize = 12.sp,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { testing = c }, colors = ButtonDefaults.buttonColors(containerColor = Coral)) { Text("Test") }
                                OutlinedButton(onClick = { editing = c }) { Text("Edit") }
                                OutlinedButton(onClick = { SonyStore.remove(context, c.id); reload() }) { Text("Remove") }
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((code, label) in SonyModels.known) {
                            Button(onClick = { editing = SonyCameraConfig(name = label, model = code) }) { Text("+ $label") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SonyEditPanel(
    initial: SonyCameraConfig,
    bind: (Socket) -> Unit,
    subnet: () -> Pair<String, Int>?,
    onSave: (SonyCameraConfig) -> Unit,
    onCancel: () -> Unit,
) {
    var name by remember { mutableStateOf(initial.name) }
    var model by remember { mutableStateOf(initial.model) }
    var host by remember { mutableStateOf(initial.host) }
    var user by remember { mutableStateOf(initial.user) }
    var password by remember { mutableStateOf(initial.password) }
    var scanning by remember { mutableStateOf(false) }
    var scanNote by remember { mutableStateOf<String?>(null) }
    val hits = remember { mutableStateListOf<Pair<String, String>>() }
    val scope = rememberCoroutineScope()
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Sony camera", color = Color.White, fontSize = 20.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((code, label) in SonyModels.known) {
                FilterChip(selected = model == code, onClick = { model = code; if (name.isBlank() || SonyModels.known.any { it.second == name }) name = label },
                    label = { Text(label) })
            }
        }
        OutlinedTextField(name, { name = it }, label = { Text("Name on the stage") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(host, { host = it.trim() }, label = { Text("IP address (empty: find on Wi-Fi)") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(enabled = !scanning, onClick = {
                scanning = true
                hits.clear()
                scanNote = null
                scope.launch {
                    val found = withContext(Dispatchers.IO) { scanSubnet(bind, subnet()) }
                    hits.addAll(found)
                    scanNote = if (subnet() == null) "This phone is not on Wi-Fi." else if (found.isEmpty()) "No Sony remote service found." else null
                    scanning = false
                }
            }) { Text(if (scanning) "Searching…" else "Find on Wi-Fi") }
            scanNote?.let { Text(it, color = Color(0xFFB0B4B8), fontSize = 12.sp) }
        }
        for ((ip, what) in hits) {
            TextButton(onClick = { host = ip }) { Text("$ip  ·  $what", color = Coral) }
        }
        HorizontalDivider()
        Text("Access Authentication (camera: Network Option › Access Authen. Info). Leave empty for pairing.",
            color = Color(0xFFB0B4B8), fontSize = 12.sp)
        OutlinedTextField(user, { user = it.trim() }, label = { Text("User") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(password, { password = it }, label = { Text("Password") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = name.isNotBlank() && model.isNotBlank(), onClick = {
                val keyReset = initial.host != host || initial.user != user
                onSave(initial.copy(name = name.trim(), model = model, host = host, user = user, password = password,
                    hostKey = if (keyReset) "" else initial.hostKey))
            }, colors = ButtonDefaults.buttonColors(containerColor = Coral)) { Text("Save") }
            OutlinedButton(onClick = onCancel) { Text("Cancel") }
        }
    }
}

/** Hosts on this phone's /24 (or the given prefix, at most 1024 hosts) answering Sony's PTP/IP or SSH port. */
private suspend fun scanSubnet(bind: (Socket) -> Unit, subnet: Pair<String, Int>?): List<Pair<String, String>> {
    val (address, prefix) = subnet ?: return emptyList()
    val parts = address.split('.').mapNotNull { it.toIntOrNull() }
    if (parts.size != 4) return emptyList()
    val ip = (parts[0] shl 24) or (parts[1] shl 16) or (parts[2] shl 8) or parts[3]
    val bits = prefix.coerceIn(22, 30)
    val mask = -1 shl (32 - bits)
    val base = ip and mask
    val count = (1 shl (32 - bits)) - 2
    val hosts = (1..count).map { base + it }.filter { it != ip }.map {
        "${(it ushr 24) and 255}.${(it ushr 16) and 255}.${(it ushr 8) and 255}.${it and 255}"
    }
    val out = ArrayList<Pair<String, String>>()
    kotlinx.coroutines.coroutineScope {
        for (batch in hosts.chunked(48)) {
            val r = batch.map { h ->
                async(Dispatchers.IO) {
                    when {
                        sonyProbe(bind, h, authenticated = false, timeoutMs = 400) -> h to "PTP/IP (pairing)"
                        sonyProbe(bind, h, authenticated = true, timeoutMs = 400) -> h to "SSH (Access Authentication?)"
                        else -> null
                    }
                }
            }.awaitAll()
            out += r.filterNotNull()
        }
    }
    return out
}

/** M1/M2 test: one Sony body alone, its live picture, REC and settings. */
@Composable
private fun SonyTestPanel(config: SonyCameraConfig, bind: (Socket) -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val link = remember(config.id) { SonyTileLink(context.applicationContext, bind) }
    var status by remember { mutableStateOf("Not connected") }
    var connecting by remember { mutableStateOf(false) }
    var category by remember { mutableStateOf(MultiviewSettingsCategory.ISO) }
    var fps by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    DisposableEffect(link) { onDispose { link.clear() } }
    LaunchedEffect(link) {
        var last = 0L
        while (true) {
            delay(1000)
            val f = link.frames
            fps = (f - last).toInt().coerceAtLeast(0)
            last = f
            link.failed?.let { status = "Stopped: $it" }
        }
    }
    fun connect() {
        connecting = true
        status = if (config.usesAuthentication) "Opening SSH tunnel…" else "Connecting… (confirm pairing on the camera if it asks)"
        scope.launch {
            val address = config.host.ifEmpty {
                status = "No address saved: use Find on Wi-Fi in Edit."
                connecting = false
                return@launch
            }
            val result = withContext(Dispatchers.IO) {
                runCatching { link.open(SonyStore.load(context).firstOrNull { it.id == config.id } ?: config, address, null) }
            }
            result.onSuccess {
                status = "Connected: ${link.state.model.ifEmpty { config.model }}"
                link.startPreview {}
            }.onFailure { status = "Failed: ${it.message ?: it.javaClass.simpleName}" }
            connecting = false
        }
    }
    val s = link.state
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${config.name} test", color = Color.White, fontSize = 20.sp, modifier = Modifier.weight(1f))
            // Connect/REC sit beside the title: in landscape a full-width preview would push them off screen.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (link.camera == null) {
                    Button(enabled = !connecting, onClick = ::connect) { Text(if (connecting) "Connecting…" else "Connect") }
                } else {
                    Button(
                        onClick = {
                            val start = s.recording != true
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) { link.record(start) }
                                if (!ok) link.note = "REC: the camera did not confirm"
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = if (s.recording == true) Color.DarkGray else Coral),
                    ) { Text(if (s.recording == true) "■ Stop" else "● REC") }
                    OutlinedButton(onClick = { link.clear(); status = "Disconnected" }) { Text("Disconnect") }
                }
            }
            TextButton(onClick = onBack) { Text("Back", color = Coral) }
        }
        // At most ~45 % of the screen height, so the status and settings stay reachable in landscape.
        val maxPreviewWidth = (LocalConfiguration.current.screenHeightDp * 0.45f * 16f / 9f).dp
        Box(
            Modifier.align(Alignment.CenterHorizontally).widthIn(max = maxPreviewWidth).fillMaxWidth()
                .aspectRatio(16f / 9f).background(Color.Black),
        ) {
            AndroidView(factory = { ctx ->
                TextureView(ctx).apply {
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        var surface: Surface? = null
                        override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                            surface = Surface(st).also(link::attachSurface)
                        }
                        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit
                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                            surface?.let(link::detachSurface)
                            surface?.release()
                            surface = null
                            return true
                        }
                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                    }
                }
            }, modifier = Modifier.fillMaxSize())
        }
        Text(
            "$status  ·  ${fps} fps" + (s.battery?.let { "  ·  battery $it%" } ?: "") +
                when (s.recording) { true -> "  ·  ● REC"; false -> "  ·  standby"; null -> "" },
            color = if (s.recording == true) Coral else Color.White, fontSize = 13.sp,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (c in SonySettings.categories) {
                FilterChip(selected = category == c, onClick = { category = c }, label = { Text(c.title) })
            }
        }
        SonySettingsControls(link, category, maxHeight = 420f)
        Spacer(Modifier.height(24.dp))
    }
}
