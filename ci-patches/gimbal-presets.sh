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
        // Pocket 3: presets are pan/tilt only (operator, 2026-12-15); Pocket 4P keeps its zoom.
        _controlNote.value = if (presetsSkipZoom) "Preset ${index + 1} saved" else "Preset ${index + 1} saved · ${CamFov.displayLabel(pose.zoom)}"
        Log.i(TAG, "gimbal-preset: save ${index + 1} camera=$id $pose")
    }

    fun goToGimbalPreset(index: Int) {
        if (!hasGimbal || index !in 0 until GIMBAL_PRESET_COUNT) return
        refreshGimbalPresets()
        val target = _gimbalPresets.value[index]
        if (target == null) {
            _controlNote.value = "Preset ${index + 1} empty · hold to save"
            return
        }
        val from = datalink?.latestNativeProgramFeedback?.pose ?: liveGimbalWaypoint
        if (from == null) {
            _controlNote.value = GimbalHudCopy.POSE_NOT_READY
            return
        }
        if (_gimbalMoveRunning.value) cancelProgrammedMove()
        gimbalPresetZoomJob?.cancel()
        val seconds = GIMBAL_PRESET_SECONDS[_gimbalPresetPace.value.coerceIn(0, 2)]
        // A preset is a plain firmware-paced drive to the saved pose, not the A/B take engine: that
        // engine aborts on any Follow-mode drift ("Camera moved before the take", tablet 4P) and
        // never trims the pitch a long pan leaves off. Pan/tilt first (legs of at most 150 deg),
        // the saved pitch corrected from live feedback, the saved zoom only after that.
        val zoom = target.zoom
        val lensBefore = _zoomReadout.value
        val zoomChange = !presetsSkipZoom && supportsZoom && zoom.isFinite() && zoom >= 1.0 &&
            kotlin.math.abs(zoom - lensBefore) > 0.05
        connectedCamera?.id?.let { markGimbalPresetActive(it, index) }
        Log.i(TAG, "gimbal-preset: go ${index + 1} camera=${connectedCamera?.id} ${seconds}s from=$from to=$target zoom=${if (zoomChange) zoom else "keep"}")
        val goal = target.clamped()
        restGimbalStickWire()
        prepProgrammedMoveGimbal()
        _gimbalMoveRunning.value = true
        _gimbalMovePaused.value = false
        moveDriving = true
        gimbalPresetZoomJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            var outcome = "arrived"
            try {
                presetFeedback()?.pose?.let { live ->
                    if (live != live.clamped()) {
                        Log.i(TAG, "gimbal-preset: live pose $live outside the reach; re-centering first")
                        datalink?.sendDuml(cmdSet = 0x04, cmdId = CameraCommands.CMD_GIMBAL_MODE,
                            payload = CameraCommands.gimbalRecenter(), receiver = CameraCommands.RX_GIMBAL)
                        delay(2_000)
                    }
                }
                val start = presetFeedback()?.pose ?: from
                val span = goal.yawDeg - start.yawDeg
                val legs = kotlin.math.max(1, kotlin.math.ceil(kotlin.math.abs(span) / 150.0).toInt())
                val legSeconds = (kotlin.math.round(seconds / legs * 10) / 10).coerceIn(0.5, 25.5)
                for (leg in 1..legs) {
                    if (!_gimbalMoveRunning.value) { outcome = "interrupted"; break }
                    val u = leg.toDouble() / legs
                    val way = goal.copy(yawDeg = start.yawDeg + span * u,
                        pitchDeg = start.pitchDeg + (goal.pitchDeg - start.pitchDeg) * u)
                    if (!sendPresetTarget(way, legSeconds)) { outcome = "not sent (feedback)"; break }
                    delay((legSeconds * 1000).toLong() + 150)
                }
                if (outcome == "arrived") {
                    for (trim in 1..3) {
                        delay(350)
                        if (!_gimbalMoveRunning.value) { outcome = "interrupted"; break }
                        val live = presetFeedback()?.pose ?: break
                        val dy = goal.yawDeg - live.yawDeg
                        val dp = goal.pitchDeg - live.pitchDeg
                        if (kotlin.math.abs(dy) <= 0.6 && kotlin.math.abs(dp) <= 0.6) break
                        if (kotlin.math.abs(dy) > 10 || kotlin.math.abs(dp) > 10) {
                            Log.i(TAG, "gimbal-preset: trim skipped, off by yaw ${"%.1f".format(dy)} pitch ${"%.1f".format(dp)}")
                            break
                        }
                        Log.i(TAG, "gimbal-preset: trim $trim yaw ${"%.1f".format(dy)} pitch ${"%.1f".format(dp)}")
                        if (!sendPresetTarget(goal, 0.6)) break
                        delay(750)
                    }
                }
            } finally {
                // A newer preset tap cancelled this drive and owns the move state now.
                val current = gimbalPresetZoomJob === coroutineContext[kotlinx.coroutines.Job]
                if (!current) {
                } else if (outcome == "interrupted") {
                    datalink?.sendDuml(cmdSet = 0x04, cmdId = CameraCommands.CMD_GIMBAL_ANGLE,
                        payload = CameraCommands.gimbalTimedStop(), flags = 0, receiver = CameraCommands.RX_GIMBAL)
                } else if (_gimbalMoveRunning.value) {
                    _gimbalMoveRunning.value = false
                    moveDriving = false
                    gimbalRestedAt = SystemClock.elapsedRealtime()
                }
            }
            Log.i(TAG, "gimbal-preset: move ${index + 1} $outcome at ${presetFeedback()?.pose}")
            if (outcome == "not sent (feedback)") _controlNote.value = GimbalHudCopy.POSE_NOT_READY
            // Only while the lens still sits where it was: an operator zoom in between wins.
            fun pending() = kotlin.math.abs(zoom - _zoomReadout.value) > 0.05 && kotlin.math.abs(lensBefore - _zoomReadout.value) <= 0.05
            if (!zoomChange || outcome == "interrupted" || !pending()) return@launch
            applyGimbalPresetZoom(zoom)
            delay(2_500)
            if (pending() && !_gimbalMoveRunning.value) {
                Log.i(TAG, "gimbal-preset: zoom again ${CamFov.displayLabel(zoom)} (lens ${CamFov.displayLabel(_zoomReadout.value)})")
                applyGimbalPresetZoom(zoom)
            }
        }
        gimbalPresetZoomJob?.start()
    }

    private val presetsSkipZoom: Boolean
        get() = connectedCamera?.model?.name?.contains("Pocket 3", ignoreCase = true) == true

    private fun presetFeedback(): NativeGimbalFeedback? {
        val sample = datalink?.latestNativeProgramFeedback ?: return null
        return sample.takeIf { SystemClock.elapsedRealtimeNanos() / 1e9 - it.receivedAt in 0.0..0.3 }
    }

    /**
     * One timed target with its native pitch derived from the live pose (native falls 1 deg per
     * 1 deg of look-up, as in GimbalMoveEngine.planFromLive), so a handle that tilted since the
     * save does not skew the pitch.
     */
    private fun sendPresetTarget(way: GimbalWaypoint, seconds: Double): Boolean {
        val link = datalink ?: return false
        val sample = presetFeedback() ?: return false
        val live = sample.pose
        val liveNative = live.nativePitchDeg ?: return false
        val native = com.opencapture.opencine.motion.GimbalPath.wrapAngle(liveNative - (way.pitchDeg - live.pitchDeg))
        val payload = CameraCommands.gimbalTimedTarget(way.clamped().copy(nativePitchDeg = native), live,
            sample.nativePitch, liveNative, kotlin.math.round(seconds * 10) / 10) ?: return false
        link.sendDuml(cmdSet = 0x04, cmdId = CameraCommands.CMD_GIMBAL_ANGLE, payload = payload, flags = 0,
            receiver = CameraCommands.RX_GIMBAL)
        return true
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
# Multiview: presets 1-4 for the focused (blue-framed) tile in the empty strip under the grid. Same
# store as Live View (per camera id), same plain timed-target drive over that tile's own datalink,
# zoom after the pan. Hidden for tiles without a gimbal (Sony bodies) and while a tile is in Live View.
mkdir -p Apps/Android/app/src/main/kotlin/com/opencapture/openpocketcine/multiview
cat > Apps/Android/app/src/main/kotlin/com/opencapture/openpocketcine/multiview/MultiviewGimbalPresets.kt <<'KT'
package com.opencapture.openpocketcine.multiview

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opencapture.opencine.dji.DatalinkDriver
import com.opencapture.opencine.dji.NativeGimbalFeedback
import com.opencapture.opencine.dji.clamped
import com.opencapture.opencine.dji.CMD_GIMBAL_ANGLE
import com.opencapture.opencine.dji.CMD_GIMBAL_MODE
import com.opencapture.opencine.dji.gimbalRecenter
import com.opencapture.opencine.dji.CMD_ZOOM
import com.opencapture.opencine.dji.RX_GIMBAL
import com.opencapture.opencine.dji.gimbalTimedTarget
import com.opencapture.opencine.dji.zoomLens
import com.opencapture.opencine.motion.GimbalPath
import com.opencapture.opencine.motion.GimbalWaypoint
import com.opencapture.opencine.vocabulary.CamFov
import com.opencapture.opencine.vocabulary.CameraCommands
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val MV_PRESET_TAG = "MultiviewPresets"
private val MV_PRESET_SECONDS = doubleArrayOf(1.5, 4.0, 10.0)
private val MV_PRESET_PACE = listOf("FAST", "MID", "CINE")

/** The Live View preset store ("openpocketcine.gimbal-presets", `id#i` = yaw,pitch,zoom,nativePitch). */
internal class MultiviewPresetStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("openpocketcine.gimbal-presets", Context.MODE_PRIVATE)
    fun preset(id: String, i: Int): GimbalWaypoint? {
        val p = prefs.getString("$id#$i", null)?.split(',') ?: return null
        if (p.size < 3) return null
        return GimbalWaypoint(p[0].toDoubleOrNull() ?: return null, p[1].toDoubleOrNull() ?: return null,
            p[2].toDoubleOrNull() ?: return null, p.getOrNull(3)?.toDoubleOrNull())
    }
    fun save(id: String, i: Int, pose: GimbalWaypoint) {
        prefs.edit().putString("$id#$i", "${pose.yawDeg},${pose.pitchDeg},${pose.zoom},${pose.nativePitchDeg ?: ""}")
            .putInt("$id#active", i).apply()
    }
    fun active(id: String): Int = prefs.getInt("$id#active", -1)
    fun setActive(id: String, i: Int) = prefs.edit().putInt("$id#active", i).apply()
    var pace: Int
        get() = prefs.getInt("pace", 1).coerceIn(0, 2)
        set(value) = prefs.edit().putInt("pace", value.coerceIn(0, 2)).apply()
}

private fun freshFeedback(driver: DatalinkDriver): NativeGimbalFeedback? =
    driver.latestNativeProgramFeedback?.takeIf { SystemClock.elapsedRealtimeNanos() / 1e9 - it.receivedAt in 0.0..0.3 }

/** Same rule as the Live View preset: native pitch rebased on the live pose (1 deg per deg of look-up). */
private fun sendTarget(driver: DatalinkDriver, way: GimbalWaypoint, seconds: Double): Boolean {
    val sample = freshFeedback(driver) ?: return false
    val live = sample.pose
    val liveNative = live.nativePitchDeg ?: return false
    val native = GimbalPath.wrapAngle(liveNative - (way.pitchDeg - live.pitchDeg))
    val payload = CameraCommands.gimbalTimedTarget(way.clamped().copy(nativePitchDeg = native), live,
        sample.nativePitch, liveNative, kotlin.math.round(seconds * 10) / 10) ?: return false
    driver.sendDuml(cmdSet = 0x04, cmdId = CameraCommands.CMD_GIMBAL_ANGLE, payload = payload, flags = 0,
        receiver = CameraCommands.RX_GIMBAL)
    return true
}

private suspend fun drivePreset(driver: DatalinkDriver, goal: GimbalWaypoint, seconds: Double, lensNow: () -> Double, skipZoom: Boolean) {
    val target = goal.clamped()
    freshFeedback(driver)?.pose?.let { live ->
        if (live != live.clamped()) {
            Log.i(MV_PRESET_TAG, "live pose $live outside the reach; re-centering first")
            driver.sendDuml(cmdSet = 0x04, cmdId = CameraCommands.CMD_GIMBAL_MODE, payload = CameraCommands.gimbalRecenter(),
                receiver = CameraCommands.RX_GIMBAL)
            delay(2_000)
        }
    }
    val start = freshFeedback(driver)?.pose ?: run { Log.i(MV_PRESET_TAG, "no fresh gimbal feedback"); return }
    val lensBefore = lensNow()
    val span = target.yawDeg - start.yawDeg
    val legs = kotlin.math.max(1, kotlin.math.ceil(kotlin.math.abs(span) / 150.0).toInt())
    val legSeconds = (kotlin.math.round(seconds / legs * 10) / 10).coerceIn(0.5, 25.5)
    Log.i(MV_PRESET_TAG, "go from=$start to=$target ${seconds}s legs=$legs")
    run {
        for (leg in 1..legs) {
            val u = leg.toDouble() / legs
            val way = target.copy(yawDeg = start.yawDeg + span * u, pitchDeg = start.pitchDeg + (target.pitchDeg - start.pitchDeg) * u)
            if (!sendTarget(driver, way, legSeconds)) { Log.i(MV_PRESET_TAG, "leg $leg not sent"); return }
            delay((legSeconds * 1000).toLong() + 150)
        }
        for (trim in 1..3) {
            delay(350)
            val live = freshFeedback(driver)?.pose ?: break
            if (kotlin.math.abs(target.yawDeg - live.yawDeg) <= 0.6 && kotlin.math.abs(target.pitchDeg - live.pitchDeg) <= 0.6) break
            if (kotlin.math.abs(target.yawDeg - live.yawDeg) > 10 || kotlin.math.abs(target.pitchDeg - live.pitchDeg) > 10) {
                Log.i(MV_PRESET_TAG, "trim skipped, off by more than 10 deg at $live")
                break
            }
            if (!sendTarget(driver, target, 0.6)) break
            delay(750)
        }
    }
    Log.i(MV_PRESET_TAG, "arrived at ${freshFeedback(driver)?.pose}")
    val zoom = goal.zoom
    if (!skipZoom && zoom.isFinite() && zoom >= 1.0 && kotlin.math.abs(zoom - lensBefore) > 0.05 && kotlin.math.abs(lensNow() - lensBefore) <= 0.05) {
        repeat(2) {
            if (kotlin.math.abs(zoom - lensNow()) <= 0.05) return
            driver.sendDuml(0x02, CameraCommands.CMD_ZOOM, CameraCommands.zoomLens(CamFov.pinchLens(zoom)))
            Log.i(MV_PRESET_TAG, "zoom ${CamFov.displayLabel(zoom)}")
            delay(2_500)
        }
    }
}

/** Presets 1-4 and the pace chip for the focused tile; nothing for a tile without a gimbal. */
@Composable
internal fun MultiviewPresetBar(session: MultiviewSession, modifier: Modifier = Modifier) {
    if (session.tiles.any { it.liveModel != null }) return
    val tile = session.tiles.getOrNull(session.focusedIndex) ?: return
    val camera = tile.camera ?: return
    if (!camera.model.hasGimbal) return
    // Pocket 3: presets are pan/tilt only (operator, 2026-12-15).
    val skipZoom = camera.model.name.contains("Pocket 3", ignoreCase = true)
    val context = LocalContext.current
    val store = remember { MultiviewPresetStore(context) }
    val scope = rememberCoroutineScope()
    val jobs = remember { HashMap<Int, Job>() }
    var revision by remember { mutableIntStateOf(0) }
    var pace by remember { mutableIntStateOf(store.pace) }
    var note by remember { mutableStateOf<String?>(null) }
    val haptics = LocalHapticFeedback.current
    val id = camera.id
    val presets = remember(id, revision) { List(4) { store.preset(id, it) } }
    val active = remember(id, revision) { store.active(id) }
    fun lens(): Double = tile.settings.zoomFactor ?: 1.0
    Row(modifier.padding(bottom = 14.dp).background(Color(0xB3141618), RoundedCornerShape(26.dp)).padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(note ?: "CAM ${'A' + tile.index}", color = Color(0xCCFFFFFF), fontSize = 12.sp, modifier = Modifier.padding(horizontal = 6.dp))
        for (i in 0 until 4) {
            val set = presets[i] != null
            val on = set && i == active
            Box(
                Modifier.size(48.dp)
                    .background(when { on -> Color(0xF2FF6F4D); set -> Color(0xCC3A3F45); else -> Color(0x80000000) }, CircleShape)
                    .border(if (on) 2.dp else 1.dp, if (on) Color.White else Color(0x40FFFFFF), CircleShape)
                    .semantics { contentDescription = "Multiview gimbal preset ${i + 1}" + (if (on) " active" else if (set) " set" else " empty") }
                    .pointerInput(id, i, tile.index) {
                        detectTapGestures(
                            onTap = {
                                val driver = tile.driver
                                val goal = store.preset(id, i)
                                when {
                                    goal == null -> note = "Preset ${i + 1} empty · hold to save"
                                    driver == null -> note = "Camera not connected"
                                    else -> {
                                        store.setActive(id, i)
                                        revision += 1
                                        note = null
                                        jobs[tile.index]?.cancel()
                                        jobs[tile.index] = scope.launch {
                                            drivePreset(driver, goal, MV_PRESET_SECONDS[store.pace], ::lens, skipZoom)
                                        }
                                    }
                                }
                            },
                            onLongPress = {
                                val driver = tile.driver
                                val live = driver?.let(::freshFeedback)?.pose
                                if (live == null) {
                                    note = "Gimbal pose not ready"
                                } else {
                                    haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                                    val pose = live.copy(zoom = lens()).clamped()
                                    store.save(id, i, pose)
                                    revision += 1
                                    note = if (skipZoom) "Preset ${i + 1} saved" else "Preset ${i + 1} saved · ${CamFov.displayLabel(pose.zoom)}"
                                    Log.i(MV_PRESET_TAG, "save ${i + 1} camera=$id $pose")
                                }
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text("${i + 1}", color = if (set) Color.White else Color(0x80FFFFFF), fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
        }
        Box(
            Modifier.size(48.dp).background(Color(0x99000000), RoundedCornerShape(12.dp))
                .semantics { contentDescription = "Preset pace ${MV_PRESET_PACE[pace]}" }
                .pointerInput(pace) {
                    detectTapGestures(onTap = {
                        pace = (pace + 1) % 3
                        store.pace = pace
                    })
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(MV_PRESET_PACE[pace], color = Color(0xFFFFC857), fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
    }
}
KT
python3 - <<'PYMV'
p = "Apps/Android/app/src/main/kotlin/com/opencapture/openpocketcine/multiview/MultiviewScreen.kt"
s = open(p, encoding="utf-8").read()
old = "com.opencapture.opencine.appkit.MultiviewScreen(session.coordinator, session.screenHost, onClose)\n"
if s.count(old) != 1:
    raise SystemExit("gimbal-presets: MultiviewScreen anchor missing")
i = s.index(old)
line_start = s.rindex("\n", 0, i) + 1
indent = s[line_start:i]
new = (old.rstrip("\n") + "\n" + indent +
       "MultiviewPresetBar(session, Modifier.align(Alignment.BottomCenter))\n")
new = ("androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {\n" + indent + "    " + old + indent +
       "    MultiviewPresetBar(session, Modifier.align(Alignment.BottomCenter))\n" + indent + "}\n")
s = s[:i] + new + s[i + len(old):]
open(p, "w", encoding="utf-8", newline="\n").write(s)
PYMV
grep -q 'MultiviewPresetBar(session, Modifier.align(Alignment.BottomCenter))' Apps/Android/app/src/main/kotlin/com/opencapture/openpocketcine/multiview/MultiviewScreen.kt
echo "gimbal-presets: applied"
