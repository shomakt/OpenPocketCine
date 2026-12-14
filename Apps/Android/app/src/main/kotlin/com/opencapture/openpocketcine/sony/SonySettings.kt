package com.opencapture.openpocketcine.sony

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opencapture.opencine.appkit.MultiviewSettingsCategory

/** Readable values for Sony's PTP encodings. */
object SonyFormat {
    fun iso(v: Long): String {
        if (v == SonyCamera.ISO_AUTO || (v and 0xFFFFFF) == 0xFFFFFFL) return "ISO AUTO"
        val base = v and 0xFFFFFF
        val ext = if (v and 0x10000000L != 0L) " ext" else ""
        val nr = when ((v shr 24) and 0x0F) { 1L -> " MFNR"; 2L -> " MFNR+"; else -> "" }
        return "ISO $base$ext$nr"
    }

    fun shutter(v: Long): String {
        if (v == 0L) return "BULB"
        if (v == 0xFFFFFFFFL || v == -1L) return "--"
        val num = (v shr 16) and 0xFFFF
        val den = v and 0xFFFF
        if (den == 0L) return "--"
        if (num == 1L && den > 1) return "1/$den"
        if (den == 10L) return if (num % 10 == 0L) "${num / 10}\"" else "${num / 10}.${num % 10}\""
        if (den == 1L) return "$num\""
        return "$num/$den"
    }

    fun fNumber(v: Long): String = when (v) {
        0xFFFDL -> "Closed"
        0xFFFEL, 0xFFFFL, 0L -> "F--"
        else -> if (v % 100 == 0L) "F${v / 100}" else "F%.1f".format(v / 100.0)
    }

    fun whiteBalance(v: Long): String = when (v) {
        0x0001L -> "Manual"
        0x0002L -> "AWB"
        0x0003L -> "One push"
        0x0004L -> "Daylight"
        0x0005L -> "Fluorescent"
        0x0006L -> "Tungsten"
        0x0007L -> "Flash"
        0x8001L -> "Fluor. warm"
        0x8002L -> "Fluor. cool"
        0x8003L -> "Fluor. day white"
        0x8004L -> "Fluor. daylight"
        0x8010L -> "Cloudy"
        0x8011L -> "Shade"
        0x8012L -> "Color temp"
        0x8020L, 0x8021L, 0x8022L -> "Custom ${v - 0x801F}"
        0x8023L -> "Custom"
        0x8030L -> "Underwater"
        else -> "WB 0x%04X".format(v)
    }

    fun focusMode(v: Long): String = when (v) {
        0x0001L -> "MF"
        0x0002L -> "AF-S"
        0x8004L -> "AF-C"
        0x8005L -> "AF-A"
        0x8006L -> "DMF"
        else -> "Focus 0x%04X".format(v)
    }

    fun focusArea(v: Long): String = when (v) {
        0x0001L -> "Wide"
        0x0002L -> "Zone"
        0x0003L -> "Center"
        0x0101L -> "Spot S"
        0x0102L -> "Spot M"
        0x0103L -> "Spot L"
        0x0104L -> "Expand spot"
        0x0201L -> "Track wide"
        0x0202L -> "Track zone"
        0x0203L -> "Track center"
        0x0204L -> "Track spot S"
        0x0205L -> "Track spot M"
        0x0206L -> "Track spot L"
        0x0207L -> "Track expand"
        else -> "Area 0x%04X".format(v)
    }

    fun kelvin(v: Long): String = when (v) {
        0L -> "<2500K"
        0xFFFFL -> ">9900K"
        else -> "${v}K"
    }
}

/** The Multiview settings popup's categories for a Sony tile. */
object SonySettings {
    val categories: List<MultiviewSettingsCategory> = listOf(
        MultiviewSettingsCategory.ISO,
        MultiviewSettingsCategory.SHUTTER,
        MultiviewSettingsCategory.APERTURE,
        MultiviewSettingsCategory.WB,
        MultiviewSettingsCategory.FOCUS,
    )

    val kelvinPresets: List<Long> = listOf(2800, 3200, 4300, 5000, 5600, 6500, 7500)
}

/** One settings category for a Sony link: the camera's accepted values as chips. */
@Composable
fun SonySettingsControls(link: SonyTileLink, category: MultiviewSettingsCategory, maxHeight: Float, locked: Boolean = false) {
    val state = link.state
    if (locked) {
        Text("Settings are locked on the stage.", color = Color(0xFFB0B0B0), fontSize = 13.sp, modifier = Modifier.padding(8.dp))
        return
    }
    Column(
        Modifier.fillMaxWidth().heightIn(max = maxHeight.dp).verticalScroll(rememberScrollState()).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (category) {
            MultiviewSettingsCategory.ISO -> {
                val iso = state.iso
                if ((iso == null || iso.choices.isEmpty()) && state.isoActual != null) {
                    // The body offers no ISO list (ISO AUTO in movie mode): show what it uses now.
                    Text("ISO: AUTO, now ${state.isoActual}", color = Color.White, fontSize = 13.sp)
                    Text("The camera offers no ISO list while ISO is AUTO. Set an ISO on the camera to choose it here.",
                        color = Color(0xFFB0B0B0), fontSize = 12.sp)
                } else {
                    PropChips(iso, SonyFormat::iso, "ISO") { v -> link.control("ISO") { it.setIso(v) } }
                }
            }
            MultiviewSettingsCategory.SHUTTER ->
                PropChips(state.shutter, SonyFormat::shutter, "Shutter") { v -> link.control("Shutter") { it.setShutter(v) } }
            MultiviewSettingsCategory.APERTURE ->
                PropChips(state.fNumber, SonyFormat::fNumber, "Iris") { v -> link.control("Iris") { it.setFNumber(v) } }
            MultiviewSettingsCategory.WB -> {
                PropChips(state.whiteBalance, SonyFormat::whiteBalance, "White balance") { v ->
                    link.control("White balance") { it.setWhiteBalance(v) }
                }
                KelvinRow(link, state)
            }
            MultiviewSettingsCategory.FOCUS -> SonyFocusControls(link, state)
            else -> Text("Not available on this Sony camera", color = Color.White)
        }
        link.note?.let { Text(it, color = Color(0xFFFF8A80), fontSize = 12.sp) }
    }
}

/** FOCUS: mode, area, one-shot AF and Near/Far steps (manual focus). */
@Composable
internal fun SonyFocusControls(link: SonyTileLink, state: SonyState) {
    PropChips(state.focusMode, SonyFormat::focusMode, "Focus mode") { v -> link.control("Focus mode") { it.setFocusMode(v) } }
    PropChips(state.focusArea, SonyFormat::focusArea, "Focus area") { v -> link.control("Focus area") { it.setFocusArea(v) } }
    val mf = state.focusMode?.current == SonyCamera.FOCUS_MF
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(enabled = !mf, onClick = {
            link.control("AF") { cam -> if (!cam.autoFocus()) link.postNote("AF: sent (no focus confirmation)") }
        }) { Text("AF") }
        Text(
            when (state.focusFound) { true -> "● in focus"; false -> "○ not in focus"; null -> "" },
            color = if (state.focusFound == true) Color(0xFF7CD992) else Color(0xFFB0B0B0), fontSize = 12.sp,
        )
    }
    Text(if (mf) "Manual focus: Near / Far" else "Near / Far drive the lens in MF (and DMF after AF).",
        color = Color(0xFFB0B0B0), fontSize = 12.sp)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (n in listOf(-7, -3, -1, 1, 3, 7)) {
            OutlinedButton(onClick = { link.control("Focus") { it.manualFocus(n) } }) {
                Text(if (n < 0) "Near ${-n}" else "Far $n")
            }
        }
    }
    Text("Tap the picture in full screen to focus there.", color = Color(0xFFB0B0B0), fontSize = 12.sp)
}

@Composable
internal fun KelvinRow(link: SonyTileLink, state: SonyState) {
    val temp = state.colorTemp
    Text(
        "Color temperature: " + (temp?.current?.let(SonyFormat::kelvin) ?: "--"),
        color = Color.White, fontSize = 13.sp,
    )
    val step = temp?.rangeStep?.takeIf { it > 0 } ?: 100L
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = {
            val v = ((temp?.current ?: 5600L) - step).coerceAtLeast(temp?.rangeMin ?: 2500L)
            link.control("Color temp") { it.setColorTemp(v) }
        }) { Text("−$step") }
        OutlinedButton(onClick = {
            val v = ((temp?.current ?: 5600L) + step).coerceAtMost(temp?.rangeMax ?: 9900L)
            link.control("Color temp") { it.setColorTemp(v) }
        }) { Text("+$step") }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (k in SonySettings.kelvinPresets) {
            FilterChip(
                selected = temp?.current == k && state.whiteBalance?.current == SonyCamera.WB_COLOR_TEMP,
                onClick = { link.control("Color temp") { it.setColorTemp(k) } },
                label = { Text("${k}K") },
            )
        }
    }
}

@Composable
internal fun PropChips(prop: SonyProp?, format: (Long) -> String, title: String, set: (Long) -> Unit) {
    if (prop == null) {
        Text("$title: waiting for the camera", color = Color.White)
        return
    }
    Text("$title: ${format(prop.current)}" + if (!prop.writable || !prop.enabled) " (locked on camera)" else "",
        color = Color.White, fontSize = 13.sp)
    val values = prop.choices.ifEmpty { listOf(prop.current) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (v in values) {
            FilterChip(
                selected = v == prop.current,
                enabled = prop.writable && prop.enabled,
                onClick = { set(v) },
                label = { Text(format(v)) },
            )
        }
    }
}
