#!/usr/bin/env bash
# Four gimbal pose presets per camera (1-4), in single-camera Live View and in Multiview's
# borrowed Live View. Long press stores the live pose (pan, tilt, zoom), a tap drives the
# zoom back over the plain zoom command and pan/tilt there as a one-leg native program
# (A = live pose, B = preset) without the 3 s countdown. The last stored or recalled preset
# is highlighted. Pace: Fast 1.5 s / Mid 4 s / Cine 10 s. Presets are stored per camera id in
# SharedPreferences, so they survive an app restart and a Multiview tile finds its own.
set -euo pipefail
PY=$(command -v python3 || command -v python)
"$PY" - <<'PYEOF'
import sys

def patch(path, pairs):
    with open(path, encoding="utf-8", newline="") as fh:
        text = fh.read()
    for old, new in pairs:
        n = text.count(old)
        if n != 1:
            sys.exit(f"gimbal-presets: {path}: expected 1 match, found {n}: {old[:80]!r}")
        text = text.replace(old, new)
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(text)
    print(f"gimbal-presets: patched {path}")

# --- Session: store, recall, run a preset leg --------------------------------------------
session = "../OpenCine/Android/dji/src/main/kotlin/com/opencapture/opencine/dji/PocketCameraSession.kt"
SESSION_BLOCK = '''    // --- Gimbal presets 1-4 (honor-build): per camera id, kept in SharedPreferences ---------
    private val gimbalPresetPrefs = appContext.getSharedPreferences("openpocketcine.gimbal-presets", Context.MODE_PRIVATE)
    private val _gimbalPresets = MutableStateFlow<List<GimbalWaypoint?>>(List(GIMBAL_PRESET_COUNT) { null })
    private var gimbalPresetCameraId: String? = null
    private var gimbalPresetZoomJob: kotlinx.coroutines.Job? = null
    private val _gimbalPresetPace = MutableStateFlow(gimbalPresetPrefs.getInt("pace", 1).coerceIn(0, 2))
    val gimbalPresetPace: StateFlow<Int> = _gimbalPresetPace.asStateFlow()
    /** Last preset stored or recalled on this camera: the bar highlights it. */
    private val _gimbalActivePreset = MutableStateFlow(-1)
    val gimbalActivePreset: StateFlow<Int> = _gimbalActivePreset.asStateFlow()

    /** The connected camera's presets; reloads when the camera changes. */
    val gimbalPresets: StateFlow<List<GimbalWaypoint?>>
        get() {
            refreshGimbalPresets()
            return _gimbalPresets.asStateFlow()
        }

    private fun refreshGimbalPresets() {
        val id = connectedCamera?.id
        if (id == gimbalPresetCameraId) return
        gimbalPresetCameraId = id
        _gimbalActivePreset.value = id?.let { gimbalPresetPrefs.getInt("$it#active", -1) } ?: -1
        _gimbalPresets.value = List(GIMBAL_PRESET_COUNT) { i ->
            id?.let { gimbalPresetPrefs.getString("$it#$i", null) }?.let(::decodeGimbalPreset)
        }
    }

    private fun decodeGimbalPreset(raw: String): GimbalWaypoint? {
        val p = raw.split(',')
        if (p.size < 3) return null
        val yaw = p[0].toDoubleOrNull() ?: return null
        val pitch = p[1].toDoubleOrNull() ?: return null
        val zoom = p[2].toDoubleOrNull() ?: return null
        return GimbalWaypoint(yaw, pitch, zoom, p.getOrNull(3)?.toDoubleOrNull())
    }

    fun setGimbalPresetPace(pace: Int) {
        val next = pace.coerceIn(0, 2)
        _gimbalPresetPace.value = next
        gimbalPresetPrefs.edit().putInt("pace", next).apply()
    }

    fun saveGimbalPreset(index: Int) {
        if (!hasGimbal || index !in 0 until GIMBAL_PRESET_COUNT) return
        refreshGimbalPresets()
        val id = connectedCamera?.id ?: return
        val point = liveGimbalWaypoint
        if (point == null || gimbalTelemetryAge() > 0.5 || point.nativePitchDeg == null) {
            _controlNote.value = GimbalHudCopy.POSE_NOT_READY
            return
        }
        if (gimbalStickHeld || moveDriving) {
            _controlNote.value = GimbalHudCopy.HOLD_STILL
            return
        }
        val pose = point.clamped()
        val nat = pose.nativePitchDeg?.toString() ?: ""
        gimbalPresetPrefs.edit().putString("$id#$index", "${pose.yawDeg},${pose.pitchDeg},${pose.zoom},$nat").apply()
        _gimbalPresets.value = _gimbalPresets.value.toMutableList().also { it[index] = pose }
        markGimbalPresetActive(id, index)
        _controlNote.value = "Preset ${index + 1} saved · ${CamFov.displayLabel(pose.zoom)}"
        Log.i(TAG, "gimbal-preset: save ${index + 1} camera=$id $pose")
    }

    fun goToGimbalPreset(index: Int) {
        if (!hasGimbal || index !in 0 until GIMBAL_PRESET_COUNT) return
        refreshGimbalPresets()
        val target = _gimbalPresets.value[index]
        if (target == null) {
            _controlNote.value = "Hold ${index + 1} to save this pose"
            return
        }
        val from = datalink?.latestNativeProgramFeedback?.pose ?: liveGimbalWaypoint
        if (from == null) {
            _controlNote.value = GimbalHudCopy.POSE_NOT_READY
            return
        }
        if (_gimbalMoveRunning.value) cancelProgrammedMove()
        val seconds = GIMBAL_PRESET_SECONDS[_gimbalPresetPace.value.coerceIn(0, 2)]
        // Zoom goes over the plain zoom command (same as the 1x/2x chips and the slider): the
        // native program's zoom leg refuses or drops out on missing lens feedback, which left
        // presets recalling only pan and tilt. The program then moves pan/tilt alone.
        val zoom = target.zoom
        val lensBefore = _zoomReadout.value
        val zoomChange = supportsZoom && zoom.isFinite() && zoom >= 1.0 &&
            kotlin.math.abs(zoom - _zoomReadout.value) > 0.05
        if (zoomChange) {
            applyGimbalPresetZoom(zoom)
        }
        val program = GimbalProgram(a = from, b = target.copy(zoom = from.zoom), durationAB = seconds)
        connectedCamera?.id?.let { markGimbalPresetActive(it, index) }
        Log.i(TAG, "gimbal-preset: go ${index + 1} camera=${connectedCamera?.id} ${seconds}s from=$from to=$target zoom=${if (zoomChange) zoom else "keep"}")
        runProgrammedMove(program, quick = true)
        // A zoom write sent while the gimbal program starts can be dropped by the body (seen on
        // the Pocket 4P): once the leg is over, write the preset zoom again if the lens is off.
        gimbalPresetZoomJob?.cancel()
        gimbalPresetZoomJob = if (!supportsZoom || !zoom.isFinite() || zoom < 1.0) null else scope.launch {
            delay(600)
            // Only while the lens still sits where it was: an operator zoom in between wins.
            fun dropped() = kotlin.math.abs(zoom - _zoomReadout.value) > 0.05 && kotlin.math.abs(lensBefore - _zoomReadout.value) <= 0.05
            if (dropped() && !_gimbalMoveRunning.value) applyGimbalPresetZoom(zoom)
            delay((seconds * 1000).toLong() + 400)
            while (_gimbalMoveRunning.value) delay(200)
            if (dropped()) {
                Log.i(TAG, "gimbal-preset: zoom again ${CamFov.displayLabel(zoom)} (lens ${CamFov.displayLabel(_zoomReadout.value)})")
                applyGimbalPresetZoom(zoom)
            }
        }
    }

    private fun applyGimbalPresetZoom(zoom: Double) {
        if (CamFov.chipWrite(zoom) != null) setZoom(zoom) else setZoomSlider(zoom)
    }

    private fun markGimbalPresetActive(id: String, index: Int) {
        _gimbalActivePreset.value = index
        gimbalPresetPrefs.edit().putInt("$id#active", index).apply()
    }

'''
patch(session, [
    ("    fun setGimbalWaypoint(slot: GimbalWaypointSlot) {\n",
     SESSION_BLOCK + "    fun setGimbalWaypoint(slot: GimbalWaypointSlot) {\n"),
    ("    fun runProgrammedMove() {\n",
     "    fun runProgrammedMove(presetProgram: GimbalProgram? = null, quick: Boolean = false) {\n"),
    ("        val program = _gimbalProgram.value\n        link.programmedZoomFailure(program)",
     "        val program = presetProgram ?: _gimbalProgram.value\n        link.programmedZoomFailure(program)"),
    ("        _gimbalMoveCountdown.value = 3\n",
     "        _gimbalMoveCountdown.value = if (quick) null else 3\n"),
    ("            awaitMotionStartCountdown(pause = { delay(1_000) }) { _gimbalMoveCountdown.value = it }\n",
     "            if (!quick) awaitMotionStartCountdown(pause = { delay(1_000) }) { _gimbalMoveCountdown.value = it }\n"),
    ("            if (!canRunProgrammedMove) {\n",
     "            if (if (presetProgram == null) !canRunProgrammedMove else (decoder.lastPresentedAt == null || isLiveVideoStale())) {\n"),
])
with open(session, "a", encoding="utf-8", newline="") as fh:
    fh.write('''
private const val GIMBAL_PRESET_COUNT = 4
/** Fast, Mid, Cine (slow, filmic). */
private val GIMBAL_PRESET_SECONDS = doubleArrayOf(1.5, 4.0, 10.0)
''')

# --- Chrome host: default no-op members, so every other host still compiles -----------------
chrome = "../OpenCine/Android/camera-controls/src/main/kotlin/com/opencapture/opencine/cameracontrols/LiveGimbalChrome.kt"
patch(chrome, [
    ("import androidx.compose.foundation.gestures.awaitFirstDown\n",
     "import androidx.compose.foundation.gestures.awaitFirstDown\nimport androidx.compose.foundation.gestures.detectTapGestures\nimport androidx.compose.foundation.border\n"),
    ("    fun cancelProgrammedMove()\n}\n",
     "    fun cancelProgrammedMove()\n"
     "    val gimbalPresetsFlow: StateFlow<List<GimbalWaypoint?>> get() = NoGimbalPresets.presets\n"
     "    val gimbalPresetPaceFlow: StateFlow<Int> get() = NoGimbalPresets.pace\n"
     "    val gimbalActivePresetFlow: StateFlow<Int> get() = NoGimbalPresets.active\n"
     "    fun saveGimbalPreset(index: Int) {}\n"
     "    fun goToGimbalPreset(index: Int) {}\n"
     "    fun setGimbalPresetPace(pace: Int) {}\n"
     "}\n"),
])
with open(chrome, "a", encoding="utf-8", newline="") as fh:
    fh.write('''
internal object NoGimbalPresets {
    val presets: StateFlow<List<GimbalWaypoint?>> = kotlinx.coroutines.flow.MutableStateFlow(List(4) { null })
    val pace: StateFlow<Int> = kotlinx.coroutines.flow.MutableStateFlow(1)
    val active: StateFlow<Int> = kotlinx.coroutines.flow.MutableStateFlow(-1)
}

private val GIMBAL_PRESET_PACE_LABELS = listOf("FAST", "MID", "CINE")

/**
 * Presets 1-4 beside the gimbal stick: tap drives the gimbal to the stored pose, long press
 * stores the live one. The pace chip cycles Fast / Mid / Cine. Landscape stacks them left of
 * the stick, portrait lays them in a row above the zoom and gimbal buttons.
 */
@Composable
fun LiveGimbalPresetBar(model: GimbalChromeHost, layout: LiveMonitorLayout, cluster: GimbalCluster, enabled: Boolean) {
    val cameraId = model.connectedCameraId
    val presets by remember(cameraId) { model.gimbalPresetsFlow }.collectAsState()
    val pace by model.gimbalPresetPaceFlow.collectAsState()
    val active by remember(cameraId) { model.gimbalActivePresetFlow }.collectAsState()
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    val cell = 40f
    val gap = 6f
    val count = presets.size + 1
    val span = count * cell + (count - 1) * gap
    val stick = cluster.stick
    val landscape = layout.viewportWidth >= layout.viewportHeight
    val top = listOf(stick, cluster.zoom, cluster.controls).filter { !it.isEmpty }.minOf { it.minY }
    val frame = if (landscape) {
        val x = stick.minX - cell - 10f
        val y = (stick.maxY - span).coerceIn(8f, kotlin.math.max(8f, layout.viewportHeight - span - 8f))
        MonitorRect(x, y, cell, span)
    } else {
        val x = (stick.midX - span / 2f).coerceIn(8f, kotlin.math.max(8f, layout.viewportWidth - span - 8f))
        MonitorRect(x, top - cell - 10f, span, cell)
    }
    val buttons: @Composable () -> Unit = {
        presets.forEachIndexed { i, pose ->
            val set = pose != null
            val on = set && i == active
            Box(
                Modifier.size(cell.dp)
                    .background(when { on -> Color(0xF2FF6F4D); set -> Color(0xCC3A3F45); else -> Color(0x80000000) }, CircleShape)
                    .border(if (on) 2.dp else 1.dp, if (on) Color.White else Color(0x40FFFFFF), CircleShape)
                    .semantics { contentDescription = "Gimbal preset ${i + 1}" + (if (on) " active" else if (set) " set" else " empty") }
                    .testTag("gimbal.preset.${i + 1}")
                    .pointerInput(enabled, i) {
                        if (enabled) detectTapGestures(
                            onTap = { model.goToGimbalPreset(i) },
                            onLongPress = {
                                haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                                model.saveGimbalPreset(i)
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text("${i + 1}", color = if (set) Color.White else Color(0x80FFFFFF), fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
        }
        Box(
            Modifier.size(cell.dp).background(Color(0x99000000), RoundedCornerShape(10.dp))
                .semantics { contentDescription = "Preset pace ${GIMBAL_PRESET_PACE_LABELS[pace.coerceIn(0, 2)]}" }
                .testTag("gimbal.preset.pace")
                .pointerInput(enabled, pace) {
                    if (enabled) detectTapGestures(
                        onTap = { model.setGimbalPresetPace((pace + 1) % 3) },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(GIMBAL_PRESET_PACE_LABELS[pace.coerceIn(0, 2)], color = Color(0xFFFFC857), fontSize = 10.sp, fontWeight = FontWeight.Bold)
        }
    }
    Box(Modifier.offset(frame.x.dp, frame.y.dp).size(frame.width.dp, frame.height.dp).alpha(if (enabled) 1f else .4f)) {
        if (landscape) Column(verticalArrangement = Arrangement.spacedBy(gap.dp)) { buttons() }
        else Row(horizontalArrangement = Arrangement.spacedBy(gap.dp)) { buttons() }
    }
}
''')

# --- Place the bar in the operator chrome, next to the stick --------------------------------
surface = "../OpenCine/Android/camera-controls/src/main/kotlin/com/opencapture/opencine/cameracontrols/MonitorOperatorVocabularySurface.kt"
patch(surface, [
    ("                    onRecenter = source.stick.recenter, onFlip = source.stick.flip)\n            }\n        }\n",
     "                    onRecenter = source.stick.recenter, onFlip = source.stick.flip)\n            }\n        }\n"
     "        if (!capturePresented && showGimbal && !cluster.stick.isEmpty) {\n"
     "            Box(Modifier.fillMaxSize().monitorChromeHidden(zoomOpen)) {\n"
     "                LiveGimbalPresetBar(source.host, layout, cluster,\n"
     "                    enabled = !locked && shell.cover == null && interactive)\n"
     "            }\n"
     "        }\n"),
])

# --- App model: route the chrome's preset calls to the session ------------------------------
app = "Apps/Android/app/src/main/kotlin/com/opencapture/openpocketcine/AppModel.kt"
patch(app, [
    ("    override fun cancelProgrammedMove() = session.cancelProgrammedMove()\n",
     "    override fun cancelProgrammedMove() = session.cancelProgrammedMove()\n"
     "    override val gimbalPresetsFlow get() = session.gimbalPresets\n"
     "    override val gimbalPresetPaceFlow get() = session.gimbalPresetPace\n"
     "    override val gimbalActivePresetFlow get() = session.gimbalActivePreset\n"
     "    override fun saveGimbalPreset(index: Int) = session.saveGimbalPreset(index)\n"
     "    override fun goToGimbalPreset(index: Int) = session.goToGimbalPreset(index)\n"
     "    override fun setGimbalPresetPace(pace: Int) = session.setGimbalPresetPace(pace)\n"),
])
PYEOF
grep -q 'fun goToGimbalPreset' ../OpenCine/Android/dji/src/main/kotlin/com/opencapture/opencine/dji/PocketCameraSession.kt
grep -q 'LiveGimbalPresetBar(source.host' ../OpenCine/Android/camera-controls/src/main/kotlin/com/opencapture/opencine/cameracontrols/MonitorOperatorVocabularySurface.kt
echo "gimbal-presets: applied"
