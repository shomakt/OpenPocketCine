package com.opencapture.openpocketcine.multiview

import android.media.AudioManager
import android.media.ToneGenerator
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** DJI has no "time left" reading: at ~130 Mb/s (4K) ten minutes take about 9.8 GB. */
private const val DJI_TEN_MINUTES_MB = 9_800

/**
 * sony-build: what needs the operator now, per camera: battery under 15 %, card under ten minutes
 * or full, no picture for 3 s or a dropped link. Sony bodies report no temperature over PTP/IP and
 * DJI's status carries none either, so overheating is not shown.
 */
internal fun MultiviewSession.alerts(now: Long = SystemClock.elapsedRealtime()): List<Pair<String, String>> {
    val out = mutableListOf<Pair<String, String>>()
    for (t in tiles) {
        val cam = t.camera ?: continue
        val name = cam.name
        fun add(kind: String, text: String) { out += "${t.index}:$kind" to "$name: $text" }
        if (t.isSonyTile) {
            val s = t.sony.state
            val low = (s.battery?.let { it < 15 } ?: false) || (s.batteryBars?.let { it.first == 0 } ?: false)
            if (low && !s.externalPower) add("battery", "battery low")
            s.mediaSeconds?.let { if (it <= 0L) add("card", "card full or missing") else if (it < 600L) add("card", "card < 10 min") }
            when {
                t.sony.failed != null || (t.failureMessage != null && !t.connecting) -> add("link", "disconnected")
                t.sony.hasPicture && t.sony.lastJpegAt > 0L && now - t.sony.lastJpegAt > 3_000L -> add("picture", "no picture")
            }
        } else {
            val st = t.settings
            if (st.batteryPercent in 0..14) add("battery", "battery ${st.batteryPercent} %")
            if (st.storageTotalMb > 0) {
                if (st.storageFreeMb <= 0) add("card", "card full") else if (st.storageFreeMb < DJI_TEN_MINUTES_MB) add("card", "card < 10 min")
            }
            val last = t.decoder.lastPresentedAt
            when {
                t.failureMessage != null && !t.connecting -> add("link", "disconnected")
                t.hasPicture && last != null && now - last > 3_000L -> add("picture", "no picture")
            }
        }
    }
    return out
}

/** The alert strip at the top of the stage; one beep and one buzz when a new alert appears. */
@Composable
internal fun MultiviewAlertStrip(session: MultiviewSession, modifier: Modifier = Modifier) {
    var shown by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    val view = LocalView.current
    LaunchedEffect(session) {
        val seen = HashSet<String>()
        val tone = runCatching { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 70) }.getOrNull()
        try {
            while (true) {
                val now = session.alerts()
                val keys = now.map { it.first }.toSet()
                val fresh = keys - seen
                if (fresh.isNotEmpty()) {
                    tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 180)
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    multiviewLog("multiview: alert ${now.filter { it.first in fresh }.joinToString(" · ") { it.second }}")
                }
                // An alert that clears and comes back alerts again.
                seen.retainAll(keys)
                seen.addAll(keys)
                shown = now
                delay(1_000)
            }
        } finally {
            tone?.release()
        }
    }
    if (shown.isEmpty()) return
    Text(
        "⚠ " + shown.joinToString("   ·   ") { it.second },
        color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
        modifier = modifier.widthIn(max = 900.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xE6C62828))
            .padding(horizontal = 14.dp, vertical = 7.dp),
    )
}
