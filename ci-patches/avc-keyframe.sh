#!/usr/bin/env bash
# Pocket 3 sends H.264. Its P-slice header byte 0x21 (nal_ref_idc=1, type 1) reads as HEVC type 16
# (BLA), so every P-frame was taken for a keyframe: the gates opened on undecodable frames and no
# keyframe was requested -> picture for a moment, then black. A base-layer HEVC header always has
# bit 0 clear; the real AVC IDR check (type 5) stays. HevcDecoder no longer trusts the HEVC-typed
# summary string either.
set -euo pipefail
a=../OpenCine/Android/media/src/main/kotlin/com/opencapture/opencine/media/LiveAccessUnit.kt
d=../OpenCine/Android/decoder/src/main/kotlin/com/opencapture/opencine/decoder/HevcDecoder.kt
sed -i 's/            if (hevcType in 16..21) return true/            if (hevcType in 16..21 \&\& (first and 0x01) == 0) return true/' "$a"
sed -i 's/val idr = LiveAccessUnit.isIdrPicture(types, accessUnit)/val idr = LiveAccessUnit.isIdrPicture("", accessUnit)/' "$d"
grep -n 'hevcType in 16..21 && (first and 0x01) == 0' "$a"
grep -n 'isIdrPicture("", accessUnit)' "$d"
# Same misread in the codec fallback: an AVC slice (odd NAL type, bit 0 set) is never a base-layer HEVC header.
v=../OpenCine/Android/media/src/main/kotlin/com/opencapture/opencine/media/LiveVideo.kt
sed -i 's/        accessUnitCarriesKeyframe(annexB, detect(annexB) ?: LiveVideoCodec.HEVC)/        accessUnitCarriesKeyframe(annexB, detect(annexB) ?: if (Hevc.nalHeaders(annexB).any { (it.toInt() and 0x01) != 0 }) LiveVideoCodec.AVC else LiveVideoCodec.HEVC)/' "$v"
grep -n 'LiveVideoCodec.AVC else LiveVideoCodec.HEVC)' "$v"
