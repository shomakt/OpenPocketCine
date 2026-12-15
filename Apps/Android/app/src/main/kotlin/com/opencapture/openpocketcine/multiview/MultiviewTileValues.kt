package com.opencapture.openpocketcine.multiview

import com.opencapture.opencine.appkit.MultiviewReadout
import com.opencapture.opencine.appkit.MultiviewRecordContext
import com.opencapture.opencine.appkit.MultiviewTally
import com.opencapture.opencine.appkit.MultiviewTileReadings
import com.opencapture.opencine.appkit.recordContext
import com.opencapture.opencine.core.PowerStatus
import com.opencapture.opencine.cameracontrols.cameraBatteryReadoutLabel
import com.opencapture.opencine.vocabulary.CameraCommands
import com.opencapture.opencine.vocabulary.CameraStatus
import com.opencapture.opencine.vocabulary.StorageReadout
import com.opencapture.opencine.vocabulary.storageReadout
import com.opencapture.opencine.media.storageReadout
import com.opencapture.opencine.core.StorageStatus
import com.opencapture.opencine.vocabulary.VideoResolution

/** Display values come from the existing throttled tile status; no telemetry polling. */
internal data class MultiviewTileReadouts(
    val letter: String,
    val name: String,
    val model: String,
    val timecode: String,
    val battery: String,
    val storage: String,
    val recording: String,
    val isRecording: Boolean,
    val format: String,
    val recovery: String?,
)

internal fun multiviewTileReadouts(
    index: Int, name: String, model: String, settings: CameraStatus, timecode: String?,
    recordingObservation: Boolean?, recordingBusy: Boolean,
    recovering: Boolean, hasPicture: Boolean, failure: String?,
    power: PowerStatus,
    colorFamily: String = "pocket",
    storage: StorageStatus? = null,
): MultiviewTileReadouts {
    val elapsed = settings.recordElapsedSec.coerceAtLeast(0)
    // As iOS: the last reported observation is shown even when status is stale.
    val recording = MultiviewTally.text(
        recording = recordingObservation,
        seconds = elapsed, waiting = recordingBusy, holding = recovering, failed = failure != null,
    )
    val resolution = VideoResolution.fromRaw(settings.resolutionCode)?.label ?: "—"
    val fps = if (settings.fps > 0) "${settings.fps}p" else "—"
    val color = if (settings.colorMode < 0) "—" else CameraCommands.colorLabel(settings.colorMode, colorFamily)
    return MultiviewTileReadouts(
        letter = ('A' + index.coerceIn(0, 3)).toString(), name = name, model = model,
        timecode = timecode ?: "\u2014",
        battery = cameraBatteryReadoutLabel(power.batteryReading) ?: "\u2014",
        storage = (if (storage != null) storage.storageReadout else settings.storageReadout)?.free ?: StorageReadout.UNAVAILABLE,
        recording = recording, isRecording = recordingObservation == true,
        format = "$resolution $fps · $color",
        recovery = when {
            failure != null -> "Connection needs attention"
            recovering -> "Restoring picture…"
            !hasPicture -> "Waiting for picture…"
            else -> null
        },
    )
}

internal fun multiviewExposureReadouts(settings: CameraStatus): List<Pair<String, String>> = listOf(
    "ISO" to if (settings.iso > 0) settings.iso.toString() else "—",
    "SHUTTER" to if (settings.shutterDenom > 0) "1/${settings.shutterDenom}" else "—",
    "WB" to when {
        settings.wbMode == CameraCommands.WB_AUTO -> "Auto"
        settings.wbMode < 0 -> "—"
        settings.wbKelvin > 0 -> "${settings.wbKelvin}K"
        else -> "—"
    },
    "FOCUS" to settings.focusLabel,
)

/** The program readouts and Grid's in-tile row. */
internal fun multiviewStageReadouts(settings: CameraStatus): List<MultiviewReadout> =
    multiviewExposureReadouts(settings).map { (title, value) -> MultiviewReadout(title, value) }

/** Pocket's camera readings for one slot, null while it is empty; the shared stage tile adds its own. */
internal fun MultiviewSession.tileReadings(index: Int): MultiviewTileReadings? {
    val tile = tiles[index]
    val camera = tile.camera ?: return null
    if (tile.isSonyTile) return sonyTileReadings(camera.name, camera.model.name, tile.sony.state, tile.sony.hasPicture, tile.sony.signalLine(),
        tile.sony.recordingSince?.let { ((android.os.SystemClock.elapsedRealtime() - it) / 1000).toInt() })
    val power = tile.control.current.power
    val readouts = multiviewTileReadouts(
        index, camera.name, camera.model.name, tile.settings, tile.timecodeReadout,
        tile.recordingObservation?.first, tile.recordingBusy, tile.recovering, tile.hasPicture, tile.failureMessage,
        power = power, colorFamily = camera.model.family, storage = tile.control.snapshots.value.storage,
    )
    return MultiviewTileReadings(
        name = camera.name, model = camera.model.name, format = readouts.format, storage = readouts.storage,
        timecode = tile.timecodeReadout, readouts = multiviewStageReadouts(tile.settings),
        recordingSeconds = tile.settings.recordElapsedSec.coerceAtLeast(0), power = power,
        hasPicture = tile.hasPicture,
    )
}

/** The record plan for every camera (null) or one slot, with what blocks it now. */
internal fun MultiviewSession.recordContext(slot: Int?): MultiviewRecordContext = coordinator.recordContext(slot)

/** sony-build: a Sony tile's program readouts from its PTP properties (ISO, shutter, WB, iris, battery icon). */
internal fun sonyStageReadouts(state: com.opencapture.openpocketcine.sony.SonyState): List<MultiviewReadout> {
    val F = com.opencapture.openpocketcine.sony.SonyFormat
    val iso = state.iso
    val isoText = when {
        iso != null && iso.choices.isNotEmpty() && iso.current != 0L ->
            F.iso(iso.current).removePrefix("ISO ").let { if (it == "AUTO") "A " + (state.isoActual?.toString() ?: "") else it }.trim()
        state.isoActual != null -> "A ${state.isoActual}"
        else -> "\u2014"
    }
    val shutter = state.shutter?.current?.let(F::shutter) ?: "\u2014"
    val wb = state.whiteBalance?.current?.let { v ->
        when (v) {
            com.opencapture.openpocketcine.sony.SonyCamera.WB_COLOR_TEMP -> state.colorTemp?.current?.let(F::kelvin) ?: "K"
            0x0002L -> "Auto"
            else -> F.whiteBalance(v)
        }
    } ?: "\u2014"
    val iris = state.fNumber?.current?.let(F::fNumber) ?: "\u2014"
    return listOf(
        MultiviewReadout("ISO", isoText), MultiviewReadout("SHUTTER", shutter),
        MultiviewReadout("WB", wb), MultiviewReadout("IRIS", iris),
    )
}

/** Movie time left on the card, "2h59m" / "12m"; "CARD FULL" at zero. */
internal fun sonyMediaLabel(seconds: Long): String = when {
    seconds <= 0L -> "CARD FULL"
    seconds >= 3600L -> "%dh%02dm".format(seconds / 3600, (seconds % 3600) / 60)
    else -> "${seconds / 60}m"
}

internal fun sonyTileReadings(
    name: String, model: String, state: com.opencapture.openpocketcine.sony.SonyState, hasPicture: Boolean,
    signal: String = "",
    recordingSeconds: Int? = null,
): MultiviewTileReadings {
    val now = com.opencapture.opencine.core.MonotonicInstant.now()
    val battery = when {
        state.battery != null -> com.opencapture.opencine.core.ObservedValue(
            state.battery / 100.0, com.opencapture.opencine.core.ObservationOrigin.CAMERA_REPORTED, now,
            precision = com.opencapture.opencine.core.ObservationPrecision.Exact,
        )
        state.batteryBars != null -> com.opencapture.opencine.core.ObservedValue(
            state.batteryBars.first.toDouble() / state.batteryBars.second, com.opencapture.opencine.core.ObservationOrigin.CAMERA_REPORTED, now,
            precision = com.opencapture.opencine.core.ObservationPrecision.Quantized(1.0 / state.batteryBars.second),
        )
        else -> com.opencapture.opencine.core.ObservedValue.unknown
    }
    val power = PowerStatus(
        battery = battery,
        externalPower = if (state.externalPower) com.opencapture.opencine.core.ObservedValue(
            true, com.opencapture.opencine.core.ObservationOrigin.CAMERA_REPORTED, now,
        ) else com.opencapture.opencine.core.ObservedValue.unknown,
    )
    return MultiviewTileReadings(
        name = name, model = model, format = "Sony", storage = listOfNotNull(signal.ifEmpty { null }, state.mediaSeconds?.let(::sonyMediaLabel))
            .joinToString("  ").ifEmpty { MultiviewTally.UNAVAILABLE },
        timecode = null, readouts = sonyStageReadouts(state), recordingSeconds = recordingSeconds, power = power,
        hasPicture = hasPicture,
    )
}
