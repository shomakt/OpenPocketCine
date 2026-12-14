#!/usr/bin/env bash
# Multiview tile shows its link signal (4 bars, from the frames its own decoder takes in per second
# against 25 fps, OperatorLinkHealth.bars; dots without picture) and the tablet's Wi-Fi band and
# channel (the shared network the cameras stream over), before the free storage.
set -euo pipefail
s=Apps/Android/app/src/main/kotlin/com/opencapture/openpocketcine/multiview/MultiviewSession.kt
f=Apps/Android/app/src/main/kotlin/com/opencapture/openpocketcine/multiview/MultiviewTileValues.kt
perl -0pi -e 's/    private val app = context\.applicationContext\n/    internal val app = context.applicationContext\n/' "$s"
grep -q 'internal val app = context.applicationContext' "$s" || { echo "multiview-tile-signal: app not exposed" >&2; exit 1; }
perl -0pi -e 's/name = camera\.name, model = camera\.model\.name, format = readouts\.format, storage = readouts\.storage,/name = camera.name, model = camera.model.name, format = readouts.format,\n        storage = multiviewSignalLine(app, tile.decoder, tile.hasPicture) + "  " + readouts.storage,/' "$f"
cat >> "$f" <<'KT'

private class MultiviewSignalSample(var frames: Int, var at: Long, var fps: Double = -1.0)
private val multiviewSignalSamples = java.util.WeakHashMap<Any, MultiviewSignalSample>()
private var multiviewWifiLabel = ""
private var multiviewWifiAt = 0L

/** "▂▄▆█ 5 GHz ch36": the tile's received frame rate against 25 fps, then the tablet's Wi-Fi band. */
internal fun multiviewSignalLine(app: android.content.Context, decoder: com.opencapture.opencine.decoder.HevcDecoder,
    hasPicture: Boolean): String {
    val now = android.os.SystemClock.elapsedRealtime()
    val frames = decoder.framesEnqueued.get()
    return synchronized(multiviewSignalSamples) {
        val s = multiviewSignalSamples.getOrPut(decoder) { MultiviewSignalSample(frames, now) }
        val dt = now - s.at
        if (frames < s.frames) { s.frames = frames; s.at = now; s.fps = -1.0 }
        else if (dt >= 1000L) { s.fps = (frames - s.frames) * 1000.0 / dt; s.frames = frames; s.at = now }
        val stale = decoder.lastPresentedAt?.let { now - it > 2000L } ?: true
        val bars = when {
            !hasPicture || stale -> 0
            s.fps < 0.0 -> 4
            else -> com.opencapture.opencine.cameracontrols.OperatorLinkHealth.bars(true, 1, true, s.fps)
        }
        if (now - multiviewWifiAt > 3000L || multiviewWifiAt == 0L) {
            multiviewWifiAt = now
            multiviewWifiLabel = runCatching {
                val wifi = app.getSystemService(android.content.Context.WIFI_SERVICE) as android.net.wifi.WifiManager
                @Suppress("DEPRECATION") val mhz = wifi.connectionInfo?.frequency ?: -1
                when {
                    mhz in 2401..2499 -> "2.4 GHz ch${(mhz - 2407) / 5}"
                    mhz in 4900..5899 -> "5 GHz ch${(mhz - 5000) / 5}"
                    mhz in 5925..7125 -> "6 GHz ch${(mhz - 5950) / 5}"
                    else -> ""
                }
            }.getOrDefault("")
        }
        "▂▄▆█".take(bars) + "·".repeat(4 - bars) + (if (multiviewWifiLabel.isEmpty()) "" else " $multiviewWifiLabel")
    }
}
KT
grep -q 'multiviewSignalLine(app, tile.decoder' "$f" || { echo "multiview-tile-signal did not apply" >&2; exit 1; }
grep -n 'multiviewSignalLine' "$f"
