#!/usr/bin/env bash
# Multiview borrowed Live View never runs the session's keepalive loop, so firstPictureSettled
# stays false and every gimbal stick, programmed move and gimbal setting is dropped.
# In a borrowed session the tile's decoder already presents the picture: count that as settled.
set -euo pipefail
f=../OpenCine/Android/dji/src/main/kotlin/com/opencapture/opencine/dji/PocketCameraSession.kt
sed -i 's/^    private var firstPictureSettled = false$/    private var firstPictureSettled = false\n    private val pictureSettled: Boolean\n        get() = firstPictureSettled || (isMultiviewBorrowed \&\& decoder.lastPresentedAt != null)/' "$f"
sed -i 's/!firstPictureSettled || isLiveVideoStale()/!pictureSettled || isLiveVideoStale()/' "$f"
sed -i 's/if (!firstPictureSettled || decoder.lastPresentedAt == null/if (!pictureSettled || decoder.lastPresentedAt == null/' "$f"
sed -i 's/warming = !firstPictureSettled ||/warming = !pictureSettled ||/' "$f"
sed -i 's/get() = firstPictureSettled \&\& decoder.lastPresentedAt/get() = pictureSettled \&\& decoder.lastPresentedAt/' "$f"
[ "$(grep -c -w 'pictureSettled' "$f")" -ge 5 ] || { echo "patch did not apply fully" >&2; exit 1; }
grep -n -w pictureSettled "$f"
