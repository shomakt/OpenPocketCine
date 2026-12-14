#!/usr/bin/env bash
# Multiview tile mirrored the Pocket 4P picture while its gimbal faced forward: the pose seed latches
# commanded180 = true for good whenever the first attitude after join reads |yaw| > 90 deg, so a head
# panned sideways at connect (or a yaw the 4P reports on another reference) mirrors the tile forever.
# A tile now mirrors only when the body itself reports the selfie face as well.
set -euo pipefail
f=Apps/Android/app/src/main/kotlin/com/opencapture/openpocketcine/multiview/MultiviewSession.kt
flip='(pose.poseViewFlip \&\& pose.face == com.opencapture.opencine.vocabulary.CameraCommands.GIMBAL_FACE_SELFIE)'
perl -0pi -e "s/            if \(liveModel == null\) poseViewFlip = pose\.poseViewFlip\n/            if (liveModel == null) {\n                val flip = $flip\n                if (flip != poseViewFlip) multiviewLog(\"multiview: tile mirror=\\\$flip commanded180=\\\${pose.commanded180} face=\\\${pose.face} yaw=\\\${pose.yawTenthDeg}\")\n                poseViewFlip = flip\n            }\n/" "$f"
perl -0pi -e "s/        tile\.poseViewFlip = tile\.pose\.poseViewFlip\n/        tile.poseViewFlip = tile.${flip//pose./pose.}\n/" "$f"
perl -0pi -e 's/tile\.\(pose\.poseViewFlip && pose\.face/(tile.pose.poseViewFlip \&\& tile.pose.face/' "$f"
[ "$(grep -c 'GIMBAL_FACE_SELFIE' "$f")" -ge 2 ] || { echo "multiview-no-false-mirror did not apply" >&2; exit 1; }
grep -n 'GIMBAL_FACE_SELFIE\|tile mirror=' "$f"
