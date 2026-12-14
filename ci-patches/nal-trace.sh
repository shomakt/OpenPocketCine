#!/usr/bin/env bash
# Measurement + fix for the Pocket 3 (AVC) black tile.
# 1) NalTrace: writes the NAL header bytes the decoder receives to diagnostics/nal.log
#    (Honor hides app logcat), so we can see what the camera sends while the decoder waits.
# 2) An AVC AU that carries an SPS (odd header byte, type 7) counts as random access: DJI AVC
#    sends SPS/PPS in front of its intra frames. HEVC headers are always even, so HEVC is unaffected.
set -euo pipefail
dir=../OpenCine/Android/decoder/src/main/kotlin/com/opencapture/opencine/decoder
cat > "$dir/NalTrace.kt" <<'KT'
package com.opencapture.opencine.decoder

import java.io.File

internal object NalTrace {
    private val file = File("/sdcard/Android/data/com.opencapture.openpocketcine.perf/files/diagnostics/nal.log")
    private var lines = 0
    private var seen = 0L

    @Synchronized
    fun note(codec: String?, idr: Boolean, awaiting: Boolean, configured: Boolean, au: ByteArray) {
        seen += 1
        val heads = StringBuilder()
        var i = 0
        while (i + 3 < au.size && heads.length < 60) {
            if (au[i].toInt() == 0 && au[i + 1].toInt() == 0 && au[i + 2].toInt() == 1) {
                heads.append(String.format("%02x ", au[i + 3].toInt() and 0xFF)); i += 3
            } else i += 1
        }
        val key = idr || heads.contains("67") || heads.contains("27") || heads.contains("47") ||
            heads.contains("65") || heads.contains("25") || heads.contains("45")
        if (!(awaiting || key) && seen % 100L != 0L) return
        if (lines > 20000) return
        lines += 1
        try {
            file.appendText("${System.currentTimeMillis()} codec=$codec idr=$idr await=$awaiting cfg=$configured n=$seen bytes=${au.size} heads=$heads\n")
        } catch (_: Throwable) {}
    }
}
KT
d=$dir/HevcDecoder.kt
sed -i 's/^        if (idr) pendingIdr = accessUnit.copyOf()$/        NalTrace.note(liveCodec?.name, idr, randomAccess.awaitingIdr, configured, accessUnit)\n        if (idr) pendingIdr = accessUnit.copyOf()/' "$d"
grep -n 'NalTrace.note' "$d"
a=../OpenCine/Android/media/src/main/kotlin/com/opencapture/opencine/media/LiveAccessUnit.kt
sed -i 's/^            if (first and 0x1F == 5) return true$/            if (first and 0x1F == 5) return true\n            if ((first and 0x01) == 1 \&\& (first and 0x1F) == 7) return true/' "$a"
grep -n '(first and 0x1F) == 7' "$a"
